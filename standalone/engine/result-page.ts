// Budget the serialized response, not just snippet lengths. The caller retains
// at most 100 rows; count may include rows outside this page.
export function resultPage<T>(meta: Record<string, unknown>, rows: readonly T[], count: number,
  skip: number, budgetBytes = 8192) {
  if (!Number.isSafeInteger(skip) || skip < 0 || !Number.isSafeInteger(count) || count < 0 ||
      !Number.isInteger(budgetBytes) || budgetBytes < 1024 || budgetBytes > 16384) {
    throw Error("Invalid result page or budget (1024-16384 bytes)")
  }
  const page: T[] = []
  let consumed = 0, omittedOversize = 0
  const encode = (items: readonly T[], used: number, omitted: number) => JSON.stringify({
    ...meta, count, skip, budgetBytes, omittedOversize: omitted, rows: items,
    next: skip + used < count ? skip + used : undefined,
  })
  for (const row of rows) {
    if (Buffer.byteLength(encode([...page, row], consumed + 1, omittedOversize)) <= budgetBytes - 32) {
      page.push(row); consumed++; continue
    }
    if (page.length) break
    consumed++; omittedOversize++
  }
  const output = encode(page, consumed, omittedOversize)
  if (Buffer.byteLength(output) > budgetBytes) throw Error("Result metadata exceeds requested budget")
  if (skip + consumed < count && consumed === 0) throw Error("Result pagination could not advance")
  return { output }
}
