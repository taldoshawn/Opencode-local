package ai.opencode.feature.session

import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Include child activity as quoted history. A tool-provided session ID alone is never authority. */
object SessionTreeExport {
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun children(item: JsonObject) = (item["content"] as? JsonArray).orEmpty().mapNotNull { part ->
        val tool = part as? JsonObject ?: return@mapNotNull null
        if (tool.string("type") != "tool" || tool.string("name") !in setOf("subagent","task")) return@mapNotNull null
        val state = tool["state"] as? JsonObject
        val meta = state?.get("metadata") as? JsonObject
        meta?.string("sessionID")?.takeIf { it.matches(Regex("ses_[a-zA-Z0-9_-]{1,128}")) }
    }

    suspend fun collect(client: OpenCodeClient, server: OpenCodeServer, id: String, bytes: ByteArray): ByteArray =
        withContext(Dispatchers.IO) {
            if (!bytes.decodeToString().contains("sessionID")) return@withContext bytes
            val root = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence=true)).jsonObject
            val data = root["data"] as? JsonObject ?: root
            val items = data["messages"] as? JsonArray ?: return@withContext bytes
            val queue = ArrayDeque<Pair<String,String>>()
            val seen = mutableSetOf(id)
            fun enqueue(parent: String, rows: JsonArray) {
                for (row in rows) for (child in children(row as? JsonObject ?: continue)) {
                    if (seen.add(child)) queue.addLast(parent to child)
                }
            }
            enqueue(id,items)
            if (queue.isEmpty()) return@withContext bytes
            val merged = items.toMutableList()
            fun note(text: String) {
                merged.add(buildJsonObject {
                    put("type","assistant")
                    putJsonArray("content") { add(buildJsonObject { put("type","text"); put("text",text) }) }
                })
            }
            while (queue.isNotEmpty()) {
                val (parent, child) = queue.removeFirst()
                try {
                    val session = client.getSession(server,child)
                    check(session.id == child && session.parentID == parent)
                    val source = Json.parseToJsonElement(client.exportSession(server,child).decodeToString()).jsonObject
                    val transfer = source["data"] as? JsonObject ?: source
                    val rows = transfer["messages"] as? JsonArray ?: error(localized(R.string.session_export_no_history))
                    check((transfer["info"] as? JsonObject)?.string("id") == child)
                    enqueue(child,rows)
                    note(localized(R.string.session_tree_start, child, parent))
                    val history = ExportPrivacy.sanitize(transfer).getValue("messages").jsonArray
                    for (entry in history) {
                        val row = entry.jsonObject
                        val body = when (row.string("type")) {
                            "user" -> localized(R.string.session_tree_task, row.string("text").orEmpty())
                            "shell" -> "$ " + row.string("command").orEmpty() + "\n" + (row["output"] as? JsonObject)?.string("output").orEmpty()
                            else -> (row["content"] as? JsonArray).orEmpty().joinToString("\n") { it.jsonObject.string("text").orEmpty() }
                        }
                        note("[$child] " + body)
                    }
                    note(localized(R.string.session_tree_end, child))
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { note(localized(R.string.session_tree_unavailable, child)) }
            }
            buildJsonObject { put("data",JsonObject(data + ("messages" to JsonArray(merged)))) }.toString().encodeToByteArray()
        }
}
