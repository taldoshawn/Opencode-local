// ws-compatible WebSocket client/server for the Node 24 ARM32 engine.
// Implements RFC 6455 for the surface used by the bundle: noServer servers,
// handleUpgrade, connection events, ping/pong, masking, fragmentation and close.
import { EventEmitter } from "node:events"
import crypto from "node:crypto"
import http from "node:http"
import https from "node:https"
import { Duplex } from "node:stream"

const CONNECTING = 0
const OPEN = 1
const CLOSING = 2
const CLOSED = 3
const GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

function normalizeReason(reason) {
  if (reason === undefined || reason === null) return Buffer.alloc(0)
  return Buffer.isBuffer(reason) ? reason : Buffer.from(String(reason), "utf8")
}

export class Sender {
  constructor() {
    this._mask = null
  }
  static frame(opcode, payload, mask = false) {
    const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload ?? "")
    const length = data.length
    const extra = length < 126 ? 0 : length < 65536 ? 2 : 8
    const header = Buffer.allocUnsafe(2 + extra + (mask ? 4 : 0))
    header[0] = 0x80 | (opcode & 0x0f)
    let offset = 2
    if (length < 126) {
      header[1] = length
    } else if (length < 65536) {
      header[1] = 126
      header.writeUInt16BE(length, 2)
      offset = 4
    } else {
      header[1] = 127
      header.writeUInt32BE(Math.floor(length / 0x100000000), 2)
      header.writeUInt32BE(length >>> 0, 6)
      offset = 10
    }
    if (!mask) return Buffer.concat([header, data])
    header[1] |= 0x80
    const key = crypto.randomBytes(4)
    key.copy(header, offset)
    const masked = Buffer.allocUnsafe(length)
    for (let index = 0; index < length; index++) masked[index] = data[index] ^ key[index & 3]
    return Buffer.concat([header, masked])
  }
}

export class Receiver {
  constructor() {
    this.buffer = Buffer.alloc(0)
  }
  push(chunk) {
    this.buffer = this.buffer.length ? Buffer.concat([this.buffer, chunk]) : chunk
    const frames = []
    for (;;) {
      const buffer = this.buffer
      if (buffer.length < 2) break
      const fin = (buffer[0] & 0x80) !== 0
      const opcode = buffer[0] & 0x0f
      const masked = (buffer[1] & 0x80) !== 0
      let length = buffer[1] & 0x7f
      let offset = 2
      if (length === 126) {
        if (buffer.length < 4) break
        length = buffer.readUInt16BE(2)
        offset = 4
      } else if (length === 127) {
        if (buffer.length < 10) break
        const high = buffer.readUInt32BE(2)
        if (high > 0x1fffff) throw Object.assign(new Error("Frame length out of range"), { code: 1009 })
        length = high * 0x100000000 + buffer.readUInt32BE(6)
        offset = 10
      }
      if (opcode >= 0x8 && (length > 125 || !fin)) throw Object.assign(new Error("Invalid control frame"), { code: 1002 })
      const maskOffset = offset
      if (masked) offset += 4
      if (buffer.length < offset + length) break
      let payload = buffer.subarray(offset, offset + length)
      if (masked) {
        const key = buffer.subarray(maskOffset, maskOffset + 4)
        const copy = Buffer.allocUnsafe(length)
        for (let index = 0; index < length; index++) copy[index] = payload[index] ^ key[index & 3]
        payload = copy
      } else {
        payload = Buffer.from(payload)
      }
      this.buffer = buffer.subarray(offset + length)
      frames.push({ fin, opcode, payload, masked })
    }
    return frames
  }
}

class SocketCore extends EventEmitter {
  constructor(options = {}) {
    super()
    this._isServer = !!options.server
    this._maxPayload = options.maxPayload || 0
    this._receiver = new Receiver()
    this._paused = false
    this._queue = []
    this._fragments = null
    this._fragmentOpcode = 0
    this._fragmentLength = 0
    this._closeEmitted = false
    this._closeSent = false
    this._closeInfo = null
    this._closeTimer = null
    this._socket = null
    this.readyState = CONNECTING
    this.binaryType = "nodebuffer"
    this.onopen = null
    this.onmessage = null
    this.onerror = null
    this.onclose = null
    this._server = null
  }

