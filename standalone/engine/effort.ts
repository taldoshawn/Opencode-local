import fs from "node:fs"
import path from "node:path"

export type Effort = "light" | "standard" | "thorough"

export function currentEffort(legacy = process.env.OC_STRATEGY, session?: string): Effort {
  const file = process.env.OC_HARNESS_EFFORT_FILE
  if (file) {
    // Session overrides share the app's atomic settings file. Ignore malformed
    // or oversized data and never derive a path from a session identifier.
    if (session && /^ses_[a-zA-Z0-9_-]{1,100}$/.test(session)) {
      try {
        const overrides = path.join(path.dirname(file), "harness-effort-sessions.json")
        const stats = fs.lstatSync(overrides)
        if (stats.isFile() && stats.size <= 65536) {
          const map = JSON.parse(fs.readFileSync(overrides, "utf8"))
          const value = Object.hasOwn(map, session) ? map[session] : undefined
          if (value === "light" || value === "standard" || value === "thorough") return value
        }
      } catch { /* Fall back to the default effort. */ }
    }
    try {
      const stats = fs.lstatSync(file)
      if (stats.isFile() && stats.size <= 16) {
        const value = fs.readFileSync(file, "utf8").trim()
        if (value === "light" || value === "standard" || value === "thorough") return value
      }
    } catch {
      // A missing setting uses the migrated default.
    }
  }
  return legacy === "Fast" ? "light" : legacy === "Max" ? "thorough" : "standard"
}
