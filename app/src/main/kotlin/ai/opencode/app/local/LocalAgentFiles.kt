package ai.opencode.app.local

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class LocalAgentFiles(private val files: LocalFiles) {
    enum class Mode(val wireValue: String) {
        Primary("primary"), Subagent("subagent"), All("all");

        companion object {
            fun fromWire(value: String) = entries.firstOrNull { it.wireValue == value } ?: Primary
        }
    }

    data class Agent(
        val file: String,
        val name: String,
        val description: String,
        val model: String,
        val permissions: String,
        val instructions: String,
        val mode: Mode = Mode.Primary,
    )
    private val index = "home/.config/opencode/android-agents-index.json"
    private fun paths(): List<String> {
        val file = files.resolve(index)
        if (!file.exists()) return emptyList()
        val array = JSONArray(file.readText())
        return (0 until array.length()).map { array.getString(it) }.also { paths -> require(paths.size <= 128 && paths.all { it.matches(Regex("home/\\.config/opencode/(?:modes|android-agents)/android-[a-f0-9-]+\\.md")) }) }
    }
    fun list(): List<Agent> = paths().map { read(it) }
    /** List rows need metadata only; load the real instruction body when opening an editor. */
    fun listMetadata(): List<Agent> = paths().map { path ->
        val header = files.resolve(path).bufferedReader(Charsets.UTF_8).use { reader ->
            require(reader.readLine() == "---") { "Cabeçalho de agente inválido" }
            val text = StringBuilder()
            while (true) {
                val line = reader.readLine() ?: error("Cabeçalho de agente incompleto")
                if (line == "---") break
                text.append(line).append('\n'); require(text.length <= 131072) { "Metadados de agente grandes demais" }
            }
            JSONObject(text.toString())
        }
        Agent(path, header.getString("name"), header.optString("description"), header.optString("model"), header.optJSONArray("permissions")?.toString(2) ?: "[]", "", Mode.fromWire(header.optString("mode")))
    }
    fun read(path: String): Agent {
        require(path in paths())
        val text = files.read(path).text
        require(text.startsWith("---\n")) { "Cabeçalho de agente inválido; abra o Markdown no editor de arquivos" }
        val end = text.indexOf("\n---\n", 4); require(end > 0)
        val data = JSONObject(text.substring(4, end))
        return Agent(path, data.getString("name"), data.optString("description"), data.optString("model"), data.optJSONArray("permissions")?.toString(2) ?: "[]", text.substring(end + 5), Mode.fromWire(data.optString("mode")))
    }
    @Synchronized fun save(agent: Agent): Agent {
        require(agent.name.isNotBlank() && agent.name.length <= 80 && '\n' !in agent.name && '\u0000' !in agent.name)
        require(agent.name.trim().lowercase() !in setOf("build", "plan", "explore", "general", "compaction", "title", "summary", "android-review")) { "Nome reservado pelo motor" }
        val paths = paths()
        require(agent.file.isNotEmpty() || paths.size < 128) { "Limite de 128 agentes personalizados" }
        require(listMetadata().none { it.file != agent.file && it.name == agent.name.trim() }) { "Já existe um agente com esse nome" }
        require(agent.model.isBlank() || agent.model.matches(Regex("[^/#\\s]+/[^#\\s]+(?:#[^#\\s]+)?")))
        val rules = JSONArray(agent.permissions)
        require(rules.length() <= 256)
        for (i in 0 until rules.length()) { val rule = rules.getJSONObject(i); require(rule.getString("effect") in listOf("allow", "ask", "deny")); require(rule.getString("action").isNotBlank()); rule.getString("resource") }
        val path = agent.file.ifEmpty { "home/.config/opencode/android-agents/android-${UUID.randomUUID()}.md" }
        require(agent.file.isEmpty() || path in paths)
        val metadata = JSONObject().put("name", agent.name.trim()).put("description", agent.description).put("mode", agent.mode.wireValue).put("permissions", rules)
        if (agent.model.isNotBlank()) metadata.put("model", agent.model.trim())
        files.save(files.read(path), "---\n${metadata.toString(2)}\n---\n${agent.instructions}")
        if (path !in paths) try { writeIndex(paths + path) } catch (e: Exception) { files.resolve(path).delete(); throw e }
        return read(path)
    }
    fun duplicate(agent: Agent): Agent = save(read(agent.file).copy(file = "", name = agent.name.take(60) + " cópia " + UUID.randomUUID().toString().take(4)))
    @Synchronized fun delete(agent: Agent) {
        require(agent.file in paths())
        val source = files.resolve(agent.file)
        val trash = files.resolve("agent-trash/${UUID.randomUUID()}.md").apply { parentFile!!.mkdirs() }
        val remaining = paths() - agent.file
        java.nio.file.Files.move(source.toPath(), trash.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        try { writeIndex(remaining) } catch (e: Exception) {
            runCatching { java.nio.file.Files.move(trash.toPath(), source.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE) }
            throw e
        }
    }
    @Synchronized fun move(agent: Agent, delta: Int) {
        val list = paths().toMutableList(); val from = list.indexOf(agent.file); require(from >= 0)
        val to = (from + delta).coerceIn(0, list.lastIndex); java.util.Collections.swap(list, from, to); writeIndex(list)
    }
    /** Native explicit config is streamed from the actual Markdown, never passed as a giant env value. */
    fun writeRuntimeConfiguration(): java.io.File {
        val destination = java.io.File(files.root, "runtime-agents.json")
        require(!java.nio.file.Files.isSymbolicLink(destination.toPath())) { "Configuração de runtime não pode ser um link" }
        val temporary = java.io.File(files.root, ".runtime-agents-${UUID.randomUUID()}.tmp")
        try {
            java.nio.file.Files.newBufferedWriter(temporary.toPath(), Charsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { output ->
                output.write("{\"agents\":{\"android-review\":")
                output.write(reviewer().toString())
                paths().forEach { path ->
                    val agent = read(path)
                    val value = JSONObject().put("mode", agent.mode.wireValue).put("description", agent.description).put("system", agent.instructions).put("permissions", JSONArray(agent.permissions))
                    if (agent.model.isNotBlank()) value.put("model", agent.model)
                    output.write(",")
                    output.write(JSONObject.quote(agent.name).replace("{file:", "\\u007bfile:").replace("{env:", "\\u007benv:")); output.write(":"); output.write(value.toString().replace("{file:", "\\u007bfile:").replace("{env:", "\\u007benv:"))
                }
                output.write("}}")
            }
            java.nio.file.Files.move(temporary.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            return destination
        } finally { temporary.delete() }
    }
    private fun reviewer(): JSONObject {
        val permissions = JSONArray()
        fun rule(action: String, resource: String, effect: String) {
            permissions.put(JSONObject().put("action", action).put("resource", resource).put("effect", effect))
        }
        rule("*", "*", "deny")
        for (tool in listOf("read", "grep", "glob")) rule(tool, "*", "allow")
        rule("read", "*.env", "deny")
        rule("read", "*.env.*", "deny")
        return JSONObject()
            .put("mode", Mode.Subagent.wireValue)
            .put("description", "Independent, read-only review of changes against the original requirements and recorded evidence.")
            .put("system", "Review the original request, requirements, actual diff, and test evidence supplied by the caller. Inspect relevant project files. Prioritize correctness, regressions, error paths and missing tests; separate confirmed findings from hypotheses. For each finding provide severity, file and line, reproduction or evidence, expected versus actual behavior, and a focused recommendation. Report uncovered requirements and what you could not verify. Return no findings only when supported by inspected evidence. Never claim execution of tests you were not allowed to run.")
            .put("permissions", permissions)
    }

    private fun writeIndex(paths: List<String>) { files.save(files.read(index), JSONArray(paths).toString(2) + "\n") }
}
