// bun:ffi subset for the Node 24 ARM32 engine.
// OPENCODE_ANDROID_PTY points at libocpty.so, built as an N-API addon for armeabi-v7a.
import fs from "node:fs"
import os from "node:os"
import path from "node:path"

export const FFIType = Object.freeze({
  cstring: "cstring",
  ptr: "ptr",
  i32: "i32",
  u32: "u32",
  i64: "i64",
  u64: "u64",
  f32: "f32",
  f64: "f64",
  bool: "bool",
  u8: "u8",
  i8: "i8",
  u16: "u16",
  i16: "i16",
  void: "void",
})

export function ptr(value) {
  return value
}

export class CString {
  constructor(value) {
    this.value = String(value)
  }
}

function pointer(value) {
  if (Buffer.isBuffer(value) || ArrayBuffer.isView(value) || value instanceof ArrayBuffer) {
    throw new TypeError("read.* needs a raw pointer")
  }
  return value
}

export const read = {
  i32: (address, offset = 0) => new Int32Array(pointer(address), offset, 1)[0],
  u32: (address, offset = 0) => new Uint32Array(pointer(address), offset, 1)[0],
  i8: (address, offset = 0) => new Int8Array(pointer(address), offset, 1)[0],
  u8: (address, offset = 0) => new Uint8Array(pointer(address), offset, 1)[0],
  ptr: (address, offset = 0) => pointer(address),
  cstring: () => {
    throw new TypeError("read.cstring is not available in the Node shim")
  },
}

function loadAddon(filename) {
  if (process.platform === "win32") throw new Error("bun:ffi is not available on Windows in the Node shim")
  const candidates = [filename]
  let temporary = null
  const load = (file) => {
    const module = { exports: {} }
    process.dlopen(module, file)
    return module.exports
  }
  try {
    return load(candidates[0])
  } catch (cause) {
    if (!/\.node$/i.test(filename)) {
      try {
        temporary = path.join(os.tmpdir(), `oc-addon-${process.pid}-${Date.now()}-${Math.random().toString(16).slice(2)}.node`)
        fs.copyFileSync(filename, temporary)
        fs.chmodSync(temporary, 0o700)
        return load(temporary)
      } catch (fallback) {
        throw new Error(`dlopen(${filename}) failed: ${cause?.message || cause}; copy fallback: ${fallback?.message || fallback}`)
      } finally {
        if (temporary) {
          try { fs.unlinkSync(temporary) } catch {}
        }
      }
    }
    throw new Error(`dlopen(${filename}) failed: ${cause?.message || cause}`)
  }
}

function argument(type, value) {
  if (type === FFIType.cstring || type === "cstring") {
    if (typeof value === "string") return Buffer.from(value + "\0", "utf8")
    if (Buffer.isBuffer(value) || value instanceof Uint8Array) return value
    if (value instanceof CString) return Buffer.from(value.value + "\0", "utf8")
    throw new TypeError("cstring argument must be a string or buffer")
  }
  if (type === FFIType.ptr || type === "ptr") {
    if (value === null || value === undefined) return null
    if (Buffer.isBuffer(value) || ArrayBuffer.isView(value) || value instanceof ArrayBuffer || typeof value === "number") return value
    throw new TypeError("ptr argument must be a Buffer, TypedArray, ArrayBuffer or null")
  }
  if (typeof value === "number" || typeof value === "bigint" || typeof value === "boolean") return Number(value)
  throw new TypeError(`Unsupported FFI argument type ${String(type)}`)
}

export function dlopen(filename, symbols) {
  if (!filename || typeof filename !== "string") throw new TypeError("dlopen expects a library path")
  const addon = loadAddon(filename)
  const exports = {}
  for (const [name, spec] of Object.entries(symbols || {})) {
    const fn = addon[name]
    if (typeof fn !== "function") throw new Error(`Missing symbol ${name} in ${filename}`)
    const args = Array.isArray(spec?.args) ? spec.args : []
    const returns = spec?.returns
    exports[name] = (...values) => {
      const converted = values.map((value, index) => argument(args[index], value))
      const result = fn(...converted)
      if (returns === FFIType.i32 || returns === "i32" || returns === FFIType.u32 || returns === "u32") return result | 0
      return result
    }
  }
  return { symbols: exports, close() {} }
}

export default { dlopen, ptr, FFIType, CString, read }
