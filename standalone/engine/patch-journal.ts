import fs from "node:fs"
import path from "node:path"
import { createHash, randomUUID } from "node:crypto"
import { safeWrite } from "./guard"

const limit = 8 * 1024 * 1024
const retained = 16
const owner = randomUUID()
const activeRestores = new Set<string>()
const idPattern = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/
const sha = (bytes: string | Uint8Array) => createHash("sha256").update(bytes).digest("hex")

type FileRevision = { key: string, hash: string, mode: number } | null
type Entry = {
  file: string
  original: FileRevision
  published: FileRevision
  pending: boolean
  touched: boolean
  restoredRevision?: FileRevision
}
type Record = {
  owner: string
  session: string
  created: number
  state: "applying" | "committed" | "recovery" | "restored" | "conflict"
  files: Entry[]
}

function within(root: string, file: string) {
  const relative = path.relative(root, file)
  return relative.length > 0 && !path.isAbsolute(relative) && relative !== ".." && !relative.startsWith("../")
}

function verifyPath(root: string, file: string) {
  if (!within(root, file) || fs.realpathSync(root) !== root) throw Error("Caminho fora da revisão local")
  for (let dir = path.dirname(file); dir !== root; dir = path.dirname(dir)) {
    try {
      if (!fs.lstatSync(dir).isDirectory()) throw Error("Diretório da transação foi substituído")
    } catch (error: any) {
      if (error.code !== "ENOENT") throw error
    }
  }
}

function revision(root: string, file: string): FileRevision {
  verifyPath(root, file)
  try {
    const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK)
    try {
      const statKey = (stat: fs.BigIntStats) => [stat.dev, stat.ino, stat.size, stat.mtimeNs, stat.ctimeNs].join(":")
      const stat = fs.fstatSync(fd, { bigint: true })
      if (!stat.isFile() || stat.nlink !== 1n || stat.size > BigInt(limit)) throw Error("Arquivo inadequado para recuperação")
      const bytes = Buffer.alloc(Number(stat.size))
      let offset = 0
      while (offset < bytes.length) {
        const count = fs.readSync(fd, bytes, offset, bytes.length - offset, offset)
        if (count === 0) throw Error("Arquivo mudou durante a leitura")
        offset += count
      }
      const key = statKey(stat)
      if (key !== statKey(fs.fstatSync(fd, { bigint: true })) ||
          key !== statKey(fs.lstatSync(file, { bigint: true }))) throw Error("Arquivo mudou durante a leitura")
      return { key, hash: sha(bytes), mode: Number(stat.mode & 0o777n) }
    } finally { fs.closeSync(fd) }
  } catch (error: any) {
    if (error.code === "ENOENT") return null
    throw error
  }
}

function same(left: FileRevision, right: FileRevision) {
  return left?.key === right?.key && left?.hash === right?.hash && left?.mode === right?.mode
}

