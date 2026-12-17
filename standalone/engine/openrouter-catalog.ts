export const openRouterRefresh = "30 seconds"

function record(value: unknown): Record<string, unknown> | undefined {
  if (value !== null && typeof value === "object" && !Array.isArray(value)) {
    return value as Record<string, unknown>
  }
}

function strings(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((item): item is string => typeof item === "string") : []
}

function limit(value: unknown): number {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0 ? value : 0
}

function perMillion(value: unknown): number | undefined {
  if (typeof value !== "string" || !/^\d+(?:\.\d+)?(?:e-?\d+)?$/i.test(value)) return
  const price = Number(value) * 1_000_000
  if (Number.isFinite(price) && (price > 0 || /^0+(?:\.0+)?(?:e-?\d+)?$/i.test(value))) return price
}

function chatModel(model: Record<string, unknown>, id: string) {
  if (!/^~?[a-z0-9][a-z0-9_.-]*\/[a-z0-9][a-z0-9_.:-]*$/i.test(id) || id.length > 256) return
  const name = model.name
  if (typeof name !== "string" || !name.trim() || name.length > 256) return
  const architecture = record(model.architecture)
  const input = strings(architecture?.input_modalities).map((modality) => modality === "file" ? "pdf" : modality)
  const output = strings(architecture?.output_modalities)
  const endpoints = strings(model.endpoints)
  if (!input.includes("text") || !output.includes("text")) return
  if (endpoints.length && !endpoints.includes("/api/v1/chat/completions")) return
  const parameters = strings(model.supported_parameters)
  const pricing = record(model.pricing)
  const prompt = perMillion(pricing?.prompt)
  const completion = perMillion(pricing?.completion)
  const read = perMillion(pricing?.input_cache_read)
  const write = perMillion(pricing?.input_cache_write)
  // OpenCode's cost schema is token-based and cannot represent per-request or tool charges.
  const cost = prompt === undefined || completion === undefined
    ? undefined
    : { input: prompt, output: completion, read: read ?? prompt, write: write ?? prompt }
  const top = record(model.top_provider)
  return {
    id,
    name: name.trim(),
    capabilities: { input, output, tools: parameters.includes("tools"), temperature: parameters.includes("temperature") },
    limit: { context: limit(model.context_length), output: limit(top?.max_completion_tokens) },
    released: limit(model.created) * 1000,
    cost,
  }
}

export type OpenRouterChat = NonNullable<ReturnType<typeof chatModel>>

export function openRouterCatalog(data: readonly unknown[]) {
  const ids = new Set<string>()
  const models: OpenRouterChat[] = []
  for (const value of data) {
    const model = record(value)
    const id = model?.id
    if (!model || typeof id !== "string" || !id || ids.has(id)) continue
    ids.add(id)
    const chat = chatModel(model, id)
    if (chat) models.push(chat)
  }
  // An upstream reordering alone should not refresh every open model picker.
  return { ids: [...ids].sort(), models: models.sort((a, b) => a.id.localeCompare(b.id)) }
}
