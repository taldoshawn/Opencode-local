package ai.opencode.feature.transcript.rows

import ai.opencode.core.strings.localized
import ai.opencode.feature.transcript.R
import ai.opencode.server.model.OpenCodeToolCall
import kotlinx.serialization.json.*
import java.time.Duration
import java.time.Instant

internal data class Operation(val label: String, val icon: String, val kind: String)
internal data class ActivityReport(
    val state: String, val failed: Boolean, val facts: List<String>,
    val link: String? = null, val patch: String? = null,
)

internal object ActivityReports {
    private val github = mapOf(
        "get_file_contents" to Operation("Ler arquivo", "doc.text", "file"),
        "create_or_update_file" to Operation("Gravar arquivo", "pencil", "file"),
        "push_files" to Operation("Enviar arquivos", "doc", "commit"),
        "delete_file" to Operation("Excluir arquivo", "trash", "file"),
        "create_branch" to Operation("Criar branch", "arrow.triangle.branch", "branch"),
        "list_branches" to Operation("Branches", "arrow.triangle.branch", "branch"),
        "get_commit" to Operation("Commit", "checkmark.circle", "commit"),
        "list_commits" to Operation("Commits", "checklist", "commit"),
    )
    private val separators = Regex("[.\\s/-]+")
    fun githubName(name: String): String? {
        val key = name.lowercase().replace(separators, "_")
        if (!key.startsWith("github_") && !key.startsWith("mcp__github__")) return null
        return key.substringAfter("github_").trimStart('_')
    }
    fun operation(call: OpenCodeToolCall): Operation? {
        val key = githubName(call.name)
        if (key != null) {
            val method = call.input.obj?.get("method")?.string.orEmpty()
            return github[key] ?: when {
                "artifact" in key || "artifact" in method -> Operation("Artefatos", "doc", "artifact")
                "log" in key || "log" in method -> Operation("Logs", "terminal", "logs")
                "pull_request" in key -> Operation("Pull request", "arrow.triangle.branch", "pr")
                "actions" in key || "workflow" in key -> Operation("GitHub Actions", "gearshape", "action")
                else -> Operation("GitHub", "globe", "remote")
            }
        }
        return when (call.name.substringAfterLast("android_device_").trimStart('_')) {
            "github_action_wait" -> Operation("GitHub Actions", "gearshape", "action")
            "apklint_decompile", "apklint_status", "apklint_wait" -> Operation("Descompilar APK", "doc", "transfer")
            "adb_root_shell" -> Operation("ADB · root", "terminal", "device")
            "adb_shell" -> Operation("ADB", "terminal", "device")
            "root_shell" -> Operation("Root · su", "terminal", "device")
            "file_recovery" -> Operation("Recuperação de arquivos", "clock", "file_recovery")
            "task_checks" -> Operation("Verificações", "gearshape", "checks")
            "code_intel" -> when (call.input.obj?.get("action")?.string) {
                "rename_local" -> Operation("Renomear símbolo local", "pencil", "intel")
                "map" -> Operation("Mapear dependências", "arrow.triangle.branch", "intel")
                "definition" -> Operation("Localizar definição", "magnifyingglass", "intel")
                "references" -> Operation("Buscar referências", "magnifyingglass", "intel")
                "diagnostics" -> Operation("Diagnóstico do código", "doc.text", "intel")
                else -> Operation("Listar símbolos", "magnifyingglass", "intel")
            }
            "code_inspect" -> Operation("Analisar código", "magnifyingglass", "search")
            else -> null
        }
    }

