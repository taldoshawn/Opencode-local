import {test,expect} from "bun:test"
import {mkdtemp,readFile,writeFile,rm,symlink,mkdir,readdir} from "node:fs/promises"
import {join} from "node:path"
import {tmpdir} from "node:os"
import {safeWrite} from "../engine/guard"
import {attempt,inspect} from "../engine/analysis"
import {currentEffort} from "../engine/effort"

test("lexical search preserves absolute line numbers and continuation",()=>{
  const page={offset:60,content:"import foo\nclass Bar:\n    def func(self):\n        return Bar()",next:64}
  expect(inspect(page,"references Bar")).toContain("63 ")
  expect(inspect(page,"outline")).toContain("62 ")
  expect(inspect(page,"imports")).toContain("60 import")
  expect(inspect(page,"imports")).toContain("offset=64")
  expect(()=>inspect(page,"references .*")).toThrow()
})
test("failure breaker separates operations and normalizes nested arguments",()=>{
  const args = { path: "b", range: { start: 3, end: 6 } }
  const call = () => attempt("a", "read", args, "Max")
  const first = call()
  const concurrent = call()
  first.fail("tool")
  expect(call().blocked).toBeFalse()
  attempt("a", "grep", {}).pass()
  concurrent.fail("tool")
  expect(call().blocked).toBeTrue()
  expect(attempt("a", "read", { range: { end: 6, start: 3 }, path: "b" }, "Max").blocked).toBeTrue()
  expect(attempt("b", "read", args, "Max").blocked).toBeFalse()
  expect(attempt("a", "read", { ...args, path: "c" }, "Max").blocked).toBeFalse()
  call().pass()
  expect(call().blocked).toBeFalse()
})
test("effort is reloaded for the next tool and migrates from legacy defaults", async () => {
  const dir = await mkdtemp(join(tmpdir(), "oc-effort-"))
  const file = join(dir, "effort")
  const previous = process.env.OC_HARNESS_EFFORT_FILE
  process.env.OC_HARNESS_EFFORT_FILE = file
  try {
    expect(currentEffort("Fast")).toBe("light")
    expect(currentEffort("Max")).toBe("thorough")
    await writeFile(file, "light\n")
    const call = () => attempt("effort", "read", { path: "a" })
    call().fail()
    call().fail()
    expect(call().blocked).toBeFalse()
    await writeFile(file, "thorough\n")
    expect(call().blocked).toBeTrue()
    call().pass()
  } finally {
    if (previous === undefined) delete process.env.OC_HARNESS_EFFORT_FILE
    else process.env.OC_HARNESS_EFFORT_FILE = previous
    await rm(dir, { recursive: true, force: true })
  }
})
test("concurrent create, syntax, link and backup guards",async()=>{
  const root=await mkdtemp(join(tmpdir(),"oc-"))
  const dir=join(root,"projects")
  const before=process.env.OC_RECOVERY
  try {
    await mkdir(dir)
    process.env.OC_RECOVERY=join(root,"editor-backups")
    const file=join(dir,"config.json")
    const results=await Promise.allSettled(["{}","[]"].map(x=>safeWrite(file,Buffer.from(x),"Deep")))
    expect(results.filter(r=>r.status==="fulfilled")).toHaveLength(1)
    const old=await readFile(file,"utf8")
    await expect(safeWrite(file,Buffer.from("{"),"Max")).rejects.toThrow()
    expect(await readFile(file,"utf8")).toBe(old)
    await safeWrite(file,Buffer.from("true"),"Max")
    const backup=(await readdir(process.env.OC_RECOVERY))[0]
    expect(await readFile(join(process.env.OC_RECOVERY,backup),"utf8")).toBe(old)
    await symlink(file,file+".link")
    await expect(safeWrite(file+".link",Buffer.from("x"))).rejects.toThrow()
    expect(await readFile(file,"utf8")).toBe("true")
    expect((await readdir(dir)).some(f=>f.startsWith(".oc-"))).toBeFalse()
  } finally {
    if(before===undefined) delete process.env.OC_RECOVERY
    else process.env.OC_RECOVERY=before
    await rm(root,{recursive:true,force:true})
  }
})
