import { createHash } from "node:crypto"
import { verifySnapshot, queryPageKey } from "./source-graph"

type Source = { file: string, text: string }
type Candidate = { file: string, line: number, score: number, snippet: string, revision: string, snippetTruncated?: boolean }
const terms = (value: string) => value.replace(/([a-z0-9])([A-Z])/g, "$1 $2")
  .toLowerCase().match(/[\p{L}\p{N}]+/gu) ?? []
const maxRows = 64
const maxLines = 100_000
const maxBytes = 4 * 1024 * 1024

// Operates only on source bytes already authorized and read by code_intel. No
// background filesystem traversal, global source cache or external service.
export function searchContext(sources: readonly Source[], query: string, skip = 0, budgetBytes = 8192, expected?: string, expectedKey?: string) {
  if (!Number.isInteger(budgetBytes) || budgetBytes < 1024 || budgetBytes > 16384) throw Error("Orcamento entre 1024 e 16384 bytes")
  if (query.length > 160 || !Number.isInteger(skip) || skip < 0 || skip >= maxRows) throw Error("Consulta ou pagina invalida")
  const wanted = [...new Set(terms(query).filter(word => word.length >= 2))]
  if (!wanted.length || wanted.length > 12) throw Error("Use de um a doze termos de pesquisa")
  if (sources.length > 100 || sources.reduce((n, source) => n + Buffer.byteLength(source.text), 0) > maxBytes) {
    throw Error("Limite de fontes excedido")
  }
  const snapshot = verifySnapshot(sources, expected)
  const pageKey = queryPageKey(snapshot, ["context_search", query], expectedKey)
  const rows: Candidate[] = []
  let scanned = 0
  let limited = false
  const compare = (a: Candidate, b: Candidate) => b.score - a.score ||
    (a.file < b.file ? -1 : a.file > b.file ? 1 : a.line - b.line)
  for (const source of sources) {
    if (scanned >= maxLines) { limited = true; break }
    const lines = source.text.split("\n", maxLines - scanned + 1)
    const revision = createHash("sha256").update(source.text).digest("hex")
    const fileTerms = new Set(terms(source.file))
    for (let i = 0; i < lines.length; i++) {
      if (scanned++ >= maxLines) { limited = true; break }
      if (lines[i].length > 4096) limited = true
      const text = lines[i].slice(0, 4096)
      const tokens = terms(text)
      const lineTerms = new Set(tokens)
      const matched = wanted.filter(word => lineTerms.has(word))
      if (!matched.length) continue
      const score = matched.length * 5 + wanted.filter(word => fileTerms.has(word)).length * 2 +
        (matched.length === wanted.length ? 4 : 0) +
        (wanted.length > 1 && tokens.join(" ").includes(wanted.join(" ")) ? 3 : 0) +
        (/\b(?:class|interface|def|fn|fun|function|struct|trait|enum)\b/.test(text) ? 2 : 0)
      const row = { file: source.file, line: i + 1, score, revision,
        snippet: lines.slice(Math.max(0, i - 1), i + 2).map((line, j) =>
          (Math.max(0, i - 1) + j + 1) + ": " + line.slice(0, 320)).join("\n") }
      // Bound retained candidates during the scan, not just the returned page.
      const overlaps = rows.filter(other => other.file === row.file && Math.abs(other.line - row.line) <= 2)
      if (overlaps.some(other => compare(row, other) >= 0)) continue
      for (const other of overlaps) rows.splice(rows.indexOf(other), 1)
      rows.push(row)
      rows.sort(compare)
      if (rows.length > maxRows) { rows.pop(); limited = true }
    }
  }
  const page: Candidate[] = []
  let cursor = skip
  let omittedOversize = 0
  const serialize = (items: Candidate[], end: number, omitted: number) => JSON.stringify({
    scope: "Authorized source bytes only; lexical relevance, not resolved references.",
    snapshot, pageKey, scanned: Math.min(scanned, maxLines), limited, candidates: rows.length, budgetBytes,
    omittedOversize: omitted, rows: items, next: end < rows.length ? end : undefined,
  })
  // Budget the actual UTF-8 JSON (including metadata and escaping). Reserve room
  // for counters; if a path alone cannot fit, advance past it explicitly.
  while (cursor < rows.length && page.length < 10) {
    const row = rows[cursor]
    if (Buffer.byteLength(serialize([...page, row], cursor + 1, omittedOversize)) <= budgetBytes - 64) {
      page.push(row); cursor++; continue
    }
    if (page.length) break
    const compact = { ...row, snippet: "", snippetTruncated: true }
    if (Buffer.byteLength(serialize([compact], cursor + 1, omittedOversize)) <= budgetBytes - 64) page.push(compact)
    else omittedOversize++
    cursor++
  }
  const output = serialize(page, cursor, omittedOversize)
  if (Buffer.byteLength(output) > budgetBytes) throw Error("Resposta excede o orcamento")
  return { output }
}
