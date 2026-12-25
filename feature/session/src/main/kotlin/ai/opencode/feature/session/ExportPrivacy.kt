package ai.opencode.feature.session

import ai.opencode.core.strings.localized
import kotlinx.serialization.json.*

/** A public transcript is built from visible text. Never copy opaque plugin data, even for a future part type. */
object ExportPrivacy {
    private fun JsonObject.plain(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun clean(text: String?): String {
        val value = text.orEmpty()
        if (value.contains("\"mcp\"") || value.contains("\"plugins\"") || value.contains("\"headers\"") ||
            value.contains("\"env\"") || value.contains("\"credentials\"")) {
            val parsed = runCatching { Json.parseToJsonElement(value) }.getOrNull()
            if (parsed is JsonObject || parsed is JsonArray) return SecretFilter.clean(maskConfig(parsed).toString())
        }
        return SecretFilter.clean(value)
    }
    private fun maskConfig(value: JsonElement): JsonElement = when (value) {
        is JsonArray -> JsonArray(value.map(::maskConfig))
        is JsonObject -> JsonObject(value.mapValues { (key, item) ->
            if (key.lowercase() in setOf("mcp","plugins","headers","env","environment","credentials","auth","cookies")) JsonPrimitive(localized(R.string.session_export_hidden))
            else maskConfig(item)
        })
        else -> value
    }
    private fun JsonObjectBuilder.identity(item: JsonObject) {
        item.plain("id")?.takeIf { it.matches(Regex("(?:ses|msg)_[a-zA-Z0-9_-]{1,128}")) }?.let { put("id",clean(it)) }
        val time = item["time"] as? JsonObject ?: return
        put("time",buildJsonObject {
            for (key in listOf("created","updated","completed")) {
                val value = time[key] as? JsonPrimitive ?: continue
                if (!value.isString && value.longOrNull != null) put(key,value)
            }
        })
    }
    private fun tool(part: JsonObject, detailed: Boolean): String {
        val state = part["state"] as? JsonObject
        val name = (part.plain("name") ?: part.plain("tool"))
            ?.takeIf { it.matches(Regex("[a-zA-Z0-9_.-]{1,120}")) } ?: "tool"
        val status = when (state?.plain("status")) {
            "completed", "success" -> localized(R.string.session_export_status_completed)
            "failed", "error" -> localized(R.string.session_export_status_failed)
            "streaming", "running" -> localized(R.string.session_export_status_running)
            "waiting", "queued", "pending" -> localized(R.string.session_export_status_pending)
            "interrupted", "aborted", "cancelled", "canceled" -> localized(R.string.session_export_status_cancelled)
            else -> localized(R.string.session_export_status_unavailable)
        }
        val summary = localized(R.string.session_export_tool_summary, clean(name), status)
        if (!detailed || state == null) return summary
        val lines = (state["content"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonObject)?.takeIf { p -> p.plain("type") == "text" }?.plain("text")?.let { text -> clean(text) }
        }
        val output = lines.joinToString("\n").ifBlank { state.plain("output").orEmpty() }
        val error = (state["error"] as? JsonObject)?.plain("message") ?: state.plain("error")
        val input = state["input"] as? JsonObject ?: part["input"] as? JsonObject
        val args = listOf("command","path","filePath","file_path","filename","owner","repo","branch",
            "sha","base","head","run_id","job_id","pull_number","action","description","subagent_type","repository","id","page")
            .mapNotNull { key ->
                val value = input?.get(key) as? JsonPrimitive ?: return@mapNotNull null
                "$key = " + value.content
            }
        val metadata = state["metadata"] as? JsonObject
        val facts = buildList<String> {
            (metadata?.get("exit") as? JsonPrimitive)?.intOrNull?.let { add("exit = $it") }
            if (name in setOf("subagent","task")) {
                metadata?.plain("sessionID")?.takeIf { it.matches(Regex("ses_[a-zA-Z0-9_-]+")) }?.let { add(localized(R.string.session_export_subagent, it)) }
            }
            for (value in (metadata?.get("files") as? JsonArray).orEmpty()) {
                val file = value as? JsonObject ?: continue
                val path = file.plain("file") ?: continue
                val patch = file.plain("patch").orEmpty()
                val action = when {
                    patch.contains("--- /dev/null") || patch.contains("*** Add File:") -> localized(R.string.session_export_file_created)
                    patch.contains("+++ /dev/null") || patch.contains("*** Delete File:") -> localized(R.string.session_export_file_deleted)
                    else -> localized(R.string.session_export_file_changed)
                }
                add("$action · $path")
            }
            val patch = input?.plain("patchText") ?: input?.plain("patch")
            patch?.lineSequence()?.filter { it.startsWith("*** Add File: ") || it.startsWith("*** Update File: ") ||
                it.startsWith("*** Delete File: ") || it.startsWith("*** Move to: ") }?.forEach { add(it) }
        }
        val body = clean((args + facts + listOfNotNull(clean(output), error)).joinToString("\n"))
        return if (body.isBlank()) summary else summary + "\n\n" + body.prependIndent("    ")
    }

    private fun message(item: JsonObject, detailed: Boolean): JsonObject? {
        val info = item["info"] as? JsonObject
        val kind = item.plain("type") ?: item.plain("role") ?: info?.plain("role") ?: return null
        val parts = item["content"] as? JsonArray ?: item["parts"] as? JsonArray
        val direct = item.plain("text") ?: item.plain("content")
        val visibleParts = parts.orEmpty().filterIsInstance<JsonObject>().filter {
            it["synthetic"] != JsonPrimitive(true) && it["ignored"] != JsonPrimitive(true)
        }
        if (kind !in setOf("assistant","user","shell")) {
            val event = when (kind) {
                "idle" -> listOfNotNull(item.plain("outcome"),(item["error"] as? JsonObject)?.plain("message")).joinToString(" · ")
                "model-switched" -> (item["model"] as? JsonObject)?.plain("id") ?: return null
                "skill" -> item.plain("name") ?: return null
                "compaction" -> item.plain("status") ?: return null
                else -> return null
            }
            if (event.isBlank()) return null
            return buildJsonObject {
                identity(item)
                put("type","assistant")
                putJsonArray("content") { add(buildJsonObject { put("type","text"); put("text",clean("[$kind] $event")) }) }
            }
        }
        return buildJsonObject {
            put("type",kind)
            identity(info ?: item)
            when (kind) {
                "user" -> {
                    val text = direct?.takeIf { it.isNotBlank() } ?: visibleParts.filter { it.plain("type") == "text" }.mapNotNull { it.plain("text") }.joinToString("\n")
                    val files = (item["files"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.plain("name") }
                    put("text",clean((listOf(text) + files.map { localized(R.string.session_export_attachment, it) }).joinToString("\n")))
                }
                "shell" -> {
                    put("command", if (detailed) clean(item.plain("command")) else localized(R.string.session_export_hidden))
                    val result = item["output"] as? JsonObject
                    val output = listOfNotNull(result?.plain("output") ?: item.plain("output"), result?.plain("stderr"), item.plain("stderr"),
                        (item["exit"] as? JsonPrimitive)?.content?.let { "exit = $it" }).joinToString("\n")
                    put("output",buildJsonObject { put("output",if (detailed) clean(output) else localized(R.string.session_export_hidden)) })
                }
                "assistant" -> put("content",buildJsonArray {
                    var hasText = false
                    fun addText(value: String) {
                        add(buildJsonObject { put("type","text"); put("text",value) })
                    }
                    for (part in visibleParts) {
                        when (part.plain("type")) {
                            "text" -> part.plain("text")?.takeIf { it.isNotBlank() }?.let {
                                hasText = true
                                addText(clean(it))
                            }
                            "tool" -> addText(tool(part, detailed))
                            "patch", "file", "subtask", "retry" -> {
                                val fields = listOf("filename", "path", "description", "agent", "status", "action")
                                    .mapNotNull { part.plain(it) } + (part["files"] as? JsonArray).orEmpty()
                                    .mapNotNull { (it as? JsonPrimitive)?.content }
                                if (fields.isNotEmpty()) addText(clean(part.plain("type") + " · " + fields.joinToString("\n")))
                            }
                        }
                    }
                    if (!hasText && !direct.isNullOrBlank()) addText(clean(direct))
                    ((info ?: item)["retry"] as? JsonObject)?.let { retry ->
                        val attempt = (retry["attempt"] as? JsonPrimitive)?.intOrNull
                        val reason = (retry["error"] as? JsonObject)?.plain("message")
                        addText(clean(listOfNotNull(localized(R.string.session_export_retry),attempt?.toString(),reason).joinToString(" · ")))
                    }
                    ((info ?: item)["error"] as? JsonObject)?.let { err ->
                        (err.plain("message") ?: (err["data"] as? JsonObject)?.plain("message"))?.let { addText(clean(localized(R.string.session_export_error_prefix, it))) }
                    }
                })
            }
        }
    }
    fun sanitize(root: JsonObject, detailed: Boolean = true): JsonObject {
        val info = root["info"] as? JsonObject ?: throw SessionExport.Failure()
        val messages = root["messages"] as? JsonArray ?: throw SessionExport.Failure()
        return buildJsonObject {
            put("transcriptVersion", 2)
            put("info",buildJsonObject {
                identity(info)
                put("title",clean(info.plain("title")))
            })
            put("messages",buildJsonArray {
                for (value in messages) {
                    val item=value as? JsonObject ?: throw SessionExport.Failure()
                    val entry = message(item, detailed) ?: continue
                    if (entry.plain("type") == "assistant" && (entry["content"] as? JsonArray).isNullOrEmpty()) continue
                    add(entry)
                }
            })
        }
    }
    fun encoded(bytes: ByteArray, detailed: Boolean = true): ByteArray {
        val source=Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence=true)).jsonObject
        val data=sanitize(source["data"] as? JsonObject ?: source, detailed)
        return buildJsonObject { put("data",data) }.toString().encodeToByteArray()
    }
}
