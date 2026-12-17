package ai.opencode.app.local

import java.io.InputStream
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal object LocalSessionImport {
    private const val maxBytes = 8 * 1024 * 1024
    private val jsonSessionID = Regex("ses_[A-Za-z0-9]{1,128}")
    private val roles = Regex("^## (User|Assistant|Shell|Usuário|Assistente)[ \\t]*$")
    private val fences = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")

    class Invalid : Exception()
    class TooLarge : Exception()

    fun read(input: InputStream): String {
        val bytes = input.readNBytes(maxBytes + 1)
        if (bytes.size > maxBytes) throw TooLarge()
        return try {
            bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw Invalid()
        }
    }

    fun json(text: String, directory: String): JsonObject {
        val root = (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject) ?: throw Invalid()
        val transfer = (root["data"] as? JsonObject) ?: root
        val sourceInfo = (transfer["info"] as? JsonObject) ?: throw Invalid()
        val id = sourceInfo.string("id") ?: throw Invalid()
        if (!jsonSessionID.matches(id)) throw Invalid()
        val sourceMessages = transfer["messages"] as? JsonArray ?: throw Invalid()
        // Transcript exports carry operational state as well. Apply the receiving project's permissions and paths.
        val info = JsonObject(sourceInfo.filterKeys { it in setOf("id", "title", "projectID", "cost", "tokens", "time") })
        val messages = sourceMessages.mapNotNull { item ->
            val message = item as? JsonObject ?: throw Invalid()
            when (message.string("type")) {
                "user" -> JsonObject(message.filterKeys { it in setOf("id", "time", "type", "text", "files") })
                "assistant" -> JsonObject(message - "snapshot" - "metadata")
                "shell" -> JsonObject(message - "snapshot" - "metadata")
                else -> null
            }
        }
        return request(info, messages, directory)
    }

    fun markdown(text: String, fileTitle: String, directory: String, timestamp: Long): JsonObject {
        val content = text.replace("\r\n", "\n").trim()
        if (content.isEmpty()) throw Invalid()
        val id = MessageDigest.getInstance("SHA-256")
            .digest("$directory\n$content".encodeToByteArray()).take(16).joinToString("") { "%02x".format(it) }
        val title = content.lineSequence().first().takeIf { it.startsWith("# ") }?.drop(2)?.trim().orEmpty()
        val info = buildJsonObject {
            put("id", "ses_$id")
            put("title", (title.ifBlank { fileTitle }).take(160))
            put("projectID", "global")
            put("cost", 0)
            putJsonObject("tokens") {
                put("input", 0)
                put("output", 0)
                put("reasoning", 0)
                putJsonObject("cache") { put("read", 0); put("write", 0) }
            }
            putJsonObject("time") { put("created", timestamp); put("updated", timestamp) }
        }
        val messages = markdownMessages(content).mapIndexed { index, (role, body) ->
            buildJsonObject {
                put("id", "msg_$id$index")
                put("type", role)
                putJsonObject("time") {
                    put("created", timestamp + index)
                    if (role == "assistant") put("completed", timestamp + index)
                }
                if (role == "user") {
                    put("text", body)
                } else {
                    put("agent", "imported")
                    putJsonObject("model") { put("providerID", "imported"); put("id", "markdown") }
                    putJsonArray("content") { add(buildJsonObject { put("type", "text"); put("text", body) }) }
                }
            }
        }
        return request(info, messages, directory)
    }

    private fun request(info: JsonObject, messages: List<JsonObject>, directory: String): JsonObject {
        val location = buildJsonObject { put("directory", directory) }
        return buildJsonObject {
            put("info", JsonObject(info + ("location" to location)))
            put("messages", JsonArray(messages))
            put("location", location)
        }
    }

    private fun markdownMessages(content: String): List<Pair<String, String>> {
        val messages = mutableListOf<Pair<String, String>>()
        var fence: String? = null
        var role: String? = null
        var start = 0
        var offset = 0
        var divider = -1
        content.lineSequence().forEach { line ->
            val marker = fences.matchEntire(line)
            val open = fence
            if (open != null) {
                if (marker != null && marker.groupValues[1].startsWith(open) && marker.groupValues[2].isBlank()) fence = null
            } else if (marker != null) {
                fence = marker.groupValues[1]
                divider = -1
            } else if (line.trimEnd() == "---") {
                divider = offset
            } else if (line.isNotBlank()) {
                val heading = roles.matchEntire(line)?.groupValues?.get(1)
                if (heading != null && (divider >= start || offset == 0)) {
                    role?.let { messages.add(it to content.substring(start, divider).trim()) }
                    role = if (heading == "User" || heading == "Usuário") "user" else "assistant"
                    start = offset + line.length + 1
                }
                divider = -1
            }
            offset += line.length + 1
        }
        val last = role ?: return listOf("assistant" to content)
        messages.add(last to content.substring(start.coerceAtMost(content.length)).trim())
        return messages.filter { it.second.isNotEmpty() }.ifEmpty { throw Invalid() }
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
