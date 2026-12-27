package ai.opencode.app.local

import ai.opencode.server.OpenCodeServer
import kotlinx.coroutines.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class InstallerWarpTests {
    @Test fun quotaAndGeneric429RecoverButContextAndOtherErrorsDoNot() {
        assertEquals(InstallerWarpPolicy.ErrorKind.Quota, InstallerWarpPolicy.classify("FreeUsageLimitError: free usage limit", 429))
        assertEquals(InstallerWarpPolicy.ErrorKind.Quota, InstallerWarpPolicy.classify("", null, "provider.free-limit"))
        assertEquals(InstallerWarpPolicy.ErrorKind.RateLimit, InstallerWarpPolicy.classify("Too many requests", 429))
        assertEquals(InstallerWarpPolicy.ErrorKind.Ignore, InstallerWarpPolicy.classify("context length exceeded; free usage limit", 400))
        assertEquals(InstallerWarpPolicy.ErrorKind.Ignore, InstallerWarpPolicy.classify("invalid model: free usage limit", 400))
        assertEquals(InstallerWarpPolicy.ErrorKind.Other, InstallerWarpPolicy.classify("TLS certificate verification failed", 503))
        assertTrue(InstallerWarpPolicy.recoverable(InstallerWarpPolicy.ErrorKind.Quota))
        assertTrue(InstallerWarpPolicy.recoverable(InstallerWarpPolicy.ErrorKind.RateLimit))
        assertFalse(InstallerWarpPolicy.recoverable(InstallerWarpPolicy.ErrorKind.Ignore))
        assertFalse(InstallerWarpPolicy.recoverable(InstallerWarpPolicy.ErrorKind.Other))
    }

    @Test fun rotationDecisionHonorsCooldownAndPause() {
        assertTrue(InstallerWarpPolicy.decision(now = 10_000, last = 0, streak = 0, pending = true).run)
        val cooling = InstallerWarpPolicy.decision(now = 10_000, last = 9_000, streak = 0, pending = true)
        assertFalse(cooling.run)
        assertEquals(2_000L, cooling.waitMs)
        assertEquals(0L, InstallerWarpPolicy.decision(now = 10_000, last = 9_000, streak = 0, pending = false).waitMs)
        val paused = InstallerWarpPolicy.decision(now = 100_000, last = 10_000, streak = 10, pending = true)
        assertFalse(paused.run)
        assertTrue(paused.pause)
        assertEquals(InstallerWarpPolicy.PAUSE_MS, paused.waitMs)
        assertTrue(InstallerWarpPolicy.decision(now = 100_000, last = 10_000, streak = 9, pending = true).run)
    }

    @Test fun recoveryBackoffIsBoundedAndDoesNotBusyLoop() {
        assertEquals(5000L, InstallerWarpPolicy.recoveryDelay(1))
        assertEquals(10000L, InstallerWarpPolicy.recoveryDelay(2))
        assertEquals(300000L, InstallerWarpPolicy.recoveryDelay(100))
        assertEquals(15, InstallerWarpPolicy.attempts(null))
        assertEquals(15, InstallerWarpPolicy.attempts(1))
        assertEquals(50, InstallerWarpPolicy.attempts(99))
        assertEquals(180000L, InstallerWarpPolicy.LIMIT_RETRY_MS)
        assertEquals(3, InstallerWarpPolicy.LIMIT_RETRIES)
        assertEquals(3, InstallerWarpPolicy.LIMIT_STOP_STREAK)
        assertEquals(3_000L, InstallerWarpPolicy.COOLDOWN_MS)
        assertEquals(10, InstallerWarpPolicy.PAUSE_AFTER_STREAK)
        assertEquals(180000L, InstallerWarpPolicy.PAUSE_MS)
    }

    @Test fun endpointsFollowInfinite2661AndProbeIdentifiersAreStable() {
        assertEquals(16, InstallerWarpPolicy.endpoints.size)
        assertEquals(InstallerWarpPolicy.endpoints.size, InstallerWarpPolicy.endpoints.distinct().size)
        assertTrue("162.159.192.1:854" in InstallerWarpPolicy.endpoints)
        assertTrue("162.159.193.1:4500" in InstallerWarpPolicy.endpoints)
        assertTrue("162.159.192.1:500" in InstallerWarpPolicy.endpoints)
        assertEquals(1280, InstallerWarpPolicy.WARP_MTU)
        assertEquals(15, InstallerWarpPolicy.WARP_KEEPALIVE)
        assertEquals("opencode/deepseek-v4.1-flash-free", InstallerWarpPolicy.PROBE_MODEL)
        val id = InstallerWarpPolicy.probeSessionId()
        assertTrue(id.startsWith("ses_probe"))
        assertEquals(30, id.length)
        assertTrue(id.matches(Regex("ses_[A-Za-z0-9_]{1,120}")))
        assertNotEquals(id, InstallerWarpPolicy.probeSessionId())
        val message = InstallerWarpPolicy.recoveryMessageId("evt_fixture_failure")
        assertTrue(message.startsWith("msg_warp_"))
        assertEquals(message, InstallerWarpPolicy.recoveryMessageId("evt_fixture_failure"))
        assertNotEquals(message, InstallerWarpPolicy.recoveryMessageId("evt_other"))
    }

    @Test fun profileRejectsCommandsAndPublicListenersAndCanonicalizesIpv6() {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        val profile = "[Interface]\nPrivateKey = $key\nAddress = 172.16.0.2/32\nDNS = 1.1.1.1\n[Peer]\nPublicKey = $key\nAllowedIPs = 0.0.0.0/0\nEndpoint = engage.cloudflareclient.com:2408\n"
        val generated = InstallerWarpPolicy.withEndpoint(InstallerWarpPolicy.profile(profile), InstallerWarpPolicy.endpoints[0], 40011)
        assertTrue(generated.contains("BindAddress = 127.0.0.1:40011"))
        assertTrue(generated.contains("MTU = 1280"))
        assertTrue(generated.contains("PersistentKeepalive = 15"))
        assertTrue(generated.contains("Endpoint = 162.159.192.1"))
        assertThrows(IllegalArgumentException::class.java) { InstallerWarpPolicy.profile(profile + "PostUp = sh bad.sh\n") }
        assertThrows(IllegalArgumentException::class.java) { InstallerWarpPolicy.profile(profile + "[http]\nBindAddress = 0.0.0.0:8080\n") }
        assertEquals(InstallerWarpPolicy.networkKey("2606:4700:0:1::123"), InstallerWarpPolicy.networkKey("2606:4700:0000:0001:0:0:0:456"))
        assertNotEquals(InstallerWarpPolicy.networkKey("2606:4700:0:1::123"), InstallerWarpPolicy.networkKey("2606:4700:0:2::123"))
    }

    @Test fun switchboardChangesNewConnectionsAndKeepsExistingOnes() {
        fun backend(letter: Int): Pair<ServerSocket, Thread> {
            val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val thread = Thread { server.accept().use { socket -> socket.soTimeout = 3000; repeat(2) { if (socket.getInputStream().read() >= 0) { socket.getOutputStream().write(letter); socket.getOutputStream().flush() } } } }
            thread.isDaemon = true; thread.start(); return server to thread
        }
        val (a, at) = backend(65); val (b, bt) = backend(66)
        try {
            WarpSwitchboard(0).use { front ->
                front.select(a.localPort)
                Socket("127.0.0.1", front.port).use { first ->
                    first.soTimeout = 3000; first.getOutputStream().write(1); assertEquals(65, first.getInputStream().read())
                    front.select(b.localPort)
                    Socket("127.0.0.1", front.port).use { second ->
                        second.soTimeout = 3000; second.getOutputStream().write(1); assertEquals(66, second.getInputStream().read())
                        first.getOutputStream().write(2); assertEquals(65, first.getInputStream().read())
                        second.getOutputStream().write(2); assertEquals(66, second.getInputStream().read())
                    }
                }
            }
        } finally { a.close(); b.close(); at.join(3500); bt.join(3500) }
    }

    @Test fun switchboardFailsClosedWithoutBackendAndClosesActiveSockets() {
        val backend = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            backend.accept().use { socket ->
                accepted.countDown()
                socket.soTimeout = 5000
                if (socket.getInputStream().read() == -1) closed.countDown()
            }
        }.apply { isDaemon = true; start() }
        val front = WarpSwitchboard(0)
        try {
            Socket("127.0.0.1", front.port).use { client ->
                client.soTimeout = 3000
                assertEquals(-1, client.getInputStream().read())
            }
            front.select(backend.localPort)
            Socket("127.0.0.1", front.port).use { client ->
                client.soTimeout = 3000
                assertTrue(accepted.await(3, java.util.concurrent.TimeUnit.SECONDS))
                front.clear()
                assertEquals(-1, client.getInputStream().read())
                assertTrue(closed.await(3, java.util.concurrent.TimeUnit.SECONDS))
                Socket("127.0.0.1", front.port).use { blocked ->
                    blocked.soTimeout = 3000
                    assertEquals(-1, blocked.getInputStream().read())
                }
            }
        } finally { front.close(); backend.close(); worker.join(3500) }
    }

    private class FakeWarp : QuotaWarpRecovery {
        override var lastFlipMs = 0L
        override var lastRotationMs = 0L
        val rotations = AtomicInteger()
        val waitingCalls = AtomicInteger()
        var permit = true
        val failed = AtomicInteger()
        override fun waiting(milliseconds: Long) { waitingCalls.incrementAndGet() }
        override fun recoveryFailed() { failed.incrementAndGet() }
        override fun permitAutomaticRotation() = permit
        override suspend fun rotate(quota: Boolean): Boolean {
            rotations.incrementAndGet()
            lastRotationMs = System.currentTimeMillis()
            lastFlipMs = lastRotationMs
            return true
        }
    }

    private data class FixtureResult(
        val posts: Int,
        val rotations: Int,
        val failed: Int,
        val waitingCalls: Int,
        val probeCreates: Int,
        val probePrompts: Int,
        val probePolls: Int,
        val probeDeletes: Int,
        val snapshots: Int,
        val events: Int,
        val eventPath: String,
    )

    private fun watcherFixture(
        eventType: String = "session.execution.failed",
        errorType: String = "ProviderError",
        status: Int? = 429,
        message: String = "free usage limit",
        modelProvider: String = "opencode",
        modelId: String = "deepseek-v4.1-flash-free",
        sendStarted: Boolean = true,
        snapshotModel: JSONObject? = null,
        snapshotOutcome: String = "failed",
        snapshotIdleOffset: Long = 0L,
        snapshotBusyOffset: Long = -500L,
        busyAfterFirst: Boolean = false,
        userActsAtSnapshot: Int? = null,
        snapshotStatusAt: Set<Int> = emptySet(),
        permit: Boolean = true,
        postStatus: Int = 200,
        probeOutcomes: List<String> = listOf("ok"),
        timing: LocalQuotaWatcher.Timing = FAST_TIMING,
        duplicateEvent: Boolean = true,
        waitFor: (FixtureResult) -> Boolean,
    ) = runBlocking {
        val service = MockWebServer()
        val warp = FakeWarp().also { it.permit = permit }
        val posts = AtomicInteger()
        val snapshots = AtomicInteger()
        val events = AtomicInteger()
        val eventPath = AtomicReference("")
        val probeCreates = AtomicInteger()
        val probePrompts = AtomicInteger()
        val probePolls = AtomicInteger()
        val probeDeletes = AtomicInteger()
        val outcomes = probeOutcomes.ifEmpty { listOf("ok") }
        val probeSequence = AtomicInteger()
        val probeBySession = ConcurrentHashMap<String, String>()
        val timestamp = System.currentTimeMillis()
        val error = JSONObject().put("type", errorType).put("message", message)
        if (status != null) error.put("status", status)
        val data = JSONObject().put("sessionID", "ses_fixture").put("error", error)
        if (eventType == "session.retry.scheduled") {
            data.put("assistantMessageID", "msg_fixture").put("attempt", 1).put("at", timestamp)
        }
        val failure = JSONObject().put("type", eventType).put("id", "evt_fixture_failure").put("created", timestamp).put("data", data)
        val started = JSONObject().put("type", "session.step.started").put("id", "evt_fixture_started").put("created", timestamp - 100)
            .put("data", JSONObject().put("sessionID", "ses_fixture").put("model", JSONObject().put("providerID", modelProvider).put("id", modelId)))
        val sse = buildString {
            if (sendStarted) append("data: $started\n\n")
            append("data: $failure\n\n")
            if (duplicateEvent) append("data: $failure\n\n")
        }
        service.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val probeSession = Regex("^/api/session/(ses_probe[A-Za-z0-9_]+)(/.*)?$").matchEntire(path)?.groupValues?.get(1)
                return when {
                    path.startsWith("/api/event") -> {
                        events.incrementAndGet()
                        eventPath.set(path)
                        MockResponse().setHeader("Content-Type", "text/event-stream").setBody(sse)
                    }
                    request.method == "POST" && path == "/api/session" -> {
                        probeCreates.incrementAndGet()
                        val payload = JSONObject(request.body.readUtf8())
                        val id = payload.getString("id")
                        assertTrue(id.startsWith("ses_probe"))
                        assertTrue(id.matches(Regex("ses_[A-Za-z0-9_]{1,120}")))
                        assertEquals("IP probe", payload.getString("title"))
                        val model = payload.getJSONObject("model")
                        assertEquals("opencode", model.getString("providerID"))
                        assertEquals("deepseek-v4.1-flash-free", model.getString("id"))
                        assertFalse(model.has("variant"))
                        val index = probeSequence.getAndIncrement()
                        probeBySession[id] = outcomes.getOrElse(index) { outcomes.last() }
                        MockResponse().setBody(JSONObject().put("data", JSONObject().put("id", id)).toString())
                    }
                    request.method == "POST" && probeSession != null && path == "/api/session/$probeSession/prompt" -> {
                        probePrompts.incrementAndGet()
                        val payload = JSONObject(request.body.readUtf8())
                        assertEquals(InstallerWarpPolicy.PROBE_PROMPT, payload.getString("text"))
                        MockResponse().setBody("{\"data\":{}}")
                    }
                    probeSession != null && path == "/api/session/$probeSession/message" -> {
                        probePolls.incrementAndGet()
                        when (probeBySession[probeSession] ?: "failed") {
                            "ok" -> MockResponse().setBody("{\"data\":[{\"type\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"pong\"}]}]}")
                            "limit" -> MockResponse().setBody("{\"data\":[{\"type\":\"assistant\",\"content\":[],\"error\":{\"type\":\"provider.free-limit\",\"message\":\"Free usage limit reached.\"}}]}")
                            "retry" -> MockResponse().setBody("{\"data\":[{\"type\":\"assistant\",\"content\":[],\"error\":{\"type\":\"provider.transport\",\"message\":\"ECONNRESET network error\"}}]}")
                            else -> MockResponse().setBody("{\"data\":[{\"type\":\"assistant\",\"content\":[],\"error\":{\"type\":\"ProviderError\",\"message\":\"internal failure\"}}]}")
                        }
                    }
                    request.method == "DELETE" && probeSession != null && path == "/api/session/$probeSession" -> {
                        probeDeletes.incrementAndGet()
                        MockResponse().setResponseCode(204)
                    }
                    path == "/api/session/ses_fixture/prompt" -> {
                        val payload = JSONObject(request.body.readUtf8())
                        assertEquals(InstallerWarpPolicy.recoveryMessageId("evt_fixture_failure"), payload.getString("id"))
                        assertEquals("Continue.", payload.getString("text"))
                        assertEquals("evt_fixture_failure", payload.getJSONObject("metadata").getString("standalone-warp-recovery"))
                        posts.incrementAndGet()
                        MockResponse().setResponseCode(postStatus).setBody("{\"data\":{}}")
                    }
                    request.method == "GET" && path == "/api/session/ses_fixture" -> {
                        val n = snapshots.incrementAndGet()
                        if (n in snapshotStatusAt) return MockResponse().setResponseCode(503).setBody("{}")
                        val idle = timestamp + snapshotIdleOffset
                        val userActed = (busyAfterFirst && n > 1) || (userActsAtSnapshot != null && n >= userActsAtSnapshot)
                        val busy = if (userActed) idle + 1 else idle + snapshotBusyOffset
                        val time = JSONObject().put("created", timestamp - 5_000).put("updated", idle).put("idle", idle).put("busy", busy)
                        val info = JSONObject().put("id", "ses_fixture").put("title", "Fixture").put("outcome", snapshotOutcome).put("time", time)
                            .put("model", snapshotModel ?: JSONObject().put("providerID", "opencode").put("id", "deepseek-v4.1-flash-free"))
                        MockResponse().setBody(JSONObject().put("data", info).toString())
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        service.start()
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val watcher = LocalQuotaWatcher(
            OpenCodeServer(url = service.url("/").toString().trimEnd('/'), username = "opencode", password = "fixture-only"),
            warp,
            owner,
            allowed = { true },
            timing = timing,
        )
        fun result() = FixtureResult(posts.get(), warp.rotations.get(), warp.failed.get(), warp.waitingCalls.get(), probeCreates.get(), probePrompts.get(), probePolls.get(), probeDeletes.get(), snapshots.get(), events.get(), eventPath.get())
        try {
            watcher.start()
            withTimeout(7_000) {
                while (!waitFor(result())) delay(25)
            }
            delay(1300)
            result()
        } finally {
            watcher.stop()
            owner.cancel()
            service.shutdown()
        }
    }

    @Test fun freeQuotaRotatesProbesAndResumesOnceAcrossDuplicateEvents() {
        val result = watcherFixture(waitFor = { it.posts >= 1 })
        assertEquals(1, result.posts)
        assertEquals(1, result.rotations)
        assertEquals(1, result.probeCreates)
        assertEquals(1, result.probePrompts)
        assertEquals(1, result.probeDeletes)
        assertTrue(result.snapshots >= 3)
        val path = result.eventPath.substringAfter('?')
        assertTrue(path.contains("types=session.step.started"))
        assertTrue(path.contains("types=session.retry.scheduled"))
        assertTrue(path.contains("types=session.execution.failed"))
        assertFalse(path.contains("session.step.failed"))
        assertFalse(path.contains("session.error"))
    }

    @Test fun genericHttp429RotatesAndResumes() {
        val result = watcherFixture(message = "Too many requests", waitFor = { it.posts >= 1 })
        assertEquals(1, result.posts)
        assertEquals(1, result.rotations)
        assertEquals(1, result.probeDeletes)
    }

    @Test fun providerFreeLimitTypeTriggersWithoutStatus() {
        val result = watcherFixture(errorType = "provider.free-limit", status = null, message = "Free usage limit reached.", waitFor = { it.posts >= 1 })
        assertEquals(1, result.posts)
        assertEquals(1, result.rotations)
    }

    @Test fun coalescedIdleOneMillisecondAfterEventStillConfirmsTerminalFailure() {
        val result = watcherFixture(snapshotIdleOffset = 1, waitFor = { it.posts >= 1 })
        assertEquals(1, result.posts)
        assertEquals(1, result.rotations)
    }

    @Test fun snapshotModelUsedWhenStepEventIsMissing() {
        val model = JSONObject().put("providerID", "opencode").put("id", "deepseek-v4.1-flash-free")
        val result = watcherFixture(sendStarted = false, snapshotModel = model, waitFor = { it.posts >= 1 })
        assertEquals(1, result.posts)
        assertEquals(1, result.rotations)
        assertEquals(1, result.probeDeletes)
    }

    @Test fun snapshotModelFromOtherProviderIsRejectedWhenStepEventIsMissing() {
        val model = JSONObject().put("providerID", "deepseek").put("id", "deepseek-chat")
        val result = watcherFixture(sendStarted = false, snapshotModel = model, waitFor = { it.events >= 1 })
        assertEquals(0, result.posts)
        assertEquals(0, result.rotations)
        assertEquals(0, result.probeCreates)
    }

    @Test fun staleIdleBeforeEventDoesNotConfirmFailure() {
        val result = watcherFixture(snapshotIdleOffset = -5_000, waitFor = { it.snapshots >= 2 })
        assertEquals(0, result.posts)
        assertEquals(0, result.rotations)
        assertEquals(0, result.probeCreates)
    }

    @Test fun snapshotOutcomeNotFailedDoesNotRecover() {
        val result = watcherFixture(snapshotOutcome = "succeeded", waitFor = { it.snapshots >= 2 })
        assertEquals(0, result.posts)
        assertEquals(0, result.rotations)
        assertEquals(0, result.probeCreates)
    }

    @Test fun paidProviderDoesNotTriggerFreeQuotaRecovery() {
        val result = watcherFixture(modelProvider = "deepseek", waitFor = { it.events >= 1 })
        assertEquals(0, result.posts)
        assertEquals(0, result.rotations)
        assertEquals(0, result.probeCreates)
        assertEquals(0, result.snapshots)
    }

    @Test fun contextErrorDoesNotRotateOrResume() {
        val result = watcherFixture(message = "context length exceeded; free usage limit", status = 400, waitFor = { it.events >= 1 })
        assertEquals(0, result.posts)
        assertEquals(0, result.rotations)
        assertEquals(0, result.probeCreates)
    }

    @Test fun userStartingAnotherTurnCancelsAutomaticRecovery() {
        val result = watcherFixture(busyAfterFirst = true, waitFor = { it.snapshots >= 2 || it.rotations > 0 || it.posts > 0 })
        assertEquals(0, result.posts)
        assertEquals(0, result.rotations)
    }

    @Test fun rotationBudgetStopsRecovery() {
        val result = watcherFixture(permit = false, waitFor = { it.failed >= 1 || it.rotations > 0 || it.posts > 0 })
        assertEquals(0, result.posts)
        assertEquals(0, result.rotations)
        assertEquals(1, result.failed)
    }

    @Test fun uncertainResumeIsNotAutomaticallyPostedAgain() {
        val result = watcherFixture(postStatus = 500, waitFor = { it.posts >= 1 })
        assertEquals(1, result.posts)
        assertEquals(1, result.rotations)
        assertEquals(1, result.probeDeletes)
    }

    @Test fun limitedProbesRotateUntilNewRouteThenResumeOnce() {
        val result = watcherFixture(probeOutcomes = listOf("limit", "limit", "ok"), waitFor = { it.posts >= 1 })
        assertEquals(1, result.posts)
        assertEquals(3, result.rotations)
        assertEquals(3, result.probeCreates)
        assertEquals(3, result.probePrompts)
        assertEquals(3, result.probeDeletes)
        assertEquals(0, result.failed)
    }

    @Test fun persistentLimitedRoutesStopEarlyAndRetryLater() {
        val result = watcherFixture(
            probeOutcomes = List(14) { "limit" } + "ok",
            timing = FAST_TIMING.copy(maxRotations = 15, maxRetries = 1),
            waitFor = { it.failed >= 1 },
        )
        assertEquals(0, result.posts)
        assertEquals(6, result.rotations)
        assertEquals(6, result.probeCreates)
        assertEquals(6, result.probeDeletes)
        assertEquals(0, result.waitingCalls)
        assertEquals(1, result.failed)
    }

    @Test fun failedProbeExhaustsBudgetAndRetriesThenFails() {
        val result = watcherFixture(
            probeOutcomes = listOf("limit"),
            timing = FAST_TIMING.copy(maxRotations = 3, maxRetries = 1, pauseAfterStreak = 2),
            waitFor = { it.failed >= 1 },
        )
        assertEquals(0, result.posts)
        assertEquals(6, result.rotations)
        assertEquals(6, result.probeCreates)
        assertEquals(6, result.probeDeletes)
        assertEquals(2, result.waitingCalls)
        assertEquals(1, result.failed)
    }

    @Test fun retryAfterDelayResumesWhenFailurePersisted() {
        val result = watcherFixture(
            probeOutcomes = listOf("limit", "limit", "ok"),
            timing = FAST_TIMING.copy(maxRotations = 2, maxRetries = 1),
            waitFor = { it.posts >= 1 },
        )
        assertEquals(1, result.posts)
        assertEquals(3, result.rotations)
        assertEquals(3, result.probeCreates)
        assertEquals(3, result.probeDeletes)
        assertEquals(0, result.failed)
    }

    @Test fun retryScheduledProbesAcrossLimitedRoutes() {
        val result = watcherFixture(
            eventType = "session.retry.scheduled",
            errorType = "ProviderError",
            status = 429,
            message = "Too many requests",
            probeOutcomes = listOf("limit", "ok"),
            waitFor = { it.probeDeletes >= 2 },
        )
        assertEquals(0, result.posts)
        assertEquals(2, result.rotations)
        assertEquals(2, result.probeCreates)
        assertEquals(2, result.probeDeletes)
        assertEquals(0, result.snapshots)
        assertEquals(0, result.failed)
    }

    @Test fun userMessageDuringRetryDelayCancelsResume() {
        val result = watcherFixture(
            probeOutcomes = listOf("limit"),
            timing = FAST_TIMING.copy(maxRotations = 1, maxRetries = 1),
            userActsAtSnapshot = 4,
            waitFor = { it.snapshots >= 4 },
        )
        assertEquals(0, result.posts)
        assertEquals(1, result.rotations)
        assertEquals(1, result.probeDeletes)
        assertEquals(0, result.failed)
    }

    @Test fun transientSnapshotErrorDuringRetryDoesNotPostOrCrash() {
        val result = watcherFixture(
            probeOutcomes = listOf("limit"),
            timing = FAST_TIMING.copy(maxRotations = 1, maxRetries = 1),
            snapshotStatusAt = setOf(4),
            waitFor = { it.failed >= 1 },
        )
        assertEquals(0, result.posts)
        assertEquals(1, result.rotations)
        assertEquals(1, result.failed)
    }

    private companion object {
        val FAST_TIMING = LocalQuotaWatcher.Timing(
            cooldownMs = 0L,
            pauseMs = 20L,
            probeDelayMs = 1L,
            probeRetryDelayMs = 5L,
            pollIntervalMs = 1L,
            pollAttempts = 20,
            retryDelayMs = 25L,
            maxRetries = 1,
            confirmWindowMs = 500L,
            confirmStepMs = 10L,
        )
    }
}
