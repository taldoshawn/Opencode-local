import fs from "node:fs"
import path from "node:path"
import { createHash, randomUUID } from "node:crypto"
import { currentEffort } from "./effort"

type Step = {
  id: string, command: string, after?: readonly string[],
  inputs?: readonly string[], criterion?: string, priority?: number, covers?: readonly string[],
  workdir?: string,
}
type Requirement = { id: string, description: string }
type State = "pending" | "running" | "passed" | "failed" | "interrupted" | "stale" | "unverified"
type Entry = {
  id: string, key: string, after: string[], state: State, exit?: number, at?: number,
  token?: string, owner?: string, revision?: string, inputs?: string[], criterion?: string, priority?: number, covers?: string[],
  workdir?: string,
}
type Journal = { id: string, root?: string, steps: Entry[], requirements?: Requirement[], goal?: string }
type CheckInput = { steps?: readonly Step[], replace?: string, requirements?: readonly Requirement[],
  goal?: string, supervise?: boolean }
type ShellResult = { exit?: number, signal?: string, killed?: string, timeout?: boolean }
const epoch = randomUUID()
const hash = (s: string) => createHash("sha256").update(s).digest("hex")
const ignored = new Set([".git", ".gradle", "node_modules", "build", "target"])
const maxEntries = 4096

function fingerprint(root: string, session: string) {
  const entries: string[] = []
  const thorough = currentEffort(undefined, session) === "thorough"
  const maxEntriesForEffort = thorough ? maxEntries * 2 : maxEntries
  let scanned = 0
  function scan(dir: string, depth = 0) {
    if (depth > 64 || fs.realpathSync(dir) !== dir) throw Error("Diretório de revisão mudou")
    const cursor = fs.opendirSync(dir)
    try {
      for (let child = cursor.readSync(); child; child = cursor.readSync()) {
        const file = path.join(dir, child.name)
        const stat = fs.lstatSync(file, { bigint: true })
        if (++scanned > maxEntriesForEffort) throw Error("Escopo excede o limite de revisão")
        if ((stat.isDirectory() || child.name === ".git") && ignored.has(child.name)) continue
        const relative = path.relative(root, file)
        entries.push(JSON.stringify([relative, stat.mode.toString(), stat.ino.toString(),
          ...(stat.isDirectory() ? [] : [stat.size, stat.mtimeNs, stat.ctimeNs].map(String))]))
        if (stat.isDirectory()) scan(file, depth + 1)
      }
    } finally { cursor.closeSync() }
  }
  try {
    if (root === path.parse(root).root || fs.realpathSync(root) !== root) return
    scan(root)
    return hash(entries.sort().join("\n"))
  } catch {
    return undefined
  }
}

function revisions(root: string, session: string) {
  const files = new Map<string, string | undefined>()
  let project: { value?: string } | undefined
  let remaining = 16 * 1024 * 1024
  let buffer: Buffer | undefined
  function fileRevision(relative: string) {
    if (files.has(relative)) return files.get(relative)
    let revision: string | undefined
    try {
      const absolute = path.join(root, relative)
      if (fs.realpathSync(absolute) !== absolute) throw Error("Caminho de verificação mudou")
      const fd = fs.openSync(absolute, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK)
      try {
        const statKey = (stat: fs.BigIntStats) => [stat.dev, stat.ino, stat.size, stat.mtimeNs, stat.ctimeNs].join(":")
        const start = fs.fstatSync(fd, { bigint: true })
        if (!start.isFile() || start.size > BigInt(remaining)) throw Error("Entrada fora do limite de verificação")
        const digest = createHash("sha256")
        let length = Number(start.size)
        buffer ??= Buffer.alloc(64 * 1024)
        while (length > 0) {
          const count = fs.readSync(fd, buffer, 0, Math.min(buffer.length, length), null)
          if (count === 0) throw Error("Entrada mudou durante a verificação")
          digest.update(buffer.subarray(0, count))
          length -= count
          remaining -= count
        }
        const current = fs.lstatSync(absolute, { bigint: true })
        if (statKey(start) !== statKey(current) || statKey(start) !== statKey(fs.fstatSync(fd, { bigint: true }))) {
          throw Error("Entrada mudou durante a verificação")
        }
        revision = hash(JSON.stringify([relative, start.mode.toString(), digest.digest("hex")]))
      } finally { fs.closeSync(fd) }
    } catch {
      revision = undefined
    }
    files.set(relative, revision)
    return revision
  }
  return (step: Entry) => {
    if (step.inputs === undefined) {
      project ??= { value: fingerprint(root, session) }
      return project.value
    }
    const values = step.inputs.map(fileRevision)
    return values.some(value => value === undefined) ? undefined : hash(JSON.stringify(values))
  }
}

