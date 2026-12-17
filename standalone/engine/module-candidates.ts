import path from "node:path"
import { dependencyImpact, verifySnapshot, type Source, type ImportEdge } from "./source-graph"

type Language = "python" | "java" | "kotlin" | "rust"
export type ModuleFacts = { file: string, language: Language, packageName?: string,
  declarations: string[], imports: string[], incomplete?: boolean }
const identifier = /^[A-Za-z_][A-Za-z0-9_]*$/
const dotted = /^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*$/
const trim = (value: string) => value.trim().replace(/;$/, "").trim()

// Conservative candidate mapping, not compiler resolution. No filesystem,
// project configuration, package installation or language-server process.
export function moduleCandidates(sources: readonly Source[], facts: readonly ModuleFacts[], root: string,
  skip = 0, budgetBytes = 8192, expected?: string, pageKey?: string) {
  if (!path.isAbsolute(root) || path.normalize(root) !== root || !sources.length) throw Error("Use a normalized absolute moduleRoot")
  const allowed = new Set(sources.map(s => s.file))
  if (facts.length !== sources.length || new Set(facts.map(f => f.file)).size !== facts.length ||
      facts.some(f => !allowed.has(f.file))) throw Error("Source facts do not match authorized files")
  const snapshot = verifySnapshot(sources, expected)
  const relative = new Map<string, string>()
  const keys = new Map<string, Set<string>>()
  const modules = new Map<string, string>()
  const edges: ImportEdge[] = []
  let ambiguous = 0
  let incomplete = facts.some(f => f.incomplete)
  function add(key: string, file: string) {
    const group = keys.get(key) ?? new Set<string>()
    group.add(file); keys.set(key, group)
  }
  for (const fact of facts) {
    const rel = path.relative(root, fact.file)
    if (!rel || rel === ".." || rel.startsWith("../") || path.isAbsolute(rel)) throw Error("All sources must be inside moduleRoot")
    relative.set(fact.file, rel)
    if (fact.language === "python") {
      const module = rel.replace(/\.pyi?$/, "").replace(/(?:^|\/)__init__$/, "").replaceAll("/", ".")
      if (dotted.test(module)) { modules.set(fact.file, module); add("py:" + module, fact.file) }
    } else if (fact.language === "java" || fact.language === "kotlin") {
      const pkg = fact.packageName ?? ""
      if (pkg && !dotted.test(pkg)) { incomplete = true; continue }
      for (const name of fact.declarations) if (identifier.test(name)) {
        add("jvm:" + (pkg ? pkg + "." : "") + name, fact.file)
      }
    } else {
      // Conventional Rust layout only. #[path], cfg and crate roots are not resolved.
      const parts = rel.replace(/\.rs$/, "").split("/")
      if (parts.length === 1 && ["lib", "main"].includes(parts[0])) parts.pop()
      else if (parts.at(-1) === "mod") parts.pop()
      if (parts.every(part => identifier.test(part))) {
        const module = parts.join("::")
        modules.set(fact.file, module); add("rs:" + module, fact.file)
      }
    }
  }
  function link(fact: ModuleFacts, specifier: string, candidates: string[]) {
    const matched = new Set<string>()
    for (const key of candidates) for (const file of keys.get(key) ?? []) if (file !== fact.file) matched.add(file)
    if (matched.size > 1) ambiguous++
    // Ambiguous candidates deliberately remain unresolved, rather than choosing
    // a plausible-looking file or declaring the other candidate unaffected.
    if (matched.size !== 1) edges.push({ from: fact.file, to: null, specifier })
    else edges.push({ from: fact.file, to: [...matched][0], specifier })
  }
  for (const fact of facts) for (const original of fact.imports) {
    const raw = trim(original)
    if (fact.language === "python") {
      const text = raw.replace(/\\\r?\n/g, " ").replace(/[\r\n]/g, " ")
      const direct = /^import\s+(.+)$/.exec(text)
      if (direct) {
        for (const item of direct[1].split(",")) {
          const name = item.trim().split(/\s+as\s+/)[0]
          link(fact, raw, dotted.test(name) ? ["py:" + name] : [])
        }
        continue
      }
      const from = /^from\s+([.A-Za-z_][.A-Za-z0-9_]*)\s+import\s+(.+)$/.exec(text)
      if (!from) { link(fact, raw, []); continue }
      let name = from[1]
      const dots = /^\.+/.exec(name)?.[0].length ?? 0
      if (dots) {
        const module = modules.get(fact.file)
        if (!module) { link(fact, raw, []); continue }
        const pkg = module.split(".")
        if (!/(?:^|\/)__init__\.pyi?$/.test(relative.get(fact.file)!)) pkg.pop()
        if (dots > pkg.length) { link(fact, raw, []); continue }
        pkg.splice(pkg.length - dots + 1)
        const suffix = name.slice(dots)
        name = [...pkg, ...(suffix ? [suffix] : [])].join(".")
      }
      if (!dotted.test(name)) { link(fact, raw, []); continue }
      // from a import b may load a or its submodule b. Record the base
      // module and each exact listed submodule when present, never infer symbols.
      let found = false
      if (keys.has("py:" + name)) { link(fact, raw, ["py:" + name]); found = true }
      for (const item of from[2].replace(/[()]/g, "").split(",")) {
        const part = item.trim().split(/\s+as\s+/)[0]
        if (identifier.test(part) && keys.has("py:" + name + "." + part)) {
          link(fact, raw, ["py:" + name + "." + part]); found = true
        }
      }
      if (!found) link(fact, raw, [])
    } else if (fact.language === "java" || fact.language === "kotlin") {
      const match = /^import\s+(?:static\s+)?([A-Za-z_][A-Za-z0-9_.]*)(?:\s+as\s+[A-Za-z_][A-Za-z0-9_]*)?$/.exec(raw)
      if (!match || !dotted.test(match[1])) { link(fact, raw, []); continue }
      const parts = match[1].split(".")
      // Longest explicitly declared top-level name; a member import is only
      // evidence of a possible dependency on the containing file.
      const candidates: string[] = []
      while (parts.length) {
        const key = "jvm:" + parts.join(".")
        if (keys.has(key)) { candidates.push(key); break }
        parts.pop()
      }
      link(fact, raw, candidates)
    } else {
      const module = modules.get(fact.file)
      const declaration = /^(?:pub\s+)?mod\s+([A-Za-z_][A-Za-z0-9_]*)$/.exec(raw)
      if (module !== undefined && declaration) {
        link(fact, raw, ["rs:" + [module, declaration[1]].filter(Boolean).join("::")]); continue
      }
      const use = /^(?:pub\s+)?use\s+((?:crate|self|super)::[A-Za-z_][A-Za-z0-9_:]*)(?:\s+as\s+[A-Za-z_][A-Za-z0-9_]*)?$/.exec(raw)
      if (module === undefined || !use) { link(fact, raw, []); continue }
      const parts = use[1].split("::")
      const head = parts.shift()
      const prefix = module ? module.split("::") : []
      if (head === "crate") prefix.length = 0
      if (head === "super") { if (!prefix.length) { link(fact, raw, []); continue } prefix.pop() }
      const qualified = [...prefix, ...parts]
      const candidates: string[] = []
      while (qualified.length) {
        const key = "rs:" + qualified.join("::")
        if (keys.has(key)) { candidates.push(key); break }
        qualified.pop()
      }
      link(fact, raw, candidates)
    }
  }
  return dependencyImpact(sources, edges, skip, budgetBytes, snapshot, {
    analysis: "static-module-candidate-impact", semantic: false, ambiguous, incomplete, pageKey,
    scope: "Candidates within supplied files and moduleRoot only. Imports, wildcard/implicit references, package configuration and dynamic dependencies may be unresolved. No proof of absence of impact.",
  })
}
