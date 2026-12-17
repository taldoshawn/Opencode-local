package ai.opencode.app.local

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Local metadata only. No command, page content, URL or tool result is stored. */
object LocalTaskHistory {
    data class Entry(val name: String, val id: String = UUID.randomUUID().toString(),
        val at: Long = System.currentTimeMillis(), val start: Long = SystemClock.elapsedRealtime(),
        val duration: Long? = null, val completed: Boolean? = null, val cancelled: Boolean = false,
        val interrupted: Boolean = false)
    private data class Active(val name:String, val request:Any?, val job:kotlinx.coroutines.Job)
    private val running = java.util.concurrent.ConcurrentHashMap<String,Active>()
    fun register(entry:Entry, request:Any?, job:kotlinx.coroutines.Job) {
        running[entry.id] = Active(entry.name,request,job)
    }
    fun cancel(id:String) { running[id]?.job?.cancel() }
    fun cancelRequest(id:Any) { running.values.filter { it.request==id }.forEach { it.job.cancel() } }
    fun revoke(vararg names:String) { running.values.filter { it.name in names }.forEach { it.job.cancel() } }
    private val rows = MutableStateFlow<List<Entry>>(emptyList())
    val tasks = rows.asStateFlow()
    private var storage: SharedPreferences? = null
    private const val historyLimit = 48
    private const val historyKey = "entries"

    @Synchronized fun recover(context: Context) {
        if (storage != null) return
        val preferences = context.getSharedPreferences("standalone-task-history-v1", Context.MODE_PRIVATE)
        val previous = decode(preferences.getString(historyKey, "").orEmpty())
        storage = preferences
        publish(rows.value + previous)
    }

    @Synchronized fun start(name: String): Entry = Entry(name).also { entry ->
        publish(listOf(entry) + rows.value)
    }

    @Synchronized fun end(entry: Entry?, completed: Boolean) {
        if (entry == null) return
        if (rows.value.none { it.id == entry.id && it.completed == null }) return
        val result = entry.copy(cancelled=running.remove(entry.id)?.job?.isCancelled==true, completed = completed, duration = SystemClock.elapsedRealtime() - entry.start)
        publish(rows.value.map { if (it.id == entry.id) result else it })
    }

    private fun publish(snapshot: List<Entry>) {
        val unique = snapshot.distinctBy { it.id }
        val active = unique.filter { it.completed == null }
        rows.value = active + unique.filter { it.completed != null }.take(historyLimit)
        storage?.edit()?.putString(historyKey, encode(rows.value))?.apply()
    }

    internal fun encode(entries: List<Entry>): String = JSONArray().apply {
        for (entry in entries.take(historyLimit)) {
            val status = when {
                entry.interrupted -> "interrupted"
                entry.cancelled -> "cancelled"
                entry.completed == null -> "running"
                entry.completed -> "returned"
                else -> "failed"
            }
            val name = entry.name.takeIf { it in recordedNames } ?: "operation"
            put(JSONObject().put("id", entry.id).put("name", name).put("at", entry.at)
                .put("status", status).put("duration", entry.duration))
        }
    }.toString()

    internal fun decode(raw: String): List<Entry> {
        if (raw.length > 32 * 1024) return emptyList()
        val entries = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until minOf(historyLimit, entries.length())).mapNotNull { index ->
            runCatching {
                val row = entries.getJSONObject(index)
                val id = row.getString("id")
                require(UUID.fromString(id).toString() == id)
                val status = row.getString("status")
                require(status in setOf("running", "returned", "failed", "interrupted", "cancelled"))
                val name = row.getString("name").takeIf { it in recordedNames } ?: "operation"
                val duration = row.optLong("duration", -1).takeIf { it >= 0 }
                Entry(name, id, row.getLong("at"), start = 0, duration = duration, completed = status == "returned",
                    cancelled = status == "cancelled", interrupted = status in setOf("running", "interrupted"))
            }.getOrNull()
        }
    }

    private val recordedNames = setOf("adb_shell", "adb_root_shell", "root_shell", "github_action_wait", "apklint_wait",
        "browser_open", "browser_inspect", "browser_click", "browser_fill", "browser_scroll", "browser_tab",
        "browser_history", "browser_download", "browser_upload", "browser_screenshot", "browser_javascript",
        "browser_close", "workflow", "stat", "sha256sum", "wc")
}
