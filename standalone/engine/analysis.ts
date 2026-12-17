import {createHash} from "node:crypto"
import {currentEffort} from "./effort"

// Lexical inspection of an already authorized page. Never reads a second path.
export function inspect(page: {content:string,offset:number,next?:number}, query:string) {
  const match = /^(outline|imports|duplicates|references)(?: ([$\p{L}_][$\p{L}\p{N}_]*))?$/u.exec(query.trim())
  if (!match || (match[1]==="references") !== !!match[2]) throw Error("Use outline, imports, duplicates ou references Nome")
  const seen = new Map<string,number>()
  const result:string[] = []
  const lines = page.content.split("\n")
  for (const [i,line] of lines.entries()) {
    const n = page.offset+i
    const text = line.trim()
    if (match[1]==="duplicates") {
      if (text.length < 24) continue
      const previous = seen.get(text)
      seen.set(text,n)
      if (previous) result.push(n+" = "+previous)
      continue
    }
    if (match[1]==="outline" && !/\b(?:fun|def|class|interface|enum|record|struct|trait|function|object|fn|type|protocol)\s+[$\p{L}_]|^(?:public|private|protected)\s+[\w<>\[\] ]+\s+\w+\s*\(/u.test(text)) continue
    if (match[1]==="imports" && !/^(?:import\b|from\b|use\b|#include|require\(|export .* from )/.test(text)) continue
    if (match[1]==="references" && !text.match(/[$\p{L}_][$\p{L}\p{N}_]*/gu)?.includes(match[2]!)) continue
    result.push(n+" "+text.slice(0,320))
  }
  return ["Análise lexical da página "+page.offset+" · "+result.length+" ocorrência(s)",...result,
    ...(page.next ? ["Continue com offset="+page.next] : [])].join("\n")
}

type Failure = { session: string, count: number, until: number, kind: string }
const failures = new Map<string, Failure>()
const limit = 512
const ttl = 60_000

function normalize(_key: string, value: unknown) {
  if (value === null || typeof value !== "object" || Array.isArray(value)) return value
  return Object.fromEntries(Object.entries(value).sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0))
}

export function attempt(session: string, name: string, args: unknown, mode = process.env.OC_STRATEGY, now = Date.now) {
  const operation = name === "shell" && args !== null && typeof args === "object" && !Array.isArray(args)
    ? Object.fromEntries(Object.entries(args).filter(([key]) => key !== "description"))
    : args
  const key = createHash("sha256").update(JSON.stringify([session, name, operation], normalize)).digest("hex")
  const effort = currentEffort(mode, session)
  const threshold = effort === "thorough" ? 2 : effort === "light" ? 4 : 3
  function active() {
    const failure = failures.get(key)
    if (failure && failure.until > now()) return failure
    failures.delete(key)
  }
  const previous = active()
  return {
    blocked: (previous?.count ?? 0) >= threshold,
    kind: previous?.kind,
    count: previous?.count ?? 0,
    retryAfterMs: Math.max(0, (previous?.until ?? 0) - now()),
    fail(kind = "tool") {
      const count = (active()?.count ?? 0) + 1
      failures.delete(key)
      const time = now()
      for (const [expired, failure] of failures) {
        if (failure.until <= time) failures.delete(expired)
      }
      failures.set(key, { session, count, until: time + ttl, kind })
      if (failures.size > limit) failures.delete(failures.keys().next().value!)
    },
    pass() { failures.delete(key) },
  }
}


export function progress(session: string) {
  for (const [key, failure] of failures) if (failure.session === session) failures.delete(key)
}
