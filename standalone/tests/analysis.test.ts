import { test, expect } from "bun:test"
import { attempt, progress } from "../engine/analysis"

test("retries remain session scoped, deterministic, and bounded in time", () => {
  let time = 1000
  const now = () => time
  const retry = () => attempt("retry-fixture", "edit", { file: "a.ts", text: "new" }, "Max", now)
  retry().fail("tool")
  attempt("retry-fixture", "edit", { text: "new", file: "a.ts" }, "Max", now).fail("tool")
  expect(retry().blocked).toBeTrue()
  expect(retry().count).toBe(2)
  expect(retry().kind).toBe("tool")
  expect(retry().retryAfterMs).toBe(60000)
  expect(attempt("different-session", "edit", { file: "a.ts", text: "new" }, "Max", now).blocked).toBeFalse()
  expect(attempt("retry-fixture", "edit", { file: "a.ts", text: "corrected" }, "Max", now).blocked).toBeFalse()
  time += 60001
  expect(retry().blocked).toBeFalse()
  expect(retry().count).toBe(0)
  retry().fail()
  retry().pass()
  expect(retry().count).toBe(0)
})

import { communicationReminder } from "../engine/communication"
import { patch } from "../engine/port"
import { readFileSync } from "node:fs"
import { resolve } from "node:path"

test("communication uses real visible text and tool history without asking for another inference", () => {
  const user = {role:"user",content:[{type:"text",text:"Explique compactação"}]}
  const tool = {role:"assistant",content:[{type:"tool-call"}]}
  expect(communicationReminder([user])).toBeUndefined()
  expect(communicationReminder([user,...Array(6).fill(tool)])).toBeUndefined()
  expect(communicationReminder([user,...Array(7).fill(tool)])).toContain("resultado verificável")
  const text = {role:"assistant",content:[{type:"text",text:"O teste passou. Vou validar a retomada."}]}
  expect(communicationReminder([user,...Array(9).fill(tool),text])).toBeUndefined()
  expect(communicationReminder([user,...Array(9).fill(tool),{role:"assistant",content:[{type:"reasoning",text:"hidden"}]}])).toBeDefined()
  expect(communicationReminder([user,...Array(9).fill(tool),user])).toBeUndefined()
  expect(communicationReminder([user,...Array(8).fill(tool),{role:"assistant",content:[{type:"text",text:" "}]}])).toBeDefined()
  expect(communicationReminder([{role:"assistant",content:[{type:"text",text:"resultado"},...Array(7).fill({type:"tool-call"})]}])).toBeDefined()
})

test("pinned compaction retains language, acceptance criteria, test evidence and quota pauses", () => {
  const file = resolve(process.env.OPENCODE_SOURCE!,"packages/core/src/session/compaction.ts")
  const source = patch(file,readFileSync(file,"utf8"))
  expect(source).toContain("Preserve the user's response language")
  expect(source).toContain("critical acceptance criteria")
  expect(source).toContain("actual test results and pending verification")
  expect(source).toContain("Preserve provider quota pauses and Retry-After deadlines")
})

test("the patched retry controller stops exhausted quota and long delays, preserving transient backoff", async () => {
  const root = process.env.OPENCODE_SOURCE!
  const original = resolve(root,"packages/core/src/model-retry.ts")
  const target = resolve(root,"packages/cli/.android-port/retry-fixture-"+process.pid+".ts")
  const { unlink } = await import("node:fs/promises")
  await Bun.write(target,patch(original,readFileSync(original,"utf8")).replace('export * as ModelRetry from "./model-retry.js"',''))
  try {
    const { policy } = await import(target)
    const { Effect } = await import(Bun.resolveSync("effect",resolve(root,"packages/core")))
    const decide = await Effect.runPromise(policy)
    const run = (reason:object) => Effect.runPromise(decide({cause:{reason},retry:true}))
    expect(await run({_tag:"QuotaExceeded",retryAfterMs:1000})).toBeUndefined()
    expect(await run({_tag:"RateLimit",retryAfterMs:900001})).toBeUndefined()
    expect(await run({_tag:"ProviderInternal",retryAfterMs:3600000})).toBeUndefined()
    const next = await run({_tag:"RateLimit",retryAfterMs:15000})
    expect(next.retry).toBeTrue()
    expect(next.delay).toBeGreaterThanOrEqual(15000)
  } finally { await unlink(target) }
})


test("shell descriptions do not reset deterministic failures, while workdir and command remain distinct", () => {
  const call = (description:string, workdir="pkg", command="exit 9") =>
    attempt("shell-description-regression", "shell", {command,description,workdir}, "Max")
  call("first attempt").fail("shell")
  call("retry with a different label").fail("shell")
  expect(call("new label").blocked).toBeTrue()
  expect(call("new label").count).toBe(2)
  expect(call("new label","other").blocked).toBeFalse()
  expect(call("new label","pkg","exit 0").blocked).toBeFalse()
  call("new label").pass()
  expect(call("after recovery").blocked).toBeFalse()
})


test("confirmed mutation progress reopens retries in its own session without treating reads as progress", () => {
  const call = (session="mutation-progress") => attempt(session,"shell",{command:"test -f repaired.txt"},"Max")
  for (const session of ["mutation-progress","other-mutation-session"]) {
    call(session).fail("shell"); call(session).fail("shell")
  }
  attempt("mutation-progress","read",{path:"a"},"Max").pass()
  expect(call().blocked).toBeTrue()
  progress("mutation-progress")
  expect(call().blocked).toBeFalse()
  expect(call("other-mutation-session").blocked).toBeTrue()
})
