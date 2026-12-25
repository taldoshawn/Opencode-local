package ai.opencode.feature.transcript.rows

import ai.opencode.core.strings.localized
import ai.opencode.core.strings.localizedPlural
import ai.opencode.feature.transcript.R
import androidx.annotation.StringRes
import ai.opencode.server.model.OpenCodeToolCall
import kotlinx.serialization.json.*
import java.time.Duration
import java.time.Instant

internal data class Operation(@StringRes val labelRes: Int, val icon: String, val kind: String)

private enum class ActivityState(@StringRes val titleRes: Int) {
    Waiting(R.string.transcript_activity_waiting),
    Running(R.string.transcript_tool_running),
    CompletedUnknown(R.string.transcript_activity_completed_unknown),
    Cancelled(R.string.transcript_activity_cancelled),
    Failed(R.string.transcript_tool_failed),
    Completed(R.string.transcript_tool_completed),
    Declined(R.string.transcript_activity_declined),
    Skipped(R.string.transcript_activity_skipped),
    Interrupted(R.string.transcript_activity_interrupted),
    Unverified(R.string.transcript_activity_unverified),
    Uploading(R.string.transcript_activity_uploading),
    Downloading(R.string.transcript_activity_downloading),
    Preparing(R.string.transcript_activity_preparing),
    Extracting(R.string.transcript_activity_extracting),
    AuthFailed(R.string.transcript_activity_auth_failed),
    AccessDenied(R.string.transcript_activity_access_denied),
    BackgroundRunning(R.string.transcript_activity_background_running),
    UnknownState(R.string.transcript_activity_unknown_state),
    ActionCompleted(R.string.transcript_activity_action_completed),
    RequestedUnconfirmed(R.string.transcript_activity_requested_unconfirmed),
    ActionUnknownState(R.string.transcript_activity_action_unknown_state),
    NoChecks(R.string.transcript_activity_no_checks),
    ChecksUnverified(R.string.transcript_activity_checks_unverified),
    ChecksStale(R.string.transcript_activity_checks_stale),
    DeliveryUnvalidated(R.string.transcript_activity_delivery_unvalidated),
    OutputChanged(R.string.transcript_activity_output_changed),
    OutputsVerified(R.string.transcript_activity_outputs_verified),
    DeliveryUnconfirmed(R.string.transcript_activity_delivery_unconfirmed),
    ChecksPending(R.string.transcript_activity_checks_pending),
    RestoreCompleted(R.string.transcript_activity_restore_completed),
    RestoreConflict(R.string.transcript_activity_restore_conflict),
    CheckpointsConsulted(R.string.transcript_activity_checkpoints_consulted),
    TransferConsult(R.string.transcript_activity_transfer_consult),
}
internal data class ActivityReport(
    val state: String, val failed: Boolean, val facts: List<String>,
    val link: String? = null, val patch: String? = null,
)

