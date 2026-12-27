// Minimal Bun global for the Node 24 ARM32 engine (only the APIs the bundle calls).
import { createHash } from "node:crypto"
import { createRequire, isBuiltin } from "node:module"
import fs from "node:fs"
import fsp from "node:fs/promises"
import path from "node:path"
import { Readable } from "node:stream"
import { fileURLToPath } from "node:url"

function probeFile(abs) {
  const candidates = [abs]
  if (!path.extname(abs)) {
    for (const ext of [".ts", ".mts", ".cts", ".tsx", ".js", ".mjs", ".cjs", ".json", ".node", ".wasm"])
      candidates.push(abs + ext)
  }
  for (const ext of [".ts", ".js", ".mjs", ".cjs", ".json"]) candidates.push(path.join(abs, "index" + ext))
  for (const candidate of candidates) {
    try {
      const st = fs.statSync(candidate)
      if (st.isFile()) return candidate
    } catch {}
  }
  return null
}

function parentDirectory(parent) {
  const resolved = path.resolve(parent)
  try {
    if (fs.statSync(resolved).isDirectory()) return resolved
  } catch {}
  return path.dirname(resolved)
}

function resolveSync(specifier, parent) {
  if (typeof specifier !== "string" || !specifier) throw new TypeError("Bun.resolveSync expects a module specifier")
  if (specifier.startsWith("node:")) return specifier
  if (isBuiltin(specifier)) return "node:" + specifier
  if (specifier.startsWith("file:")) {
    const file = fileURLToPath(specifier)
    const found = probeFile(file)
    if (found) return found
    throw Object.assign(new Error(`Cannot find module '${specifier}'`), { code: "MODULE_NOT_FOUND" })
  }
  if (specifier.startsWith("/") || specifier.startsWith("./") || specifier.startsWith("../")) {
    const directory = parent ? parentDirectory(parent) : process.cwd()
    const found = probeFile(path.resolve(directory, specifier))
    if (found) return found
  }
  const directory = parent ? parentDirectory(parent) : process.cwd()
  try {
    return createRequire(path.join(directory, "noop.js")).resolve(specifier)
  } catch (cause) {
    const error = new Error(`Cannot find module '${specifier}' from '${directory}'`)
    error.code = "MODULE_NOT_FOUND"
    error.cause = cause
    throw error
  }
}

class CryptoHasher {
  constructor(algorithm = "sha256", _options) {
    this._hash = createHash(algorithm)
  }
  update(data, encoding) {
    if (typeof data === "string") this._hash.update(data, encoding || "utf8")
    else if (data instanceof ArrayBuffer) this._hash.update(Buffer.from(data))
    else if (ArrayBuffer.isView(data)) this._hash.update(Buffer.from(data.buffer, data.byteOffset, data.byteLength))
    else throw new TypeError("CryptoHasher.update expects a string or binary data")
    return this
  }
  digest(encoding) {
    if (encoding === undefined) return new Uint8Array(this._hash.digest())
    if (encoding === "buffer") return this._hash.digest()
    return this._hash.digest(encoding)
  }
  copy() {
    const copy = Object.create(CryptoHasher.prototype)
    copy._hash = this._hash.copy()
    return copy
  }
  get byteLength() {
    return this._hash.copy().digest().byteLength
  }
}

function which(cmd, options = {}) {
  if (typeof cmd !== "string" || !cmd) return null
  const cwd = options.cwd || process.cwd()
  const candidates = cmd.includes("/")
    ? [path.resolve(cwd, cmd)]
    : String(options.PATH ?? process.env.PATH ?? "")
        .split(path.delimiter)
        .filter(Boolean)
        .map((directory) => path.resolve(cwd, directory, cmd))
  for (const candidate of candidates) {
    try {
      const st = fs.statSync(candidate)
      if (!st.isFile()) continue
      fs.accessSync(candidate, fs.constants.X_OK)
      return candidate
    } catch {}
  }
  return null
}