function journal(session: string, stateHome: string) {
  const dir = path.join(stateHome, "oc-checks")
  const file = path.join(dir, hash(session) + ".json")
  function load(): Journal | undefined {
    try {
      if (fs.lstatSync(file).size > 65536) throw Error("Diário de verificações inválido")
      const data: Journal = JSON.parse(fs.readFileSync(file, "utf8"))
      for (const step of data.steps) {
        if ((step.state === "running" && step.owner !== epoch) || (step.state as string) === "background") {
          reset(step, "interrupted")
        }
      }
      return data
    } catch (error: any) {
      if (error.code !== "ENOENT") throw error
    }
  }
  function save(data: Journal) {
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
    const tmp = file + "." + randomUUID()
    const fd = fs.openSync(tmp, "wx", 0o600)
    try {
      try {
        const serialized = JSON.stringify(data)
        if (Buffer.byteLength(serialized) > 65536) throw Error("Plano excede o limite de armazenamento")
        fs.writeFileSync(fd, serialized)
        fs.fsyncSync(fd)
      }
      finally { fs.closeSync(fd) }
      fs.renameSync(tmp, file)
      const parent = fs.openSync(dir, fs.constants.O_RDONLY | fs.constants.O_DIRECTORY)
      try { fs.fsyncSync(parent) } finally { fs.closeSync(parent) }
    } finally { fs.rmSync(tmp, { force: true }) }
  }
  return { load, save }
}

function reset(step: Entry, state: State = "pending") {
  step.state = state
  delete step.token
  delete step.owner
  delete step.revision
}

function ready(plan: Journal, entry: Entry) {
  return entry.after.every(id => plan.steps.some(step => step.id === id && step.state === "passed"))
}

function refresh(plan: Journal, revision: (step: Entry) => string | undefined) {
  for (const step of plan.steps) {
    if (step.state !== "passed") continue
    if (!ready(plan, step)) {
      reset(step, "stale")
      continue
    }
    const value = revision(step)
    if (!value || !step.revision) reset(step, "unverified")
    else if (value !== step.revision) reset(step, "stale")
  }
}

function stepKey(command: string, workdir?: string) {
  return hash(workdir === undefined ? command : workdir + "\0" + command)
}

function normalizeWorkdir(value: string | undefined) {
  if (value === undefined || value === ".") return undefined
  if (!value || value.length > 160 || path.isAbsolute(value) || /[\x00-\x1f\\]/.test(value) ||
      value === "~" || value.startsWith("~/") ||
      value.split("/").some(part => part === "" || part === "." || part === "..")) {
    throw Error("Use um diretório relativo exato em workdir")
  }
  return value
}

export function shellWorkdir(root: string, cwd: string) {
  try {
    if (fs.realpathSync(root) !== root || fs.realpathSync(cwd) !== cwd) return
  } catch {
    return
  }
  const relative = path.relative(root, cwd)
  if (relative === "") return "."
  if (relative === ".." || relative.startsWith(".." + path.sep) || path.isAbsolute(relative)) return
  return relative.split(path.sep).join("/")
}

function linkedSteps(input: readonly Step[]) {
  if (input.length < 1 || input.length > 32) throw Error("Escolha de uma a 32 verificações")
  const keys = new Set<string>()
  const byID = new Map<string, Entry>()
  for (const { id, command, after = [], inputs, criterion, priority, covers, workdir: requestedWorkdir } of input) {
    const workdir = normalizeWorkdir(requestedWorkdir)
    const key = stepKey(command, workdir)
    if (!/^[a-zA-Z0-9_-]{1,48}$/.test(id) || byID.has(id) || keys.has(key) ||
        !command.trim() || command.length > 8192 || after.length > 32 ||
        (criterion !== undefined && (criterion.length > 160 || /[\x00-\x1f]/.test(criterion))) ||
        (priority !== undefined && (!Number.isInteger(priority) || priority < 0 || priority > 100))) {
      throw Error("Etapa inválida ou duplicada")
    }
    if (inputs && (inputs.length < 1 || inputs.length > 8 || inputs.some(file =>
      file.length > 160 || path.isAbsolute(file) || file.split("/").some(part =>
        part === "" || part === "." || part === "..") || /[\x00-\x1f*?\[\]\\]/.test(file)))) {
      throw Error("Use de um a oito caminhos relativos exatos em inputs")
    }
    if (covers && (covers.length > 32 || covers.some(id => !/^[a-zA-Z0-9_-]{1,48}$/.test(id)))) {
      throw Error("Identificadores de requisitos inválidos")
    }
    keys.add(key)
    byID.set(id, {
      id, key, after: [...new Set(after)].sort(), state: "pending",
      ...(inputs && { inputs: [...new Set(inputs)].sort() }),
      ...(criterion !== undefined && { criterion }),
      ...(priority !== undefined && { priority }),
      ...(covers !== undefined && { covers: [...new Set(covers)].sort() }),
      ...(workdir !== undefined && { workdir }),
    })
  }
  const sorted: Entry[] = []
  const visited = new Set<string>()
  const visiting = new Set<string>()
  function visit(id: string) {
    if (visited.has(id)) return
    const step = byID.get(id)
    if (!step || visiting.has(id)) throw Error("Dependência inexistente ou cíclica")
    visiting.add(id)
    for (const dependency of step.after) visit(dependency)
    visiting.delete(id)
    visited.add(id)
    sorted.push(step)
  }
  for (const id of byID.keys()) visit(id)
  return sorted
}

