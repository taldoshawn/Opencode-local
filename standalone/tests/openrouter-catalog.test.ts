import { expect, test } from "bun:test"
import { openRouterCatalog } from "../engine/openrouter-catalog"

const glm = {
  name: "Z.ai: GLM (free)",
  created: 1787151053,
  context_length: 1048576,
  top_provider: { max_completion_tokens: 943718 },
  pricing: { prompt: "0", completion: "0" },
  architecture: { input_modalities: ["text"], output_modalities: ["text"] },
  endpoints: ["/api/v1/chat/completions"],
  supported_parameters: ["tools", "reasoning_effort"],
}

test("retains account IDs and offers chat models with their published metadata", () => {
  const first = { ...glm, id: "~z-ai/glm-latest:free" }
  const second = { ...glm, id: "z-ai/glm-5.3:free" }
  const nonChat = { ...glm, id: "vendor/embedding", architecture: { output_modalities: ["embeddings"] } }
  const catalog = openRouterCatalog([first, second, first, nonChat, null, {}])
  expect(catalog.ids).toEqual([nonChat.id, second.id, first.id])
  expect(catalog.models.map((model) => model.id).sort()).toEqual([second.id, first.id])
  expect(catalog.models[0]).toMatchObject({
    capabilities: { tools: true, input: ["text"], output: ["text"] },
    cost: { input: 0, output: 0 },
    limit: { context: 1048576, output: 943718 },
  })
  expect(openRouterCatalog([second, first, nonChat])).toEqual(catalog)
})

test("converts token prices and leaves invalid or missing prices unknown", () => {
  const id = "vendor/new-chat"
  const paid = { ...glm, id, pricing: { prompt: "3e-7", completion: "0.000001", input_cache_read: "0.0000001" } }
  const cost = openRouterCatalog([paid]).models[0].cost!
  expect(cost.input).toBeCloseTo(0.3)
  expect(cost.output).toBe(1)
  expect(cost.read).toBeCloseTo(0.1)
  expect(cost.write).toBeCloseTo(0.3)
  for (const prompt of [undefined, "-1", "1e-999", "", "NaN"]) {
    const unknown = { ...glm, id, pricing: { prompt, completion: "0" } }
    expect(openRouterCatalog([unknown]).models[0].cost).toBeUndefined()
  }
  expect(openRouterCatalog([{ ...glm, id, endpoints: ["/api/v1/embeddings"] }]).models).toEqual([])
})