function store(root: string) {
  const state = process.env.XDG_STATE_HOME
  if (!state) throw Error("Armazenamento de recuperação indisponível")
  const directory = path.join(state, "oc-patches", sha(root))
  const file = (id: string) => {
    if (!idPattern.test(id)) throw Error("Identificador de transação inválido")
    return path.join(directory, id + ".json")
  }
  function readPrivate(location: string, maximum: number): unknown {
    const stat = fs.lstatSync(location)
    if (!stat.isFile() || stat.nlink !== 1 || stat.size > maximum) throw Error("Diário de patch inválido")
    return JSON.parse(fs.readFileSync(location, "utf8"))
  }
  function read(id: string): Record {
    const record = readPrivate(file(id), 65536) as Record
    if (!Array.isArray(record.files) || record.files.length > 64 ||
        record.files.some(entry => !within(root, path.resolve(root, entry.file)) || path.isAbsolute(entry.file))) {
      throw Error("Diário de patch inválido")
    }
    return record
  }
  function atomic(location: string, contents: string) {
    fs.mkdirSync(directory, { recursive: true, mode: 0o700 })
    const tmp = location + "." + randomUUID()
    try {
      const fd = fs.openSync(tmp, "wx", 0o600)
      try { fs.writeFileSync(fd, contents); fs.fsyncSync(fd) }
      finally { fs.closeSync(fd) }
      fs.renameSync(tmp, location)
      const parent = fs.openSync(directory, fs.constants.O_RDONLY | fs.constants.O_DIRECTORY)
      try { fs.fsyncSync(parent) } finally { fs.closeSync(parent) }
    } finally { fs.rmSync(tmp, { force: true }) }
  }
  function write(id: string, record: Record) {
    const data = JSON.stringify(record)
    if (Buffer.byteLength(data) > 65536) throw Error("Metadados da transação excedem 64 KiB")
    atomic(file(id), data)
  }
  function keep(id: string, snapshots: (string | null)[]) {
    atomic(file(id) + ".snapshot", JSON.stringify(snapshots))
  }
  function snapshots(id: string) {
    const data = readPrivate(file(id) + ".snapshot", limit + 1024)
    if (!Array.isArray(data) || data.some(entry => entry !== null && typeof entry !== "string")) {
      throw Error("Snapshot da transação inválido")
    }
    return data as (string | null)[]
  }
  function list() {
    if (!fs.existsSync(directory)) return []
    return fs.readdirSync(directory)
      .filter(name => name.endsWith(".json") && idPattern.test(name.slice(0, -5)))
      .map(name => name.slice(0, -5))
      .map(id => {
        const record = read(id)
        return {
          id, session: record.session, created: record.created, files: record.files.length,
          state: record.state === "applying" && record.owner !== owner ? "interrupted" : record.state,
        }
      })
      .sort((a, b) => b.created - a.created)
  }
  function makeRoom() {
    const existing = list()
    if (fs.existsSync(directory)) {
      const saved = new Set(existing.map(record => record.id))
      for (const name of fs.readdirSync(directory)) {
        const match = /^(.+)\.json\.snapshot$/.exec(name)
        if (!match || !idPattern.test(match[1]) || saved.has(match[1])) continue
        const location = path.join(directory, name)
        const stat = fs.lstatSync(location)
        if (stat.isFile() && Date.now() - stat.mtimeMs > 60 * 60 * 1000) fs.unlinkSync(location)
      }
    }
    let count = existing.length
    for (const { id, state } of existing.slice().reverse()) {
      if (count < retained) break
      if (state === "committed" || state === "restored" || state === "conflict") {
        fs.unlinkSync(file(id))
        fs.rmSync(file(id) + ".snapshot", { force: true })
        count--
      }
    }
    return count < retained
  }
  return { read, write, keep, snapshots, list, makeRoom }
}

export function startPatch(root: string, session: string, snapshots: { file: string, content: string | null }[],
  writes: { file: string, content: string | null }[]) {
  if (root === path.parse(root).root || snapshots.some(entry => !within(root, entry.file))) return
  if (!process.env.XDG_STATE_HOME) throw Error("Armazenamento de recuperação indisponível; nenhuma edição iniciada")
  if (snapshots.length > 64 || snapshots.reduce((bytes, entry) => bytes + Buffer.byteLength(JSON.stringify(entry.content)), 0) > limit) {
    throw Error("Checkpoint excede os limites; divida a edição antes de continuar")
  }
  const files = snapshots.map(({ file, content }) => {
    const original = revision(root, file)
    if (original?.hash !== (content === null ? undefined : sha(content))) throw Error("Revisão alterada antes do patch")
    return { file: path.relative(root, file), original, published: original, pending: false, touched: false }
  })
  for (const { file, content } of writes) {
    if (!within(root, file)) throw Error("Destino fora do projeto")
    if (content !== null && Buffer.byteLength(content) > limit) throw Error("Destino excede o limite do checkpoint")
  }
  const journal = store(root)
  if (!journal.makeRoom()) throw Error("Diário de recuperação cheio de transações pendentes; resolva-as antes de editar")
  const id = randomUUID()
  const record: Record = { owner, session, created: Date.now(), state: "applying", files }
  journal.keep(id, snapshots.map(entry => entry.content))
  journal.write(id, record)
  function find(file: string) {
    const entry = files.find(item => item.file === path.relative(root, file))
    if (!entry) throw Error("Destino não consta na transação")
    return entry
  }
  return {
    id,
    begin(file: string) {
      const entry = find(file)
      if (!same(revision(root, file), entry.published)) throw Error("Arquivo alterado durante o patch: " + entry.file)
      entry.pending = true
      journal.write(id, record)
    },
    finish(file: string, content: string | null) {
      const entry = find(file)
      const current = revision(root, file)
      if (current?.hash !== (content === null ? undefined : sha(content))) throw Error("Conteúdo publicado diverge: " + entry.file)
      entry.published = current
      entry.pending = false
      entry.touched = true
      journal.write(id, record)
    },
    settle(ok: boolean) {
      record.state = ok ? "committed" : "recovery"
      journal.write(id, record)
    },
  }
}