export function checkInputPaths(root: string, steps: readonly Step[]) {
  const inputs = linkedSteps(steps).flatMap(step => step.inputs ?? [])
  return [...new Set(inputs)].map(input => path.join(root, input))
}

function validateRequirements(input: readonly Requirement[], steps: readonly Entry[]) {
  if (input.length > 32) throw Error("Escolha no máximo 32 requisitos")
  const requirements = new Map<string, string>()
  for (const { id, description } of input) {
    if (!/^[a-zA-Z0-9_-]{1,48}$/.test(id) || requirements.has(id) ||
        !description.trim() || description.length > 320 || /[\x00-\x1f]/.test(description)) {
      throw Error("Requisito inválido ou duplicado")
    }
    requirements.set(id, description)
  }
  for (const step of steps) {
    if (step.covers?.some(id => !requirements.has(id))) throw Error("Etapa referencia requisito inexistente")
  }
  return [...requirements].map(([id, description]) => ({ id, description }))
}

function replan(previous: Journal, plan: Journal) {
  const oldRequirements = new Map(previous.requirements?.map(req => [req.id, req.description]))
  const newRequirements = new Map(plan.requirements?.map(req => [req.id, req.description]))
  const earlier = new Map(previous.steps.map(step => [step.id, step]))
  for (const step of plan.steps) {
    const old = earlier.get(step.id)
    if (!old || previous.root !== plan.root || previous.goal !== plan.goal || old.key !== step.key || old.workdir !== step.workdir || old.criterion !== step.criterion ||
        JSON.stringify([...old.after].sort()) !== JSON.stringify(step.after) ||
        JSON.stringify(old.inputs) !== JSON.stringify(step.inputs) ||
        JSON.stringify(old.covers) !== JSON.stringify(step.covers) ||
        step.covers?.some(id => oldRequirements.get(id) !== newRequirements.get(id)) || !ready(plan, step)) continue
    const { state, revision, at, exit, owner, token } = old
    Object.assign(step, { state, revision, at, exit, owner, token })
  }
  const retained = new Set(plan.steps.map(step => step.token))
  if (previous.steps.some(step => step.state === "running" && !retained.has(step.token))) {
    throw Error("O novo plano altera uma etapa em execução. Aguarde ou interrompa o comando primeiro.")
  }
}

