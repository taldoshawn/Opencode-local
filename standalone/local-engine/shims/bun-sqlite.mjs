// bun:sqlite over node:sqlite for the Node 24 ARM32 engine.
import { DatabaseSync } from "node:sqlite"

export const constants = Object.freeze({
  SQLITE_OK: 0,
  SQLITE_ERROR: 1,
  SQLITE_INTERNAL: 2,
  SQLITE_PERM: 3,
  SQLITE_ABORT: 4,
  SQLITE_BUSY: 5,
  SQLITE_LOCKED: 6,
  SQLITE_NOMEM: 7,
  SQLITE_READONLY: 8,
  SQLITE_INTERRUPT: 9,
  SQLITE_IOERR: 10,
  SQLITE_CORRUPT: 11,
  SQLITE_NOTFOUND: 12,
  SQLITE_FULL: 13,
  SQLITE_CANTOPEN: 14,
  SQLITE_PROTOCOL: 15,
  SQLITE_EMPTY: 16,
  SQLITE_SCHEMA: 17,
  SQLITE_TOOBIG: 18,
  SQLITE_CONSTRAINT: 19,
  SQLITE_MISMATCH: 20,
  SQLITE_MISUSE: 21,
  SQLITE_NOLFS: 22,
  SQLITE_AUTH: 23,
  SQLITE_FORMAT: 24,
  SQLITE_RANGE: 25,
  SQLITE_NOTADB: 26,
  SQLITE_OPEN_READONLY: 0x00000001,
  SQLITE_OPEN_READWRITE: 0x00000002,
  SQLITE_OPEN_CREATE: 0x00000004,
  SQLITE_OPEN_DELETEONCLOSE: 0x00000008,
  SQLITE_OPEN_EXCLUSIVE: 0x00000010,
  SQLITE_OPEN_AUTOPROXY: 0x00000020,
  SQLITE_OPEN_URI: 0x00000040,
  SQLITE_OPEN_MEMORY: 0x00000080,
  SQLITE_OPEN_MAIN_DB: 0x00000100,
  SQLITE_OPEN_TEMP_DB: 0x00000200,
  SQLITE_OPEN_TRANSIENT_DB: 0x00000400,
  SQLITE_OPEN_NOMUTEX: 0x00008000,
  SQLITE_OPEN_FULLMUTEX: 0x00010000,
  SQLITE_OPEN_SHAREDCACHE: 0x00020000,
  SQLITE_OPEN_PRIVATECACHE: 0x00040000,
  SQLITE_OPEN_WAL: 0x00080000,
  SQLITE_CONSTRAINT_CHECK: 275,
  SQLITE_CONSTRAINT_COMMITHOOK: 531,
  SQLITE_CONSTRAINT_FOREIGNKEY: 787,
  SQLITE_CONSTRAINT_FUNCTION: 1043,
  SQLITE_CONSTRAINT_NOTNULL: 1299,
  SQLITE_CONSTRAINT_PRIMARYKEY: 1555,
  SQLITE_CONSTRAINT_TRIGGER: 1811,
  SQLITE_CONSTRAINT_UNIQUE: 2067,
  SQLITE_CONSTRAINT_VTAB: 2323,
  SQLITE_CONSTRAINT_ROWID: 2579,
  SQLITE_CONSTRAINT_DATATYPE: 3091,
  SQLITE_BUSY_RECOVERY: 261,
  SQLITE_BUSY_SNAPSHOT: 517,
  SQLITE_BUSY_TIMEOUT: 773,
  SQLITE_LOCKED_SHAREDCACHE: 262,
  SQLITE_READONLY_RECOVERY: 264,
  SQLITE_READONLY_CANTLOCK: 520,
  SQLITE_READONLY_ROLLBACK: 776,
  SQLITE_READONLY_DBMOVED: 1032,
  SQLITE_READONLY_CANTINIT: 1288,
  SQLITE_IOERR_READ: 266,
  SQLITE_IOERR_WRITE: 778,
  SQLITE_IOERR_FSYNC: 1034,
  SQLITE_IOERR_TRUNCATE: 1546,
  SQLITE_IOERR_FSTAT: 1802,
  SQLITE_IOERR_NOMEM: 12 | (2 << 8),
})

const codeNames = new Map()
for (const [name, value] of Object.entries(constants)) {
  if (!name.startsWith("SQLITE_") || typeof value !== "number") continue
  if (/^SQLITE_OPEN_|^SQLITE_CHANGESET_/.test(name)) continue
  const previous = codeNames.get(value)
  if (!previous || name.length > previous.length) codeNames.set(value, name)
}
codeNames.set(1, "SQLITE_ERROR")

export class SQLiteError extends Error {
  constructor(message, code, errno) {
    super(message)
    this.name = "SQLiteError"
    this.code = code
    this.errno = errno
  }
}

function wrap(cause) {
  if (cause instanceof SQLiteError) return cause
  const errcode = typeof cause?.errcode === "number"
    ? cause.errcode
    : typeof cause?.errno === "number"
      ? cause.errno
      : 1
  const code = codeNames.get(errcode) || codeNames.get(errcode & 0xff) || "SQLITE_ERROR"
  const error = new SQLiteError(String(cause?.message ?? cause), code, errcode)
  error.cause = cause
  return error
}