    /** Only compare verified Git blobs from the same group. Truncated snapshots fail closed. */
    fun comparison(calls: List<OpenCodeToolCall>, write: OpenCodeToolCall): String? {
        if (githubName(write.name) != "create_or_update_file") return null
        val fields = write.input.obj ?: return null
        val sha = fields["sha"]?.string ?: return null
        val after = fields["content"]?.string?.takeIf { it.length <= 128000 } ?: return null
        if (listOf("owner","repo","path").any { fields[it]?.string.isNullOrBlank() }) return null
        val index = calls.indexOfFirst { it.callID == write.callID }
        if (index <= 0) return null
        fun matches(text: String, expected: String): Boolean {
            val bytes = text.toByteArray()
            val digest = java.security.MessageDigest.getInstance("SHA-1")
            digest.update("blob ${bytes.size}\u0000".toByteArray())
            return digest.digest(bytes).joinToString("") { "%02x".format(it) } == expected
        }
        for (i in index - 1 downTo 0) {
            val read = calls[i]
            if (githubName(read.name) != "get_file_contents" || read.status != OpenCodeToolCall.Status.Completed) continue
            if (listOf("owner","repo","path").any { read.input.obj?.get(it) != fields[it] }) continue
            for (raw in read.output) {
                if (raw.length > 256000) continue
                val data = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                val content = data?.field("content") ?: raw
                val old = if (data?.field("encoding") == "base64") {
                    runCatching { java.util.Base64.getMimeDecoder().decode(content).toString(Charsets.UTF_8) }.getOrNull() ?: continue
                } else content
                if (after.endsWith("\n… output truncated") || old.length > 128000 || !matches(old,sha)) continue
                val lines = ai.opencode.feature.media.DiffPreviewLines.replacement(old,after)
                return lines.joinToString("\n") { it.text }
            }
        }
        return null
    }