export function listPatches(root: string) {
  return store(root).list()
}

function targets(record: Record, selected?: readonly string[]) {
  if (record.state === "applying" && record.owner === owner) throw Error("O patch ainda está ativo")
  const selection = selected === undefined ? undefined : new Set(selected)
  if (selection && (selection.size === 0 || selection.size > 64 ||
      [...selection].some(file => !record.files.some(entry => entry.file === file)))) {
    throw Error("Selecione caminhos exatos do checkpoint")
  }
  return record.files.filter(entry => (entry.touched || entry.pending) && (!selection || selection.has(entry.file)))
}

export function patchPaths(root: string, id: string, selected?: readonly string[]) {
  return targets(store(root).read(id), selected).map(entry => path.join(root, entry.file))
}

export async function restorePatch(root: string, id: string, selected?: readonly string[]) {
  const key = path.join(root, id)
  if (activeRestores.has(key)) throw Error("O checkpoint já está sendo restaurado")
  activeRestores.add(key)
  try { return await restoreFiles(root, id, selected) }
  finally { activeRestores.delete(key) }
}

async function restoreFiles(root: string, id: string, selected?: readonly string[]) {
  const journal = store(root)
  const record = journal.read(id)
  const chosen = new Set(targets(record, selected))
  const originalState = record.state
  const contents = journal.snapshots(id)
  const entries = record.files.flatMap((entry, index) => chosen.has(entry) ? [{ entry, before: contents[index] }] : []).reverse()
  if (contents.length !== record.files.length ||
      entries.some(({ entry, before }) => (before === null ? undefined : sha(before)) !== entry.original?.hash)) {
    throw Error("Integridade do snapshot da transação não confirmada")
  }
  // A later, completed restoration may have recreated exactly the publication
  // of an older checkpoint with a new inode/timestamps. Trust only the exact
  // revision recorded by that restoration, never content equality alone.
  const receipts = journal.list().filter(item => item.id !== id && item.created >= record.created &&
    item.state !== "applying" && item.state !== "interrupted").map(item => journal.read(item.id))
  function matches(entry: Entry, current: FileRevision) {
    if (same(current, entry.published)) return true
    if (entry.pending || !entry.touched || current === null || entry.published === null) return false
    if (current.hash !== entry.published.hash || current.mode !== entry.published.mode) return false
    const seen = new Set<string>()
    const queue = [entry.published]
    for (let from = queue.shift(); from; from = queue.shift()) {
      if (seen.has(from.key)) continue
      seen.add(from.key)
      if (same(from, current)) return true
      for (const later of receipts) for (const saved of later.files) {
        if (saved.file === entry.file && !saved.pending && !saved.touched &&
            saved.restoredRevision && same(saved.original, from) &&
            saved.restoredRevision.hash === from.hash && saved.restoredRevision.mode === from.mode &&
            !seen.has(saved.restoredRevision.key)) queue.push(saved.restoredRevision)
      }
    }
    return false
  }
  const conflicts = entries.filter(({ entry }) => !matches(entry, revision(root, path.join(root, entry.file))))
  if (conflicts.length) {
    record.state = "conflict"
    journal.write(id, record)
    return { id, restored: [], conflicts: conflicts.map(({ entry }) => entry.file) }
  }
  const restored: string[] = []
  for (const { entry, before } of entries) {
    const file = path.join(root, entry.file)
    const current = revision(root, file)
    if (!matches(entry, current)) {
      record.state = "conflict"
      journal.write(id, record)
      return { id, restored, conflicts: [entry.file] }
    }
    if (entry.touched) {
      entry.pending = true
      record.state = "recovery"
      journal.write(id, record)
      if (before === null) {
        if (current !== null) fs.unlinkSync(file)
      } else {
        await safeWrite(file, Buffer.from(before), { expectedRevision: current?.key ?? null, restoreMode: entry.original?.mode })
      }
      const after = revision(root, file)
      if (after?.hash !== entry.original?.hash || after?.mode !== entry.original?.mode) throw Error("Restauro não confirmado: " + entry.file)
      entry.restoredRevision = after
      restored.push(entry.file)
    }
    entry.pending = false
    entry.touched = false
    journal.write(id, record)
  }
  record.state = record.files.some(entry => entry.touched || entry.pending) ? originalState : "restored"
  journal.write(id, record)
  return { id, restored, conflicts: [] }
}