function normalizeParams(params) {
  if (params.length === 1 && params[0] && typeof params[0] === "object" && !Array.isArray(params[0]) &&
      !(params[0] instanceof Uint8Array) && !(params[0] instanceof ArrayBuffer)) {
    const named = params[0]
    const out = {}
    for (const [key, value] of Object.entries(named)) out[key] = typeof value === "boolean" ? (value ? 1 : 0) : value
    return [out]
  }
  return params.map((value) => (typeof value === "boolean" ? (value ? 1 : 0) : value))
}

class Statement {
  constructor(db, sql) {
    this.#db = db
    this.#sql = sql
    this.node = null
    this.bigint = false
  }
  #db
  #sql
  #open() {
    if (!this.node) {
      try {
        this.node = this.#db.raw.prepare(this.#sql)
        if (this.bigint) this.node.setReadBigInts(true)
      } catch (cause) {
        throw wrap(cause)
      }
    }
    return this.node
  }
  safeIntegers(value) {
    const on = !!value
    if (on !== this.bigint) {
      if (this.node) {
        try {
          this.node.setReadBigInts(on)
        } catch (cause) {
          throw wrap(cause)
        }
      }
      this.bigint = on
    }
    return this
  }
  #arrays(node, on) {
    if (typeof node.setReturnArrays === "function") node.setReturnArrays(on)
  }
  #call(kind, params) {
    const node = this.#open()
    const args = normalizeParams(params)
    try {
      if (kind === "values") {
        this.#arrays(node, true)
        try {
          return node.all(...args)
        } finally {
          this.#arrays(node, false)
        }
      }
      if (kind === "all") {
        this.#arrays(node, false)
        return node.all(...args)
      }
      if (kind === "get") {
        this.#arrays(node, false)
        const row = node.get(...args)
        return row === undefined ? null : row
      }
      if (kind === "run") {
        const result = node.run(...args)
        return { changes: Number(result.changes), lastInsertRowid: typeof result.lastInsertRowid === "bigint" ? result.lastInsertRowid : Number(result.lastInsertRowid) }
      }
      throw new TypeError(`Unknown statement call ${kind}`)
    } catch (cause) {
      throw wrap(cause)
    }
  }
  all(...params) {
    return this.#call("all", params)
  }
  get(...params) {
    return this.#call("get", params)
  }
  values(...params) {
    return this.#call("values", params)
  }
  run(...params) {
    return this.#call("run", params)
  }
  iterate(...params) {
    const rows = this.#call("all", params)
    return rows[Symbol.iterator]()
  }
  [Symbol.iterator]() {
    return this.iterate()
  }
  get columnNames() {
    try {
      const node = this.#open()
      return typeof node.columns === "function" ? node.columns().map((column) => column.name) : []
    } catch (cause) {
      throw wrap(cause)
    }
  }
  get paramsCount() {
    try {
      const node = this.#open()
      return typeof node.columns === "function" ? -1 : -1
    } catch {
      return -1
    }
  }
  toString() {
    return this.#sql
  }
}

export class Database {
  #cache = new Map()
  #filename
  raw = null

  constructor(filename, options) {
    const nodeOptions = { open: true, allowExtension: true, enableForeignKeyConstraints: true }
    if (typeof options === "number") {
      const flags = options | 0
      if ((flags & constants.SQLITE_OPEN_READONLY) && !(flags & constants.SQLITE_OPEN_READWRITE)) nodeOptions.readOnly = true
    } else if (options && typeof options === "object") {
      const readonly = options.readonly !== undefined ? options.readonly : options.readOnly
      if (readonly !== undefined) nodeOptions.readOnly = !!readonly
      if (typeof options.timeout === "number" && Number.isFinite(options.timeout) && options.timeout >= 0) nodeOptions.timeout = options.timeout
    }
    this.#filename = String(filename)
    try {
      this.raw = new DatabaseSync(this.#filename, nodeOptions)
    } catch (cause) {
      throw wrap(cause)
    }
  }

  get filename() {
    return this.#filename
  }

  get inTransaction() {
    try {
      return !!this.raw.isTransaction
    } catch (cause) {
      throw wrap(cause)
    }
  }

  query(sql) {
    let statement = this.#cache.get(sql)
    if (!statement) {
      if (this.#cache.size >= 256) this.#cache.delete(this.#cache.keys().next().value)
      statement = new Statement(this, sql)
      this.#cache.set(sql, statement)
    }
    return statement
  }

  prepare(sql) {
    return this.query(sql)
  }

  run(sql, ...params) {
    try {
      if (params.length === 0) {
        this.raw.exec(sql)
        return { changes: 0, lastInsertRowid: 0 }
      }
      return this.query(sql).run(...params)
    } catch (cause) {
      throw wrap(cause)
    }
  }

  exec(sql) {
    try {
      this.raw.exec(sql)
      return this
    } catch (cause) {
      throw wrap(cause)
    }
  }

  close() {
    try {
      this.#cache.clear()
      this.raw.close()
    } catch (cause) {
      throw wrap(cause)
    }
  }

  serialize(options) {
    try {
      const bytes = this.raw.serialize(options)
      return bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes)
    } catch (cause) {
      throw wrap(cause)
    }
  }

  loadExtension(path) {
    try {
      this.raw.loadExtension(path)
      return this
    } catch (cause) {
      throw wrap(cause)
    }
  }

  function() {
    throw new SQLiteError("Database.function is not implemented in the Node shim", "SQLITE_MISUSE", 21)
  }

  aggregate() {
    throw new SQLiteError("Database.aggregate is not implemented in the Node shim", "SQLITE_MISUSE", 21)
  }
}

export default { Database, SQLiteError, constants }
