package ai.opencode.feature.transcript.rows

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

val LocalRunMonitor = staticCompositionLocalOf<GitHubRunMonitor?> { null }

class RunReadException(message: String, val retryAfterMillis: Long? = null) : Exception(message)
data class RunSnapshot(val result: String, val finished: Boolean, val warning: String?, val retryAfterMillis: Long? = null)
data class RunWatch(val active: Boolean, val snapshot: RunSnapshot? = null, val warning: String? = null)

class GitHubRunMonitor(
    private val scope: CoroutineScope,
    private val onActiveChanged: (Set<String>) -> Unit = {},
    private val read: suspend (String) -> String,
) {
    private val jobs = mutableMapOf<String, Job>()
    private val mutableWatches = MutableStateFlow<Map<String, RunWatch>>(emptyMap())
    val watches: StateFlow<Map<String, RunWatch>> = mutableWatches.asStateFlow()

    @Synchronized
    fun start(link: String): Boolean {
        if (!RunMonitor.accepts(link)) return false
        if (link in jobs) return true
        if (jobs.size >= 3) return false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val finished = withTimeoutOrNull(90 * 60_000L) {
                watch(link)
                true
            }
            if (finished == null) {
                publish(link, RunWatch(true, watches.value[link]?.snapshot, "Tempo de acompanhamento atingido."))
            }
        }
        jobs[link] = job
        onActiveChanged(jobs.keys.toSet())
        publish(link, RunWatch(true, watches.value[link]?.snapshot))
        job.invokeOnCompletion {
            synchronized(this) {
                if (jobs[link] == job) {
                    jobs.remove(link)
                    onActiveChanged(jobs.keys.toSet())
                    watches.value[link]?.let { publish(link, it.copy(active = false)) }
                }
            }
        }
        job.start()
        return true
    }

    @Synchronized
    fun stop(link: String) {
        jobs[link]?.cancel()
    }

    suspend fun await(link: String): RunWatch {
        require(RunMonitor.accepts(link)) { "Informe o link exato da execução do GitHub Actions." }
        check(start(link)) { "Limite de acompanhamentos simultâneos atingido." }
        return checkNotNull(watches.first { it[link]?.active == false }[link])
    }

    private fun publish(link: String, watch: RunWatch) {
        mutableWatches.update { states ->
            val updated = states - link + (link to watch)
            val drop = (updated.size - 16).coerceAtLeast(0)
            updated - updated.entries.filter { !it.value.active }.take(drop).map { it.key }.toSet()
        }
    }

    private suspend fun watch(link: String) {
        var transientFailures = 0
        var incompleteJobReads = 0
        var lastResult: String? = null
        var pollInterval = 15_000L
        while (true) {
            val snapshot = try {
                RunMonitor.refresh(link, read)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val retry = (error as? RunReadException)?.retryAfterMillis
                publish(link, RunWatch(true, watches.value[link]?.snapshot, error.message))
                if (retry == null || ++transientFailures >= 5) return
                delay(maxOf(retry, 15_000L shl (transientFailures - 1)))
                continue
            }
            transientFailures = 0
            publish(link, RunWatch(true, snapshot, snapshot.warning))
            val retryJobs = snapshot.retryAfterMillis
            if (retryJobs == null) incompleteJobReads = 0 else incompleteJobReads++
            if (snapshot.finished && (retryJobs == null || incompleteJobReads >= 5)) return
            pollInterval = if (snapshot.result == lastResult) (2 * pollInterval).coerceAtMost(120_000L) else 15_000L
            lastResult = snapshot.result
            val backoff = if (retryJobs == null) pollInterval else 15_000L shl (incompleteJobReads - 1).coerceAtMost(4)
            delay(maxOf(backoff, retryJobs ?: 0L))
        }
    }
}

internal object RunMonitor {
    private const val pageSize = 25
    private const val maxPages = 4
    private val run = Regex("https://github\\.com/([a-zA-Z0-9_-][a-zA-Z0-9_.-]*/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*)/actions/runs/([0-9]{1,20})")
    fun accepts(link: String) = run.matches(link)

    suspend fun refresh(link: String, read: suspend (String) -> String): RunSnapshot {
        val (repo, id) = requireNotNull(run.matchEntire(link)).destructured
        val resource = "/repos/$repo/actions/runs/$id"
        val data = Json.parseToJsonElement(read(resource)).jsonObject
        require(data["id"]?.jsonPrimitive?.content == id &&
            data["repository"]?.jsonObject?.get("full_name")?.jsonPrimitive?.content.equals(repo, true)) {
            "Execução divergente da solicitada"
        }
        val finished = data["status"]?.jsonPrimitive?.content == "completed"
        val jobs = linkedMapOf<String, JsonObject>()
        var reportedTotal: Int? = null
        var warning: String? = null
        var retryAfterMillis: Long? = null
        try {
            for (page in 1..maxPages) {
                val response = Json.parseToJsonElement(read("$resource/jobs?per_page=$pageSize&page=$page")).jsonObject
                reportedTotal = response["total_count"]?.jsonPrimitive?.intOrNull
                val items = response.getValue("jobs").jsonArray
                for (item in items) {
                    val job = item.jsonObject
                    if (job["run_id"]?.jsonPrimitive?.content != id) continue
                    val key = job["id"]?.jsonPrimitive?.content ?: continue
                    jobs[key] = buildJsonObject {
                        for (field in listOf("id", "name", "status", "conclusion", "started_at", "completed_at")) {
                            job[field]?.let { put(field, it) }
                        }
                        val steps = job["steps"] as? JsonArray
                        if (steps != null) {
                            val relevant = steps.filterIsInstance<JsonObject>().filter {
                                it["status"]?.jsonPrimitive?.content == "in_progress" ||
                                    it["conclusion"]?.jsonPrimitive?.content == "failure"
                            }
                            put("steps", JsonArray(relevant.take(3)))
                        }
                    }
                }
                if (items.size < pageSize || (reportedTotal ?: Int.MAX_VALUE) <= page * pageSize) break
            }
            if ((reportedTotal ?: 0) > jobs.size) warning = "Jobs disponíveis aqui: ${jobs.size} de $reportedTotal. Abra no GitHub para ver todos."
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            warning = "Não foi possível consultar todos os jobs."
            retryAfterMillis = (error as? RunReadException)?.retryAfterMillis
        }
        val compact = buildJsonObject {
            put("run_id", id)
            for (key in listOf("name", "status", "conclusion", "run_started_at", "updated_at")) data[key]?.let { put(key, it) }
            reportedTotal?.let { put("jobs_total", it) }
            put("jobs", JsonArray(jobs.values.toList()))
        }
        return RunSnapshot(compact.toString(), finished, warning, retryAfterMillis)
    }
}
