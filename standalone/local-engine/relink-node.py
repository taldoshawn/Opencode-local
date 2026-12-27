#!/usr/bin/env python3
"""Build the Node 24 runnable engine bundle (ARM32 port) from base-2.5.1.zip.

Usage: relink-node.py [output-directory]   (default: ./engine-node)
The output runs with: node --no-warnings <output>/main.mjs serve --stdio ...
Requires Node 24 in PATH (or OC_NODE) to transform the TypeScript adapters.
"""
from pathlib import Path
import json, os, re, shutil, hashlib, subprocess, sys, zipfile

here = Path(__file__).resolve().parent
root = Path(sys.argv[1] if len(sys.argv) > 1 else Path.cwd() / 'engine-node').resolve()
if root.exists():
    shutil.rmtree(root)
root.mkdir(parents=True)

archive = here / 'base-2.5.1.zip'
if hashlib.sha256(archive.read_bytes()).hexdigest() != '9a854cf1ecdd77405f59b5e0e6de1d17d5c384c0fc5a48cdc8c673113d2401a2':
    raise ValueError('Engine resource package changed')
with zipfile.ZipFile(archive) as z:
    z.extractall(root / 'extracted')
bundle = root / 'extracted'
src = here.parent / 'engine'
(root / 'adapters').mkdir()
shutil.copytree(here / 'shims', root / 'shims')

def node_specifier(match):
    quote, spec = match.group(1), match.group(2)
    if spec.startswith('./') or spec.startswith('../'):
        if not Path(spec).suffix:
            spec += '.mjs'
    return f'from {quote}{spec}{quote}'

adapter_names = ['guide', 'effort', 'large-text', 'warp-health', 'workspace-policy', 'project-hub', 'strategy', 'codex-stream', 'codex']
sources = {}
for name in adapter_names:
    text = (src / (name + '.ts')).read_text()
    text = re.sub(r'from\s+(["\'])(\.\.?/[^"\']+)\1', node_specifier, text)
    sources[name] = text
transform = '''
const { stripTypeScriptTypes } = require("node:module");
const fs = require("node:fs");
const input = JSON.parse(fs.readFileSync(0, "utf8"));
const output = {};
for (const [name, code] of Object.entries(input)) output[name] = stripTypeScriptTypes(code, { mode: "transform" });
process.stdout.write(JSON.stringify(output));
'''
node = os.environ.get("OC_NODE", "node")
done = subprocess.run([node, "--no-warnings", "-e", transform], input=json.dumps(sources).encode(), stdout=subprocess.PIPE, check=True)
for name, code in json.loads(done.stdout).items():
    (root / 'adapters' / (name + '.mjs')).write_text(code)

body = (bundle / 'main.js').read_text()

def replace(a, b, n=1):
    global body
    assert body.count(a) == n, (a[:80], body.count(a), n)
    body = body.replace(a, b)

