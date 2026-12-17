import { test, expect } from "bun:test"
import { moduleCandidates, type ModuleFacts } from "../engine/module-candidates"

const root = "/virtual/src"
const fact = (file: string, language: ModuleFacts["language"], imports: string[] = [], declarations: string[] = [], packageName?: string): ModuleFacts => ({
  file: root + "/" + file, language, imports, declarations, packageName,
})
const run = (facts: ModuleFacts[], expected?: string) => JSON.parse(moduleCandidates(
  facts.map(f => ({file:f.file,text:JSON.stringify(f)})), facts, root, 0, 8192, expected).output)

test("Python relative imports and transitive module candidates", () => {
  const files = [fact("pkg/core.py","python"), fact("pkg/service.py","python",["from .core import value"]),
    fact("main.py","python",["from pkg import service", "import absent"]), fact("other.py","python",["import unknown"])]
  const report=run(files)
  expect(report.analysis).toBe("static-module-candidate-impact")
  expect(report.semantic).toBeFalse()
  expect(report.rows.map((row:{file:string,distance:number})=>[row.file,row.distance])).toEqual([
    [root+"/pkg/service.py",1],[root+"/main.py",2],
  ])
  expect(report.unresolved).toBe(2)
  expect(()=>run([...files].reverse(),report.snapshot)).toThrow("Source snapshot changed")
})

test("JVM explicit import candidates cross Java and Kotlin without guessing wildcard imports", () => {
  const files=[fact("core/A.java","java",[],["A"],"demo.core"),fact("B.kt","kotlin",["import demo.core.A"],["B"],"demo"),
    fact("C.java","java",["import demo.B;", "import demo.core.*;"],["C"],"demo.test")]
  const report=run(files)
  expect(report.rows.map((row:{file:string,distance:number})=>[row.file,row.distance])).toEqual([[root+"/B.kt",1],[root+"/C.java",2]])
  expect(report.unresolved).toBe(1)
  const ambiguous=run([...files,fact("Other.java","java",[],["A"],"demo.core")])
  expect(ambiguous.ambiguous).toBe(1)
  expect(ambiguous.rows).toEqual([])
})

test("Rust conventional module layout, explicit uncertainty and project boundary", () => {
  const files=[fact("core.rs","rust"),fact("lib.rs","rust",["mod core;","mod service;"]),
    fact("service.rs","rust",["use crate::core::Value;","use external::Something;"])]
  const report=run(files)
  expect(report.rows.map((row:{file:string})=>row.file)).toEqual([root+"/lib.rs",root+"/service.rs"])
  expect(report.unresolved).toBe(1)
  const outside={...files[0],file:"/elsewhere/core.rs"}
  expect(()=>run([outside,...files.slice(1)])).toThrow("inside moduleRoot")
  expect(run([{...files[0],incomplete:true},...files.slice(1)]).incomplete).toBeTrue()
})

test("duplicate Python runtime/stub module remains ambiguous", () => {
  const report=run([fact("core.py","python"),fact("core.pyi","python"),fact("main.py","python",["import core"])])
  expect(report.ambiguous).toBe(1)
  expect(report.unresolved).toBe(1)
  expect(report.rows).toEqual([])
})