// Deterministic regex scanner for plugin dependency tracking (Bun.Transpiler().scan).
function scanImports(code) {
  const imports = []
  if (typeof code !== "string") return imports
  const patterns = [
    [/(?:^|[;{}()\n])\s*(?:import|export)\s+(?:[^"'`;\n]*?\s+from\s*)?["']([^"'\n]+)["']/g, "import-statement"],
    [/\bimport\s*\(\s*["']([^"'\n]+)["']\s*\)/g, "dynamic-import"],
    [/\brequire\s*\(\s*["']([^"'\n]+)["']\s*\)/g, "require-call"],
  ]
  for (const [pattern, kind] of patterns) {
    let match
    while ((match = pattern.exec(code))) imports.push({ path: match[1], kind })
  }
  return imports
}

function scanExports(code) {
  const exports = []
  if (typeof code !== "string") return exports
  const patterns = [
    /\bexport\s+(?:async\s+)?(?:function|const|let|var|class)\s+([A-Za-z_$][\w$]*)/g,
    /\bexport\s*\{([^}]*)\}/g,
  ]
  for (const [index, pattern] of patterns.entries()) {
    let match
    while ((match = pattern.exec(code))) {
      for (const entry of match[1].split(",")) {
        const name = entry.trim().split(/\s+as\s+/).pop()?.trim()
        if (name) exports.push({ name, kind: index === 0 ? "export-statement" : "export-list" })
      }
    }
  }
  return exports
}

class Transpiler {
  constructor(options = {}) {
    this.loader = options.loader || "ts"
    this.target = options.target || "bun"
    this.macro = null
    this.deadCodeElimination = false
  }
  scan(code) {
    return { imports: scanImports(code), exports: scanExports(code) }
  }
  scanImports(code) {
    return scanImports(code)
  }
  transformSync(code) {
    return String(code)
  }
}

class BunFile {
  constructor(name) {
    this.name = name
    this.path = name
  }
  async arrayBuffer() {
    const data = await fsp.readFile(this.name)
    return data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength)
  }
  async bytes() {
    const data = await fsp.readFile(this.name)
    return new Uint8Array(data.buffer, data.byteOffset, data.byteLength)
  }
  async text() {
    return fsp.readFile(this.name, "utf8")
  }
  async json() {
    return JSON.parse(await fsp.readFile(this.name, "utf8"))
  }
  async exists() {
    try {
      await fsp.access(this.name)
      return true
    } catch {
      return false
    }
  }
  get size() {
    try {
      return fs.statSync(this.name).size
    } catch {
      return 0
    }
  }
  get type() {
    const ext = path.extname(this.name).toLowerCase()
    if (ext === ".wasm") return "application/wasm"
    if (ext === ".json") return "application/json"
    if (ext === ".txt" || ext === ".md") return "text/plain;charset=utf-8"
    return "application/octet-stream"
  }
  stream() {
    return Readable.toWeb(fs.createReadStream(this.name))
  }
  slice(start, end) {
    return new BunFileSlice(this.name, start, end)
  }
  async delete() {
    await fsp.unlink(this.name)
  }
}

class BunFileSlice {
  constructor(name, start = 0, end) {
    this.name = name
    this.start = start
    this.end = end
  }
  async arrayBuffer() {
    const handle = await fsp.open(this.name, "r")
    try {
      const { size } = await handle.stat()
      const start = this.start < 0 ? Math.max(0, size + this.start) : this.start
      const end = this.end === undefined ? size : this.end < 0 ? Math.max(0, size + this.end) : Math.min(size, this.end)
      const length = Math.max(0, end - start)
      const buffer = Buffer.alloc(length)
      if (length) await handle.read(buffer, 0, length, start)
      return buffer.buffer.slice(buffer.byteOffset, buffer.byteOffset + buffer.byteLength)
    } finally {
      await handle.close()
    }
  }
  async bytes() {
    return new Uint8Array(await this.arrayBuffer())
  }
}

function file(input) {
  return new BunFile(input instanceof URL ? fileURLToPath(input) : String(input))
}

async function write(destination, data, options = {}) {
  const target = typeof destination === "string" || destination instanceof URL ? file(destination).name : destination?.name
  if (!target) throw new TypeError("Bun.write expects a path or a BunFile")
  if (options.createPath !== false) await fsp.mkdir(path.dirname(target), { recursive: true })
  let payload = data
  if (data instanceof BunFile) payload = await fsp.readFile(data.name)
  else if (data instanceof BunFileSlice) payload = Buffer.from(await data.arrayBuffer())
  else if (data instanceof Response) payload = Buffer.from(await data.arrayBuffer())
  else if (data instanceof ArrayBuffer) payload = Buffer.from(data)
  else if (ArrayBuffer.isView(data)) payload = Buffer.from(data.buffer, data.byteOffset, data.byteLength)
  await fsp.writeFile(target, payload)
  return typeof payload === "string" ? Buffer.byteLength(payload) : payload.byteLength
}

const Bun = { resolveSync, CryptoHasher, which, Transpiler, file, write }

export default Bun
export { resolveSync, CryptoHasher, which, Transpiler, file, write }