  get OPEN() { return OPEN }
  get CONNECTING() { return CONNECTING }
  get CLOSING() { return CLOSING }
  get CLOSED() { return CLOSED }

  get bufferedAmount() {
    return this._socket ? this._socket.writableLength : 0
  }

  _attachSocket(socket, head) {
    this._socket = socket
    this.readyState = OPEN
    try { socket.setNoDelay(true) } catch {}
    socket.on("data", (chunk) => this._onData(chunk))
    socket.on("error", (error) => {
      this._emitError(error)
      this._scheduleFinalize(1006, Buffer.alloc(0), 250)
    })
    socket.on("close", () => {
      const info = this._closeInfo
      this._finalize(info ? info.code : 1006, info ? info.reason : Buffer.alloc(0))
    })
    if (head && head.length) queueMicrotask(() => this._onData(head))
  }

  _emitError(error) {
    if (typeof this.onerror === "function") {
      try { this.onerror({ type: "error", message: error?.message || String(error), error, target: this }) } catch {}
    }
    if (this.listenerCount("error") > 0) this.emit("error", error)
  }

  _onData(chunk) {
    if (this.readyState === CLOSED || this._closeEmitted) return
    let frames
    try {
      frames = this._receiver.push(chunk)
    } catch (error) {
      this._fail(error?.code === 1009 ? 1009 : 1002, error)
      return
    }
    for (const frame of frames) {
      if (this._closeEmitted) break
      this._onFrame(frame)
    }
  }

  _onFrame(frame) {
    const { fin, opcode, payload } = frame
    if (opcode === 0x8) {
      if (payload.length === 1) { this._fail(1002, new Error("Invalid close frame")); return }
      let code = 1005
      let reason = Buffer.alloc(0)
      if (payload.length >= 2) {
        code = payload.readUInt16BE(0)
        reason = Buffer.from(payload.subarray(2))
      }
      this._closeInfo = { code, reason }
      if (this.readyState === OPEN) this._sendCloseFrame(code === 1005 ? 1000 : code, reason)
      this.readyState = CLOSING
      try { this._socket?.end() } catch {}
      this._scheduleFinalize(code, reason, 1000)
      return
    }
    if (opcode === 0x9) {
      if (this.readyState === OPEN) this._writeFrame(0xA, payload)
      if (this.listenerCount("ping") > 0) this.emit("ping", payload)
      return
    }
    if (opcode === 0xA) {
      if (this.listenerCount("pong") > 0) this.emit("pong", payload)
      return
    }
    if (opcode === 0x0) {
      if (!this._fragments) { this._fail(1002, new Error("Unexpected continuation frame")); return }
      this._fragments.push(payload)
      this._fragmentLength += payload.length
      if (this._maxPayload && this._fragmentLength > this._maxPayload) { this._fail(1009, new Error("Max payload size exceeded")); return }
      if (fin) {
        const data = Buffer.concat(this._fragments)
        const op = this._fragmentOpcode
        this._fragments = null
        this._deliver(op, data)
      }
      return
    }
    if (opcode === 0x1 || opcode === 0x2) {
      if (this._fragments) { this._fail(1002, new Error("Unexpected data frame during fragmentation")); return }
      if (this._maxPayload && payload.length > this._maxPayload) { this._fail(1009, new Error("Max payload size exceeded")); return }
      if (fin) this._deliver(opcode, payload)
      else {
        this._fragments = [payload]
        this._fragmentOpcode = opcode
        this._fragmentLength = payload.length
      }
      return
    }
    this._fail(1002, new Error(`Unsupported opcode ${opcode}`))
  }

  _deliver(opcode, data) {
    if (this._paused) {
      this._queue.push({ opcode, data })
      return
    }
    this._emitMessage(opcode, data)
  }