prelude = '''import {createRequire as __ocCreateRequire} from "node:module";
import {fileURLToPath as __ocFileURLToPath} from "node:url";
import __ocBun from "./shims/bun.mjs";
const Bun=__ocBun;
import.meta.require=__ocCreateRequire(import.meta.url);
const __ocAssetPath=(name)=>__ocFileURLToPath(new URL("./extracted/"+name,import.meta.url));
import {codexStep as ocCodex, stopCodex as ocStop} from "./adapters/codex.mjs"
import {guide as ocGuide, refused as ocRefused, localAccessEvents as ocEvents} from "./adapters/guide.mjs"
import {ToolGate as OcToolGate, resourceBudget as ocBudget} from "./adapters/effort.mjs"
import {scopeDirectory as ocCwd, scoped as ocScope, workspaceRefusal as ocPolicy} from "./adapters/workspace-policy.mjs"
import {projectRequest as ocProject} from "./adapters/project-hub.mjs"
import {searchText as ocSearch,rankedText as ocRanked} from "./adapters/large-text.mjs"
import {watchWarp as ocWatch,routeEngineFetch as ocRoute} from "./adapters/warp-health.mjs"
'''
replace('request:!stepLimitReached&&!loaded.session.parentID&&(process.env.OC_ANDROID_MANAGED==="1"||process.env.OC_RESOURCE_LEVEL_FILE)?guide2(prepared.request):prepared.request,options:prepared.options', 'request:ocScope(!stepLimitReached&&(process.env.OC_ANDROID_MANAGED==="1"||process.env.OC_RESOURCE_LEVEL_FILE)?ocGuide(prepared.request,loaded.agent.id===(process.env.OC_CODEX_AGENT||"codex")):prepared.request,()=>activeCwd===undefined ? (loaded.session.location?.workspaceID==null ? loaded.session.location?.directory : undefined) : (activeCwd.environment.local ? activeCwd.absolute : undefined)),options:prepared.options')
# Serialize only admission, never the lifetime of a background session.
prelude += 'let ocAdmission;\n'
replace('let override=input.model===void 0?void 0:yield*resolveModel(input.model);if(existing!==void 0)', '''
return yield*(ocAdmission??=makeUnsafe5(1)).withPermit(gen3(function*(){
if(process.env.OC_ANDROID_MANAGED==="1"||process.env.OC_RESOURCE_LEVEL_FILE){
 const profile=ocBudget().id;
 const capacity=profile==="critical"?0:profile==="economy"?1:2;
 const children=(yield*jobs.runningBackground).filter(job=>job.kind==="subagent");
 if(!capacity||children.length>=capacity&&!children.some(job=>job.childSessionID===existing?.id))
   return yield*new ToolFailure({message:capacity?"Mobile subagent limit reached. Wait for a background result. Do not poll.":"Memory critical. Continue without delegating."});
}
let override=input.model===void 0?void 0:yield*resolveModel(input.model);if(existing!==void 0)''')
replace('backgroundResult2(child.id)}).pipe(map9(', 'backgroundResult2(child.id)}))}).pipe(map9(')
replace('new ToolGate(input.prepared.request.tools)', 'new OcToolGate(input.prepared.request.tools)')
replace('localAccessEvents(input.prepared.request)', 'ocEvents(input.prepared.request)')
replace('providerStream=(localEvents?fromIterable4(localEvents):llm.stream(input.prepared.request,input.prepared.options))', '''cxMode=input.agent===(process.env.OC_CODEX_AGENT||"codex") && process.env.OC_ANDROID_MANAGED==="1",
cxReset=(!cxMode||localEvents)?ocStop(input.sessionID):void 0,
cxCwd=ocCwd(input.prepared.request),cxReq=ocProject(input.prepared.request,cxCwd),
providerStream=(localEvents?fromIterable4(localEvents):cxMode?fromIterableEffect(contextWith2(cxContext=>tryPromise2({try:cxSignal=>ocCodex(input.sessionID,cxCwd,{req:cxReq,signal:cxSignal,model:async(cxRequest,cxAbort,cxCollect)=>{
const events=[];
await runPromiseWith2(cxContext)(llm.stream(cxRequest,input.prepared.options).pipe(runForEach2(ev=>gen3(function*(){
for(const part of cxCollect(ev,events)){
if(!publisher.hasStarted())yield*join(pendingStartSnapshot);
yield*publisher.publish(part);
if(firstOutputAt===void 0&&publisher.outputStarted())firstOutputAt=yield*currentTimeMillis2;
}
}))),{signal:cxAbort});
return events
}}),catch:e=>new Error5({message:"Codex unavailable"})}))):llm.stream(cxReq,input.prepared.options))''')
replace('refused2(input.prepared.request,call.name,call.input)', 'ocPolicy(input.prepared.request,call.name,call.input)??ocRefused(input.prepared.request,call.name,call.input)')
replace('tool.name.startsWith("screen_")?screenScope(', '(tool.name.startsWith("screen_")||tool.name.startsWith("browser_")||tool.name==="apklint_decompile")?screenScope(', 2)
replace('delete env.OPENCODE_CONFIG_CONTENT,delete env.OC_PROJECT_ROOT', 'delete env.OPENCODE_CONFIG_CONTENT,delete env.OC_WARP_PROOF,delete env.OC_PROJECT_HUB,delete env.OC_PROJECT_ROOT')
replace('return{id,name:name2.trim(),capabilities:{input,output,tools:parameters.includes("tools")', 'return{id,name:name2.trim(),effort:parameters.includes("reasoning")||parameters.includes("reasoning_effort"),capabilities:{input,output,tools:parameters.includes("tools")')
replace('name:name2,capabilities,limit,released,cost}of catalog.models){if(models.get(ID45.openrouter,id))continue;models.update(ID45.openrouter,id,(model)=>{model.type="chat",model.name=name2', '''name:name2,capabilities,limit,released,cost,effort}of catalog.models){
let known=models.get(ID45.openrouter,id),levels=["low","medium","high"].map(id=>({id,settings:{reasoning:{effort:id}}}));
if(known){
 if(effort&&!known.variants?.length)models.update(ID45.openrouter,id,(model)=>{if(!model.variants?.length)model.variants=levels});
 continue
}
models.update(ID45.openrouter,id,(model)=>{model.type="chat";if(effort)model.variants=levels;model.name=name2''')
replace('let release=startManagedDevice();try{await', 'let release=startManagedDevice();ocRoute();let ocEnd=ocWatch();try{await')
replace('finally{release?.()}}', 'finally{ocEnd();release?.()}}')
port = (src / 'port.ts').read_text()
tool = port[port.index('name:"search_text",options:'):port.index('name:"project_brief",options:')]
for a, b in [('Schema.Struct', 'Struct'), ('Schema.optionalKey', 'optionalKey2'), ('Schema.Int', 'Int'), ('Schema.String', 'String6'), ('Effect.gen', 'gen3'), ('Effect.tryPromise', 'tryPromise2'), ('Effect.mapError', 'mapError3'), ('Effect.orDie', 'orDie3'), ('rankedText:searchText', 'ocRanked:ocSearch'), ('CLAUDE_CONFIG_DIR', 'CLAUDE_CONFIG_DIR')]:
    tool = tool.replace(a, b)