internal object ActivityReports {
    private val github = mapOf(
        "get_file_contents" to Operation(R.string.transcript_activity_op_read_file, "doc.text", "file"),
        "create_or_update_file" to Operation(R.string.transcript_activity_op_write_file, "pencil", "file"),
        "push_files" to Operation(R.string.transcript_activity_op_send_files, "doc", "commit"),
        "delete_file" to Operation(R.string.transcript_activity_op_delete_file, "trash", "file"),
        "create_branch" to Operation(R.string.transcript_activity_op_create_branch, "arrow.triangle.branch", "branch"),
        "list_branches" to Operation(R.string.transcript_activity_op_branches, "arrow.triangle.branch", "branch"),
        "get_commit" to Operation(R.string.transcript_activity_op_commit, "checkmark.circle", "commit"),
        "list_commits" to Operation(R.string.transcript_activity_op_commits, "checklist", "commit"),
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
                "artifact" in key || "artifact" in method -> Operation(R.string.transcript_activity_op_artifacts, "doc", "artifact")
                "log" in key || "log" in method -> Operation(R.string.transcript_activity_op_logs, "terminal", "logs")
                "pull_request" in key -> Operation(R.string.transcript_activity_op_pull_request, "arrow.triangle.branch", "pr")
                "actions" in key || "workflow" in key -> Operation(R.string.transcript_activity_op_github_actions, "gearshape", "action")
                else -> Operation(R.string.transcript_activity_op_github, "globe", "remote")
            }
        }
        return when (call.name.substringAfterLast("android_device_").trimStart('_')) {
            "github_action_wait" -> Operation(R.string.transcript_activity_op_github_actions, "gearshape", "action")
            "apklint_decompile", "apklint_status", "apklint_wait" -> Operation(R.string.transcript_activity_op_decompile_apk, "doc", "transfer")
            "adb_root_shell" -> Operation(R.string.transcript_activity_op_adb_root, "terminal", "device")
            "adb_shell" -> Operation(R.string.transcript_activity_op_adb, "terminal", "device")
            "root_shell" -> Operation(R.string.transcript_activity_op_root_su, "terminal", "device")
            "file_recovery" -> Operation(R.string.transcript_activity_op_file_recovery, "clock", "file_recovery")
            "task_checks" -> Operation(R.string.transcript_activity_op_checks, "gearshape", "checks")
            "project_brief" -> Operation(R.string.transcript_activity_op_project_memory, "doc", "intel")
            "code_intel" -> when (call.input.obj?.get("action")?.string) {
                "index" -> Operation(R.string.transcript_activity_op_declaration_index, "magnifyingglass", "intel")
                "rename_local" -> Operation(R.string.transcript_activity_op_rename_local_symbol, "pencil", "intel")
                "map" -> Operation(R.string.transcript_activity_op_map_dependencies, "arrow.triangle.branch", "intel")
                "definition" -> Operation(R.string.transcript_activity_op_locate_definition, "magnifyingglass", "intel")
                "references" -> Operation(R.string.transcript_activity_op_search_references, "magnifyingglass", "intel")
                "diagnostics" -> Operation(R.string.transcript_activity_op_code_diagnostics, "doc.text", "intel")
                else -> Operation(R.string.transcript_activity_op_list_symbols, "magnifyingglass", "intel")
            }
            "code_inspect" -> Operation(R.string.transcript_activity_op_analyze_code, "magnifyingglass", "search")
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
    private fun statusCode(value: String?): ActivityState? = when (value) {
        "queued","pending","requested","waiting","awaiting_authorization" -> ActivityState.Waiting
        "in_progress","running","processing" -> ActivityState.Running
        "completed" -> ActivityState.CompletedUnknown
        "cancelled","canceled" -> ActivityState.Cancelled
        "failure","failed","timed_out","action_required" -> ActivityState.Failed
        "success","done" -> ActivityState.Completed
        "denied" -> ActivityState.Declined
        "skipped" -> ActivityState.Skipped
        "interrupted" -> ActivityState.Interrupted
        "uploading" -> ActivityState.Uploading
        "downloading" -> ActivityState.Downloading
        "preparing" -> ActivityState.Preparing
        "extracting" -> ActivityState.Extracting
        else -> null
    }
    private fun status(value: String?): String? = statusCode(value)?.let { localized(it.titleRes) }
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
            call.decline != null -> ActivityState.Declined
            call.errorType?.contains("cancel", true) == true || call.errorType?.contains("abort", true) == true -> ActivityState.Cancelled
            failed && ("401" in error || "Bad credentials" in error) -> ActivityState.AuthFailed
            failed && ("403" in error || "Forbidden" in error) -> ActivityState.AccessDenied
            failed -> ActivityState.Failed
            call.isShell && call.metadata["status"]?.string == "running" -> ActivityState.BackgroundRunning
            call.status == OpenCodeToolCall.Status.Streaming -> ActivityState.Preparing
            call.status == OpenCodeToolCall.Status.Running -> ActivityState.Running
            call.status == OpenCodeToolCall.Status.Waiting -> ActivityState.Waiting
            call.status == OpenCodeToolCall.Status.Interrupted -> ActivityState.Interrupted
            call.status == OpenCodeToolCall.Status.Unverified -> ActivityState.Unverified
            call.status == OpenCodeToolCall.Status.Unknown -> ActivityState.UnknownState
            op?.kind == "action" -> ActivityState.ActionCompleted
            else -> ActivityState.Completed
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
                    val observed = statusCode(run.field("status"))
                    state = if (trigger && id == null && observed !in listOf(ActivityState.Waiting,ActivityState.Running,ActivityState.Failed,ActivityState.Cancelled)) {
                        ActivityState.RequestedUnconfirmed
                    } else statusCode(run.field("conclusion")) ?: observed ?:
                        if (trigger) ActivityState.RequestedUnconfirmed else ActivityState.ActionUnknownState
                }
                if (id != null && base != null) link = "$base/actions/runs/$id"
                if (link == null && call.name.substringAfterLast("android_device_").trimStart('_') == "github_action_wait") {
                    link = input("url")?.takeIf(RunMonitor::accepts)
                }
                run.field("warning")?.let { facts += it }
                run.field("jobs_total")?.let { facts += localized(R.string.transcript_activity_jobs_reported, it) }
                facts += listOfNotNull(input("workflow_id") ?: run.field("name"), id?.let { "#$it" }).joinToString(" · ")
                if (run.field("status") == "completed") {
                    val elapsed = runCatching { Duration.between(Instant.parse(run.field("run_started_at")),Instant.parse(run.field("updated_at"))).seconds }.getOrNull()
                    if (elapsed != null && elapsed >= 0) facts += localized(R.string.transcript_activity_elapsed_update, elapsed)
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
                result.field("count")?.let { raw ->
                    val count = raw.toIntOrNull()
                    facts += if (count != null) localizedPlural(R.plurals.transcript_activity_occurrences, count, count) else raw
                }
                result.field("next")?.let { facts += localized(R.string.transcript_activity_next_page_from, it) }
            }
            "checks" -> if (!failed && call.status == OpenCodeToolCall.Status.Completed) {
                val steps = (result["steps"] as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
                val passed = steps.count { it.field("state") == "passed" }
                state = when {
                    steps.isEmpty() -> ActivityState.NoChecks
                    steps.any { it.field("state") == "failed" } -> ActivityState.Failed
                    steps.any { it.field("state") == "interrupted" } -> ActivityState.Interrupted
                    steps.any { it.field("state") == "unverified" } -> ActivityState.ChecksUnverified
                    steps.any { it.field("state") == "stale" } -> ActivityState.ChecksStale
                    result.field("delivery") == "failed" || steps.any { it.field("delivery") == "failed" } -> ActivityState.DeliveryUnvalidated
                    result.field("delivery") == "stale" || steps.any { it.field("delivery") == "stale" } -> ActivityState.OutputChanged
                    passed == steps.size && result.field("checksPassed") == "true" -> {
                        val asserted = steps.filter { (it["assertions"] as? JsonArray)?.isNotEmpty() == true }
                        if (result.field("delivery") == "verified" && asserted.isNotEmpty() &&
                            asserted.all { it.field("delivery") == "verified" }) ActivityState.OutputsVerified
                        else ActivityState.DeliveryUnconfirmed
                    }
                    else -> ActivityState.ChecksPending
                }
                if (steps.isNotEmpty()) facts += localizedPlural(R.plurals.transcript_activity_commands_passed, passed, passed, steps.size)
                steps.filter { it.field("reason") != null }.take(3).forEach {
                    facts += "${it.field("id")} · ${it.field("reason")}"
                }
                if (result.field("autoContinue") == "true") {
                    facts += localized(R.string.transcript_activity_auto_resume, result.field("remindersUsed") ?: "0")
                }
                steps.filter { it.field("state") != "passed" }.take(3).forEach {
                    val label = when (it.field("state")) {
                        "failed" -> it.field("exit")?.let { code -> localized(R.string.transcript_activity_step_exit, code) } ?: localized(R.string.transcript_activity_step_failure)
                        "running" -> localized(R.string.transcript_activity_step_running)
                        "interrupted" -> localized(R.string.transcript_activity_step_interrupted)
                        "background" -> localized(R.string.transcript_activity_step_no_final_confirmation)
                        "stale" -> localized(R.string.transcript_activity_step_revision_changed)
                        "unverified" -> localized(R.string.transcript_activity_step_revision_unavailable)
                        else -> if (it.field("ready") == "false") localized(R.string.transcript_activity_step_awaits_dependencies) else localized(R.string.transcript_activity_step_pending)
                    }
                    facts += "${it.field("id")} · $label"
                }
            }
            "file_recovery" -> if (call.status == OpenCodeToolCall.Status.Completed && !failed) {
                state = when (result.field("state")) {
                    "restored" -> ActivityState.RestoreCompleted
                    "conflict" -> ActivityState.RestoreConflict
                    else -> ActivityState.CheckpointsConsulted
                }
                val restored = (result["restored"] as? JsonArray)?.size
                val conflicts = (result["conflicts"] as? JsonArray)?.size
                restored?.let { facts += localizedPlural(R.plurals.transcript_activity_restored_files, it, it) }
                conflicts?.takeIf { it > 0 }?.let { facts += localizedPlural(R.plurals.transcript_activity_restore_conflicts, it, it) }
            }
            "transfer" -> {
                if (!failed && call.status == OpenCodeToolCall.Status.Completed) {
                    state = statusCode(result.field("stage")) ?: ActivityState.TransferConsult
                }
                if (result.field("waitExpired") == "true") facts += localized(R.string.transcript_activity_wait_expired)
                val total = result.field("total")?.toLongOrNull()
                val bytes = result.field("bytes")?.toLongOrNull()
                if (total != null && total > 0 && bytes != null && bytes in 0..total) facts += "${100*bytes/total}%"
                facts += listOfNotNull(result.field("file"),result.field("detail"),result.field("result"))
            }
            "pr","commit","branch","artifact","logs","remote" -> facts += listOfNotNull(input("method"), input("title"), input("message"), result.field("title"), result.field("sha"), result.field("name"))
            else -> {
                if (call.isShell || op?.kind == "device") {
                    facts += listOfNotNull(input("description"), call.metadata["exit"]?.let { localized(R.string.transcript_activity_exit_output, it.displayText) }, call.metadata["fullOutputPath"]?.string)
                    call.metadata["pid"]?.let { facts += "PID ${it.displayText}" }
                    if (call.metadata["truncated"]?.displayText == "true") facts += localized(R.string.transcript_activity_partial_output)
                } else facts += listOfNotNull(call.inputPath, input("pattern"), input("inspect"))
            }
        }
        call.metadata["transactionID"]?.string?.let { facts += localized(R.string.transcript_activity_checkpoint, it) }
        val patch = result.field("patch")
        if (patch != null) {
            val counts = patch.lineSequence().groupingBy { it.firstOrNull() }.eachCount()
            facts += "+${counts['+'] ?: 0}  −${counts['-'] ?: 0}"
        }
        val start = call.startedAt
        val end = call.completedAt
        if (start != null && end != null && end >= start) facts += localized(R.string.transcript_activity_call_duration, Duration.between(start,end).toMillis())
        return ActivityReport(localized(state.titleRes), failed || state == ActivityState.DeliveryUnvalidated || state == ActivityState.Failed || state == ActivityState.RestoreConflict, facts.filter { it.isNotBlank() }.map { it.take(250) }, link, patch)
    }
}