    private fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun String?.numeric() = this?.takeIf { it.matches(Regex("[0-9]{1,20}")) }
    private fun status(value: String?) = when (value) {
        "queued","pending","requested","waiting","awaiting_authorization" -> "Aguardando"
        "in_progress","running","processing" -> "Em execução"
        "completed" -> "Finalizado · resultado desconhecido"
        "cancelled","canceled" -> "Cancelado"
        "failure","failed","timed_out","action_required" -> "Falhou"
        "success","done" -> "Concluído"
        "denied" -> "Recusado"
        "skipped" -> "Ignorado"
        "interrupted" -> "Interrompido"
        "uploading" -> "Enviando"
        "downloading" -> "Baixando"
        "preparing" -> "Preparando"
        "extracting" -> "Extraindo"
        else -> null
    }
    fun jobDetails(snapshot: RunSnapshot): String? {
        val run = runCatching { Json.parseToJsonElement(snapshot.result) as? JsonObject }.getOrNull()
        val jobs = (run?.get("jobs") as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
        if (jobs.isEmpty()) return null
        return jobs.joinToString("\n") { job ->
            val steps = (job["steps"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
            val label = status(job.field("conclusion")) ?: status(job.field("status"))
            val elapsed = runCatching {
                Duration.between(Instant.parse(job.field("started_at")), Instant.parse(job.field("completed_at"))).seconds
            }.getOrNull()?.takeIf { it >= 0 }?.let { "${it}s" }
            val header = listOfNotNull(job.field("name"), label, elapsed).joinToString(" · ")
            val detail = steps.mapNotNull { it.field("name") }.joinToString("\n") { "  $it" }
            if (detail.isEmpty()) header else "$header\n$detail"
        }
    }

    fun report(call: OpenCodeToolCall): ActivityReport {
        fun input(k: String) = call.input.obj?.get(k)?.string?.take(240)
        val observation = call.metadata["androidWait"]?.string
        val jobID = call.metadata["jobID"]?.string
        if (call.status == OpenCodeToolCall.Status.Completed && jobID != null &&
            observation in setOf("github_action_wait", "apklint_wait")) {
            val runLink = input("url")?.takeIf(RunMonitor::accepts)
            return ActivityReport(localized(R.string.transcript_observation_started), false, listOfNotNull(input("id"), jobID), runLink)
        }
        val op = operation(call)
        val data = if (op == null) null else call.output.firstOrNull()?.takeIf { it.length <= 512000 }?.let {
            runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        val result = data ?: JsonObject(emptyMap())
        val run = result["workflow_run"] as? JsonObject ?: result
        val error = call.error.orEmpty().take(1024)
        val failed = call.status == OpenCodeToolCall.Status.Error || call.metadata["error"]?.displayText == "true" ||
            result.field("isError") == "true" || (call.isShell && (call.metadata["exit"]?.displayText?.toIntOrNull() ?: 0) != 0)
        var state = when {
            call.decline != null -> "Recusado"
            call.errorType?.contains("cancel", true) == true || call.errorType?.contains("abort", true) == true -> "Cancelado"
            failed && ("401" in error || "Bad credentials" in error) -> "Falha de autenticação"
            failed && ("403" in error || "Forbidden" in error) -> "Acesso negado"
            failed -> "Falhou"
            call.isShell && call.metadata["status"]?.string == "running" -> "Em segundo plano"
            call.status == OpenCodeToolCall.Status.Streaming -> "Preparando"
            call.status == OpenCodeToolCall.Status.Running -> "Em execução"
            call.status == OpenCodeToolCall.Status.Waiting -> "Aguardando"
            call.status == OpenCodeToolCall.Status.Interrupted -> "Interrompido"
            call.status == OpenCodeToolCall.Status.Unverified -> "Não verificado"
            call.status == OpenCodeToolCall.Status.Unknown -> "Estado desconhecido"
            op?.kind == "action" -> "Consulta concluída"
            else -> "Concluído"
        }
        val facts = mutableListOf<String>()
        val owner = input("owner")
        val repo = input("repo")
        val base = if (owner != null && repo != null && listOf(owner,repo).all { it.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9_.-]*")) }) "https://github.com/$owner/$repo" else null
        if (base != null) facts += listOfNotNull("$owner/$repo", input("branch") ?: input("ref")).joinToString(" · ")
        var link = run.field("html_url")?.takeIf { base != null && it.startsWith("$base/") }
        when (op?.kind) {
            "action" -> {
                val trigger = githubName(call.name) == "actions_run_trigger" || input("method") == "run_workflow"
                val id = run.field("run_id").numeric() ?: run.field("workflow_run_id").numeric()
                    ?: (if (run.containsKey("workflow_id") || run.containsKey("run_number")) run.field("id").numeric() else null)
                    ?: call.input.obj?.get("run_id")?.compactText?.trim('"').numeric()
                if (!failed && call.status == OpenCodeToolCall.Status.Completed) {
                    val observed = status(run.field("status"))
                    state = if (trigger && id == null && observed !in listOf("Aguardando","Em execução","Falhou","Cancelado")) {
                        "Solicitado · sem confirmação"
                    } else status(run.field("conclusion")) ?: observed ?:
                        if (trigger) "Solicitado · sem confirmação" else "Consulta concluída · estado desconhecido"
                }
                if (id != null && base != null) link = "$base/actions/runs/$id"
                if (link == null && call.name.substringAfterLast("android_device_").trimStart('_') == "github_action_wait") {
                    link = input("url")?.takeIf(RunMonitor::accepts)
                }
                run.field("warning")?.let { facts += it }
                run.field("jobs_total")?.let { facts += "$it jobs informados pelo GitHub" }
                facts += listOfNotNull(input("workflow_id") ?: run.field("name"), id?.let { "#$it" }).joinToString(" · ")
                if (run.field("status") == "completed") {
                    val elapsed = runCatching { Duration.between(Instant.parse(run.field("run_started_at")),Instant.parse(run.field("updated_at"))).seconds }.getOrNull()
                    if (elapsed != null && elapsed >= 0) facts += "${elapsed}s até a última atualização"
                }
                val jobs = (run["jobs"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
                for (job in jobs.take(8)) {
                    val steps = (job["steps"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
                    val active = steps.firstOrNull { it.field("status") == "in_progress" || it.field("conclusion") == "failure" }
                    val duration = runCatching { Duration.between(Instant.parse(job.field("started_at")), Instant.parse(job.field("completed_at"))).seconds }.getOrNull()
                    facts += listOfNotNull(job.field("name"), status(job.field("conclusion") ?: job.field("status")), active?.field("name"), duration?.let { "${it}s" }).joinToString(" · ")
                }
            }
            "file" -> {
                call.inputPath?.let { facts += it }
                val sha = (result["commit"] as? JsonObject)?.field("sha")
                if (base != null && sha?.matches(Regex("[a-f0-9]{40}")) == true) link = "$base/commit/$sha"
                else if (base != null && !call.name.contains("delete")) {
                    val ref = input("ref") ?: input("branch") ?: "HEAD"
                    val path = call.inputPath
                    if (path != null && "$ref/$path".matches(Regex("[a-zA-Z0-9_./-]+")) && ".." !in "$ref/$path") link = "$base/blob/$ref/$path"
                }
            }
            "intel" -> {
                val sources = call.input.obj?.get("files")?.displayText
                if (sources != null) facts += sources.take(160)
                result.field("count")?.let { facts += "$it ocorrência(s)" }
                result.field("next")?.let { facts += "Próxima página a partir de $it" }
            }
            "checks" -> if (!failed && call.status == OpenCodeToolCall.Status.Completed) {
                val steps = (result["steps"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
                val passed = steps.count { it.field("state") == "passed" }
                state = when {
                    steps.isEmpty() -> "Sem verificações registradas"
                    steps.any { it.field("state") == "failed" } -> "Falhou"
                    steps.any { it.field("state") == "interrupted" } -> "Interrompido"
                    steps.any { it.field("state") == "unverified" } -> "Verificações sem revisão confirmada"
                    steps.any { it.field("state") == "stale" } -> "Verificações desatualizadas"
                    passed == steps.size && result.field("checksPassed") == "true" -> "Verificações passaram"
                    else -> "Verificações pendentes"
                }
                if (steps.isNotEmpty()) facts += "$passed de ${steps.size} passaram"
                steps.filter { it.field("state") != "passed" }.take(3).forEach {
                    val label = when (it.field("state")) {
                        "failed" -> it.field("exit")?.let { code -> "saída $code" } ?: "falha"
                        "running" -> "em execução"
                        "interrupted" -> "interrompida"
                        "background" -> "sem confirmação final"
                        "stale" -> "revisão alterada"
                        "unverified" -> "revisão indisponível"
                        else -> if (it.field("ready") == "false") "aguarda dependências" else "pendente"
                    }
                    facts += "${it.field("id")} · $label"
                }
            }
            "file_recovery" -> if (call.status == OpenCodeToolCall.Status.Completed && !failed) {
                state = when (result.field("state")) {
                    "restored" -> "Restauração concluída"
                    "conflict" -> "Conflito de revisão"
                    else -> "Checkpoints consultados"
                }
                val restored = (result["restored"] as? JsonArray)?.size
                val conflicts = (result["conflicts"] as? JsonArray)?.size
                restored?.let { facts += "$it arquivo(s) restaurado(s)" }
                conflicts?.takeIf { it > 0 }?.let { facts += "$it conflito(s)" }
            }
            "transfer" -> {
                if (!failed && call.status == OpenCodeToolCall.Status.Completed) {
                    state = status(result.field("stage")) ?: "Consultar andamento"
                }
                if (result.field("waitExpired") == "true") facts += "Tempo de espera atingido"
                val total = result.field("total")?.toLongOrNull()
                val bytes = result.field("bytes")?.toLongOrNull()
                if (total != null && total > 0 && bytes != null && bytes in 0..total) facts += "${100*bytes/total}%"
                facts += listOfNotNull(result.field("file"),result.field("detail"),result.field("result"))
            }
            "pr","commit","branch","artifact","logs","remote" -> facts += listOfNotNull(input("method"), input("title"), input("message"), result.field("title"), result.field("sha"), result.field("name"))
            else -> {
                if (call.isShell || op?.kind == "device") {
                    facts += listOfNotNull(input("description"), call.metadata["exit"]?.let { "Saída ${it.displayText}" }, call.metadata["fullOutputPath"]?.string)
                    call.metadata["pid"]?.let { facts += "PID ${it.displayText}" }
                    if (call.metadata["truncated"]?.displayText == "true") facts += "Saída parcial"
                } else facts += listOfNotNull(call.inputPath, input("pattern"), input("inspect"))
            }
        }
        call.metadata["transactionID"]?.string?.let { facts += "Checkpoint $it" }
        val patch = result.field("patch")
        if (patch != null) {
            val counts = patch.lineSequence().groupingBy { it.firstOrNull() }.eachCount()
            facts += "+${counts['+'] ?: 0}  −${counts['-'] ?: 0}"
        }
        val start = call.startedAt
        val end = call.completedAt
        if (start != null && end != null && end >= start) facts += "${Duration.between(start,end).toMillis()} ms · chamada"
        return ActivityReport(state, failed || state == "Falhou" || state == "Conflito de revisão", facts.filter { it.isNotBlank() }.map { it.take(250) }, link, patch)
    }
}
