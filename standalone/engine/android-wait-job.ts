import { createHash } from "node:crypto"
import { Effect } from "effect"
import type { Job } from "../../core/src/job.js"
import type { Session } from "../../core/src/session.js"
import type { SessionExecution } from "../../core/src/session/execution.js"
import { BackgroundResult } from "../../core/src/session/background-result.js"
import { SessionMessage } from "../../core/src/session/message.js"
import type { Tool } from "../../core/src/tool.js"
import { type AndroidWait, waitOnDevice, waitWindow } from "./managed-device"

export type Recovery = Extract<Job.Recovery, { kind: "android_wait" }>
type Services = {
  jobs: Job.Interface
  sessions: Pick<Session.Interface, "synthetic">
  execution: Pick<SessionExecution.Interface, "wake">
}
let managedServices: Services | undefined

export function configureAndroidWaits(services: Services) {
  managedServices = services
}

export function startAndroidWait(wait: AndroidWait, context: Tool.Context) {
  if (managedServices) return track(managedServices, recovery(wait, context))
}

export function recovery(wait: AndroidWait, context: Tool.Context): Recovery {
  return {
    kind: "android_wait",
    ...wait,
    deadline: Date.now() + waitWindow,
    sessionID: context.sessionID,
    agent: context.agent,
    messageID: context.messageID,
    callID: context.id,
  }
}

export function title(tool: AndroidWait["tool"]) {
  return tool === "github_action_wait" ? "GitHub Actions" : "APKLint"
}

function operationState(tool: AndroidWait["tool"], status: Job.Status, output?: string) {
  if (status !== "completed") return status
  try {
    const result = JSON.parse(output ?? "null")
    if (tool === "apklint_wait") {
      if (result?.waitExpired === true) return "waiting"
      if (["done", "failed", "denied", "interrupted"].includes(result?.stage)) return result.stage
    } else {
      if (result?.finished === false) return "waiting"
      if (result?.finished === true && ["success", "failure", "cancelled", "timed_out", "action_required", "skipped", "neutral", "stale", "startup_failure"].includes(result.conclusion)) {
        return result.conclusion
      }
    }
  } catch { /* Older or incomplete observations are displayed without a verification claim. */ }
  return "unverified"
}

export function deliver(services: Services, job: Pick<Job.Background, "id" | "notificationID" | "status" | "output" | "error">, saved: Recovery) {
  return Effect.gen(function* () {
    const { id, notificationID, status, output, error } = job
    if (status === "running") return
    const wake = status !== "cancelled"
    const text = output ?? error ?? "Observation cancelled. The remote operation was left as it was."
    yield* services.sessions.synthetic({
      id: notificationID,
      sessionID: saved.sessionID,
      description: title(saved.tool),
      text: BackgroundResult.render(`kind="android_wait" id="${id}" state="${status}"`, text),
      metadata: { source: "android_wait", tool: saved.tool, jobID: id, state: status,
        operationState: operationState(saved.tool, status, output), target: saved.target },
      resume: false,
    })
    yield* services.jobs.completeBackground(notificationID, wake ? saved.sessionID : undefined)
    if (wake) yield* services.execution.wake(saved.sessionID)
  }).pipe(
    Effect.catchTag("Session.NotFoundError", () => services.jobs.completeBackground(job.notificationID)),
    // Preserve the outbox row on a notification conflict. On restart it can be inspected again.
    Effect.catchTag("Session.SyntheticConflictError", () => Effect.logWarning("Android wait notification conflict", { id: job.id })),
    Effect.uninterruptible,
  )
}

export const track = Effect.fnUntraced(function* (services: Services, saved: Recovery, previous?: Job.Background,
  authorize: Effect.Effect<void, unknown> = Effect.void) {
  const id = previous?.id ?? "android-wait-" + createHash("sha256")
    .update(JSON.stringify([saved.sessionID, saved.messageID, saved.callID])).digest("hex").slice(0, 24)
  const notificationID = previous?.notificationID ?? SessionMessage.ID.create()
  yield* services.jobs.start({
    id,
    notificationID,
    type: saved.tool,
    title: title(saved.tool),
    recovery: saved,
    background: true,
    run: authorize.pipe(
      Effect.tapError((error) => Effect.logWarning("Android wait authorization check failed", { id, error })),
      Effect.mapError((error) => new Error(
        typeof error === "object" && error !== null && "_tag" in error && error._tag === "Permission.BlockedError"
          ? "Permission to observe this operation was revoked"
          : "The engine could not confirm permission to resume this observation",
      )),
      Effect.andThen(waitOnDevice(saved, saved.deadline)),
    ),
  })
  // The waiter belongs to the engine's job, not to a Location whose cache may be evicted.
  yield* Effect.gen(function* () {
    const { info } = yield* services.jobs.wait({ id })
    if (info && !info.quiet) yield* deliver(services, { ...info, notificationID }, saved)
  }).pipe(Effect.forkDetach({ startImmediately: true }))
  return {
    output: { jobID: id, state: "waiting", target: saved.target },
    content: `Monitoring ${title(saved.tool)} (${saved.target}) in the background. The engine will deliver the actual result to this session. Do not poll or repeat the remote operation while waiting.`,
    metadata: { jobID: id, androidWait: saved.tool },
  }
})
