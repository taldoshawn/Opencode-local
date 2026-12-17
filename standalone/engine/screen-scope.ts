export function screenScope(input: unknown, sessionID: string): Record<string, unknown> {
  const args = input && typeof input === "object" && !Array.isArray(input) ? input as Record<string, unknown> : {}
  return { ...args, session_id: sessionID }
}