  _emitMessage(opcode, data) {
    const isBinary = opcode === 0x2
    if (this.listenerCount("message") > 0) this.emit("message", data, isBinary)
    if (typeof this.onmessage === "function") {
      let payload
      if (!isBinary) payload = data.toString("utf8")
      else if (this.binaryType === "arraybuffer") payload = data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength)
      else payload = data
      try { this.onmessage({ type: "message", data: payload, target: this }) } catch (error) { this._emitError(error) }
    }
  }

  _writeFrame(opcode, payload, callback) {
    if (!this._socket || this._socket.destroyed || !this._socket.writable) {
      callback?.(new Error("Socket is not writable"))
      return false
    }
    try {
      this._socket.write(Sender.frame(opcode, payload, !this._isServer), () => callback?.())
      return true
    } catch (error) {
      callback?.(error)
      return false
    }
  }

  send(data, options, callback) {
    if (typeof options === "function") {
      callback = options
      options = {}
    }
    options = options || {}
    const done = typeof callback === "function" ? callback : null
    if (this.readyState !== OPEN) {
      const error = new Error("WebSocket is not open")
      if (done) done(error)
      else this._emitError(error)
      return
    }
    let opcode
    let payload
    if (Array.isArray(data)) {
      if (data.every((part) => typeof part === "string")) {
        opcode = 0x1
        payload = Buffer.from(data.join(""), "utf8")
      } else {
        opcode = 0x2
        payload = Buffer.concat(data.map((part) => {
          if (typeof part === "string") return Buffer.from(part, "utf8")
          if (Buffer.isBuffer(part)) return part
          if (ArrayBuffer.isView(part)) return Buffer.from(part.buffer, part.byteOffset, part.byteLength)
          if (part instanceof ArrayBuffer) return Buffer.from(part)
          return Buffer.from(String(part), "utf8")
        }))
      }
    } else if (typeof data === "string") {
      opcode = 0x1
      payload = Buffer.from(data, "utf8")
    } else if (Buffer.isBuffer(data)) {
      opcode = 0x2
      payload = data
    } else if (ArrayBuffer.isView(data)) {
      opcode = 0x2
      payload = Buffer.from(data.buffer, data.byteOffset, data.byteLength)
    } else if (data instanceof ArrayBuffer) {
      opcode = 0x2
      payload = Buffer.from(data)
    } else if (data && typeof data.arrayBuffer === "function") {
      data.arrayBuffer().then((buffer) => this.send(Buffer.from(buffer), options, callback), (error) => done?.(error))
      return
    } else {
      opcode = 0x1
      payload = Buffer.from(String(data), "utf8")
    }
    if (typeof options.binary === "boolean") {
      if (options.binary && opcode === 0x1) opcode = 0x2
      else if (!options.binary && opcode === 0x2) opcode = 0x1
    }
    this._writeFrame(opcode, payload, done)
  }

  ping(data, maskOrCallback, maybeCallback) {
    let callback = typeof maskOrCallback === "function" ? maskOrCallback : maybeCallback
    if (typeof data === "function") {
      callback = data
      data = undefined
    }
    let payload = Buffer.alloc(0)
    if (data !== undefined && data !== null) {
      if (typeof data === "string") payload = Buffer.from(data, "utf8")
      else if (Buffer.isBuffer(data)) payload = data.subarray(0, 125)
      else if (ArrayBuffer.isView(data)) payload = Buffer.from(data.buffer, data.byteOffset, Math.min(data.byteLength, 125))
      else payload = Buffer.from(String(data), "utf8").subarray(0, 125)
    }
    if (this.readyState !== OPEN) {
      if (typeof callback === "function") callback(new Error("WebSocket is not open"))
      return
    }
    this._writeFrame(0x9, payload, typeof callback === "function" ? callback : undefined)
  }

  _sendCloseFrame(code, reason) {
    if (this._closeSent) return
    this._closeSent = true
    let payload
    const reasonBuffer = normalizeReason(reason).subarray(0, 123)
    if (code === undefined || code === 1005 || code === 1006) {
      payload = Buffer.alloc(0)
    } else {
      payload = Buffer.allocUnsafe(2 + reasonBuffer.length)
      payload.writeUInt16BE(code & 0xffff, 0)
      reasonBuffer.copy(payload, 2)
    }
    try {
      if (this._socket && !this._socket.destroyed && this._socket.writable) {
        this._socket.write(Sender.frame(0x8, payload, !this._isServer))
      }
    } catch {}
  }

  close(code, reason) {
    if (typeof code === "string") {
      reason = code
      code = 1000
    }
    if (this.readyState === CLOSED || this.readyState === CLOSING) return
    const outgoingCode = code === undefined ? 1000 : code
    const outgoingReason = normalizeReason(reason)
    this._closeInfo = { code: outgoingCode, reason: outgoingReason }
    this.readyState = CLOSING
    this._sendCloseFrame(outgoingCode, outgoingReason)
    try {
      if (this._socket && !this._socket.destroyed) this._socket.end()
    } catch {}
    this._scheduleFinalize(outgoingCode, outgoingReason, 1000)
  }

  terminate() {
    if (this.readyState === CLOSED) return
    this.readyState = CLOSING
    try { this._socket?.destroy() } catch {}
    this._finalize(1006, Buffer.alloc(0))
  }

  pause() {
    this._paused = true
  }

  resume() {
    if (!this._paused) return
    this._paused = false
    const queue = this._queue
    this._queue = []
    for (const item of queue) this._emitMessage(item.opcode, item.data)
  }

  _fail(code, error) {
    this._emitError(error)
    this._closeInfo = { code, reason: Buffer.alloc(0) }
    if (this.readyState === OPEN) {
      this.readyState = CLOSING
      this._sendCloseFrame(code, Buffer.alloc(0))
      try { this._socket?.end() } catch {}
    }
    this._scheduleFinalize(code, Buffer.alloc(0), 400)
  }

  _scheduleFinalize(code, reason, delay) {
    if (this._closeEmitted) return
    if (this._closeTimer) return
    this._closeTimer = setTimeout(() => {
      this._closeTimer = null
      this._finalize(code, reason)
    }, delay)
    this._closeTimer.unref?.()
  }

  _finalize(code, reason) {
    if (this._closeEmitted) return
    this._closeEmitted = true
    this.readyState = CLOSED
    if (this._closeTimer) {
      clearTimeout(this._closeTimer)
      this._closeTimer = null
    }
    const buffer = Buffer.isBuffer(reason) ? reason : Buffer.from(String(reason ?? ""), "utf8")
    if (this._server) {
      this._server.clients.delete(this)
      this._server.emit("__client-close")
    }
    if (this.listenerCount("close") > 0) this.emit("close", code, buffer)
    if (typeof this.onclose === "function") {
      try {
        this.onclose({ type: "close", code, reason: buffer.toString("utf8"), wasClean: code !== 1006 && code !== 1005 && code !== 1015, target: this })
      } catch {}
    }
  }
}

