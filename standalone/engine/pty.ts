import { dlopen, FFIType as T, ptr } from "bun:ffi"
import type { Opts, Proc, Exit } from "@opencode/core/pty/pty"
import { stripManagedCredentials } from "oc-managed-device"
const lib = dlopen(process.env.OPENCODE_ANDROID_PTY!, {
  oc_spawn: {args:[T.cstring,T.cstring,T.ptr,T.i32,T.ptr,T.i32,T.i32,T.i32,T.ptr],returns:T.i32},
  oc_read: {args:[T.i32,T.ptr,T.i32],returns:T.i32},
  oc_write: {args:[T.i32,T.ptr,T.i32],returns:T.i32},
  oc_resize: {args:[T.i32,T.i32,T.i32],returns:T.i32},
  oc_wait: {args:[T.i32,T.ptr],returns:T.i32},
  oc_signal: {args:[T.i32,T.i32],returns:T.i32},
  oc_signal_foreground: {args:[T.i32,T.i32],returns:T.i32},
  oc_close: {args:[T.i32],returns:T.i32},
}).symbols
const z = (value: string) => { if(value.includes("\0")) throw new Error("NUL in PTY argument"); return Buffer.from(value+"\0") }
export function spawn(file: string, args: string[], opts: Opts): Proc {
  const argv=Buffer.concat([file,...args].map(z))
  const variables = {...process.env, ...opts.env, TERM:opts.name}
  stripManagedCredentials(variables)
  const env=Buffer.concat(Object.entries(variables).filter(([,v])=>v!==undefined).map(([k,v])=>z(`${k}=${v}`)))
  const fdOut=new Int32Array(1)
  const pid=lib.oc_spawn(z(file),z(opts.cwd??process.cwd()),ptr(argv),argv.length,ptr(env),env.length,opts.cols??80,opts.rows??24,ptr(fdOut))
  if(pid<0) throw new Error(`PTY spawn failed (errno ${-pid})`)
  const fd=fdOut[0], data=new Set<(s:string)=>void>(), exits=new Set<(e:Exit)=>void>()
  const buffer=Buffer.alloc(16384), decoder=new TextDecoder(), status=new Int32Array(1)
  let finished: Exit|undefined, pending=Buffer.alloc(0), closed=false
  const flush=()=> { while(pending.length) { const n=lib.oc_write(fd,ptr(pending),pending.length); if(n===-11) break; if(n<=0) throw new Error(`PTY write failed (${-n})`); pending=pending.subarray(n) } }
  const drain=()=> { for(let i=0;i<16;i++) { const n=lib.oc_read(fd,ptr(buffer),buffer.length); if(n<=0) break; const s=decoder.decode(buffer.subarray(0,n),{stream:true}); for(const f of data) f(s) } }
  const timer=setInterval(()=>{
    drain(); try { flush() } catch { pending=Buffer.alloc(0) }
    if(lib.oc_wait(pid,ptr(status))===pid) {
      drain(); const last=decoder.decode(); if(last) for(const f of data) f(last)
      clearInterval(timer); lib.oc_close(fd); closed=true
      const s=status[0]; finished={exitCode:(s&127)?128+(s&127):(s>>8)&255, signal:(s&127)||undefined}
      for(const f of exits) f(finished)
    }
  },32)
  return {pid,
    onData(f){data.add(f);return {dispose(){data.delete(f)}}},
    onExit(f){exits.add(f);if(finished)queueMicrotask(()=>f(finished!));return {dispose(){exits.delete(f)}}},
    write(s){if(closed)throw new Error("PTY closed"); const bytes=Buffer.from(s); if(pending.length+bytes.length>1048576)throw new Error("PTY input limit"); pending=Buffer.concat([pending,bytes]);flush()},
    resize(cols,rows){if(!closed&&lib.oc_resize(fd,cols,rows)<0)throw new Error("Invalid PTY size")},
    kill(signal="SIGTERM"){if(!closed) { const sig=({SIGINT:2,SIGHUP:1,SIGTERM:15,SIGKILL:9} as Record<string,number>)[signal];if(!sig)throw new Error("Unsupported signal");lib.oc_signal_foreground(fd,sig);lib.oc_signal(pid,sig) }},
  }
}
