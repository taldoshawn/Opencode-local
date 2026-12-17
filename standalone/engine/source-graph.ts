import { createHash } from "node:crypto"

export type Source = { file: string, text: string }
export type ImportEdge = { from: string, to: string | null, specifier: string }

// No filesystem access: callers must reauthorize and read all buffers on every call.
export function sourceSnapshot(sources: readonly Source[]) {
  const hash = createHash("sha256")
  for (const source of sources) {
    hash.update(JSON.stringify([source.file, createHash("sha256").update(source.text).digest("hex")]))
    hash.update("\n")
  }
  return hash.digest("hex")
}

export function verifySnapshot(sources: readonly Source[], expected?: string) {
  const snapshot = sourceSnapshot(sources)
  if (expected !== undefined && expected !== snapshot) throw Error("Source snapshot changed; restart at skip=0")
  return snapshot
}

// The source revision alone does not identify a query. This key additionally
// binds the action and its selection parameters (not the page size or offset).
// It is a consistency check, never a permission token.
export function queryPageKey(snapshot: string, parameters: readonly unknown[], expected?: string) {
  const key = createHash("sha256").update(JSON.stringify([snapshot, ...parameters])).digest("hex")
  if (expected !== undefined && expected !== key) throw Error("Analysis query changed; restart at skip=0")
  return key
}

// Reverse transitive closure of the compiler-resolved module graph. Unresolved,
// dynamic, generated and external dependencies cannot establish absence of impact.
export function dependencyImpact(sources: readonly Source[], edges: readonly ImportEdge[], skip = 0,
  budgetBytes = 8192, expected?: string, metadata: Record<string, unknown> = {}) {
  if (!sources.length || !Number.isSafeInteger(skip) || skip < 0 ||
      !Number.isInteger(budgetBytes) || budgetBytes < 1024 || budgetBytes > 16384) throw Error("Invalid impact page or budget")
  const snapshot = verifySnapshot(sources, expected)
  const primary = sources[0].file
  const allowed = new Set(sources.map(source => source.file))
  const reverse = new Map<string, Set<string>>()
  let unresolved = 0
  for (const { from, to } of edges) {
    if (!allowed.has(from)) continue
    if (!to || !allowed.has(to)) { unresolved++; continue }
    const inbound = reverse.get(to) ?? new Set<string>()
    inbound.add(from)
    reverse.set(to, inbound)
  }
  const distances = new Map([[primary, 0]])
  const queue = [primary]
  for (let i = 0; i < queue.length; i++) {
    const file = queue[i]
    for (const dependent of reverse.get(file) ?? []) {
      if (distances.has(dependent)) continue
      distances.set(dependent, distances.get(file)! + 1)
      queue.push(dependent)
    }
  }
  const rows = [...distances].filter(([file]) => file !== primary)
    .map(([file, distance]) => ({ file, distance, kind: distance === 1 ? "direct" : "transitive" }))
    .sort((a, b) => a.distance - b.distance || (a.file < b.file ? -1 : a.file > b.file ? 1 : 0))
  const page: typeof rows = []
  let cursor = Math.min(skip, rows.length), omittedOversize = 0
  const serialize = (items: typeof rows, end: number, omitted: number) => JSON.stringify({
    analysis: "resolved-static-import-impact", snapshot, primary, count: rows.length, unresolved,
    scope: "Authorized supplied JS/TS files only; dynamic imports and runtime dependencies may be missing.",
    ...metadata, omittedOversize: omitted, rows: items, next: end < rows.length ? end : undefined,
  })
  while (cursor < rows.length && page.length < 100) {
    if (Buffer.byteLength(serialize([...page, rows[cursor]], cursor + 1, omittedOversize)) <= budgetBytes - 32) {
      page.push(rows[cursor++]); continue
    }
    if (page.length) break
    cursor++; omittedOversize++
  }
  const output = serialize(page, cursor, omittedOversize)
  if (Buffer.byteLength(output) > budgetBytes) throw Error("Impact metadata exceeds the requested budget")
  return { output }
}