class WebSocketConnection extends SocketCore {
  constructor(socket, options = {}) {
    super({ server: true, maxPayload: options.maxPayload || 0 })
    this._attachSocket(socket, options.head)
  }
}

export class WebSocket extends SocketCore {
  constructor(address, protocolsOrOptions, maybeOptions) {
    let protocols
    let options = {}
    if (Array.isArray(protocolsOrOptions)) protocols = protocolsOrOptions
    else if (protocolsOrOptions && typeof protocolsOrOptions === "object") options = protocolsOrOptions
    if (maybeOptions && typeof maybeOptions === "object") options = { ...many(maybeOptions), ...options }
    super({ server: false, maxPayload: options.maxPayload || 0 })
    this.url = String(address && typeof address === "object" && "href" in address ? address.href : address)
    let parsed
    try { parsed = new URL(this.url) } catch (error) { throw error }
    if (parsed.protocol !== "ws:" && parsed.protocol !== "wss:") throw new TypeError(`Invalid WebSocket URL: ${this.url}`)
    this._secure = parsed.protocol === "wss:"
    const secure = this._secure
    const transport = secure ? https : http
    const key = crypto.randomBytes(16).toString("base64")
    const headers = {
      Connection: "Upgrade",
      Upgrade: "websocket",
      "Sec-WebSocket-Key": key,
      "Sec-WebSocket-Version": "13",
      ...(options.headers || {}),
    }
    if (protocols && protocols.length) headers["Sec-WebSocket-Protocol"] = protocols.join(", ")
    if (parsed.username || parsed.password) {
      const credentials = `${decodeURIComponent(parsed.username)}:${decodeURIComponent(parsed.password)}`
      headers.Authorization = "Basic " + Buffer.from(credentials, "utf8").toString("base64")
    }
    let settled = false
    const fail = (error) => {
      if (settled) return
      settled = true
      this.readyState = CLOSED
      this._emitError(error)
      this._finalize(1006, Buffer.alloc(0))
    }
    const request = transport.request({
      hostname: parsed.hostname,
      port: parsed.port || (secure ? 443 : 80),
      path: (parsed.pathname || "/") + (parsed.search || ""),
      method: "GET",
      headers,
      agent: options.agent,
      rejectUnauthorized: options.rejectUnauthorized,
      servername: options.servername || parsed.hostname,
    })
    this._request = request
    request.on("upgrade", (response, socket, head) => {
      if (settled) {
        socket.destroy()
        return
      }
      const expected = crypto.createHash("sha1").update(key + GUID).digest("base64")
      if (response.statusCode !== 101 || response.headers["sec-websocket-accept"] !== expected) {
        socket.destroy()
        fail(new Error(`Invalid WebSocket handshake response: ${response.statusCode}`))
        return
      }
      settled = true
      if (response.headers["sec-websocket-protocol"]) this.protocol = response.headers["sec-websocket-protocol"]
      this._attachSocket(socket, head)
      this.emit("open")
      if (typeof this.onopen === "function") {
        try { this.onopen({ type: "open", target: this }) } catch {}
      }
    })
    request.on("response", (response) => {
      response.resume()
      fail(new Error(`Unexpected server response: ${response.statusCode}`))
    })
    request.on("error", (error) => fail(error))
    request.end()
  }

