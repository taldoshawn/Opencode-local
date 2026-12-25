package ai.opencode.feature.transcript.rows

import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodeToolCall
import org.junit.Assert.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.time.Instant

class ActivityReportTests {
    private fun runCall(result: String) = OpenCodeToolCall(
        "id", name = "github_actions_run_trigger", status = OpenCodeToolCall.Status.Completed,
        input = OpenCodeJSONValue.Object(mapOf("owner" to "alice","repo" to "android","workflow_id" to "app.yml").mapValues { OpenCodeJSONValue.Str(it.value) }),
        output = listOf(result), metadata = emptyMap(), startedAt = Instant.EPOCH, completedAt = Instant.ofEpochMilli(275),
    )
    @Test fun timeUsesTheGroupWindowAndSkipsMissingData() {
        val call = runCall("ok")
        fun item(id: String, tool: OpenCodeToolCall) = ai.opencode.server.model.OpenCodeTranscriptItem.Tool(id, tool)
        val first = item("1", call)
        assertEquals("275 ms", groupTime(listOf(first, item("2", call.copy(startedAt = Instant.ofEpochMilli(150))))))
        assertNull(groupTime(listOf(first, item("2", call.copy(completedAt = null)))))
        assertNull(groupTime(listOf(item("3", call.copy(status = OpenCodeToolCall.Status.Running)))))
    }
    @Test fun changeTotalsSkipFileHeadersAndFailedEdits() {
        val patch = "--- a/cart.js\n+++ b/cart.js\n@@ -1 +1,3 @@\n-old\n+one\n+two\n+three"
        val edit = runCall("ok").copy(name="edit",metadata=mapOf("diff" to OpenCodeJSONValue.Str(patch)))
        assertEquals(3 to 1, changeCounts(edit))
        assertNull(changeCounts(edit.copy(status=OpenCodeToolCall.Status.Error)))
        assertNull(changeCounts(edit.copy(metadata=emptyMap())))
        assertEquals(1 to 1, changeCounts(edit.copy(metadata=emptyMap(),input=OpenCodeJSONValue.Object(
            mapOf("oldString" to OpenCodeJSONValue.Str("a\nb\nc"), "newString" to OpenCodeJSONValue.Str("a\nx\nc"))))))
    }
    @Test fun patchRecoveryConflictIsNotReportedAsRestored() {
        val report = ActivityReports.report(runCall(
            """{"state":"conflict","restored":[],"conflicts":["main.kt"]}""",
        ).copy(name = "file_recovery"))
        assertTrue(report.failed)
        assertEquals("Revision conflict", report.state)
        assertTrue(report.facts.contains("1 conflict"))
    }
    @Test fun acceptedObservationShowsTheRunLinkAndWaitingState() {
        val url = "https://github.com/alice/android/actions/runs/123"
        val report = ActivityReports.report(runCall("Monitoring GitHub Actions ($url) in the background.").copy(
            name = "android_device_github_action_wait",
            input = OpenCodeJSONValue.Object(mapOf("url" to OpenCodeJSONValue.Str(url))),
            metadata = mapOf("androidWait" to OpenCodeJSONValue.Str("github_action_wait"),
                "jobID" to OpenCodeJSONValue.Str("aw123")),
        ))
        assertEquals("Monitoring started", report.state)
        assertEquals(url, report.link)
        assertFalse(report.failed)
    }
    @Test fun exitZeroDoesNotVerifyMissingArtifact() {
        val report = ActivityReports.report(runCall("""{"steps":[{"id":"build","state":"passed","exit":0,"delivery":"failed","reason":"saída ausente"}],"checksPassed":true,"delivery":"failed"}""").copy(name="task_checks"))
        assertTrue(report.failed)
        assertTrue(report.facts.contains("build · saída ausente"))
    }
    @Test fun evidenceRequiresAllSteps() {
        val report = ActivityReports.report(runCall("""{"steps":[{"id":"build","state":"failed","exit":7},{"id":"test","state":"pending","ready":false}],"checksPassed":true}""").copy(name="task_checks"))
        assertTrue(report.failed)
        assertTrue(report.facts.contains("build · exit 7"))
        assertTrue(report.facts.contains("test · waiting for dependencies"))
    }
    @Test fun runMonitorRejectsMismatchesAndPreservesFailure() = kotlinx.coroutines.runBlocking {
        val link = "https://github.com/alice/android/actions/runs/123"
        assertFalse(RunMonitor.accepts(link+"?redirect=other"))
        assertFalse(RunMonitor.accepts(link.replace("github.com","github.com.example")))
        assertTrue(runCatching { RunMonitor.refresh(link) { """{"id":456}""" } }.isFailure)
        val snapshot = RunMonitor.refresh(link) { path ->
            if ("/jobs?" in path) error("jobs unavailable")
            """{"id":123,"repository":{"full_name":"alice/android"},"status":"completed","conclusion":"failure"}"""
        }
        assertTrue(snapshot.finished)
        assertNotNull(snapshot.warning)
        assertTrue(ActivityReports.report(runCall(snapshot.result)).failed)
    }
    @Test fun monitorSeparatesRerunsAndReportsCoverage() = kotlinx.coroutines.runBlocking {
        val link = "https://github.com/alice/android/actions/runs/123"
        suspend fun query(total: Int, ambiguous: Boolean) = RunMonitor.refresh(link) { path ->
            if ("/jobs?" !in path) {
                """{"id":123,"repository":{"full_name":"alice/android"},"run_attempt":2,"status":"completed","conclusion":"success"}"""
            } else {
                val page = path.substringAfterLast("page=").toInt()
                val jobs = ((page - 1) * 25 + 1..minOf(total, page * 25)).joinToString(",") {
                    val attempt = if (ambiguous && it == 1) "" else ""","run_attempt":2"""
                    """{"id":$it,"run_id":123,"name":"build"$attempt}"""
                }
                """{"total_count":$total,"jobs":[$jobs]}"""
            }
        }
        val full = query(126, false)
        assertNull(full.warning)
        fun size(snapshot: RunSnapshot) = kotlinx.serialization.json.Json.parseToJsonElement(snapshot.result)
            .jsonObject.getValue("jobs").jsonArray.size
        assertEquals(126, size(full))
        val partial = query(201, false)
        assertEquals(200, size(partial))
        assertNotNull(partial.warning)
        val ambiguous = query(2, true)
        assertEquals(1, size(ambiguous))
        assertNotNull(ambiguous.warning)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun jobWarningDoesNotEndWaitAndJobsArePaginated() = runTest {
        val link = "https://github.com/alice/android/actions/runs/123"
        val fetched = mutableListOf<String>()
        var runReads = 0
        val monitor = GitHubRunMonitor(backgroundScope) { path ->
            fetched += path
            when {
                "/jobs?" !in path -> {
                    runReads++
                    val status = if (runReads == 1) "in_progress" else "completed"
                    val conclusion = if (runReads == 1) "null" else "\"success\""
                    """{"id":123,"repository":{"full_name":"alice/android"},"status":"$status","conclusion":$conclusion}"""
                }
                runReads == 1 -> throw RunReadException("Rate limited", 30_000)
                path.endsWith("page=1") -> (1..25).joinToString(
                    prefix = """{"total_count":26,"jobs":[""", postfix = "]}",
                ) { """{"run_id":123,"id":$it,"name":"Job $it"}""" }
                else -> """{"total_count":26,"jobs":[{"run_id":123,"id":26,"name":"Job 26"}]}"""
            }
        }
        val outcome = async { monitor.await(link) }
        runCurrent()
        assertTrue(monitor.watches.value.getValue(link).active)
        assertNotNull(monitor.watches.value.getValue(link).warning)
        advanceTimeBy(29_000)
        assertEquals(1, runReads)
        advanceTimeBy(1_000)
        runCurrent()
        val result = outcome.await().snapshot!!
        assertTrue(result.finished)
        assertNull(result.warning)
        assertTrue(result.result.contains("Job 26"))
        assertTrue(fetched.any { it.endsWith("page=2") })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun completedWorkflowRetriesTemporaryJobFailureBeforeDelivering() = runTest {
        val link = "https://github.com/alice/android/actions/runs/123"
        var jobReads = 0
        val monitor = GitHubRunMonitor(backgroundScope) { path ->
            if ("/jobs?" !in path) {
                """{"id":123,"repository":{"full_name":"alice/android"},"status":"completed","conclusion":"failure"}"""
            } else {
                jobReads++
                if (jobReads == 1) throw RunReadException("Rate limited", 45_000)
                """{"total_count":1,"jobs":[{"run_id":123,"id":1,"name":"Kotlin","conclusion":"failure"}]}"""
            }
        }
        val outcome = async { monitor.await(link) }
        runCurrent()
        assertTrue(monitor.watches.value.getValue(link).active)
        advanceTimeBy(44_999)
        assertEquals(1, jobReads)
        assertFalse(outcome.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        val snapshot = outcome.await().snapshot!!
        assertTrue(snapshot.finished)
        assertTrue(snapshot.result.contains("Kotlin"))
        assertNull(snapshot.warning)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun longWorkflowRemainsAttachedAndStablePollsBackOff() = runTest {
        val link = "https://github.com/alice/android/actions/runs/123"
        val reads = mutableListOf<Long>()
        val monitor = GitHubRunMonitor(backgroundScope) { path ->
            if ("/jobs?" in path) """{"total_count":0,"jobs":[]}"""
            else {
                reads.add(testScheduler.currentTime)
                if (testScheduler.currentTime >= 12 * 60_000L) {
                    """{"id":123,"repository":{"full_name":"alice/android"},"status":"completed","conclusion":"success"}"""
                } else """{"id":123,"repository":{"full_name":"alice/android"},"status":"in_progress"}"""
            }
        }
        val outcome = async { monitor.await(link) }
        advanceTimeBy(10 * 60_000L)
        assertTrue(monitor.watches.value.getValue(link).active)
        assertFalse(outcome.isCompleted)
        assertEquals(listOf(0L, 15_000L, 45_000L, 105_000L, 225_000L), reads.take(5))
        advanceTimeBy(4 * 60_000L)
        assertTrue(outcome.await().snapshot!!.finished)
        assertTrue(reads.size < 12)
    }

    @Test fun missingToolStatusAndMissingExitAreNotCompleted() {
        assertEquals(OpenCodeToolCall.Status.Unknown, OpenCodeToolCall.Status.tool(null))
        assertEquals(OpenCodeToolCall.Status.Unknown, OpenCodeToolCall.Status.tool("future-status"))
        assertEquals(OpenCodeToolCall.Status.Waiting, OpenCodeToolCall.Status.tool("queued"))
        assertEquals(OpenCodeToolCall.Status.Unverified, OpenCodeToolCall.Status.shell("exited", null))
        assertEquals(OpenCodeToolCall.Status.Interrupted, OpenCodeToolCall.Status.shell("killed", null))
        val unknown = runCall("").copy(name = "read", status = OpenCodeToolCall.Status.Unknown)
        assertEquals("Unknown state", ActivityReports.report(unknown).state)
    }

    @Test fun capturedGitHubExecution() {
        val dir = System.getenv("OC_CAPTURE_RUN") ?: return org.junit.Assume.assumeTrue("Set OC_CAPTURE_RUN to directory with run.json and jobs.json",false)
        val raw = java.io.File(dir,"run.json").readText()
        val json = kotlinx.serialization.json.Json.parseToJsonElement(raw) as kotlinx.serialization.json.JsonObject
        val url = json.getValue("html_url").toString().trim('"')
        val snapshot = kotlinx.coroutines.runBlocking {
            RunMonitor.refresh(url) { path -> if ("/jobs?" in path) java.io.File(dir,"jobs.json").readText() else raw }
        }
        assertTrue(snapshot.finished)
        assertNull(snapshot.warning)
        val report = ActivityReports.report(runCall(snapshot.result))
        assertEquals("Completed",report.state)
        val name = kotlinx.serialization.json.Json.parseToJsonElement(java.io.File(dir, "jobs.json").readText())
            .jsonObject.getValue("jobs").jsonArray.first().jsonObject.getValue("name").jsonPrimitive.content
        assertTrue(report.facts.any { name in it })
    }
    @Test fun dispatchIsNotSuccess() {
        val report = ActivityReports.report(runCall("Workflow dispatched successfully"))
        assertTrue(report.state.contains("Requested"))
        assertNull(report.link)
        assertTrue(report.facts.any { it.contains("275 ms") })
    }
    @Test fun completedWithoutConclusionIsNotSuccess() {
        assertTrue(ActivityReports.report(runCall("""{"run_id":123,"status":"completed"}""")).state.contains("unknown"))
    }
    @Test fun failedBuildShowsJobAndStep() {
        val report = ActivityReports.report(runCall("""{"run_id":123,"status":"completed","conclusion":"failure","jobs":[{"name":"arm64","steps":[{"name":"Lint","conclusion":"failure"}]}]}"""))
        assertTrue(report.failed)
        assertEquals("https://github.com/alice/android/actions/runs/123", report.link)
        assertTrue(report.facts.any { "Lint" in it })
    }
    @Test fun unknownHostCannotSupplyButton() {
        assertNull(ActivityReports.report(runCall("""{"html_url":"https://example.com/"}""")).link)
    }
    @Test fun statusMapping() {
        for ((v,w) in mapOf("queued" to "Waiting", "in_progress" to "Running", "cancelled" to "Cancelled","success" to "Completed"))
            assertEquals(w,ActivityReports.report(runCall("""{"run_id":123,"conclusion":"$v"}""")).state)
    }
    @Test fun genericSuccessIsNotWorkflowOutcome() {
        assertTrue(ActivityReports.report(runCall("""{"status":"success"}""")).state.contains("Requested"))
    }
    @Test fun requiresMatchingBlob() {
        val fields = runCall("").input.obj!! + ("path" to OpenCodeJSONValue.Str("x.kt"))
        val read = runCall("hello").copy(name="github_get_file_contents",input=OpenCodeJSONValue.Object(fields))
        val write = runCall("").copy(name="github_create_or_update_file",callID="b",input=OpenCodeJSONValue.Object(fields+mapOf(
            "sha" to OpenCodeJSONValue.Str("b6fc4c620b67d95f953a5c1c1230aaab5db5a1b0"),"content" to OpenCodeJSONValue.Str("world"))))
        assertEquals("-hello\n+world",ActivityReports.comparison(listOf(read,write),write))
        assertNull(ActivityReports.comparison(listOf(read.copy(output=listOf("hell")),write),write))
    }
    @Test fun authenticationErrorWins() {
        assertEquals("Couldn’t authenticate",ActivityReports.report(runCall("""{"conclusion":"success"}""").copy(status=OpenCodeToolCall.Status.Error,error="HTTP 401")).state)
    }
}
