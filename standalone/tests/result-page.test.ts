import { test, expect } from "bun:test"
import { resultPage } from "../engine/result-page"

test("result pages enforce exact UTF-8 budget and account for omitted oversized rows", () => {
  const rows=Array.from({length:80},(_,id)=>({id,text:id===3?"漢".repeat(10000):"á".repeat(40)}))
  const seen:number[]=[]
  let skip=0, omitted=0
  for(let i=0;i<80;i++) {
    const {output}=resultPage({scope:"fixture"},rows.slice(skip,skip+100),rows.length,skip,1024)
    expect(Buffer.byteLength(output)<=1024).toBeTrue()
    const result=JSON.parse(output)
    seen.push(...result.rows.map((row:{id:number})=>row.id))
    omitted+=result.omittedOversize
    if(result.next===undefined)break
    expect(result.next>skip).toBeTrue()
    skip=result.next
  }
  expect(omitted).toBe(1)
  expect(seen).toEqual(rows.map(row=>row.id).filter(id=>id!==3))
})

test("invalid budget and empty nonterminal pages fail rather than silently looping", () => {
  expect(()=>resultPage({},[],1,0,1024)).toThrow("could not advance")
  expect(()=>resultPage({},[],0,0,512)).toThrow("budget")
  expect(()=>resultPage({huge:"x".repeat(2000)},[],0,0,1024)).toThrow("metadata")
})