  close(code, reason) {
    if (this.readyState === CONNECTING) {
      try { this._request?.destroy() } catch {}
      this._closeInfo = { code: 1006, reason: normalizeReason(reason) }
      this._emitError(new Error("WebSocket was closed before the connection was established"))
      this._finalize(1006, normalizeReason(reason))
      return
    }
    super.close(code, reason)
  }
}

WebSocket.CONNECTING = CONNECTING
WebSocket.OPEN = OPEN
WebSocket.CLOSING = CLOSING
WebSocket.CLOSED = CLOSED

export class WebSocketServer extends EventEmitter {
  constructor(options = {}, callback) {
    super()
    if (typeof options === "function") {
      callback = options
      options = {}
    }
    this.options = options || {}
    this.clients = new Set()
    this._maxPayload = this.options.maxPayload || 0
    this._server = null
    this._ownServer = false
    this._closed = false
    this._closing = false
    if (typeof callback === "function") this.on("connection", callback)
    if (this.options.noServer) return
    const handler = (req, res) => {
      res.writeHead(426, { "Content-Type": "text/plain" })
      res.end("Upgrade Required")
    }
    const server = this.options.server || http.createServer(handler)
    this._ownServer = !this.options.server
    this._attach(server)
    if (this.options.port !== undefined || this.options.host !== undefined) {
      server.listen(this.options.port ?? 0, this.options.host, () => this.emit("listening"))
    }
  }

  address() {
    return this._server?.address() ?? null
  }

  _emitError(error) {
    if (this.listenerCount("error") > 0) this.emit("error", error)
  }

  _attach(server) {
    this._server = server
    this._onUpgrade = (req, socket, head) => this.handleUpgrade(req, socket, head)
    server.on("upgrade", this._onUpgrade)
    this._onServerError = (error) => this._emitError(error)
    server.on("error", this._onServerError)
    this._onServerClose = () => this.emit("close")
    server.on("close", this._onServerClose)
  }

