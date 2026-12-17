// The language service sees only the buffers authorized by FileAccess for this invocation.
// Never use ts.sys, automatic type acquisition, project plugins or project-owned tsconfig.
import { createHash } from "node:crypto"
import path from "node:path"
import { dependencyImpact, verifySnapshot, queryPageKey } from "./source-graph"
import { resultPage } from "./result-page"

export const versionOf = (text: string) => createHash("sha256").update(text).digest("hex")
type Source = {file: string, text: string}
type Query = {action:string, line?:number, column?:number, newName?:string, revision?:string, skip?:number, snapshot?:string, budgetBytes?:number, pageKey?:string}
type Result = { output:string, replacement?:string }

// Retain at most one small project between related queries. Callers reauthorize
// and read every file before each invocation. No cross-project fallback lookups.
let cached: {key:string,files:Map<string,string>,versions:Map<string,string>,service:any,timer?:ReturnType<typeof setTimeout>}|undefined
function release(){
  if(!cached) return
  clearTimeout(cached.timer)
  cached.service.dispose()
  cached=undefined
}
export async function analyze(sources: Source[], query: Query, ts:any): Promise<Result> {
  const snapshot = verifySnapshot(sources, query.snapshot)
  const budget = query.budgetBytes ?? 8192
  if (!Number.isInteger(budget) || budget < 1024 || budget > 16384 || !Number.isSafeInteger(query.skip ?? 0) || (query.skip ?? 0) < 0) throw Error("Invalid result page or budget")
  if (!sources.length) throw Error("Select at least one authorized source")
  const pageKey = queryPageKey(snapshot, [query.action, query.line ?? null, query.column ?? null,
    query.action === "rename_local" ? query.newName ?? null : null], query.pageKey)
  const primary = sources[0]
  const key=JSON.stringify(sources.map(s=>s.file))
  if(cached?.key!==key) release()
  const files=cached?.files??new Map<string,string>()
  const versions=cached?.versions??new Map<string,string>()
  for(const s of sources){
    files.set(s.file,s.text)
    versions.set(s.file,versionOf(s.text))
  }
  const options = {
    target:ts.ScriptTarget.ESNext, module:ts.ModuleKind.ESNext,
    moduleResolution:ts.ModuleResolutionKind.Bundler, jsx:ts.JsxEmit.Preserve,
    allowJs:true, checkJs:true, noLib:true, noEmit:true, types:[], allowNonTsExtensions:false
  }
  const service = cached?.service ?? ts.createLanguageService({
    getCompilationSettings:()=>options,
    getScriptFileNames:()=>[...files.keys()],
    getScriptVersion:(file:string)=>versions.get(file)??"",
    getScriptSnapshot:(file:string)=>files.has(file)?ts.ScriptSnapshot.fromString(files.get(file)!):undefined,
    getCurrentDirectory:()=>path.dirname(primary.file),
    getDefaultLibFileName:()=>"/__not_loaded__.d.ts",
    fileExists:(file:string)=>files.has(file), readFile:(file:string)=>files.get(file),
    readDirectory:()=>[], useCaseSensitiveFileNames:()=>true,
  })
  cached={key,files,versions,service,timer:cached?.timer}
  try {
    const program=service.getProgram()
    const unit=program?.getSourceFile(primary.file)
    if(!unit) throw Error("Arquivo ausente no programa")
    const revision=versions.get(primary.file)!
    const skip=query.skip??0
    const rows:any[]=[]
    let count=0
    function emit(row:any) { if(count++>=skip && rows.length<100) rows.push(row) }
    const point=(file:string, offset:number)=>{
      const item=program.getSourceFile(file)
      if(!item) throw Error("Referência fora do conjunto autorizado")
      const p=item.getLineAndCharacterOfPosition(offset)
      return {file,line:p.line+1,column:p.character+1}
    }
    let replacement:string|undefined
    let omittedExternal=0
    let callTarget: Record<string,unknown>|undefined
    switch(query.action) {
      case "impact": {
        const edges = sources.flatMap(({file,text}) =>
          ts.preProcessFile(text,true,true).importedFiles.map((entry:any) => ({
            from:file, specifier:entry.fileName,
            to:ts.resolveModuleName(entry.fileName,file,options,{
              fileExists:(f:string)=>files.has(f),readFile:(f:string)=>files.get(f),
            }).resolvedModule?.resolvedFileName ?? null,
          })))
        return dependencyImpact(sources,edges,skip,budget,snapshot,{pageKey})
      }
      case "map":
      case "symbols":
        for(const {file} of sources) {
          const node=program.getSourceFile(file)
          if (!node) continue
          if(query.action==="map") {
            const deps=ts.preProcessFile(files.get(file)!,true,true).importedFiles.map((d:any)=>d.fileName)
            for(const dependency of deps) {
              const resolved=ts.resolveModuleName(dependency,file,options,{
                fileExists:(f:string)=>files.has(f),readFile:(f:string)=>files.get(f)
              }).resolvedModule?.resolvedFileName
              emit({file,dependency:dependency.slice(0,300),resolved:resolved??null})
            }
            if(!deps.length) emit({file,dependencies:[]})
          } else {
            const walk=(node:any)=>{
              if(node.name && (ts.isFunctionLike(node)||ts.isClassDeclaration(node)||ts.isInterfaceDeclaration(node)||
                ts.isVariableDeclaration(node)||ts.isTypeAliasDeclaration(node)||ts.isEnumDeclaration(node))) {
                emit({...point(file,node.name.getStart()),name:node.name.getText().slice(0,160),kind:ts.SyntaxKind[node.kind],
                  endLine:point(file,node.end).line})
              }
              ts.forEachChild(node,walk)
            }
            walk(node)
          }
        }
        break
      case "diagnostics":
        for(const {file} of sources) {
          for(const item of [...service.getSyntacticDiagnostics(file), ...service.getSemanticDiagnostics(file)])
            emit({...point(file,item.start??0),code:item.code,category:ts.DiagnosticCategory[item.category],
              message:ts.flattenDiagnosticMessageText(item.messageText," ").slice(0,500)})
        }
        break
      case "references":
      case "symbol_trace":
      case "callers":
      case "callees":
      case "definition":
      case "rename_local": {
        const line=(query.line??0)-1, col=(query.column??0)-1
        const starts=unit.getLineStarts()
        if(!Number.isInteger(line)||!Number.isInteger(col)||line<0||col<0||line>=starts.length ||
          starts[line]+col>=(starts[line+1]??primary.text.length)) throw Error("Use linha e coluna UTF-16 válidas, começando em 1")
        const position=starts[line]+col
        const token=ts.getTokenAtPosition(unit,position)
        if (!token || !ts.isIdentifier(token) || token.getStart()>position || position>=token.end) throw Error("Selecione um identificador")
        if(query.action==="rename_local") {
          const next=query.newName
          if(query.revision!==revision) throw Error("Revisão divergente. Repita a consulta de símbolos.")
          if(!next || !ts.isIdentifierText(next,options.target) || ts.stringToToken(next)!==undefined ||
            next===token.text || next==="eval" || next==="arguments" || next.length>128) throw Error("Novo nome inválido")
          const symbol=program.getTypeChecker().getSymbolAtLocation(token)
          const decl=symbol?.valueDeclaration
          if (!decl || decl.getSourceFile()!==unit || !(ts.isVariableDeclaration(decl)||ts.isParameter(decl)) ||
            !ts.isIdentifier(decl.name) || !ts.findAncestor(decl.parent,(n:any)=>ts.isFunctionLike(n)))
            throw Error("Apenas variáveis locais e parâmetros não exportados de funções")
          if(ts.isParameter(decl) && decl.modifiers?.length) throw Error("Parâmetro de propriedade não é local")
          if(service.getSyntacticDiagnostics(primary.file).length) throw Error("Corrija a sintaxe antes de renomear")
          let collision=false
          function visit(n:any) {
            if(ts.isIdentifier(n) && (n.text===next || n.text==="eval") || ts.isWithStatement(n)) collision=true
            ts.forEachChild(n,visit)
          }
          visit(unit)
          if(collision) throw Error("Possível colisão ou acesso dinâmico. Nenhuma edição aplicada.")
          const refs=service.findRenameLocations(primary.file,position,false,false,true)
          if(!refs?.length) throw Error("Símbolo sem referências verificáveis")
          let source=primary.text
          let last=source.length
          for(const ref of [...refs].sort((a,b)=>b.textSpan.start-a.textSpan.start)) {
            const {start,length}=ref.textSpan
            if(ref.fileName!==primary.file || start+length>last || source.slice(start,start+length)!==token.text)
              throw Error("Referências ambíguas ou externas")
            const id=ts.getTokenAtPosition(unit,start)
            if(ts.isShorthandPropertyAssignment(id.parent)) throw Error("Propriedade abreviada exige revisão manual")
            source=source.slice(0,start)+(ref.prefixText??"")+next+(ref.suffixText??"")+source.slice(start+length)
            last=start
            emit(point(primary.file,start))
          }
          const updated=ts.createSourceFile(primary.file,source,options.target,true)
          if(updated.parseDiagnostics.length) throw Error("Sintaxe inválida após renomeação")
          replacement=source
        } else if (query.action === "callers" || query.action === "callees") {
          // Ask the compiler for immediate call hierarchy edges, not lexical matches.
          // Calls via dynamic dispatch, reflection or unlisted files may be absent.
          const prepared=service.prepareCallHierarchy(primary.file,position)
          const candidates=Array.isArray(prepared)?prepared:prepared?[prepared]:[]
          const allowed=candidates.filter((item:any)=>files.has(item.file)&&program.getSourceFile(item.file))
          if(candidates.length!==1 || allowed.length!==1)
            throw Error("Selecione uma declaração de função inequívoca nas fontes autorizadas")
          const target=allowed[0]
          callTarget={...point(target.file,target.selectionSpan.start),name:target.name.slice(0,160),kind:target.kind}
          const incoming=query.action==="callers"
          const calls=incoming?service.provideCallHierarchyIncomingCalls(target.file,target.selectionSpan.start):
            service.provideCallHierarchyOutgoingCalls(target.file,target.selectionSpan.start)
          const sorted=(calls??[]).map((call:any)=>({item:incoming?call.from:call.to,spans:call.fromSpans}))
            .sort((a:any,b:any)=>a.item.file<b.item.file?-1:a.item.file>b.item.file?1:
              a.item.selectionSpan.start-b.item.selectionSpan.start)
          for(const {item,spans} of sorted) {
            const siteFile=incoming?item.file:target.file
            if(!files.has(item.file)||!program.getSourceFile(item.file)||!files.has(siteFile)) {
              omittedExternal+=spans.length
              continue
            }
            const seen=new Set<number>()
            for(const span of [...spans].sort((a:any,b:any)=>a.start-b.start)) {
              if(seen.has(span.start))continue
              seen.add(span.start)
              emit({...point(item.file,item.selectionSpan.start),name:item.name.slice(0,160),kind:item.kind,
                callSite:{...point(siteFile,span.start),length:span.length}})
            }
          }
        } else if (query.action === "symbol_trace") {
          // The compiler groups aliases and re-exports separately. Collect their
          // definitions and uses, but never read a file outside the supplied set.
          const occurrences = new Map<string, {file:string,start:number,length:number,definition:boolean,write:boolean}>()
          function add(ref:any, definition:boolean) {
            if (!files.has(ref.fileName) || !program.getSourceFile(ref.fileName)) { omittedExternal++; return }
            const {start,length}=ref.textSpan
            const key=JSON.stringify([ref.fileName,start,length])
            const prior=occurrences.get(key)
            occurrences.set(key,{file:ref.fileName,start,length,
              definition:definition || ref.isDefinition === true || !!prior?.definition,
              write:ref.isWriteAccess === true || !!prior?.write})
          }
          const groups = service.findReferences(primary.file,position) ?? []
          for (const group of groups) {
            add(group.definition,true)
            for (const ref of group.references) add(ref,false)
          }
          for (const ref of [...occurrences.values()].sort((a,b)=>a.file<b.file?-1:a.file>b.file?1:a.start-b.start || a.length-b.length)) {
            emit({...point(ref.file,ref.start),length:ref.length,
              kind:ref.definition?"declaration":ref.write?"write":"read",name:files.get(ref.file)!.slice(ref.start,ref.start+ref.length).slice(0,160)})
          }
        } else {
          const refs=query.action==="definition" ? service.getDefinitionAtPosition(primary.file,position) : service.getReferencesAtPosition(primary.file,position)
          for(const ref of refs??[]) emit({...point(ref.fileName,ref.textSpan.start),length:ref.textSpan.length,write:ref.isWriteAccess})
        }
        break
      }
      default: throw Error("Ação de análise desconhecida")
    }
    return { ...resultPage({scope:"Somente arquivos autorizados, sem bibliotecas externas",revision,snapshot,pageKey,...(query.action==="symbol_trace"?{analysis:"compiler-reference-groups",omittedExternal}: {}),...(callTarget?{analysis:"compiler-call-hierarchy",direction:query.action,target:callTarget,omittedExternal,partial:true}: {})}, rows, count, skip, budget), replacement }
  } finally {
    clearTimeout(cached.timer)
    if(sources.reduce((n,s)=>n+s.text.length,0)>256*1024 || query.action==="rename_local") release()
    else {
      cached.timer=setTimeout(release,15000)
      cached.timer.unref()
    }
  }
}
