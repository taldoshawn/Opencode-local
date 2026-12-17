import { test, expect } from "bun:test"
import fs from "node:fs"
import path from "node:path"
import os from "node:os"
import { listPatches, patchPaths, restorePatch, startPatch } from "../engine/patch-journal"

async function fixture(run: (root: string) => Promise<void>) {
  const base = fs.mkdtempSync(path.join(os.tmpdir(), "oc-patch-"))
  const root = path.join(base, "project")
  fs.mkdirSync(root)
  const previous = process.env.XDG_STATE_HOME
  process.env.XDG_STATE_HOME = path.join(base, "state")
  try { await run(root) }
  finally {
    if (previous === undefined) delete process.env.XDG_STATE_HOME
    else process.env.XDG_STATE_HOME = previous
    fs.rmSync(base, { recursive: true, force: true })
  }
}

test("restores a multi-file patch with no writes on an initial conflict", () => fixture(async root => {
  const source = path.join(root, "main.txt")
  const added = path.join(root, "new.txt")
  const removed = path.join(root, "remove.txt")
  fs.writeFileSync(source, "first", { mode: 0o640 })
  fs.writeFileSync(removed, "old file")
  fs.chmodSync(removed, 0o644)
  const patch = startPatch(root, "test-session", [
    { file: source, content: "first" }, { file: added, content: null }, { file: removed, content: "old file" },
  ], [{ file: source, content: "second" }, { file: added, content: "added" }, { file: removed, content: null }])!
  patch.begin(source)
  fs.writeFileSync(source, "second")
  patch.finish(source, "second")
  patch.begin(added)
  fs.writeFileSync(added, "added")
  patch.finish(added, "added")
  patch.begin(removed)
  fs.unlinkSync(removed)
  patch.finish(removed, null)
  patch.settle(true)
  expect(patchPaths(root, patch.id)).toEqual([source, added, removed])
  expect(listPatches(root)[0]).toMatchObject({ state: "committed", files: 3, session: "test-session" })
  expect(() => patchPaths(root, patch.id, ["../other.txt"])).toThrow()
  const partial = restorePatch(root, patch.id, ["main.txt"])
  await expect(restorePatch(root, patch.id, ["new.txt"])).rejects.toThrow("já está sendo restaurado")
  expect(await partial).toMatchObject({ restored: ["main.txt"], conflicts: [] })
  expect(fs.readFileSync(added, "utf8")).toBe("added")
  expect(listPatches(root)[0].state).toBe("committed")
  const result = await restorePatch(root, patch.id)
  expect(result.restored).toHaveLength(2)
  expect(fs.readFileSync(source, "utf8")).toBe("first")
  expect(fs.existsSync(added)).toBeFalse()
  expect(fs.readFileSync(removed, "utf8")).toBe("old file")
  expect(fs.statSync(removed).mode & 0o777).toBe(0o644)
  expect((await restorePatch(root, patch.id)).restored).toEqual([])

  const next = startPatch(root, "test-session", [
    { file: source, content: "first" }, { file: added, content: null },
  ], [{ file: source, content: "second" }, { file: added, content: "added" }])!
  next.begin(source)
  fs.writeFileSync(source, "second")
  next.finish(source, "second")
  next.begin(added)
  fs.writeFileSync(added, "added")
  next.finish(added, "added")
  next.settle(true)
  fs.writeFileSync(source, "changed by user")
  expect(await restorePatch(root, next.id)).toMatchObject({ restored: [], conflicts: ["main.txt"] })
  expect(fs.readFileSync(source, "utf8")).toBe("changed by user")
  expect(fs.readFileSync(added, "utf8")).toBe("added")
}))

