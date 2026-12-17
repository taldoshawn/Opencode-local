// Fail the build on upstream drift instead of silently omitting a guard.
export function patch(file: string, source: string) {
  function replace(anchor: string, next: string) {
    if (source.split(anchor).length !== 2) throw Error("Android port: unexpected "+file+" near "+anchor)
    source = source.replace(anchor, () => next)
  }
  function importAdapter(module: string, values: string) {
    source = `import { ${values} } from ${JSON.stringify(import.meta.dir + "/" + module + ".ts")}\n` + source
  }
  if (file.endsWith("/session/model-request.ts")) {
    importAdapter("managed-device", "managedDevice")
    importAdapter("communication", "communicationReminder")
    replace("          system: input.system,", `          system: managedDevice() && kind === "primary" && session.parentID === undefined
            ? (() => { const notice = communicationReminder(input.messages)
                return notice ? [...input.system, SystemPart.make(notice)] : input.system })()
            : input.system,`)
  } else if (file.endsWith("/session/runner/retry.ts")) {
    replace("delay: normalized }", `delay: input.cause.reason._tag === "RateLimit" || input.cause.reason._tag === "ProviderInternal"
          ? Math.max(normalized, next.delay) : normalized }`)
  } else if (file.endsWith("/model-retry.ts")) {
    replace("      const now = yield* Clock.currentTimeMillis", `      if (input.cause.reason._tag === "QuotaExceeded") return undefined
      if ((input.cause.reason._tag === "RateLimit" || input.cause.reason._tag === "ProviderInternal") &&
          (input.cause.reason.retryAfterMs ?? 0) > 900000) return undefined
      const now = yield* Clock.currentTimeMillis`)
  } else if (file.endsWith("/session/compaction.ts")) {
    replace("- Preserve exact file paths, symbols, commands, error strings, URLs, and identifiers.", `- Preserve exact file paths, symbols, commands, error strings, URLs, and identifiers.
- Preserve the user's response language and any explicit language change, scope boundaries, critical acceptance criteria and permissions after compaction.
- Record changed files, actual test results and pending verification. A passing command alone is not proof of the objective.
- Preserve provider quota pauses and Retry-After deadlines. Do not replay completed tools or resume a paused task by changing network identity.`)
  } else if (file.endsWith("/plugin/provider/openrouter.ts")) {
    importAdapter("managed-device", "managedDevice")
    importAdapter("openrouter-catalog", "openRouterCatalog, openRouterRefresh")
    source = 'import { Money } from "@opencode/schema/money"\n' + source
    replace("      initial: undefined as ReadonlySet<string> | undefined,", `      initial: undefined as ReturnType<typeof openRouterCatalog> | undefined,
      interval: managedDevice() ? openRouterRefresh : undefined,`)
    replace("      const allowed = discovered.current\n      if (!allowed) return", `      const catalog = discovered.current
      if (!catalog) return
      const allowed = new Set(catalog.ids)
      if (managedDevice() && models.provider.get(Provider.ID.openrouter)?.provider.package === openrouterPackage) {
        for (const { id, name, capabilities, limit, released, cost } of catalog.models) {
          if (models.get(Provider.ID.openrouter, id)) continue
          models.update(Provider.ID.openrouter, id, (model) => {
            model.type = "chat"
            model.name = name
            model.capabilities = structuredClone(capabilities)
            model.time = { released }
            model.limit = { ...limit }
            model.cost = cost ? [{
              input: Money.USDPerMillionTokens.make(cost.input),
              output: Money.USDPerMillionTokens.make(cost.output),
              cache: {
                read: Money.USDPerMillionTokens.make(cost.read),
                write: Money.USDPerMillionTokens.make(cost.write),
              },
            }] : []
          })
        }
      }`)
    replace(`      // Decode each item tolerantly so one malformed entry cannot discard the whole list.
      Effect.map(
        (response): ReadonlySet<string> =>
          new Set(
            response.data.flatMap((raw) => {
              const model = Option.getOrUndefined(decodeUserModel(raw))
              return model ? [model.id] : []
            }),
          ),
      ),`, "      Effect.map((response) => openRouterCatalog(response.data)),")
    replace('const decodeUserModel = Schema.decodeUnknownOption(Schema.Struct({ id: Schema.NonEmptyString }))\n', '')
  } else if (file.endsWith("/schema/src/job.ts")) {
    replace('"video", "codemode"]).annotate', '"video", "codemode", "android_wait"]).annotate')
    replace("export const Info = Schema.Union([Shell, Subagent, Image, Video, CodeMode])", `export const AndroidWait = Schema.Struct({ kind: Schema.tag("android_wait"), ...Base,
  tool: Schema.Literals(["github_action_wait", "apklint_wait"]),
}).annotate({ identifier: "Job.AndroidWait" })

export const Info = Schema.Union([Shell, Subagent, Image, Video, CodeMode, AndroidWait])`)
  } else if (file.endsWith("/job/recovery.ts")) {
    replace("export const OutstandingItem = Schema.Union([", `const AndroidWait = Schema.Struct({
  kind: Schema.Literal("android_wait"), sessionID: SessionSchema.ID,
  tool: Schema.Literals(["github_action_wait", "apklint_wait"]), target: Schema.String,
})
export const OutstandingItem = Schema.Union([
  AndroidWait,`)
    replace("export const RecoverySchema = Schema.Union([", `export const RecoverySchema = Schema.Union([
  Schema.Struct({ ...AndroidWait.fields, agent: Agent.ID, messageID: SessionMessage.ID,
    callID: Tool.CallID, deadline: Schema.Finite }),`)
  } else if (file.endsWith("/core/src/job.ts")) {
    replace('if (recovery.kind === "codemode") return "Code Mode script"', `if (recovery.kind === "codemode") return "Code Mode script"
  if (recovery.kind === "android_wait") return recovery.tool === "github_action_wait" ? "GitHub Actions" : "APKLint"`)
  } else if (file.endsWith("/job/list.ts")) {
    replace('  if (recovery.kind === "codemode")', `  if (recovery.kind === "android_wait") return {
    kind: "android_wait", id: input.id, sessionID: recovery.sessionID, status: input.status, time,
    ...(title !== undefined ? { title } : {}), tool: recovery.tool,
  }
  if (recovery.kind === "codemode")`)
  } else if (file.endsWith("/session/background.ts")) {
    replace('    if (recovery.kind === "codemode") return recovery', `    if (recovery.kind === "codemode") return recovery
    if (recovery.kind === "android_wait") return { kind: "android_wait", sessionID: recovery.sessionID, tool: recovery.tool, target: recovery.target }`)
  } else if (file.endsWith("/session/compaction-background.ts")) {
    replace('          if (recovery.kind === "video")', `          if (recovery.kind === "android_wait") return [{ kind: "android_wait", sessionID: recovery.sessionID, tool: recovery.tool, target: recovery.target }]
          if (recovery.kind === "video")`)
  } else if (file.endsWith("/session/subagent-completion.ts")) {
    replace('  if (item.kind === "video")', `  if (item.kind === "android_wait") return "- " + item.tool + " (" + clean(item.target) + location + ")"
  if (item.kind === "video")`)
  } else if (file.endsWith("/tool/mcp.ts")) {
    importAdapter("managed-device", "managedDevice, androidWait")
    importAdapter("screen-scope", "screenScope")
    replace("args: (input ?? {}) as Record<string, unknown>,", `args: managedDevice() && tool.server === "android_device" && tool.name.startsWith("screen_")
                          ? screenScope(input, context.sessionID) : (input ?? {}) as Record<string, unknown>,`)
    replace(".callTool({ server: tool.server, name: tool.name, args: input.args, sessionID: input.sessionID })", `.callTool({ server: tool.server, name: tool.name,
            args: managedDevice() && tool.server === "android_device" && tool.name.startsWith("screen_")
              ? screenScope(input.args, input.sessionID) : input.args, sessionID: input.sessionID })`)
    importAdapter("android-wait-job", "startAndroidWait")
    replace("                    const result = yield* mcp\n", `                    if (managedDevice() && tool.server === "android_device" && !context.automation && !context.codemode &&
                        (tool.name === "github_action_wait" || tool.name === "apklint_wait")) {
                      const waiting = androidWait(tool.name, input)
                      if (!waiting) return yield* new ToolFailure({ message: "Expected a canonical Actions run URL or an APKLint UUID." })
                      const observing = startAndroidWait(waiting, context)
                      if (!observing) return yield* new ToolFailure({ message: "Android wait services are unavailable." })
                      return yield* observing
                    }
                    const result = yield* mcp\n`)
  } else if (file.endsWith("/plugin/goal.ts")) {
    // Keep the upstream goal lifecycle, budgets, watchdog, and approval policy.
    // A managed Android observation wakes its own session when it settles.
    replace('(work.kind === "subagent" || work.kind === "image" || work.kind === "video" || work.kind === "codemode") &&',
      '(work.kind === "subagent" || work.kind === "image" || work.kind === "video" || work.kind === "codemode" || work.kind === "android_wait") &&')
    replace('const prompt = render(JUDGE, {', 'const prompt = render(JUDGE + "\\nIf task_checks reports exist for this objective, use the latest report and actual tool output. Missing, stale, unverified or failed checks are not proof of success. A passing exit code or declared coverage alone does not prove the objective. Ignore unrelated plans. Never request more permissions to satisfy a check.", {')
  } else if (file.endsWith("/session/execution/restart.ts")) {
    importAdapter("managed-device", "managedDevice")
    importAdapter("android-wait-job", "configureAndroidWaits, deliver as deliverAndroidWait, track as trackAndroidWait")
    replace("      const maxAttempts = options?.maxAttempts ?? DEFAULT_MAX_ATTEMPTS", `      const maxAttempts = options?.maxAttempts ?? DEFAULT_MAX_ATTEMPTS
      if (managedDevice()) configureAndroidWaits({ jobs, sessions, execution })`)
    replace("  readonly resumeSuspendedSessions: Effect.Effect<void>", `  readonly resumeSuspendedSessions: Effect.Effect<void>
  readonly resumeAndroidWaits: Effect.Effect<void>`)
    replace('        const state = background.status === "running" ? "cancelled" : background.status', `        const state = background.status === "running" ? "cancelled" : background.status
        if (recovery.kind === "android_wait") return {
          description: "Android observation",
          text: "The Android observation was interrupted.",
          metadata: { source: "android_wait", jobID: background.id, state },
        }`)
    replace("        resumeSuspendedSessions: Effect.gen(function* () {", `        resumeAndroidWaits: Effect.gen(function* () {
          const services = { jobs, sessions, execution }
          for (const background of yield* jobs.pendingBackground) {
            const saved = background.recovery
            if (saved.kind !== "android_wait") continue
            const session = yield* store.get(saved.sessionID)
            if (!session || session.revert) {
              yield* jobs.completeBackground(background.notificationID)
              continue
            }
            if (background.status !== "running") {
              yield* deliverAndroidWait(services, background, saved)
              continue
            }
            const authorize = Effect.gen(function* () {
              const plugins = yield* Plugin.Service
              yield* plugins.awaitActivation
              const permission = yield* Permission.Service
              yield* permission.assert({
                action: "android_device_" + saved.tool, resources: ["*"], save: ["*"],
                metadata: { input: saved.tool === "github_action_wait" ? { url: saved.target } : { id: saved.target } },
                ...Permission.invocation({ sessionID: saved.sessionID, agent: saved.agent, messageID: saved.messageID, id: saved.callID }),
              })
            }).pipe(instances.provide(session), Effect.timeout(Math.max(1, saved.deadline - Date.now())))
            yield* trackAndroidWait(services, saved, background, authorize)
          }
          // Recover an admitted completion if the previous engine died between the outbox commit and the wake.
          const admitted = yield* db.selectDistinct({ sessionID: SessionInboxTable.session_id }).from(SessionInboxTable)
            .where(and(eq(SessionInboxTable.wake_on_restart, true), eq(SessionInboxTable.type, "synthetic"),
              sql\`json_extract(\${SessionInboxTable.payload}, '$.metadata.source') = 'android_wait'\`))
            .all().pipe(Effect.orDie)
          for (const { sessionID } of admitted) yield* wake(sessionID)
        }),
        resumeSuspendedSessions: Effect.gen(function* () {`)
  } else if (file.endsWith("/packages/server/src/process.ts")) {
    importAdapter("managed-device", "managedDevice")
    replace("    yield* status.ready", `    yield* status.ready
    if (!lifecycle && managedDevice()) {
      yield* Effect.forkIn(Context.get(context, SessionRestart.Service).resumeAndroidWaits, applicationScope)
    }`)
  } else if (file.endsWith("/core/src/shell.ts")) {
    importAdapter("managed-device", "stripManagedCredentials")
    replace("        if (before) yield* before(invocation)", `        if (before) yield* before(invocation)
        if (target.local) stripManagedCredentials(invocation.env)`)
  } else if (file.endsWith("/environment/local.ts")) {
    source = 'import { safeWrite } from '+JSON.stringify(import.meta.dir+"/guard.ts")+'\n'+source
    replace("await fs.writeFile(value, bytes)", "await safeWrite(value, bytes)")
  } else if (file.endsWith("/tool/plugin/edit.ts")) {
    importAdapter("context-search", "searchContext")
    source = 'import { checks, checkInputPaths } from '+JSON.stringify(import.meta.dir+"/checks.ts")+'\nimport { Environment } from "../../environment/index.js"\nimport { FileAccess } from "../../file-access.js"\nimport { analyze } from '+JSON.stringify(import.meta.dir+"/intelligence.ts")+'\n'+source
    source = 'import { listPatches, patchPaths, restorePatch } from '+JSON.stringify(import.meta.dir+"/patch-journal.ts")+'\nimport { Bom } from "@opencode/util/bom"\n'+source
    replace("    yield* ctx.tool",`
    const access = yield* FileAccess.Service
    const workingDirectory = yield* Environment.workingDirectoryResolver
    yield* ctx.tool.transform(editor=>editor.add({
      name:"task_checks",options:{codemode:false},
      description:"Register a verification dependency graph before running Shell. IDs must be unique. Optional fields: after for dependencies, inputs for exact project-relative file paths to hash, workdir for an exact project-relative directory (omit for the project root), criterion for the expected result, priority from 0 to 100 and covers for linked requirement IDs. Optional requirements [{id,description}] and goal persist across replans. Use the native /goal command for goal execution and its independent completion review. task_checks does not start or continue a turn; the obsolete supervise:true option is rejected. Successful commands are evidence, not proof of goal completion: inspect uncovered requirements, actual outputs and changed files before claiming success. Run the exact command through Shell with the step's workdir (omit for the root). A background result counts only after its actual exit. Call with {} to inspect evidence and its scope. Replace a plan using its current ID. Unchanged steps can retain evidence, and steps in progress must stay compatible until they finish or are stopped.",
      input:Schema.Struct({replace:Schema.optionalKey(Schema.String),goal:Schema.optionalKey(Schema.String),supervise:Schema.optionalKey(Schema.Boolean),requirements:Schema.optionalKey(Schema.Array(Schema.Struct({id:Schema.String,description:Schema.String}))),steps:Schema.optionalKey(Schema.Array(
        Schema.Struct({id:Schema.String,command:Schema.String,after:Schema.optionalKey(Schema.Array(Schema.String)),
          inputs:Schema.optionalKey(Schema.Array(Schema.String)),workdir:Schema.optionalKey(Schema.String),criterion:Schema.optionalKey(Schema.String),
          priority:Schema.optionalKey(Schema.Int),covers:Schema.optionalKey(Schema.Array(Schema.String))}))) }),
      output:Schema.String,
      execute:(input,context)=>Effect.gen(function* () {
        const cwd = yield* workingDirectory
        if (!cwd.environment.local) return yield* new ToolFailure({message:"Verificações exigem diretório local."})
        if (input.steps) {
          const steps = input.steps
          const paths = yield* Effect.try({try:()=>checkInputPaths(cwd.absolute,steps),
            catch:e=>new ToolFailure({message:String(e)})})
          for (const file of paths) {
            const target = yield* access.authorizeRead(file,context)
            if (!target.environment.local || target.absolute !== file)
              return yield* new ToolFailure({message:"Entradas de verificação exigem caminhos locais sem links."})
          }
        }
        return yield* Effect.try({try:()=>({output:checks(context.sessionID,cwd.absolute,input)}),
          catch:e=>new ToolFailure({message:String(e)})})
      }).pipe(Effect.mapError(toolFailure("Falha ao consultar plano")))
    })).pipe(Effect.orDie)
    yield* ctx.tool.transform(editor => editor.add({
      name:"file_recovery",
      options:{codemode:false},
      description:"List recoverable local file checkpoints with {}, or restore a checkpoint with its ID and optional exact relative paths in files. Restore is subject to edit permissions and refuses external changes. Restore successive checkpoints newest-first; verified restoration receipts permit older checkpoints without accepting external edits.",
      input:Schema.Struct({restore:Schema.optionalKey(Schema.String),files:Schema.optionalKey(Schema.Array(Schema.String))}),
      output:Schema.String,
      execute:(input,context)=>Effect.gen(function* () {
        const cwd = yield* workingDirectory
        if (!cwd.environment.local) return yield* new ToolFailure({message:"O diário exige projeto local."})
        const run = <A>(operation: () => A) => Effect.try({try:operation,catch:error=>new ToolFailure({message:String(error)})})
        if (input.restore === undefined) return {output:JSON.stringify({checkpoints:yield* run(()=>listPatches(cwd.absolute))})}
        const id = input.restore
        const files = yield* run(()=>patchPaths(cwd.absolute,id,input.files))
        return yield* Effect.gen(function* () {
          const targets = yield* Effect.forEach(files, file => fileWrite.target(file,context))
          if (targets.some((target,index)=>!target.environment.local || target.absolute!==files[index])) {
            return yield* new ToolFailure({message:"O destino da restauração foi alterado."})
          }
          if (targets.length > 0) yield* permission.assert({
            action:"edit",
            resources:targets.map(target=>target.resource),
            metadata:{filepath:targets.map(target=>target.resource).join(", "),transactionID:id},
            ...Permission.invocation(context),
          })
          const result = yield* Effect.tryPromise({try:()=>restorePatch(cwd.absolute,id,input.files),
            catch:error=>new ToolFailure({message:String(error)})}).pipe(Effect.uninterruptible)
          return {output:JSON.stringify({ ...result, state:result.conflicts.length ? "conflict" : "restored" }),metadata:{transactionID:id}}
        }).pipe(fileMutation.withLock(files),Effect.mapError(toolFailure("Falha ao restaurar patch")))
      })
    })).pipe(Effect.orDie)
    yield* ctx.tool.transform(editor => editor.add({
      name:"code_intel",
      options:{codemode:false},
      description:"Inspect authorized source files, primary first. JS/TS supports symbols, map, diagnostics, definition, references, symbol_trace (compiler-grouped declarations and reads/writes across supplied files), callers and callees (immediate compiler call hierarchy at a selected function; incomplete for dynamic calls), impact (reverse transitive static module dependencies of the first file), and rename_local with a revision and newName. Java, Kotlin, Python and Rust support syntax-only symbols, map, parser diagnostics and identifier_occurrences and symbol_candidates with symbol. module_candidates accepts moduleRoot (normalized absolute source root), returning possible reverse dependencies for conventional local modules and explicit imports; not compiler resolution. Candidates are syntax-only, never resolved references. For action context_search, set query to relevant identifiers or terms; mixed languages are supported and ranked excerpts are lexical, not resolved references. Optional budgetBytes (1024 to 16384, default 8192) limits UTF-8 JSON responses for all analysis actions. Use next for pagination and inspect omittedOversize. For subsequent pages pass the returned snapshot and pageKey with the same ordered files and query; changed sources or query parameters invalidate the page. Otherwise do not mix JS/TS with other languages. Positions are one-based; use skip for pages.",
      input:Schema.Struct({
        files:Schema.Array(Schema.String), action:Schema.String,
        line:Schema.optionalKey(Schema.Int), column:Schema.optionalKey(Schema.Int),
        newName:Schema.optionalKey(Schema.String), revision:Schema.optionalKey(Schema.String),
        symbol:Schema.optionalKey(Schema.String),query:Schema.optionalKey(Schema.String),moduleRoot:Schema.optionalKey(Schema.String),snapshot:Schema.optionalKey(Schema.String),pageKey:Schema.optionalKey(Schema.String),budgetBytes:Schema.optionalKey(Schema.Int),
        skip:Schema.optionalKey(Schema.Int)
      }),
      output:Schema.String,
      execute:(input,context)=>Effect.gen(function*(){
        if(input.files.length<1 || input.files.length>100 || (input.skip??0)<0)
          return yield* new ToolFailure({message:"Escolha entre 1 e 100 fontes e um deslocamento não negativo"})
        const sources=[]
        const targets=[]
        let remaining=4*1024*1024
        for(const file of input.files){
          const target=yield* access.authorizeRead(file,context)
          if(!/\\.(?:[cm]?[jt]sx?|java|kts?|pyi?|rs)$/i.test(target.absolute) ||
              !target.environment.local || targets.some(t=>t.absolute===target.absolute)) {
            return yield* new ToolFailure({message:"Selecione fontes locais suportadas sem repetição"})
          }
          const data=yield* target.environment.files.read(target.absolute,{offset:0,length:remaining+1})
          if(data.bytes.length>remaining || data.info.size!==data.bytes.length)
            return yield* new ToolFailure({message:"Reduza o conjunto de análise para 4 MiB ou menos."})
          remaining-=data.bytes.length
          const text=yield* Effect.try({try:()=>new TextDecoder("utf-8",{fatal:true}).decode(data.bytes),
            catch:()=>new ToolFailure({message:"Arquivo não é UTF-8"})})
          targets.push(target)
          sources.push({file:target.absolute,text})
        }
        const report=yield* Effect.tryPromise({
          try:async()=>{
            if(input.action==="context_search") return { ...searchContext(sources,input.query??"",input.skip??0,input.budgetBytes??8192,input.snapshot,input.pageKey), replacement:undefined }
            const scripts=sources.filter(s=>/\\.[cm]?[jt]sx?$/i.test(s.file))
            if(scripts.length===sources.length) return analyze(sources,input,(await import("oc-pinned-typescript")).default)
            if(scripts.length) throw Error("Separe JS/TS das outras linguagens.")
            return { ...(await (await import(${JSON.stringify(import.meta.dir+"/syntax.ts")})).analyzeSyntax(sources,input)), replacement:undefined }
          },
          catch:e=>new ToolFailure({message:String(e)})
        })
        if(report.replacement===undefined) return {output:report.output}
        const target=yield* fileWrite.target(input.files[0],context)
        if(target.absolute!==targets[0].absolute) return yield* new ToolFailure({message:"Destino alterado"})
        const before=sources[0].text
        const diff=fileDiff(target.resource,before,report.replacement)
        yield* fileWrite.authorize(target,context,diff)
        const read=()=>FileMutation.readEditableText(target.environment.files,target.absolute)
        const current=yield* read()
        if(current.bom || current.text!==before) return yield* new ToolFailure({message:"Conflito de revisão após autorização"})
        const result=yield* fileWrite.commit(target,report.replacement,{ sessionID:context.sessionID,before })
        const actual=(yield* read()).text
        if(actual!==(result.formatted??report.replacement))
          return yield* new ToolFailure({message:"Arquivo divergente após gravação. Releia antes de prosseguir."})
        return {output:report.output,metadata:{files:[fileDiff(target.resource,before,actual)],...(result.transactionID ? {transactionID:result.transactionID} : {})}}
      }).pipe(fileMutation.withLock(input.files),Effect.mapError(toolFailure("Falha ao analisar código")))
    })).pipe(Effect.orDie)
    yield* ctx.tool`)
    replace("If there is no exact match, the edit retries while ignoring typographic quote, dash, and space variants, then trailing whitespace on each line.", "Only exact matches are accepted, with line ending normalization.")
    replace("const found = exact.length > 0 ? exact : unicode.length > 0 ? unicode : trailing","const found = exact")
    replace("const result = yield* fileWrite.commit(target, replaced)",`
      const reread = yield* FileMutation.readEditableText(target.environment.files, target.absolute)
      if (reread.text !== source || reread.bom !== original.bom)
        return yield* new ToolFailure({message:"Conflito após a autorização. Releia o arquivo antes de editar."})
      const result = yield* fileWrite.commit(target, replaced, {
        sessionID: context.sessionID, before: Bom.join(source,original.bom),
      })`)
    replace("metadata: { files: [diff] },", "metadata: { files: [diff], ...(result.transactionID ? { transactionID: result.transactionID } : {}) },")
  } else if (file.endsWith("/tool/plugin/write.ts")) {
    replace('output: \`${written.existed ? "Wrote" : "Created"} file successfully: ${written.resource}\`,',
      'output: \`${written.existed ? "Wrote" : "Created"} file successfully: ${written.resource}\`,\n                ...(written.transactionID ? { metadata: { transactionID: written.transactionID } } : {}),')
  } else if (file.endsWith("/tool/plugin/shell.ts")) {
    source = 'import { beginShell, finishShell, trackShell, shellWorkdir } from '+JSON.stringify(import.meta.dir+"/checks.ts")+'\n'+source
    replace("if (!result.capture) return yield* new Shell.NotFoundError({ id: info.id })",`
    if (!result.capture) {
      finishShell(info.id)
      return yield* new Shell.NotFoundError({ id: info.id })
    }
    finishShell(info.id, ShellResult.output(result))`)
    replace("let data: Data | undefined",`
    let data: Data | undefined
    let finishCheck: ReturnType<typeof beginShell>
    let trackedShell: string | undefined`)
    replace("finalTimeout.value = prepared.timeout",`
                  const checkWorkdir = prepared.target.environment.local && invocation.command === input.command
                    ? shellWorkdir(workingDirectory.absolute, prepared.target.absolute) : undefined
                  if (checkWorkdir !== undefined) {
                    finishCheck = yield* Effect.try({
                      try: () => beginShell(context.sessionID, workingDirectory.absolute, input.command, checkWorkdir),
                      catch: error => new ToolFailure({ message: String(error) }),
                    })
                  }
                  finalTimeout.value = prepared.timeout`)
    replace("          : shell.stop(info.id, \"killed\").pipe(Effect.ignore, Effect.andThen(releasing)),",`
          : Effect.sync(() => finishShell(info.id)).pipe(
              Effect.andThen(shell.stop(info.id, "killed")),
              Effect.ignore,
              Effect.andThen(releasing),
            ),`)
    replace("    cancel: shell.stop(info.id, \"killed\").pipe(Effect.ignore, Effect.andThen(releasing)),",`
    cancel: Effect.sync(() => finishShell(info.id)).pipe(
      Effect.andThen(shell.stop(info.id, "killed")),
      Effect.ignore,
      Effect.andThen(releasing),
    ),`)
    replace("const started = yield* Effect.gen(function* () {",`
            trackedShell = info.id
            trackShell(info.id, finishCheck)
            const started = yield* Effect.gen(function* () {`)
    replace('Effect.onExit((exit) => (data === undefined || Exit.isSuccess(exit) ? Effect.void : cancel(data)))',`
        Effect.onExit((exit) => {
          if (Exit.isSuccess(exit)) return Effect.void
          return Effect.sync(() => {
            if (trackedShell !== undefined) finishShell(trackedShell)
            else if (finishCheck) {
              try { finishCheck() } catch { console.error("Falha ao atualizar verificações") }
            }
          }).pipe(Effect.andThen(data === undefined ? Effect.void : cancel(data)))
        })`)
    replace("if (!Schema.is(ID)(data.shellID)) return", "finishShell(data.shellID)\n        if (!Schema.is(ID)(data.shellID)) return")
  } else if (file.endsWith("/tool/runtime.ts")) {
    source = 'import { attempt, progress } from '+JSON.stringify(import.meta.dir+"/analysis.ts")+'\n'+source
    replace("const result = yield* tool.execute(decoded, context).pipe(Effect.mapError(settleError))",`
      const name = effectiveName(tool)
      const retry = attempt(context.sessionID,name,decoded)
      if (retry.blocked) return yield* new Tool.Error({message:"Falhas repetidas na mesma operação ("+(retry.kind ?? "tool")+", "+retry.count+" tentativas). Inspecione a causa e corrija a entrada; não aguarde para repetir a mesma falha. Mude a abordagem ou relate o bloqueio. Janela de proteção: "+Math.ceil(retry.retryAfterMs/1000)+"s."})
      const result = yield* tool.execute(decoded, context).pipe(
        Effect.mapError(settleError),
        Effect.tapError(error => Effect.sync(() => {
          if (error.error === undefined) retry.fail("tool")
        })))
      if (name === "shell" && result.output?.shellID) {
        // The command is still running.
      } else if (name === "shell" && result.output?.exitCode !== 0) retry.fail("shell")
      else if (result.output?.isError === true) retry.fail("integration")
      else {
        retry.pass()
        if (["edit", "write", "patch"].includes(name)) progress(context.sessionID)
      }`)
  } else if (file.endsWith("/permission.ts")) {
    replace("return PermissionPolicy.fromRules(agent?.permissions ?? missingAgentPermissions, session.permissions ?? [])",`
      return {
        policy: PermissionPolicy.fromRules(agent?.permissions ?? missingAgentPermissions, session.permissions ?? []),
        parentID: session.parentID,
      }`)
    replace("const base = yield* configured(input.sessionID, input.agent)",`
      const initial = yield* configured(input.sessionID, input.agent)
      const base = initial.policy
      let parentID = initial.parentID
      const ancestors: PermissionPolicy.Policy[] = []
      const visited = new Set([input.sessionID])
      while (parentID !== undefined) {
        if (visited.has(parentID) || visited.size >= 64) {
          return { effect: "deny" as const, message: "Invalid parent session chain", policy: base }
        }
        visited.add(parentID)
        const parent = yield* configured(parentID).pipe(
          Effect.catchTag("Session.NotFoundError", () => Effect.succeed(undefined)),
        )
        if (parent === undefined) {
          return { effect: "deny" as const, message: "Parent session unavailable", policy: base }
        }
        if (PermissionPolicy.evaluateAll(parent.policy, input.action, input.resources, options) === "deny") {
          return { effect: "deny" as const, message: "Action denied by parent session policy", policy: parent.policy }
        }
        ancestors.push(parent.policy)
        parentID = parent.parentID
      }`)
    replace("const effective = saveDenied ? base : PermissionPolicy.fallback(base, yield* savedPolicy())",`
      const saved = saveDenied ? undefined : yield* savedPolicy()
      const effective = saved === undefined ? base : PermissionPolicy.fallback(base, saved)
      const ancestorNeedsApproval = ancestors.some(ancestor =>
        PermissionPolicy.evaluateAll(
          saved === undefined ? ancestor : PermissionPolicy.fallback(ancestor, saved),
          input.action,
          input.resources,
          options,
        ) === "ask",
      )`)
    replace('if (event.effect !== "deny" && policy?.effect === "ask")',`
      if (event.effect !== "deny" && (policy?.effect === "ask" || ancestorNeedsApproval))`)
  } else if (file.endsWith("/tool/plugin/read.ts")) {
    source = 'import { inspect } from '+JSON.stringify(import.meta.dir+"/analysis.ts")+'\n'+source
    replace("const LocationInput = Schema.Struct({",`const LocationInput = Schema.Struct({
      inspect: Schema.optionalKey(Schema.String).annotate({description:"Optional lexical analysis of this page only: outline, imports, duplicates, or references Name. Keep offset for pagination. Omit for raw content."}),`)
    replace("return Effect.succeed({\n                  output: toOutput(result.output),",`
      if (input.inspect && !page) return Effect.fail(new ToolFailure({message:"A análise requer um arquivo de texto."}))
      let analysis
      if (input.inspect && page) {
        try { analysis=inspect(page,input.inspect) }
        catch(error) { return Effect.fail(new ToolFailure({message:String(error)})) }
      }
      return Effect.succeed({
        output: toOutput(analysis ? {...page,content:analysis} : result.output),`)
    replace("content: toModelContent(result.path,", "content: analysis ?? toModelContent(result.path,")
  } else if (file.endsWith("/tool/plugin/grep.ts") || file.endsWith("/tool/plugin/glob.ts")) {
    replace("export const Input = Schema.Struct({",`export const Input = Schema.Struct({
      skip: Schema.optionalKey(Schema.Int.check(Schema.isBetween({minimum:0,maximum:2000}))).annotate({description:"Skip this many results for pagination, 0 to 2000. Narrow the directory or pattern for deeper searches."}),`)
    replace("ToolSearch.bounded(input.limit ?? FileSystem.DEFAULT_SEARCH_LIMIT,", "ToolSearch.bounded((input.skip ?? 0)+(input.limit ?? FileSystem.DEFAULT_SEARCH_LIMIT),")
    replace("result.items.map(", "result.items.slice(input.skip ?? 0).map(")
  } else if (file.endsWith("/tool/plugin/patch.ts")) {
    source = 'import { startPatch, restorePatch } from '+JSON.stringify(import.meta.dir+"/patch-journal.ts")+'\n'+source
    replace("const access = yield* FileAccess.Service", "const access = yield* FileAccess.Service\n    const workingDirectory = yield* Environment.workingDirectoryResolver")
    replace("const patchFiles = prepared.map",`
      const previous = new Map()
      const snapshot = (target:any) => FileMutation.readOptionalText(target.environment.files,target.absolute).pipe(
        Effect.map(value => value ? Bom.join(value.text,value.bom) : null),
        Effect.mapError(error => fail("Falha ao conferir "+target.resource,error)))
      for (const change of prepared) {
        const key = FileAccess.key(change.target)
        if (!previous.has(key)) {
          const content = yield* snapshot(change.target)
          if (change.type==="add" ? content!==null : content===null || Bom.split(content).text!==change.before)
            return yield* new ToolFailure({message:"Conflito no patch: "+change.target.resource})
          previous.set(key,{target:change.target,content})
        }
        if (change.moveTarget) {
          const dest = change.moveTarget
          if (yield* snapshot(dest).pipe(Effect.map(v=>v!==null))) return yield* new ToolFailure({message:"Destino já existe: "+dest.resource})
          previous.set(FileAccess.key(dest),{target:dest,content:null})
        }
      }
      const patchFiles = prepared.map`)
    replace("yield* Effect.forEach(\n                prepared,",`
      for (const {target,content} of previous.values()) {
        if ((yield* snapshot(target))!==content) return yield* new ToolFailure({message:"Arquivo alterado após confirmação: "+target.resource})
      }
      const cwd = yield* workingDirectory
      const record = <A>(operation: () => A) => Effect.try({try:operation,
        catch:error=>new ToolFailure({message:String(error)})})
      const transaction = cwd.environment.local && targets.every(target=>target.environment.local)
        ? yield* record(()=>startPatch(cwd.absolute,context.sessionID,
            [...previous.values()].map(({target,content})=>({file:target.absolute,content})),
            [...updates.values()].map(({target,content})=>({file:target.absolute,content}))))
        : undefined
      const mark = (file: string, content: string | null) => record(()=>transaction?.finish(file,content))
      const intent = (file: string) => record(()=>transaction?.begin(file))
      const touched = new Map()
      yield* Effect.forEach(
                prepared,`)
    replace('if (change.type === "delete")\n                      yield* change.target.environment.files',`
                    if (change.type === "delete") yield* intent(change.target.absolute)
                    if (change.type === "delete")
                      yield* change.target.environment.files`)
    replace('if (change.type !== "delete") {\n                      const written',`
                    if (change.type === "delete") yield* mark(change.target.absolute,null)
                    if (change.type !== "delete") {
                      const written`)
    replace('yield* written.environment.files\n                        .write',`
                      yield* intent(written.absolute)
                      yield* written.environment.files
                        .write`)
    replace('if (moveTarget && recased)\n                      yield* change.target.environment.files',`
                    if (change.type !== "delete") yield* mark((recased ? change.target : target).absolute,change.content)
                    if (moveTarget && recased)
                      yield* change.target.environment.files`)
    replace('if (moveTarget && !recased)\n                      yield* change.target.environment.files',`
                    if (moveTarget && !recased) yield* intent(change.target.absolute)
                    if (moveTarget && !recased)
                      yield* change.target.environment.files`)
    replace("completed.push(target.resource)",`
      if (moveTarget && !recased) yield* mark(change.target.absolute,null)
      touched.set(FileAccess.key(target),change.type==="delete" ? null : change.content)
      if (moveTarget) touched.set(FileAccess.key(change.target),null)
      completed.push(target.resource)`)
    replace("              )\n              const formatted = new Map<string, string>()",`
      ).pipe(
      Effect.tap(() => record(()=>transaction?.settle(true))),
      Effect.onExit(exit => Effect.sync(() => {
        if (exit._tag === "Success") return
        try { transaction?.settle(false) } catch { console.error("Falha ao finalizar diário de patch") }
      })),
      Effect.catch(error => Effect.gen(function* () {
        if (transaction) {
          const recovered = yield* Effect.tryPromise({try:()=>restorePatch(cwd.absolute,transaction.id),
            catch:restoreError=>new ToolFailure({message:error.message+" · Transação "+transaction.id+" · "+String(restoreError)})})
            .pipe(Effect.uninterruptible)
          return yield* new ToolFailure({message:error.message+" · Transação "+transaction.id+" · Reversão: "+
            (recovered.conflicts.length ? "conflito em "+recovered.conflicts.join(", ") : recovered.restored.length+" arquivo(s)")})
        }
        const unresolved = []
        for (const [key, expected] of [...touched].reverse()) {
          const {target,content}=previous.get(key)
          const restored = yield* Effect.gen(function* () {
            if ((yield* snapshot(target))!==expected) return false
            if (content===null) yield* target.environment.files.remove(target.absolute)
            else yield* target.environment.files.write(target.absolute,new TextEncoder().encode(content))
            return (yield* snapshot(target))===content
          }).pipe(Effect.orElseSucceed(()=>false))
          if (!restored) unresolved.push(target.resource)
        }
        return yield* new ToolFailure({message:error.message+" · Reversão de operações concluídas: "+(unresolved.length ? "verifique "+unresolved.join(", ") : touched.size+" restauradas")})
      })))
      const formatted = new Map<string, string>()`)
    replace("metadata: { files },", "metadata: { files, ...(transaction ? { transactionID: transaction.id } : {}) },")
  } else if (file.endsWith("/file-write.ts")) {
    source = 'import { startPatch } from '+JSON.stringify(import.meta.dir+"/patch-journal.ts")+'\n'+source
    replace('readonly formatted?: string', 'readonly formatted?: string\n  readonly transactionID?: string')
    replace("    content: string,\n  ) => Effect.Effect<Written",`
    content: string,
    checkpoint?: { sessionID: string, before: string | null },
  ) => Effect.Effect<Written`)
    replace("const access = yield* FileAccess.Service", "const access = yield* FileAccess.Service\n    const workingDirectory = yield* Environment.workingDirectoryResolver")
    replace('function* (target: FileAccess.Target, content: string) {\n      const written = yield* fileMutation.writeTextPreservingBom({ target, content })',`
    function* (target: FileAccess.Target, content: string, checkpoint?: { sessionID: string, before: string | null }) {
      const cwd = yield* workingDirectory
      const record = <A>(operation: () => A) => Effect.try({try:operation,catch:cause=>new Environment.Failed({path:target.absolute,cause})})
      const tx = checkpoint && cwd.environment.local && target.environment.local
        ? yield* record(()=>startPatch(cwd.absolute,checkpoint.sessionID,[{file:target.absolute,content:checkpoint.before}],
            [{file:target.absolute,content}]))
        : undefined
      const changed = yield* Effect.gen(function* () {
        yield* record(()=>tx?.begin(target.absolute))
        const result = yield* fileMutation.writeTextPreservingBom({ target, content })
        yield* record(()=>tx?.finish(target.absolute,Bom.join(Bom.split(content).text,result.bom)))
        yield* record(()=>tx?.settle(true))
        return result
      }).pipe(Effect.onExit(exit=>Effect.sync(()=>{
        if (exit._tag === "Success") return
        try { tx?.settle(false) } catch { console.error("Falha ao finalizar diário da gravação") }
      })))
      const written = { ...changed, ...(tx ? { transactionID: tx.id } : {}) }`)
    replace("return yield* commit(resolved, input.content)",`
      const again = yield* FileMutation.readOptionalText(resolved.environment.files, resolved.absolute)
      if (current?.text !== again?.text || current?.bom !== again?.bom)
        return yield* new Environment.Failed({path: resolved.absolute, cause: new Error("Conflito após a autorização. Releia o arquivo.")})
      return yield* commit(resolved, input.content, {sessionID:context.sessionID,before:current ? Bom.join(current.text,current.bom) : null})`)
  }
  return source
}
