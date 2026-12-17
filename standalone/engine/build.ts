import { patch } from "./port"
import path from "node:path"
import { modelsSnapshotPlugin, bundledModelsSnapshot } from "../../core/script/models-snapshot"
import type { BunPlugin } from "bun"
import { discoverPluginRuntimeSpecifiers, pluginRuntimeLoaderCode } from "@opencode/plugin/runtime-modules"
const root=path.resolve(import.meta.dir,"../../..")
const app=process.env.ANDROID_APP!
const android=process.env.ANDROID_BUN!
const abi=process.env.ANDROID_ABI??"arm64-v8a"
const target=abi==="x86_64"?"bun-linux-x64":"bun-linux-arm64"
if(!app||!android)throw new Error("ANDROID_APP and ANDROID_BUN required")
const runtimeEntries=discoverPluginRuntimeSpecifiers()
const runtimeSource=[
 'export const resolveHostPackageRoots=()=>[]',
 'const modules={',
 ...[...runtimeEntries.keys()].map(specifier=>`${JSON.stringify(specifier)}:${pluginRuntimeLoaderCode(specifier,runtimeEntries)},`),
 '}; export const loadRuntimeModules=()=>modules',
].join("\n")
const compiler=path.join(root,"node_modules/.bun/typescript@6.0.3/node_modules/typescript/lib/typescript.js")
if(new Bun.CryptoHasher("sha256").update(await Bun.file(compiler).arrayBuffer()).digest("hex")!=="569177652966bd528c319171c7dd22860dbf72bde116cbc4f644f1d02bb12e39") throw Error("Unexpected TypeScript compiler")
const portability:BunPlugin={name:"android-bionic", setup(build){
  build.onResolve({filter:/^oc-pinned-typescript$/},()=>({path:compiler}))
  build.onResolve({filter:/^oc-managed-device$/},()=>({path:path.join(import.meta.dir,"managed-device.ts")}))
  build.onLoad({filter:/packages\/(?:core\/src\/(?:plugin\/(?:provider\/openrouter|goal)|environment\/local|tool\/plugin\/(?:edit|read|write|patch|grep|glob|shell)|tool\/(?:runtime|mcp)|job(?:\/(?:list|recovery))?|session\/(?:runner\/retry|model-request|compaction|execution\/restart|background|compaction-background|subagent-completion)|file-write|permission|shell|model-retry)|schema\/src\/job|server\/src\/process)\.ts$/},async ({path})=>({contents:patch(path,await Bun.file(path).text()),loader:"ts"}))
  build.onLoad({filter:/plugin[/\\]src[/\\]runtime-modules\.ts$/},()=>({contents:runtimeSource,loader:"ts"}))
  build.onLoad({filter:/[/\\]internal[/\\]httpApi(?:Scalar|Swagger)\.js$/},()=>({contents:'export const css="";export const javascript=""',loader:"js"}))
  build.onLoad({filter:/platform-node-shared[/\\]dist[/\\]NodeWS\.js$/},()=>({contents:'export { createWebSocketStream, extension, Receiver, Sender, subprotocol, WebSocket, WebSocketServer } from "ws"',loader:"js"}))
  build.onLoad({filter:/\/pty\/pty\.bun\.ts$/},async()=>({contents:await Bun.file(path.join(import.meta.dir,"pty.ts")).text(),loader:"ts"}))
  build.onLoad({filter:/\/persistent-pty\/binary\.bun\.ts$/},()=>({contents:'export const available=false; export async function resolveBinary(){throw new Error("Persistent PTYs unavailable on Android")}',loader:"ts"}))
  build.onLoad({filter:/\/filesystem\/fff\.bun\.ts$/},async()=>({contents:(await Bun.file(path.join(root,"packages/core/src/filesystem/fff.workerd.ts")).text()).replaceAll("workerd runtime","Android runtime"),loader:"ts"}))
  build.onLoad({filter:/\/filesystem\/watcher-binding\.ts$/},()=>({contents:'export default function(){throw new Error("Native watcher unavailable on Android")}',loader:"ts"}))
  build.onLoad({filter:/\/machine\/iroh-binding\.ts$/},()=>({contents:'export default async()=>undefined',loader:"ts"}))
  build.onResolve({filter:/^virtual:opencode-app-assets$/},()=>({path:"app-assets",namespace:"android"}))
  build.onLoad({filter:/.*/,namespace:"android"},()=>({contents:'export default ()=>Buffer.from([2,0,0,0,123,125])',loader:"js"}))
}}
const result=await Bun.build({
 entrypoints:[path.join(import.meta.dir,"main.ts"),path.join(root,"packages/cli/src/photon-worker.ts"),path.join(root,"packages/cli/src/claude-folder-worker.ts")],
 plugins:[portability,modelsSnapshotPlugin(await bundledModelsSnapshot())],
 target:"bun", minify:{whitespace:true,syntax:true,identifiers:false}, bytecode:false,
 compile:{target,executablePath:android,outfile:path.join(app,`app/src/main/jniLibs/${abi}/libopencode.so`),autoloadDotenv:false,autoloadBunfig:false,autoloadTsconfig:false,autoloadPackageJson:false,execArgv:["--smol","--use-system-ca","--no-warnings"]},
 define:{OPENCODE_VERSION:'"2.5.1"',OPENCODE_CHANNEL:'"stable"',OPENCODE_ARTIFACT:'"cli"',OPENCODE_LIBC:'"android"',FFF_LIBC:'"android"'},
 external:["node-gyp"],
})
if(!result.success){console.error(result.logs);process.exit(1)}