test("recovers confirmed writes after the original engine dies", () => fixture(async root => {
  const source = path.join(root, "owned.txt")
  const untouched = path.join(root, "untouched.txt")
  fs.writeFileSync(source, "old")
  fs.writeFileSync(untouched, "user input")
  const module = path.resolve(import.meta.dir, "../engine/patch-journal.ts")
  const worker = Bun.spawn([process.execPath, "-e", `
    import fs from "node:fs"
    import {startPatch} from ${JSON.stringify(module)}
    const [root, file, other] = process.argv.slice(1)
    const patch = startPatch(root, "crashed-session", [
      {file,content:"old"}, {file:other,content:"user input"},
    ], [{file,content:"new"},{file:other,content:"new"}])
    patch.begin(file)
    fs.writeFileSync(file,"new")
    patch.finish(file,"new")
    patch.begin(other)
    process.kill(process.pid,"SIGKILL")
  `, root, source, untouched], { env: { ...process.env, XDG_STATE_HOME: process.env.XDG_STATE_HOME! }, stdout: "ignore", stderr: "pipe" })
  const stderr = await new Response(worker.stderr).text()
  expect(await worker.exited, stderr).toBe(137)
  const [interrupted] = listPatches(root)
  expect(interrupted.state).toBe("interrupted")
  expect(await restorePatch(root, interrupted.id)).toMatchObject({ restored: ["owned.txt"], conflicts: [] })
  expect(fs.readFileSync(source, "utf8")).toBe("old")
  expect(fs.readFileSync(untouched, "utf8")).toBe("user input")
}))

test("refuses files with an unconfirmed publication, symbolic links and traversal IDs", () => fixture(async root => {
  const file = path.join(root, "file.txt")
  const alias = path.join(root, "alias.txt")
  fs.writeFileSync(file, "initial")
  fs.symlinkSync(file, alias)
  expect(() => startPatch(root, "session", [{ file: alias, content: "initial" }], [])).toThrow()
  expect(() => patchPaths(root, "../anything")).toThrow()
  const patch = startPatch(root, "session", [{ file, content: "initial" }], [{ file, content: "next" }])!
  patch.begin(file)
  fs.writeFileSync(file, "next")
  patch.settle(false)
  expect(await restorePatch(root, patch.id)).toMatchObject({ restored: [], conflicts: ["file.txt"] })
  expect(fs.readFileSync(file, "utf8")).toBe("next")
}))


test("successive restores use exact receipts and still refuse external edits", () => fixture(async root => {
  const file = path.join(root, "chain.txt")
  fs.writeFileSync(file, "A")
  const edit = (before: string, after: string) => {
    const patch = startPatch(root, "session", [{ file, content: before }], [{ file, content: after }])!
    patch.begin(file)
    fs.writeFileSync(file, after)
    patch.finish(file, after)
    patch.settle(true)
    return patch.id
  }
  const first = edit("A", "B")
  const second = edit("B", "C")
  const third = edit("C", "D")
  expect((await restorePatch(root, third)).conflicts).toEqual([])
  expect((await restorePatch(root, second)).conflicts).toEqual([])
  const intervening = edit("B", "E")
  expect((await restorePatch(root, intervening)).conflicts).toEqual([])
  expect((await restorePatch(root, first)).conflicts).toEqual([])
  expect(fs.readFileSync(file, "utf8")).toBe("A")
  const fourth = edit("A", "B")
  const fifth = edit("B", "C")
  await restorePatch(root, fifth)
  // Replace the inode, even though the content is identical.
  const outside = path.join(root, "external.txt")
  fs.writeFileSync(outside, "B")
  fs.renameSync(outside, file)
  expect((await restorePatch(root, fourth)).conflicts).toEqual(["chain.txt"])
  expect(fs.readFileSync(file, "utf8")).toBe("B")
}), 30_000)

test("local edits fail explicitly when a checkpoint cannot be stored", () => fixture(async root => {
  const file = path.join(root, "limit.txt")
  fs.writeFileSync(file, "old")
  const saved = process.env.XDG_STATE_HOME
  delete process.env.XDG_STATE_HOME
  try {
    expect(() => startPatch(root, "session", [{ file, content: "old" }], [{ file, content: "new" }])).toThrow("nenhuma edição iniciada")
  } finally { process.env.XDG_STATE_HOME = saved }
  expect(() => startPatch(root, "session", [{ file, content: "old" }], [{ file, content: "x".repeat(8 * 1024 * 1024 + 1) }])).toThrow("limite do checkpoint")
  expect(fs.readFileSync(file, "utf8")).toBe("old")
}))
