import { Database } from "bun:sqlite"
import { randomUUID } from "node:crypto"
import { mkdirSync } from "node:fs"
import { join } from "node:path"
import { Effect } from "effect"

export type AndroidWait = { tool: "github_action_wait" | "apklint_wait"; target: string }
type Bridge = { url: string; authorization: string }
let bridge: Bridge | undefined
const maxResponse = 512 * 1024
// Keep the local bridge's 90-minute observation window inside the engine's deadline.
export const waitWindow = 91 * 60_000

// Only the Android launcher can opt its private database into managed recovery. The SQLite
// lock lives in a separate database, held until exit and released by the OS on process death.
export function startManagedDevice(): (() => void) | undefined {
  if (process.env.OC_ANDROID_MANAGED !== "1") return
  const config = JSON.parse(process.env.OPENCODE_CONFIG_CONTENT ?? "{}").mcp?.servers?.android_device
  const url = config?.url
  const authorization = config?.headers?.Authorization
  const port = typeof url === "string" ? /^http:\/\/127\.0\.0\.1:(\d{4,5})\/mcp$/.exec(url)?.[1] : undefined
  const base = process.env.XDG_DATA_HOME
  if (!port || Number(port) < 1024 || Number(port) > 65535 ||
      typeof authorization !== "string" || !/^Bearer [A-Za-z0-9_-]{43}$/.test(authorization) || !base?.startsWith("/")) {
    throw new Error("Invalid managed Android bridge configuration")
  }
  mkdirSync(base, { mode: 0o700, recursive: true })
  const lock = new Database(join(base, ".android-engine-lease.sqlite"))
  try {
    lock.exec("BEGIN EXCLUSIVE")
  } catch {
    lock.close()
    throw new Error("Another Android engine owns this data directory")
  }
  bridge = { url, authorization }
  return () => {
    bridge = undefined
    lock.close()
  }
}

export function managedDevice() {
  return bridge !== undefined
}

/** Withhold launcher credentials from ordinary command and terminal environments. */
export function stripManagedCredentials(env: Record<string, string | undefined>) {
  if (!managedDevice()) return
  delete env.OPENCODE_PASSWORD
  delete env.OPENCODE_CONFIG_CONTENT
  delete env.OC_ANDROID_MANAGED
}

export function androidWait(tool: string, input: unknown): AndroidWait | undefined {
  if (!input || typeof input !== "object") return
  if (tool === "github_action_wait" && "url" in input && typeof input.url === "string" && input.url.length <= 256 &&
      /^https:\/\/github\.com\/[A-Za-z0-9_-][A-Za-z0-9_.-]*\/[A-Za-z0-9_-][A-Za-z0-9_.-]*\/actions\/runs\/[0-9]{1,20}$/.test(input.url)) {
    return { tool, target: input.url }
  }
  if (tool === "apklint_wait" && "id" in input && typeof input.id === "string" &&
      /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/.test(input.id)) {
    return { tool, target: input.id }
  }
}

async function body(response: Response) {
  if (!response.ok || !response.body) throw new Error(`Android bridge returned HTTP ${response.status}`)
  const reader = response.body.getReader()
  const decoder = new TextDecoder("utf-8", { fatal: true })
  let length = 0
  let output = ""
  try {
    while (true) {
      const next = await reader.read()
      if (next.done) return output + decoder.decode()
      length += next.value.byteLength
      if (length > maxResponse) throw new Error("Android wait result exceeds its size limit")
      output += decoder.decode(next.value, { stream: true })
    }
  } finally {
    await reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}

export function waitOnDevice(wait: AndroidWait, deadline: number) {
  return Effect.tryPromise({
    try: async (signal) => {
      const target = bridge
      const args = wait.tool === "github_action_wait" ? { url: wait.target } : { id: wait.target }
      if (!target || !androidWait(wait.tool, args)) throw new Error("Android wait is unavailable")
      const remaining = Math.min(waitWindow, deadline - Date.now())
      if (remaining <= 0) throw new Error("Android monitoring window expired")
      const requestId = randomUUID()
      const abort = AbortSignal.any([signal, AbortSignal.timeout(remaining)])
      const rpc = (request: object, abort: AbortSignal) => fetch(target.url, {
        method: "POST",
        headers: { Authorization: target.authorization, "Content-Type": "application/json" },
        body: JSON.stringify(request),
        signal: abort,
        redirect: "error",
        proxy: "",
        timeout: false,
      })
      try {
        const response = await rpc({ jsonrpc: "2.0", id: requestId, method: "tools/call", params: { name: wait.tool, arguments: args } }, abort)
        const reply = JSON.parse(await body(response))
        const item = reply.result?.content?.[0]
        if (reply.id !== requestId || item?.type !== "text" || typeof item.text !== "string") {
          throw new Error("Invalid Android wait response")
        }
        let result
        try { result = JSON.parse(item.text) } catch { throw new Error("Android bridge could not observe this operation") }
        if ((wait.tool === "github_action_wait" ? result?.html_url : result?.id) !== wait.target) {
          throw new Error("Android wait returned a different operation")
        }
        // Keep service output as quoted JSON data inside the engine's synthetic result envelope.
        return JSON.stringify(result).replaceAll("<", "\\u003c").replaceAll(">", "\\u003e").replaceAll("&", "\\u0026")
      } finally {
        if (abort.aborted) {
          await rpc({ jsonrpc: "2.0", method: "notifications/cancelled", params: { requestId } }, AbortSignal.timeout(2000))
            .then((response) => response.body?.cancel()).catch(() => {})
        }
      }
    },
    catch: (error) => error instanceof Error ? new Error(error.message) : new Error("Android monitoring failed"),
  })
}
