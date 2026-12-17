import type { Node, Language as Grammar } from "web-tree-sitter"
import runtime from "web-tree-sitter/tree-sitter.wasm" with { type: "file" }
import java from "./grammars/tree-sitter-java.wasm" with { type: "file" }
import kotlin from "./grammars/tree-sitter-kotlin.wasm" with { type: "file" }
import python from "./grammars/tree-sitter-python.wasm" with { type: "file" }
import rust from "./grammars/tree-sitter-rust.wasm" with { type: "file" }
import path from "node:path"
import { versionOf } from "./intelligence"
import { verifySnapshot, queryPageKey } from "./source-graph"
import { resultPage } from "./result-page"
import { moduleCandidates, type ModuleFacts } from "./module-candidates"

const languages = {
  java: {
    wasm: java,
    declarations: new Set(["class_declaration", "interface_declaration", "enum_declaration", "record_declaration",
      "annotation_type_declaration", "method_declaration", "constructor_declaration", "variable_declarator"]),
    imports: new Set(["package_declaration", "import_declaration"]),
  },
  kotlin: {
    wasm: kotlin,
    declarations: new Set(["class_declaration", "object_declaration", "function_declaration",
      "variable_declaration", "type_alias", "secondary_constructor"]),
    imports: new Set(["package_header", "import_header"]),
  },
  python: {
    wasm: python,
    declarations: new Set(["class_definition", "function_definition", "type_alias_statement"]),
    imports: new Set(["import_statement", "import_from_statement", "future_import_statement"]),
  },
  rust: {
    wasm: rust,
    declarations: new Set(["struct_item", "enum_item", "trait_item", "function_item", "function_signature_item",
      "mod_item", "type_item", "const_item", "static_item", "macro_definition"]),
    imports: new Set(["use_declaration", "extern_crate_declaration"]),
  },
}

type Language = keyof typeof languages
type Source = { file: string, text: string }
type Query = { action: string, skip?: number, symbol?: string, snapshot?: string, budgetBytes?: number, moduleRoot?: string, pageKey?: string }
type Row = Record<string, string | number | null>

function language(file: string): Language | undefined {
  switch (path.extname(file).toLowerCase()) {
    case ".java": return "java"
    case ".kt": case ".kts": return "kotlin"
    case ".py": case ".pyi": return "python"
    case ".rs": return "rust"
  }
}

const identifiers = new Set(["identifier", "type_identifier", "simple_identifier"])
const grammarCache = new Map<Language, Promise<Grammar>>()
let binding: Promise<typeof import("web-tree-sitter")> | undefined

async function parserFor(id: Language) {
  binding ??= (async () => {
    const module = await import("web-tree-sitter")
    await module.Parser.init({ wasmBinary: await Bun.file(runtime).arrayBuffer() })
    return module
  })().catch(error => {
    binding = undefined
    throw error
  })
  const { Parser, Language: Loader } = await binding
  let grammar = grammarCache.get(id)
  if (!grammar) {
    grammar = Bun.file(languages[id].wasm).arrayBuffer()
      .then(bytes => Loader.load(new Uint8Array(bytes)))
      .catch(error => { grammarCache.delete(id); throw error })
    grammarCache.set(id, grammar)
  }
  const selected = await grammar
  const parser = new Parser()
  parser.setLanguage(selected)
  return parser
}

