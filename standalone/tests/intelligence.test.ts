import {test,expect} from "bun:test"
import {resolve} from "node:path"
import {analyze as query, versionOf} from "../engine/intelligence"
const ts=(await import(resolve(process.env.OPENCODE_SOURCE!,"node_modules/.bun/typescript@6.0.3/node_modules/typescript/lib/typescript.js"))).default
const analyze=(sources:Parameters<typeof query>[0],input:Parameters<typeof query>[1])=>query(sources,input,ts)
const source=(text:string)=>[{file:"/virtual/a.ts",text}]
test("incremental versions, no stale symbols, diagnostics and pages",async()=>{
  const run=async(text:string,action="symbols",skip=0)=>JSON.parse((await analyze(source(text),{action,skip})).output)
  expect((await run("function old(){}")).rows[0].name).toBe("old")
  expect((await run("function fresh(){}")).rows[0].name).toBe("fresh")
  expect((await run("const a:string=2","diagnostics")).count).toBeGreaterThan(0)
  const text=Array.from({length:101},(_,i)=>"const s"+i+"="+i).join("\n")
  let cursor=0, seen:string[]=[]
  do {
    const report=await run(text,"symbols",cursor)
    expect(report.omittedOversize).toBe(0)
    seen.push(...report.rows.map((row:{name:string})=>row.name))
    if(report.next===undefined) break
    expect(report.next>cursor).toBeTrue()
    cursor=report.next
  } while(cursor<101)
  expect(seen).toEqual(Array.from({length:101},(_,i)=>"s"+i))
})
test("refuse collisions, stale revisions, local shorthand and property changes",async()=>{
  for(const body of ["const y=2;return x","return {x}","return eval('x')","return x"]){
    const text="function f(x:number){"+body+"}"
    await expect(analyze(source(text),{line:1,column:12,action:"rename_local",newName:"y",
      revision:body==="return x"?"stale":versionOf(text)})).rejects.toThrow()
  }
})

test("compiler impact resolves imports and transitive re-exports inside the authorized source set",async()=>{
  const sources=[
    {file:"/virtual/core.ts",text:"export const total=42"},
    {file:"/virtual/service.ts",text:"export {total} from './core'"},
    {file:"/virtual/test.ts",text:"import {total} from './service'; const result=total"},
    {file:"/virtual/other.ts",text:"import missing from 'unavailable'; const result=missing"},
  ]
  const report=JSON.parse((await analyze(sources,{action:"impact"})).output)
  expect(report.rows.map((row:{file:string,distance:number})=>[row.file,row.distance])).toEqual([
    ["/virtual/service.ts",1],["/virtual/test.ts",2],
  ])
  expect(report.unresolved).toBe(1)
  const updated=sources.map((item,i)=>i===2?{...item,text:"const result=42"}:item)
  await expect(analyze(updated,{action:"impact",snapshot:report.snapshot})).rejects.toThrow("Source snapshot changed")
  const fresh=JSON.parse((await analyze(updated,{action:"impact"})).output)
  expect(fresh.rows.map((row:{file:string})=>row.file)).toEqual(["/virtual/service.ts"])
})

test("compiler symbol trace follows explicit import aliases and excludes unrelated declarations",async()=>{
  const sources=[{file:"/virtual/core.ts",text:"export function total(){ return 42 }"},
    {file:"/virtual/client.ts",text:"import {total as sum} from './core'; const a=sum();"},
    {file:"/virtual/unrelated.ts",text:"export function total(){ return 0 }"}]
  const input={action:"symbol_trace",line:1,column:17,budgetBytes:1024}
  const report=JSON.parse((await analyze(sources,input)).output)
  expect(report.analysis).toBe("compiler-reference-groups")
  expect(report.rows.some((row:any)=>row.file==="/virtual/core.ts" && row.kind==="declaration")).toBeTrue()
  expect(report.rows.some((row:any)=>row.file==="/virtual/client.ts" && row.name==="sum" && row.kind==="read")).toBeTrue()
  expect(report.rows.every((row:any)=>row.file!=="/virtual/unrelated.ts")).toBeTrue()
  await expect(analyze(sources,{...input,action:"references",pageKey:report.pageKey})).rejects.toThrow("Analysis query changed")
  const same=JSON.parse((await analyze(sources,{...input,snapshot:report.snapshot,pageKey:report.pageKey})).output)
  expect(same.rows).toEqual(report.rows)
})



test("compiler call hierarchy identifies direct callers and callees without unrelated symbols", async()=>{
  const sources=[{file:"/virtual/core.ts",text:"export function total(){ return leaf() }\nfunction leaf(){ return 42 }"},
    {file:"/virtual/client.ts",text:"import {total} from './core'; function run(){ return total()+total() }"},
    {file:"/virtual/unrelated.ts",text:"function total(){ return 0 } function other(){ return total() } export {other}"}]
  const input={line:1,column:17,budgetBytes:1024}
  const incoming=JSON.parse((await analyze(sources,{...input,action:"callers"})).output)
  expect(incoming.analysis).toBe("compiler-call-hierarchy")
  expect(incoming.partial).toBeTrue()
  expect(incoming.rows.map((row:any)=>[row.file,row.name])).toEqual([["/virtual/client.ts","run"],["/virtual/client.ts","run"]])
  expect(incoming.rows[0].callSite.column < incoming.rows[1].callSite.column).toBeTrue()
  const outgoing=JSON.parse((await analyze(sources,{...input,action:"callees"})).output)
  expect(outgoing.rows.map((row:any)=>[row.file,row.name])).toEqual([["/virtual/core.ts","leaf"]])
  expect(outgoing.rows[0].callSite.file).toBe("/virtual/core.ts")
  await expect(analyze(sources,{...input,action:"callees",pageKey:incoming.pageKey})).rejects.toThrow("Analysis query changed")
})
