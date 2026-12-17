import { test, expect } from "bun:test"
import { dependencyImpact, sourceSnapshot } from "../engine/source-graph"
import { searchContext } from "../engine/context-search"

const files = ["core.ts", "a.ts", "b.ts", "test.ts", "unused.ts"].map(file => ({ file, text: "function sample() {}" }))
const edge = (from: string, to: string | null) => ({ from, to, specifier: "fixture" })

test("impact traverses reverse dependency chains and cycles without inventing external edges", () => {
  const edges = [edge("a.ts", "core.ts"), edge("b.ts", "a.ts"), edge("test.ts", "b.ts"),
    edge("a.ts", "b.ts"), edge("core.ts", "test.ts"), edge("a.ts", "core.ts"), edge("unused.ts", null), edge("unused.ts", "external.ts")]
  const result = JSON.parse(dependencyImpact(files, edges).output)
  expect(result.rows.map((row: { file: string, distance: number }) => [row.file, row.distance])).toEqual([
    ["a.ts", 1], ["b.ts", 2], ["test.ts", 3],
  ])
  expect(result.unresolved).toBe(2)
  expect(result.snapshot).toBe(sourceSnapshot(files))
})

test("all source revisions participate in pagination identity", () => {
  const first = JSON.parse(searchContext(files, "sample").output)
  expect(first.snapshot).toBe(sourceSnapshot(files))
  const changed = files.map((file, i) => i === 4 ? { ...file, text: "different" } : file)
  expect(() => searchContext(changed, "sample", 0, 8192, first.snapshot)).toThrow("Source snapshot changed")
  expect(() => dependencyImpact([...files].reverse(), [], 0, 8192, first.snapshot)).toThrow("Source snapshot changed")
  expect(JSON.parse(searchContext(files, "sample", 0, 8192, first.snapshot).output).snapshot).toBe(first.snapshot)
})

test("context pagination binds the query as well as source revisions", () => {
  const first = JSON.parse(searchContext(files,"sample").output)
  expect(() => searchContext(files,"function",0,8192,first.snapshot,first.pageKey)).toThrow("Analysis query changed")
  expect(JSON.parse(searchContext(files,"sample",0,1024,first.snapshot,first.pageKey).output).pageKey).toBe(first.pageKey)
})

test("impact obeys actual UTF-8 page budget without an endless cursor", () => {
  const sources = [{file:"core.ts",text:""},...Array.from({length:30},(_,i)=>({file:"module-"+i+"-"+"\u00e1".repeat(100)+".ts",text:""}))]
  const edges = sources.slice(1).map(source=>edge(source.file,"core.ts"))
  let skip = 0, seen = 0
  for (let page=0;page<30;page++) {
    const output = dependencyImpact(sources,edges,skip,1024).output
    expect(Buffer.byteLength(output) <= 1024).toBeTrue()
    const result = JSON.parse(output)
    seen += result.rows.length + result.omittedOversize
    if (result.next === undefined) break
    expect(result.next > skip).toBeTrue()
    skip = result.next
  }
  expect(seen).toBe(30)
})