  handleUpgrade(request, socket, head, callback) {
    if (this._closed) {
      try { socket.destroy() } catch {}
      return
    }
    const key = request.headers["sec-websocket-key"]
    const upgrade = String(request.headers.upgrade || "").toLowerCase()
    const version = String(request.headers["sec-websocket-version"] || "")
    if (!key || upgrade !== "websocket" || version !== "13") {
      try {
        socket.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
        socket.destroy()
      } catch {}
      return
    }
    const accept = crypto.createHash("sha1").update(String(key) + GUID).digest("base64")
    const offered = String(request.headers["sec-websocket-protocol"] || "")
      .split(",")
      .map((value) => value.trim())
      .filter(Boolean)
    let selected
    if (offered.length) {
      if (typeof this.options.handleProtocols === "function") selected = this.options.handleProtocols(new Set(offered), request)
      else selected = offered[0]
    }
    const lines = [
      "HTTP/1.1 101 Switching Protocols",
      "Upgrade: websocket",
      "Connection: Upgrade",
      `Sec-WebSocket-Accept: ${accept}`,
    ]
    if (selected) lines.push(`Sec-WebSocket-Protocol: ${selected}`)
    try {
      socket.setNoDelay?.(true)
      socket.write(lines.join("\r\n") + "\r\n\r\n")
    } catch {
      try { socket.destroy() } catch {}
      return
    }
    const ws = new WebSocketConnection(socket, { maxPayload: this._maxPayload, head })
    ws._server = this
    this.clients.add(ws)
    if (typeof callback === "function") callback(ws, request)
    this.emit("connection", ws, request)
  }

  close(callback) {
    if (this._closed) {
      if (typeof callback === "function") process.nextTick(callback)
      return
    }
    if (typeof callback === "function") this.once("__closed", callback)
    if (this._closing) return
    this._closing = true
    const finish = () => {
      if (this._closed) return
      this._closed = true
      if (this._server) {
        this._server.off("upgrade", this._onUpgrade)
        this._server.off("error", this._onServerError)
        if (this._ownServer) {
          let called = false
          const done = () => {
            if (called) return
            called = true
            this.emit("__closed")
          }
          try {
            this._server.close(done)
            this._server.closeIdleConnections?.()
            const timer = setTimeout(() => {
              try { this._server.closeAllConnections?.() } catch {}
              done()
            }, 500)
            timer.unref?.()
          } catch {
            done()
          }
          return
        }
      }
      this.emit("__closed")
    }
    if (this.clients.size === 0) {
      process.nextTick(finish)
      return
    }
    const onClientClose = () => {
      if (this.clients.size === 0) {
        this.off("__client-close", onClientClose)
        finish()
      }
    }
    this.on("__client-close", onClientClose)
  }
}

function many(value) {
  return value || {}
}

export const subprotocol = {
  parse(header) {
    if (header === undefined || header === null || header === "") return false
    return String(header).split(",").map((value) => value.trim()).filter(Boolean)
  },
  format(protocols) {
    return protocols.join(", ")
  },
  isProtocol(value) {
    return typeof value === "string" && /^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$/.test(value)
  },
}

export class extension extends EventEmitter {
  constructor(name = "") {
    super()
    this.name = name
  }
}

export function createWebSocketStream(ws, options = {}) {
  const duplex = new Duplex({
    ...options,
    read() {
      ws.resume?.()
    },
    write(chunk, encoding, callback) {
      ws.send(chunk, { binary: !(typeof chunk === "string") }, (error) => callback(error || null))
    },
    destroy(error, callback) {
      try { ws.close(1000) } catch {}
      callback(error)
    },
  })
  ws.on("message", (data, isBinary) => {
    if (!isBinary) duplex.push(data.toString("utf8"))
    else duplex.push(data)
  })
  ws.on("close", (code, reason) => {
    duplex.push(null)
    if (code !== 1000 && code !== 1001) duplex.destroy(new Error(`WebSocket closed with code ${code}${reason?.length ? ": " + reason.toString("utf8") : ""}`))
  })
  ws.on("error", (error) => duplex.destroy(error))
  return duplex
}

export default WebSocket