replace('name:"project_brief",options:', tool + 'name:"project_brief",options:')
assets = sorted(p for p in bundle.iterdir() if p.is_file() and p.name != 'main.js')
for i, asset in enumerate(assets):
    prelude += f'const ocAsset{i}=__ocAssetPath({json.dumps(asset.name)});\n'
    body = body.replace('"/$bunfs/root/' + asset.name + '"', 'ocAsset' + str(i))
    if asset.suffix in {'.txt', '.md'}:
        replace('__require(ocAsset' + str(i) + ')', json.dumps(asset.read_bytes().decode('utf-16le' if 0 in asset.read_bytes() else 'utf-8'), ensure_ascii=True))
prelude += 'const ocResources=[' + ','.join('ocAsset' + str(i) for i in range(len(assets))) + '];if(ocResources.length!==' + str(len(assets)) + ')throw Error("Missing local resources");\n'

# Node-specific runtime patches.
replace('import{Database}from"bun:sqlite";', 'import{Database}from"./shims/bun-sqlite.mjs";')
replace('from"bun:sqlite"', 'from"./shims/bun-sqlite.mjs"', 3)
replace('import("bun:sqlite")', 'import("./shims/bun-sqlite.mjs")')
replace('from"bun:ffi"', 'from"./shims/bun-ffi.mjs"', 2)
replace('with{type:"jsx"}', '')
replace('from"ws"', 'from"./shims/ws.mjs"', 2)
replace('import("ws")', 'import("./shims/ws.mjs")')
replace('(await import("node-fetch")).default', 'globalThis.fetch.bind(globalThis)')
replace('if(arg==="--no-warnings"||arg.startsWith("--disable-warning="))return[arg];return[]}', 'if(arg==="--no-warnings"||arg.startsWith("--disable-warning=")||arg.startsWith("--max-old-space-size="))return[arg];return[]}')
replace('function selfCommand(){let runtime=path5.basename(process.execPath,path5.extname(process.execPath)).toLowerCase();if(runtime!=="bun"&&runtime!=="node"&&runtime!=="nodejs")return[process.execPath];if(!entrypoint)throw Error("Failed to resolve CLI entrypoint");if(runtime==="node"||runtime==="nodejs")return[process.execPath,...nodeFlags(),entrypoint];return[process.execPath,entrypoint]}',
        'function selfCommand(){if(!entrypoint)throw Error("Failed to resolve CLI entrypoint");return[process.execPath,...nodeFlags(),entrypoint]}')
assert '$bunfs' not in body, 'unresolved $bunfs reference in main bundle'

(root / 'main.mjs').write_text(prelude + body)

# Workers run beside main.mjs so new URL("./<worker>.js", import.meta.url) resolves.
photon = (bundle / 'src' / 'photon-worker.js').read_text()
photon_prelude = '''import {createRequire as __ocCreateRequire} from "node:module";
import {fileURLToPath as __ocFileURLToPath} from "node:url";
import.meta.require=__ocCreateRequire(import.meta.url);
const __ocPhotonWasm=__ocFileURLToPath(new URL("./extracted/photon_rs_bg-bq08arze.wasm",import.meta.url));
'''
assert photon.count('"/$bunfs/root/photon_rs_bg-bq08arze.wasm"') == 1
photon = photon.replace('"/$bunfs/root/photon_rs_bg-bq08arze.wasm"', '__ocPhotonWasm')
assert '$bunfs' not in photon, 'unresolved $bunfs reference in photon-worker'
(root / 'photon-worker.js').write_text(photon_prelude + photon)

folder = (bundle / 'src' / 'claude-folder-worker.js').read_text()
folder_prelude = '''import {createRequire as __ocCreateRequire} from "node:module";
import __ocBun from "./shims/bun.mjs";
const Bun=__ocBun;
import.meta.require=__ocCreateRequire(import.meta.url);
'''
assert '$bunfs' not in folder, 'unresolved $bunfs reference in claude-folder-worker'
(root / 'claude-folder-worker.js').write_text(folder_prelude + folder)

(root / 'package.json').write_text(json.dumps({'name': 'opencode-engine-node', 'private': True, 'type': 'module'}, indent=1) + '\n')
print(len(body), 'characters,', len(assets), 'assets ->', root)
