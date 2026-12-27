package ai.opencode.app.local

import ai.opencode.core.io.readUpToCompat
import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Watches only structured failures. Never searches chat/tool text or replays a failed HTTP inference request. */
interface QuotaWarpRecovery {
    val lastFlipMs: Long
    val lastRotationMs: Long
    fun waiting(milliseconds: Long)
    fun recoveryFailed()
    fun permitAutomaticRotation(): Boolean
    suspend fun rotate(quota: Boolean): Boolean
}

class LocalQuotaWatcher(
    private val server: OpenCodeServer,
    private val warp: QuotaWarpRecovery,
    parent: CoroutineScope,
    private val allowed: () -> Boolean = { LocalNetworkSettings.warpEnabled() && LocalNetworkSettings.warpAuto() },
    private val timing: Timing = Timing(),
) {
    data class Timing(
        val cooldownMs: Long = InstallerWarpPolicy.COOLDOWN_MS,
        val maxRotations: Int = InstallerWarpPolicy.DEFAULT_ATTEMPTS,
        val pauseAfterStreak: Int = InstallerWarpPolicy.PAUSE_AFTER_STREAK,
        val pauseMs: Long = InstallerWarpPolicy.PAUSE_MS,
        val probeDelayMs: Long = 800L,
        val probeRetryDelayMs: Long = 700L,
        val pollIntervalMs: Long = 500L,
        val pollAttempts: Int = 80,
        val retryDelayMs: Long = InstallerWarpPolicy.LIMIT_RETRY_MS,
        val maxRetries: Int = InstallerWarpPolicy.LIMIT_RETRIES,
        val limitStopStreak: Int = InstallerWarpPolicy.LIMIT_STOP_STREAK,
        val confirmWindowMs: Long = 2_500L,
        val confirmStepMs: Long = 120L,
    )
    private data class Event(
        val type: String,
        val id: String,
        val created: Long,
        val received: Long,
        val session: String,
        val errorType: String,
        val errorMessage: String,
        val errorBody: String,
        val status: Int?,
        val model: JSONObject?,
    )
    private data class Failure(val eventId: String, val session: String, val created: Long, val idle: Long)
    private data class HttpResult(val code: Int, val body: String)

    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .dispatcher(Dispatcher().apply { maxRequests = 4; maxRequestsPerHost = 2 })
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()
    private val jsonMedia = "application/json".toMediaType()
    private val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray())
    private val failures = Channel<Event>(32, BufferOverflow.DROP_OLDEST)
    private val models = ConcurrentHashMap<String, JSONObject>()
    private val seen = LinkedHashSet<String>()
    private val probing = ConcurrentHashMap.newKeySet<String>()
    private val probeDone = ConcurrentHashMap<String, Long>()
    private val resumedAt = ConcurrentHashMap<String, Long>()
    private val stepAt = ConcurrentHashMap<String, Long>()
    private val autoRotateAt = ConcurrentHashMap<String, Long>()
    private val retryAttempts = ConcurrentHashMap<String, Int>()
    private val retryJobs = ConcurrentHashMap<String, Job>()
    @Volatile private var stream: Call? = null

    fun start() {
        scope.launch {
            for (event in failures) {
                try { recover(event) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    AppLog.network.notice { "WARP watcher: falha na recuperação tipo=${e.javaClass.simpleName}" }
                    warp.recoveryFailed()
                }
            }
        }
        scope.launch {
            var backoff = 1000L
            while (isActive) {
                try {
                    val url = "${server.url}/api/event".toHttpUrl().newBuilder()
                        .addQueryParameter("types", "session.step.started")
                        .addQueryParameter("types", "session.retry.scheduled")
                        .addQueryParameter("types", "session.execution.failed")
                        .build()
                    val call = client.newCall(Request.Builder().url(url).header("Authorization", auth).build())
                    stream = call
                    call.execute().use { response ->
                        check(response.isSuccessful)
                        backoff = 1000
                        val source = response.body.source()
                        while (isActive && !source.exhausted()) {
                            val line = source.readUtf8LineStrict(262144L)
                            if (!line.startsWith("data:")) continue
                            val event = runCatching { JSONObject(line.substringAfter(':').trim()) }.getOrNull() ?: continue
                            val data = event.optJSONObject("data") ?: event.optJSONObject("properties") ?: continue
                            val session = data.optString("sessionID")
                            if (!session.matches(SESSION)) continue
                            when (event.optString("type")) {
                                "session.step.started" -> {
                                    if (stepAt.size >= 256) stepAt.clear()
                                    stepAt[session] = System.currentTimeMillis()
                                    data.optJSONObject("model")?.let {
                                        if (models.size >= 128) models.clear()
                                        models[session] = it
                                    }
                                }
                                "session.retry.scheduled", "session.execution.failed" -> {
                                    val error = data.optJSONObject("error") ?: continue
                                    val parsed = parse(event, data, error) ?: continue
                                    failures.trySend(parsed)
                                }
                            }
                        }
                    }
                    if (isActive) delay(1000)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (isActive) delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30000)
                } finally { stream?.cancel(); stream = null }
            }
        }
    }

    private fun parse(event: JSONObject, data: JSONObject, error: JSONObject): Event? {
        val id = event.optString("id")
        if (id.isBlank()) return null
        val type = event.optString("type")
        val created = event.optLong("created", 0L)
        val session = data.optString("sessionID")
        val errorType = error.optString("type")
        val message = error.optString("message")
        val body = error.optJSONObject("response")?.optString("body").orEmpty()
        val status = error.optInt("status", 0).takeIf { it != 0 }
        return Event(
            type = type,
            id = id,
            created = created,
            received = System.currentTimeMillis(),
            session = session,
            errorType = errorType,
            errorMessage = message.take(16384),
            errorBody = body.take(16384),
            status = status,
            model = models[session],
        )
    }

    private suspend fun recover(event: Event) {
        if (!allowed()) return
        synchronized(seen) {
            if (event.id in seen) return
            seen.add(event.id)
            if (seen.size > 256) seen.remove(seen.first())
        }
        val text = "${event.errorType} ${event.errorMessage} ${event.errorBody}".take(16384)
        val kind = InstallerWarpPolicy.classify(text, event.status, event.errorType)
        if (!InstallerWarpPolicy.recoverable(kind)) return
        if (blockedSession(event.session)) return
        val now = System.currentTimeMillis()
        if (event.created > 0 && event.received - event.created > InstallerWarpPolicy.LIMIT_FRESH_MS) return
        if (event.created > 0 && event.created < (resumedAt[event.session] ?: 0L)) return
        pruneState(now)
        if (event.type == "session.retry.scheduled") {
            recoverRetry(event)
            return
        }
        if (event.type != "session.execution.failed") return
        val modelText = "${event.errorMessage} ${event.errorBody}"
        val known = event.model ?: models[event.session]
        if (known != null && !freeModel(known, modelText)) return
        val info = confirmFailure(event.session, event.created) ?: return
        val model = known ?: info.optJSONObject("model") ?: return
        if (!freeModel(model, modelText)) return
        val idle = idleFailure(info, event.created) ?: return
        currentCoroutineContext().ensureActive()
        if (!allowed()) return
        if (event.created > 0 && event.created < (resumedAt[event.session] ?: 0L)) return
        val failure = Failure(event.id, event.session, event.created, idle)
        val latest = try { snapshot(event.session) } catch (e: CancellationException) { throw e } catch (_: Exception) { return }
        if (!sameFailure(latest, failure)) return
        AppLog.network.info { "WARP watcher: limite detectado classe=$kind" }
        attemptResume(failure)
    }

    private suspend fun recoverRetry(event: Event) {
        if (!allowed()) return
        val modelText = "${event.errorMessage} ${event.errorBody}"
        val known = event.model ?: models[event.session]
        if (known != null && !freeModel(known, modelText)) return
        if (blockedSession(event.session)) return
        val model = known ?: run {
            val info = try { snapshot(event.session) } catch (e: CancellationException) { throw e } catch (_: Exception) { return }
            info.optJSONObject("model") ?: return
        }
        if (!freeModel(model, modelText)) return
        if (event.created > 0 && event.created < (resumedAt[event.session] ?: 0L)) return
        if (rotatedForStep(event.session)) return
        val outcome = rotateAndProbe(event.session)
        if (outcome != "ok" && outcome != "stopped") {
            AppLog.network.notice { "WARP watcher: sonda da retentativa resultado=$outcome" }
        }
    }

    private suspend fun confirmFailure(session: String, created: Long): JSONObject? {
        val deadline = System.currentTimeMillis() + timing.confirmWindowMs
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!allowed()) return null
            val info = try { snapshot(session) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (info != null && idleFailure(info, created) != null) return info
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            delay(minOf(timing.confirmStepMs.coerceAtLeast(1L), remaining))
        }
    }

    private suspend fun stillFailed(failure: Failure): Boolean? = try {
        sameFailure(snapshot(failure.session), failure)
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }

    private suspend fun attemptResume(failure: Failure) {
        currentCoroutineContext().ensureActive()
        if (!allowed()) return
        when (stillFailed(failure)) {
            false -> return
            null -> { scheduleRetry(failure); return }
            true -> Unit
        }
        val outcome = rotateAndProbe(failure.session)
        if (outcome == "stopped") return
        if (outcome != "ok") {
            AppLog.network.notice { "WARP watcher: recuperação sem rota válida resultado=$outcome" }
            scheduleRetry(failure)
            return
        }
        currentCoroutineContext().ensureActive()
        if (!allowed()) return
        when (stillFailed(failure)) {
            false -> return
            null -> { scheduleRetry(failure); return }
            true -> Unit
        }
        postContinue(failure)
    }

    private suspend fun postContinue(failure: Failure) {
        try {
            val result = request("POST", "/api/session/${failure.session}/prompt", JSONObject()
                .put("id", InstallerWarpPolicy.recoveryMessageId(failure.eventId))
                .put("text", "Continue.")
                .put("metadata", JSONObject().put("standalone-warp-recovery", failure.eventId)))
            check(result.code in 200..299) { "HTTP ${result.code}" }
            resumedAt[failure.session] = System.currentTimeMillis()
            retryAttempts.remove(failure.eventId)
            val current = currentCoroutineContext()[Job]
            retryJobs.remove(failure.eventId)?.let { if (it !== current) it.cancel() }
            AppLog.network.info { "WARP watcher: sessão retomada após rota validada" }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            AppLog.network.notice { "WARP watcher: retomada incerta tipo=${e.javaClass.simpleName}" }
        }
    }

    private suspend fun rotateAndProbe(session: String): String {
        val budget = timing.maxRotations.coerceAtLeast(1)
        val stopAfter = timing.limitStopStreak
        var rotations = 0
        var streak = 0
        var limits = 0
        var outcome = "limit"
        while (true) {
            if (rotations >= budget) break
            if (rotations > 0 && outcome == "limit") {
                streak++
                if (timing.pauseAfterStreak > 0 && streak >= timing.pauseAfterStreak) {
                    streak = 0
                    if (timing.pauseMs > 0) {
                        warp.waiting(timing.pauseMs)
                        delay(timing.pauseMs)
                        currentCoroutineContext().ensureActive()
                    }
                    if (!allowed()) return "stopped"
                }
            }
            when (val rotated = rotateWithCooldown(session)) {
                "ok" -> rotations++
                else -> return rotated
            }
            outcome = probeRoute()
            AppLog.network.info { "WARP watcher: sonda resultado=$outcome rotações=$rotations" }
            if (outcome != "limit") break
            limits++
            if (stopAfter > 0 && limits >= stopAfter) {
                AppLog.network.notice { "WARP watcher: limite em $limits rotas seguidas; aguardando nova tentativa" }
                break
            }
        }
        return outcome
    }

    private fun rotatedForStep(session: String): Boolean {
        val rotated = autoRotateAt[session] ?: 0L
        val step = stepAt[session] ?: 0L
        return rotated > 0L && rotated >= step && rotated > (resumedAt[session] ?: 0L)
    }

    private suspend fun rotateWithCooldown(session: String): String {
        if (!allowed()) return "stopped"
        val wait = timing.cooldownMs - (System.currentTimeMillis() - warp.lastFlipMs)
        if (wait > 0) {
            warp.waiting(wait)
            delay(wait)
        }
        currentCoroutineContext().ensureActive()
        if (!allowed()) return "stopped"
        if (!warp.permitAutomaticRotation()) {
            AppLog.network.notice { "WARP watcher: rotação recusada pelo orçamento" }
            return "denied"
        }
        if (!rotateNow()) return "failed"
        autoRotateAt[session] = System.currentTimeMillis()
        return "ok"
    }

    private suspend fun rotateNow(): Boolean = try {
        val ok = warp.rotate(quota = true)
        AppLog.network.info { "WARP watcher: rotação solicitada ok=$ok" }
        ok
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {
        AppLog.network.notice { "WARP watcher: rotação falhou tipo=${e.javaClass.simpleName}" }
        false
    }

    private suspend fun scheduleRetry(failure: Failure) {
        val attempts = retryAttempts[failure.eventId] ?: 0
        if (attempts >= timing.maxRetries) {
            AppLog.network.notice { "WARP watcher: retentativas esgotadas" }
            warp.recoveryFailed()
            return
        }
        retryAttempts[failure.eventId] = attempts + 1
        val current = currentCoroutineContext()[Job]
        retryJobs.remove(failure.eventId)?.let { if (it !== current) it.cancel() }
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                delay(timing.retryDelayMs)
                if (!allowed()) return@launch
                when (stillFailed(failure)) {
                    false -> return@launch
                    null -> { scheduleRetry(failure); return@launch }
                    true -> Unit
                }
                AppLog.network.notice { "WARP watcher: nova tentativa de recuperação=${attempts + 1}" }
                attemptResume(failure)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                AppLog.network.notice { "WARP watcher: nova tentativa falhou tipo=${e.javaClass.simpleName}" }
                warp.recoveryFailed()
            } finally {
                coroutineContext[Job]?.let { retryJobs.remove(failure.eventId, it) }
            }
        }
        retryJobs[failure.eventId] = task
        task.start()
    }

    private suspend fun probeRoute(): String {
        var outcome = probeOnce()
        if (outcome == "retry") {
            if (timing.probeRetryDelayMs > 0) delay(timing.probeRetryDelayMs)
            outcome = probeOnce()
            if (outcome == "retry") outcome = "failed"
        }
        return outcome
    }

    private suspend fun probeOnce(): String {
        if (!allowed()) return "stopped"
        val parts = InstallerWarpPolicy.PROBE_MODEL.split("/", limit = 2)
        if (parts.size != 2) return "failed"
        val probeId = InstallerWarpPolicy.probeSessionId()
        val create = JSONObject()
            .put("id", probeId)
            .put("title", InstallerWarpPolicy.PROBE_TITLE)
            .put("model", JSONObject().put("providerID", parts[0]).put("id", parts[1]))
        val created = try {
            val result = request("POST", "/api/session", create)
            if (result.code !in 200..299) return "failed"
            JSONObject(result.body)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { return "failed" }
        val id = created.optJSONObject("data")?.optString("id").orEmpty()
        if (!id.matches(SESSION) || !id.startsWith(InstallerWarpPolicy.PROBE_ID_PREFIX)) return "failed"
        probing.add(id)
        try {
            val outcome = try {
                val sent = request("POST", "/api/session/$id/prompt", JSONObject().put("text", InstallerWarpPolicy.PROBE_PROMPT))
                if (sent.code !in 200..299) "failed" else pollProbe(id)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { "failed" }
            if (outcome != "stopped" && timing.probeDelayMs > 0) delay(timing.probeDelayMs)
            var deleted = false
            repeat(3) { attempt ->
                if (!deleted) {
                    if (attempt > 0) delay(300)
                    val response = try { request("DELETE", "/api/session/$id") } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    deleted = response != null && (response.code in 200..299 || response.code == 404)
                }
            }
            if (!deleted) AppLog.network.notice { "WARP watcher: sessão de sonda não confirmada como excluída" }
            return outcome
        } finally {
            probing.remove(id)
            val now = System.currentTimeMillis()
            val iterator = probeDone.entries.iterator()
            while (iterator.hasNext()) if (now - iterator.next().value >= InstallerWarpPolicy.PROBE_DONE_MS) iterator.remove()
            if (probeDone.size >= 128) probeDone.clear()
            probeDone[id] = now
        }
    }

    private suspend fun pollProbe(id: String): String {
        repeat(timing.pollAttempts.coerceAtLeast(1)) {
            currentCoroutineContext().ensureActive()
            if (timing.pollIntervalMs > 0) delay(timing.pollIntervalMs)
            if (!allowed()) return "stopped"
            val body = try {
                val result = request("GET", "/api/session/$id/message")
                if (result.code !in 200..299) return@repeat
                JSONObject(result.body)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { return@repeat }
            val list = body.optJSONArray("data") ?: return@repeat
            var limit = false
            var retry = false
            var failed = false
            val texts = ArrayList<String>()
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                item.optJSONObject("error")?.let { error ->
                    val type = error.optString("type")
                    val message = error.optString("message")
                    val responseBody = error.optJSONObject("response")?.optString("body").orEmpty()
                    val combined = "$type $message $responseBody".take(16384)
                    val lower = combined.lowercase()
                    val kind = InstallerWarpPolicy.classify(combined, error.optInt("status", 0).takeIf { it != 0 }, type)
                    if (lower.contains("free-limit") || kind == InstallerWarpPolicy.ErrorKind.Quota || kind == InstallerWarpPolicy.ErrorKind.RateLimit) limit = true
                    else if (type.contains("transport") || lower.contains("econnreset") || lower.contains("econnrefused") || lower.contains("network error")) retry = true
                    else failed = true
                }
                val content = item.optJSONArray("content")
                if (content != null) for (j in 0 until content.length()) {
                    val part = content.optJSONObject(j) ?: continue
                    if (part.optString("type") == "text") {
                        val text = part.optString("text").trim()
                        if (text.isNotEmpty()) texts.add(text)
                    }
                }
            }
            if (limit) return "limit"
            if (retry) return "retry"
            if (failed) return "failed"
            if (texts.joinToString(" ").lowercase().contains("pong")) return "ok"
        }
        return "failed"
    }

    private fun blockedSession(session: String): Boolean {
        if (session.startsWith(InstallerWarpPolicy.PROBE_ID_PREFIX)) return true
        if (session in probing) return true
        val now = System.currentTimeMillis()
        val iterator = probeDone.entries.iterator()
        while (iterator.hasNext()) if (now - iterator.next().value >= InstallerWarpPolicy.PROBE_DONE_MS) iterator.remove()
        return probeDone.containsKey(session)
    }

    private fun pruneState(now: Long) {
        val resumed = resumedAt.entries.iterator()
        while (resumed.hasNext()) if (now - resumed.next().value > 600000L) resumed.remove()
        if (resumedAt.size > 256) resumedAt.clear()
        if (stepAt.size > 256) stepAt.clear()
        if (autoRotateAt.size > 256) autoRotateAt.clear()
        if (retryAttempts.size > 128) retryAttempts.clear()
    }

    private fun freeModel(model: JSONObject, text: String): Boolean {
        if (model.optString("providerID") != "opencode") return false
        val id = model.optString("id")
        if (!id.contains("deepseek", true)) return false
        return id.contains("free", true) || text.contains("free", true)
    }

    private fun idleFailure(info: JSONObject, created: Long): Long? {
        if (info.optString("outcome") != "failed") return null
        val time = info.optJSONObject("time") ?: return null
        if (!time.has("idle")) return null
        val idle = time.optLong("idle")
        if (time.optLong("busy", 0L) > idle) return null
        if (created > 0 && idle < created) return null
        return idle
    }

    private fun sameFailure(info: JSONObject, failure: Failure): Boolean =
        idleFailure(info, failure.created) == failure.idle

    private suspend fun snapshot(id: String): JSONObject {
        val result = request("GET", "/api/session/$id")
        check(result.code in 200..299) { "HTTP ${result.code}" }
        return JSONObject(result.body).getJSONObject("data")
    }

    private suspend fun request(method: String, path: String, payload: JSONObject? = null): HttpResult = suspendCancellableCoroutine { continuation ->
        val builder = Request.Builder().url(server.url + path).header("Authorization", auth)
        val body = if (payload != null) payload.toString().toRequestBody(jsonMedia) else null
        builder.method(method, body)
        val call = client.newCall(builder.build())
        call.timeout().timeout(15, TimeUnit.SECONDS)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        val bytes = it.body.byteStream().readUpToCompat(262145)
                        check(bytes.size <= 262144) { "Response too large" }
                        HttpResult(it.code, bytes.toString(Charsets.UTF_8))
                    }
                }
                if (continuation.isActive) result.fold({ continuation.resume(it) }, { continuation.resumeWithException(it) })
            }
        })
    }

    fun stop() {
        stream?.cancel(); stream = null
        retryJobs.values.forEach { it.cancel() }; retryJobs.clear()
        job.cancel()
        failures.close()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }

    private companion object {
        val SESSION = Regex("ses_[A-Za-z0-9_]{1,120}")
    }
}
