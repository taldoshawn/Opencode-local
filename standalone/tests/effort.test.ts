import { test, expect } from "bun:test"
import { mkdtempSync, rmSync, writeFileSync } from "node:fs"
import { join } from "node:path"
import { tmpdir } from "node:os"
import { currentEffort } from "../engine/effort"
import { attempt } from "../engine/analysis"

test("explicit session efforts persist separately and affect retry thresholds", () => {
  const previous=process.env.OC_HARNESS_EFFORT_FILE
  const dir=mkdtempSync(join(tmpdir(),"oc-effort-"))
  try {
    process.env.OC_HARNESS_EFFORT_FILE=join(dir,"harness-effort")
    writeFileSync(process.env.OC_HARNESS_EFFORT_FILE,"standard\n")
    const file=join(dir,"harness-effort-sessions.json")
    writeFileSync(file,JSON.stringify({ses_first:"light",ses_second:"thorough",ses_bad:"unknown"}))
    expect(currentEffort(undefined,"ses_first")).toBe("light")
    expect(currentEffort(undefined,"ses_second")).toBe("thorough")
    expect(currentEffort(undefined,"ses_bad")).toBe("standard")
    expect(currentEffort(undefined,"../../other")).toBe("standard")
    const a=()=>attempt("ses_first","edit",{path:"a"})
    const b=()=>attempt("ses_second","edit",{path:"a"})
    for(let i=0;i<2;i++){a().fail();b().fail()}
    expect(a().blocked).toBeFalse()
    expect(b().blocked).toBeTrue()
    a().pass(); b().pass()
    writeFileSync(file,"not json")
    expect(currentEffort(undefined,"ses_second")).toBe("standard")
  } finally {
    if(previous===undefined)delete process.env.OC_HARNESS_EFFORT_FILE
    else process.env.OC_HARNESS_EFFORT_FILE=previous
    rmSync(dir,{recursive:true,force:true})
  }
})
