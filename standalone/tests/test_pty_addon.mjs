// Exercises the N-API PTY addon through the same shim the Node engine uses.
// Usage: node test_pty_addon.mjs <libocpty.so>
import assert from "node:assert/strict"
import { dlopen, FFIType } from "../local-engine/shims/bun-ffi.mjs"

const addonPath = process.argv[2]
assert.ok(addonPath, "usage: node test_pty_addon.mjs <libocpty.so>")
const lib = dlopen(addonPath, {
  oc_spawn: { args: [FFIType.cstring, FFIType.cstring, FFIType.ptr, FFIType.i32, FFIType.ptr, FFIType.i32, FFIType.i32, FFIType.i32, FFIType.ptr], returns: FFIType.i32 },
  oc_read: { args: [FFIType.i32, FFIType.ptr, FFIType.i32], returns: FFIType.i32 },
  oc_write: { args: [FFIType.i32, FFIType.ptr, FFIType.i32], returns: FFIType.i32 },
  oc_resize: { args: [FFIType.i32, FFIType.i32, FFIType.i32], returns: FFIType.i32 },
  oc_wait: { args: [FFIType.i32, FFIType.ptr], returns: FFIType.i32 },
  oc_signal: { args: [FFIType.i32, FFIType.i32], returns: FFIType.i32 },
  oc_signal_foreground: { args: [FFIType.i32, FFIType.i32], returns: FFIType.i32 },
  oc_close: { args: [FFIType.i32], returns: FFIType.i32 },
}).symbols

const args = Buffer.from("/bin/sh\0", "utf8")
const env = Buffer.from("PATH=/usr/bin:/bin:/system/bin\0TERM=xterm\0", "utf8")
const master = new Int32Array(1)
const pid = lib.oc_spawn("/bin/sh", "/", args, args.length, env, env.length, 80, 24, master)
assert.ok(pid > 0, `oc_spawn failed: ${pid}`)
const fd = master[0]
assert.ok(fd >= 0, `oc_spawn returned an invalid master fd: ${fd}`)
assert.equal(lib.oc_resize(fd, 100, 30), 0)
assert.equal(lib.oc_resize(fd, 0, 0), -22)
assert.equal(lib.oc_signal_foreground(fd, 0), 0)
const status = new Int32Array(1)
assert.equal(lib.oc_wait(pid, status), 0)

const command = Buffer.from("printf 'OC_%s_OK\\n' PTY\n", "utf8")
assert.equal(lib.oc_write(fd, command, command.length), command.length)
const buffer = Buffer.alloc(4096)
let output = ""
const deadline = Date.now() + 5000
while (!output.includes("OC_PTY_OK") && Date.now() < deadline) {
  const count = lib.oc_read(fd, buffer, buffer.length)
  if (count > 0) output += buffer.subarray(0, count).toString("utf8")
  else {
    assert.notEqual(count, -9, "oc_read reported EBADF while the PTY was open")
    await new Promise((resolve) => setTimeout(resolve, 10))
  }
}
assert.ok(output.includes("OC_PTY_OK"), `PTY shell did not run the command: ${JSON.stringify(output.slice(0, 400))}`)

assert.equal(lib.oc_signal(pid, 9), 0)
const exitDeadline = Date.now() + 3000
let reaped = 0
while (Date.now() < exitDeadline) {
  reaped = lib.oc_wait(pid, status)
  if (reaped === pid) break
  await new Promise((resolve) => setTimeout(resolve, 10))
}
assert.equal(reaped, pid, "PTY child did not exit after SIGKILL")
assert.equal(status[0] & 0x7f, 9, `unexpected wait status ${status[0]}`)
assert.equal(lib.oc_close(fd), 0)
assert.ok(lib.oc_read(fd, buffer, 16) < 0, "oc_read must fail after close")
console.log(`PTY addon OK (pid ${pid})`)