export function checks(session: string, root: string, input: CheckInput) {
  const stateHome = process.env.XDG_STATE_HOME
  if (!stateHome) throw Error("Diretório de estado indisponível")
  const store = journal(session, stateHome)
  let plan = store.load()
  const revision = revisions(root, session)
  if (input.supervise === true) throw Error("Use o comando nativo /goal para supervisao; task_checks registra evidencias, nao inicia execucao.")
  if (plan?.root && plan.root !== root && !input.steps) {
    return JSON.stringify({ plan: plan.id, checksPassed: false, requirementsCovered: false, goalVerified: false,
      verificationStatus: "wrong-project", steps: [], requirements: [], next: [],
      evidenceNote: "O plano pertence a outro diretorio. Use replace para criar um plano neste projeto; nenhuma evidencia anterior foi alterada." })
  }
  if ((input.requirements !== undefined || input.goal !== undefined || input.supervise !== undefined) && !input.steps) {
    throw Error("Requisitos e supervisao exigem um plano de etapas")
  }
  if (input.goal !== undefined && (!input.goal.trim() || input.goal.length > 500 || /[\x00-\x1f]/.test(input.goal))) {
    throw Error("Objetivo invalido")
  }
  if (input.steps) {
    if (plan && input.replace !== plan.id) throw Error("Plano já existente. Consulte sem steps e use replace com o ID atual.")
    const steps = linkedSteps(input.steps)
    const requirements = validateRequirements(input.requirements ?? (plan?.root === root ? plan.requirements : undefined) ?? [], steps)
    const goal = input.goal ?? (plan?.root === root ? plan.goal : undefined)
    const replacement: Journal = { id: randomUUID(), root, steps, requirements, goal }
    if (plan) {
      refresh(plan, plan.root === root ? revision : () => undefined)
      replan(plan, replacement)
    }
    plan = replacement
  }
  if (plan) {
    refresh(plan, plan.root === root ? revision : () => undefined)
    store.save(plan)
  }
  const checksPassed = !!plan && plan.steps.every(step => step.state === "passed")
  const requirements = (plan?.requirements ?? []).map(requirement => {
    const linked = plan!.steps.filter(step => step.covers?.includes(requirement.id))
    return { ...requirement, checks: linked.map(step => step.id),
      state: linked.length === 0 ? "uncovered" : linked.every(step => step.state === "passed") ? "commands-passed" : "pending" }
  })
  const requirementsCovered = requirements.length > 0 && requirements.every(req => req.state === "commands-passed")
  return JSON.stringify({
    plan: plan?.id,
    goal: plan?.goal,
    checksPassed,
    requirements,
    requirementsCovered,
    verificationStatus: !plan ? "no-plan" : !checksPassed ? "checks-incomplete" :
      requirements.length && !requirementsCovered ? "coverage-incomplete" : "commands-passed",
    goalVerified: false,
    evidenceNote: "Exit codes and revisions are command evidence only. Review the actual results against the user's requirements; declared coverage does not prove correctness.",
    scope: "SHA-256 das entradas declaradas. Sem entradas, usa metadados do projeto e exclui .git, .gradle, node_modules, build e target. Links não são seguidos. O código de saída só verifica o comando registrado.",
    next: plan?.steps.filter(step => !["passed", "running"].includes(step.state) && ready(plan, step))
      .sort((left, right) => (right.priority ?? 0) - (left.priority ?? 0)).map(step => step.id) ?? [],
    steps: plan?.steps.map(step => ({
      id: step.id, after: step.after, state: step.state, ready: ready(plan!, step), exit: step.exit, at: step.at,
      inputs: step.inputs, criterion: step.criterion, priority: step.priority, covers: step.covers, workdir: step.workdir,
    })) ?? [],
  })
}

export function beginShell(session: string, root: string, command: string, workdir = ".") {
  const stateHome = process.env.XDG_STATE_HOME
  if (!stateHome) return
  const store = journal(session, stateHome)
  const plan = store.load()
  if (!plan) return
  const directory = workdir === "." ? undefined : workdir
  const step = plan.steps.find(step => step.key === stepKey(command, directory))
  if (!step) return
  if (plan.root && plan.root !== root) throw Error("Plano pertence a outro diretório. Substitua o plano antes de executar.")
  plan.root ??= root
  const atStart = revisions(root, session)
  refresh(plan, atStart)
  const before = atStart(step)
  if (!ready(plan, step)) {
    store.save(plan)
    throw Error("Dependências pendentes. Consulte task_checks antes de executar esta etapa.")
  }
  if (step.state === "running") throw Error("Esta verificação já está em execução.")
  const affected = new Set([step.id])
  for (const other of plan.steps) {
    if (!other.after.some(id => affected.has(id))) continue
    if (other.state === "running") throw Error("Uma verificação dependente ainda está em execução.")
    reset(other)
    affected.add(other.id)
  }
  reset(step, "running")
  delete step.at
  delete step.exit
  const token = randomUUID()
  step.token = token
  step.owner = epoch
  store.save(plan)
  return (output?: ShellResult) => {
    const current = store.load()
    const active = current?.steps.find(step => step.token === token)
    if (!current || !active) return
    const atExit = revisions(root, session)
    refresh(current, atExit)
    const revision = atExit(active)
    const success = output?.exit === 0 && !output.signal && !output.killed && !output.timeout
    reset(active, !output ? "interrupted" : !success ? "failed"
      : !ready(current, active) ? "stale"
      : !before || !revision ? "unverified" : before !== revision ? "stale" : "passed")
    active.revision = active.state === "passed" ? revision : undefined
    active.exit = output?.exit
    active.at = Date.now()
    store.save(current)
  }
}

const runningChecks = new Map<string, NonNullable<ReturnType<typeof beginShell>>>()

export function trackShell(id: string, finish: ReturnType<typeof beginShell>) {
  if (finish) runningChecks.set(id, finish)
}

export function finishShell(id: string, output?: ShellResult) {
  const finish = runningChecks.get(id)
  runningChecks.delete(id)
  try { finish?.(output) } catch { console.error("Falha ao atualizar verificações") }
}
