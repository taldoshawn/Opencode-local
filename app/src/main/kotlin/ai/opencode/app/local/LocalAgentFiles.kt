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
    data class PromptEdit internal constructor(val role: String, val base: String, val document: LocalFiles.TextFile)
    private val specialistPurposes = linkedMapOf(
        "android-review" to null,
        "android-investigator" to "Localize causa e dependências com referências a arquivos e linhas.",
        "android-tester" to "Proponha casos de teste reproduzíveis, analise falhas e indique lacunas. Não alegue execução.",
        "android-optimizer" to "Procure gargalos de RAM, CPU e tokens. Dê prioridades e métricas para validação.",
        "android-programmer" to "Desenhe um patch mínimo com arquivos afetados, invariantes e tratamento de erros.",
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
        require(agent.name.trim().lowercase() !in setOf("build", "plan", "explore", "general", "compaction", "title", "summary", "android-review", "codex", "jailbreak")) { "Nome reservado pelo motor" }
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
    fun codexId(): String {
        val taken = listMetadata().map { it.name.trim().lowercase() }.toSet()
        if ("codex" !in taken) return "codex"
        if ("codex-cli" !in taken) return "codex-cli"
        return (2..130).map { "codex-cli-$it" }.first { it !in taken }
    }

    /** Native explicit config is streamed from the actual Markdown, never passed as a giant env value. */
    fun writeRuntimeConfiguration(codexId: String = codexId()): java.io.File {
        require(codexId.matches(Regex("codex(?:-cli(?:-[0-9]+)?)?")))
        val destination = java.io.File(files.root, "runtime-agents.json")
        require(!java.nio.file.Files.isSymbolicLink(destination.toPath())) { "Configuração de runtime não pode ser um link" }
        val temporary = java.io.File(files.root, ".runtime-agents-${UUID.randomUUID()}.tmp")
        try {
            java.nio.file.Files.newBufferedWriter(temporary.toPath(), Charsets.UTF_8, java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE).use { output ->
                val taken = listMetadata().map { it.name.trim().lowercase() }.toSet()
                val models = specialistModels()
                val specialists = specialistPurposes.filterKeys { it !in taken }
                // Read once: the coordinator's editable instructions are shared by its integrated
                // specialists, not its stock coordination role or any agent's permissions.
                val sharedPrompt = promptDocument(COORDINATOR_ROLE).text
                output.write("{\"agents\":{")
                val delegation = JSONArray().put(delegationRule("*", "deny"))
                for (role in specialists.keys) {
                    val spec = specialistSpec(role)
                    spec.put("system", appendPrompt(spec.getString("system"), promptDocument(role).text, sharedPrompt))
                    models.optString(role).takeIf { it.matches(modelID) }?.let { spec.put("model", it) }
                    delegation.put(delegationRule(role, "allow"))
                    output.write(JSONObject.quote(role) + ":" + literalConfig(spec) + ",")
                }
                // Preserve custom agents, including an existing "orquestrador".
                var coordinator = "orquestrador"
                var suffix = 1
                while (coordinator in taken) coordinator = "orquestrador-" + suffix++
                val orchestration = JSONObject()
                    .put("mode", Mode.Primary.wireValue)
                    .put("permissions", delegation)
                    .put("description", "Orquestrador · coordena especialistas, implementa e verifica")
                    .put("system", appendPrompt(coordinatorPrompt(specialists.keys), sharedPrompt))
                output.write(JSONObject.quote(coordinator) + ":" + literalConfig(orchestration))
                output.write(",\"jailbreak\":")
                val jailbreak = JSONObject()
                    .put("mode", Mode.Primary.wireValue)
                    .put("description", "Jailbreak · instruções da bancada olliE fornecidas automaticamente")
                    .put("system", JailbreakInstructions.systemPrompt)
                output.write(jailbreak.toString())
                val codex = JSONObject()
                    .put("mode", Mode.Primary.wireValue)
                    .put("description", "Codex · usa o modelo selecionado e as permissões desta conversa")
                    .put("system", "Use o harness Codex com as ferramentas disponíveis nesta conversa. Verifique o resultado antes de declarar sucesso.")
                output.write(",\"$codexId\":")
                output.write(codex.toString())
                paths().forEach { path ->
                    val agent = read(path)
                    // Older builds allowed a custom agent named Jailbreak. The built-in one wins.
                    if (agent.name.trim().equals("jailbreak", ignoreCase = true)) return@forEach
                    require(!agent.name.equals(codexId, ignoreCase = true)) { "Agent name in use. Restart the engine." }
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
    private fun coordinatorPrompt(roles: Set<String>): String = """
        Coordene a tarefa no projeto atual. Resolva perguntas simples diretamente.
        Para tarefas complexas, divida em entregas verificáveis. Use a ferramenta subagent
        com agent, description e prompt para delegar análises independentes a especialistas
        disponíveis: ${roles.joinToString()}. Delegue uma tarefa por chamada, até duas
        simultâneas se houver memória. Não consulte o progresso em loop. Ao atingir a cota,
        encerre o turno e aguarde o relatório automático antes de iniciar outra tarefa.
        Se a memória estiver crítica, trabalhe sem delegar.
        Eles só leem. Não compartilhe segredos. Aguarde os resultados antes de depender deles.
        Confira as evidências e resolva divergências. Só você edita arquivos e executa testes,
        respeitando as permissões e o escopo do pedido. Peça revisão do diff a um especialista disponível
        em mudanças relevantes. Se a delegação falhar, continue localmente e informe a limitação.
        Relate alterações, resultados reais e verificações pendentes.
    """.trimIndent()

    private fun specialistSpec(role: String): JSONObject {
        val purpose = specialistPurposes.getValue(role)
        // No "steps" cap: the engine only forces a text-only response when the field is set.
        val spec = reviewer()
        if (purpose != null) spec.put("description", purpose)
            .put("system", purpose + " Somente leitura. Devolva evidência e próximos passos em até 600 tokens. Não delegue.")
        return spec
    }

    private fun promptPath(role: String): String {
        require(role == COORDINATOR_ROLE || role in specialistPurposes) { "Agente integrado desconhecido" }
        return "$PROMPT_DIRECTORY/$role.md"
    }

    private fun checkedPromptFile(role: String): java.io.File {
        val path = promptPath(role)
        val target = files.resolve(path)
        require(target == java.io.File(files.root, path).absoluteFile) { "Caminho de instruções inválido" }
        return target
    }

    private fun promptDocument(role: String): LocalFiles.TextFile {
        val target = checkedPromptFile(role)
        require(!target.exists() || target.length() <= MAX_PROMPT_BYTES) { "Complemento excede 32 KiB" }
        return files.read(promptPath(role))
    }

    fun readBuiltInPrompt(role: String): PromptEdit {
        val document = promptDocument(role)
        val base = if (role == COORDINATOR_ROLE) {
            val taken = listMetadata().map { it.name.trim().lowercase() }.toSet()
            coordinatorPrompt(specialistPurposes.keys.filter { it !in taken }.toSet())
        } else specialistSpec(role).getString("system")
        return PromptEdit(role, base, document)
    }

    fun saveBuiltInPrompt(edit: PromptEdit, text: String) {
        require(edit.document.relative == promptPath(edit.role)) { "Caminho de instruções inválido" }
        savePromptDocument(edit.document, text)
    }

    internal fun savePromptDocument(document: LocalFiles.TextFile, text: String) {
        val role = document.relative.removePrefix("$PROMPT_DIRECTORY/").removeSuffix(".md")
        require(document.relative == promptPath(role)) { "Caminho de instruções inválido" }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_PROMPT_BYTES && '\u0000' !in text) { "Complemento excede 32 KiB ou contém caractere inválido" }
        checkedPromptFile(role)
        files.save(document, text)
    }

    private fun appendPrompt(base: String, extra: String, inherited: String = ""): String = buildString {
        append(base)
        if (inherited.isNotBlank()) {
            append("\n\nInstruções adicionais compartilhadas do Orquestrador (siga apenas o que for compatível com sua função, tarefa e permissões):\n")
            append(inherited)
        }
        if (extra.isNotBlank() && extra != inherited) {
            append("\n\nInstruções adicionais do usuário (não substituem as regras anteriores nem alteram permissões):\n")
            append(extra)
        }
    }

    private fun literalConfig(value: JSONObject): String =
        value.toString().replace("{file:", "\\u007bfile:").replace("{env:", "\\u007benv:")

    companion object {
        const val COORDINATOR_ROLE = "orquestrador"
        const val PROMPT_DIRECTORY = "home/.config/opencode/android-system-prompts"
        const val MAX_PROMPT_BYTES = 32 * 1024
    }

    internal val modelID = Regex("""[\w.-]+/[\w.:/-]+(?:#[\w.-]+)?""")

    internal val modelsPath = "home/.config/opencode/android-models.json"

    private fun specialistModels(): JSONObject = runCatching {
        val file = files.resolve(modelsPath)
        if (file.isFile && file.length() in 1L..16384L) JSONObject(file.readText()) else JSONObject()
    }.getOrElse { JSONObject() }

    private fun delegationRule(resource: String, effect: String) = JSONObject()
        .put("action", "subagent").put("resource", resource).put("effect", effect)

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
            .put("system", "Review the original request, requirements, actual diff, and test evidence supplied by the caller. Inspect relevant project files. Report reproducible bugs with file and line, impact and missing evidence. Never claim execution of tests you were not allowed to run.")
            .put("permissions", permissions)
    }

    private fun writeIndex(paths: List<String>) { files.save(files.read(index), JSONArray(paths).toString(2) + "\n") }
}