export async function analyzeSyntax(sources: Source[], query: Query) {
  if (!["symbols", "map", "diagnostics", "identifier_occurrences", "symbol_candidates", "module_candidates"].includes(query.action)) {
    throw Error("Para Java, Kotlin, Python e Rust estão disponíveis símbolos, imports, diagnósticos sintáticos e ocorrências de identificadores. Definições, referências resolvidas e refatoração exigem um serviço semântico.")
  }
  if (["identifier_occurrences", "symbol_candidates"].includes(query.action) && !/^[$\p{L}_][$\p{L}\p{M}\p{N}_]{0,127}$/u.test(query.symbol ?? "")) {
    throw Error("Informe um identificador válido em symbol.")
  }
  const snapshot = verifySnapshot(sources, query.snapshot)
  const pageKey = queryPageKey(snapshot, [query.action, query.symbol ?? null, query.moduleRoot ?? null], query.pageKey)
  const rows: Row[] = []
  const facts: ModuleFacts[] = []
  const budget = query.budgetBytes ?? 8192
  if (!Number.isInteger(budget) || budget < 1024 || budget > 16384 || !Number.isSafeInteger(query.skip ?? 0) || (query.skip ?? 0) < 0) throw Error("Invalid result page or budget")
  if (query.action === "module_candidates" && !query.moduleRoot) throw Error("module_candidates requires moduleRoot")
  const skip = query.skip ?? 0
  let count = 0
  let nodes = 0
  let limited = false

  for (const source of sources) {
    const id = language(source.file)
    if (!id) throw Error("Selecione um conjunto de fontes Java, Kotlin, Python ou Rust.")
    const parser = await parserFor(id)
    try {
      const deadline = performance.now() + 2_000
      const tree = parser.parse(source.text, null, {
        progressCallback: () => performance.now() > deadline,
      })
      if (!tree) throw Error("Análise sintática interrompida.")
      try {
        const fact: ModuleFacts = { file: source.file, language: id, declarations: [], imports: [], incomplete: tree.rootNode.hasError }
        facts.push(fact)
        const cursor = tree.walk()
        function emit(node: Node, fields: Row) {
          if (count++ < skip || rows.length >= 100) return
          rows.push({
            file: source.file, language: id, line: node.startPosition.row + 1,
            column: node.startPosition.column + 1, endLine: node.endPosition.row + 1, ...fields,
          })
        }
        try {
          while (true) {
            if (++nodes > 100_000) { limited = true; break }
            const node = cursor.currentNode
            if (query.action === "module_candidates") {
              if ((languages[id].imports.has(node.type) && (id !== "rust" || cursor.currentDepth === 1)) ||
                  (id === "rust" && cursor.currentDepth === 1 && node.type === "mod_item" && !node.childForFieldName("body"))) {
                if (node.hasError || node.text.length > 1024 || fact.imports.length >= 512) fact.incomplete = true
                else if (["package_declaration", "package_header"].includes(node.type)) {
                  const match = /^package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;?\s*$/.exec(node.text)
                  if (match) fact.packageName = match[1]
                  else fact.incomplete = true
                } else fact.imports.push(node.text)
              }
              if ((id === "java" || id === "kotlin") && (cursor.currentDepth === 1 || (id === "kotlin" && cursor.currentDepth === 2 && node.parent?.type === "property_declaration")) && languages[id].declarations.has(node.type)) {
                const name = node.childForFieldName("name") ?? node.namedChildren.find(child => child && identifiers.has(child.type))
                if (name && name.text.length <= 128 && fact.declarations.length < 512) fact.declarations.push(name.text)
              }
            } else if (query.action === "diagnostics" && (node.isError || node.isMissing)) {
              emit(node, { kind: node.isMissing ? "missing" : "error", name: node.type })
            } else if (query.action === "symbols" && languages[id].declarations.has(node.type)) {
              const name = node.childForFieldName("name") ?? node.namedChildren.find(child => child && identifiers.has(child.type))
              if (name) emit(name, { kind: node.type, name: name.text.slice(0, 160), endLine: node.endPosition.row + 1 })
            } else if (query.action === "symbol_candidates" && identifiers.has(node.type) && node.text === query.symbol) {
              let declaration = node.parent
              // Some grammars wrap names (for example Kotlin variable declarations).
              for (let i = 0; declaration && i < 3 && !languages[id].declarations.has(declaration.type); i++) declaration = declaration.parent
              const declaredName = declaration && languages[id].declarations.has(declaration.type)
                ? declaration.childForFieldName("name") ?? declaration.namedChildren.find(child => child && identifiers.has(child.type)) : null
              const declared = declaredName?.id === node.id
              emit(node, { name: node.text, kind: declared ? "declaration-candidate" : "occurrence", resolved: null,
                endLine: declared ? declaration!.endPosition.row + 1 : node.endPosition.row + 1 })
            } else if (query.action === "map" && languages[id].imports.has(node.type)) {
              emit(node, { dependency: node.text.slice(0, 300), resolved: null })
            } else if (query.action === "identifier_occurrences" && identifiers.has(node.type) && node.text === query.symbol) {
              emit(node, { name: node.text, kind: node.type })
            }
            if (cursor.gotoFirstChild()) continue
            while (!cursor.gotoNextSibling()) {
              if (!cursor.gotoParent()) break
            }
            if (cursor.currentDepth === 0) break
          }
        } finally { cursor.delete() }
      } finally { tree.delete() }
    } finally { parser.delete() }
    if (limited) break
  }

  if (query.action === "module_candidates") {
    if (limited) throw Error("Source scan incomplete; reduce the supplied source set")
    return moduleCandidates(sources, facts, query.moduleRoot!, skip, budget, snapshot, pageKey)
  }
  return resultPage({ analysis: "syntax", semantic: false, snapshot, pageKey, action: query.action, revision: versionOf(sources[0].text),
    scope: "Análise sintática das fontes fornecidas. Imports e identificadores não são resolvidos. Diagnósticos são do parser.",
    limited }, rows, count, skip, budget)
}
