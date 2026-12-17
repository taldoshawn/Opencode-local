import { test, expect } from "bun:test"
import { searchContext } from "../engine/context-search"

test("context search ranks authorized snippets across languages", () => {
  const sources = [{ file: "/project/cache.ts", text: "// header\nfunction refreshCache() {}\n// tail" },
    { file: "/project/other.kt", text: "fun refresh() {}\nval irrelevant = 1" },
    { file: "/project/notes.py", text: "print('unrelated')" }]
  const report = JSON.parse(searchContext(sources, "refresh cache").output)
  expect(report.rows.map((row: { file: string }) => row.file)).toEqual(["/project/cache.ts", "/project/other.kt"])
  expect(report.rows[0].line).toBe(2)
  expect(report.rows[0].revision.length).toBe(64)
  expect(report.rows[0].snippet.includes("2: function refreshCache")).toBeTrue()
  expect(JSON.parse(searchContext(sources, "unmatched").output).rows).toEqual([])
})

test("context search bounds retained evidence and validates input", () => {
  const source = { file: "a.rs", text: Array.from({ length: 240 }, (_, i) => i % 3 === 0 ? "fn search() {}" : "// x").join("\n") }
  const first = JSON.parse(searchContext([source], "search").output)
  expect(first.rows.length).toBe(10)
  expect(first.limited).toBeTrue()
  expect(first.next).toBe(10)
  const second = JSON.parse(searchContext([source], "search", first.next).output)
  expect(second.rows[0].line > first.rows[0].line).toBeTrue()
  expect(() => searchContext([source], "!")).toThrow()
  expect(() => searchContext([source], "search", -1)).toThrow()
})


test("context pages respect UTF-8 budgets and make forward progress past large results", () => {
  const text = Array.from({ length: 100 }, (_, i) => i % 4 === 0 ? "fun procurar() {} // " + "á".repeat(500) : "漢".repeat(500)).join("\n")
  const sources = [{ file: "/" + "x".repeat(3000) + ".kt", text: "fun procurar() {}" }, { file: "a.kt", text }]
  let next = 0, pages = 0, omitted = 0, seen = new Set<number>()
  do {
    const output = searchContext(sources, "procurar", next, 1024).output
    expect(Buffer.byteLength(output) <= 1024).toBeTrue()
    const result = JSON.parse(output)
    omitted += result.omittedOversize
    for (const row of result.rows) {
      expect(seen.has(row.line)).toBeFalse()
      seen.add(row.line)
    }
    if (result.next === undefined) break
    expect(result.next > next).toBeTrue()
    next = result.next
    expect(++pages < 64).toBeTrue()
  } while (true)
  expect(omitted).toBe(1)
  expect(seen.size).toBe(25)
  expect(() => searchContext(sources, "procurar", 0, 999)).toThrow()
})
