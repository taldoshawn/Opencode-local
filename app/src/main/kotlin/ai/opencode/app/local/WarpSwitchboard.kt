package ai.opencode.app.local

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger

/** Stable loopback front, as instalar-termux's oc-switchboard.js. Existing connections keep their backend. */
class WarpSwitchboard(port: Int = 40000) : Closeable {
    private val server = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    private val backend = AtomicInteger(0)
    private val permits = Semaphore(16)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val executor = Executors.newCachedThreadPool { r -> Thread(null, r, "warp-relay", 256 * 1024L).apply { isDaemon = true } }
    init {
        executor.execute {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                if (!permits.tryAcquire()) { client.close(); continue }
                sockets.add(client)
                runCatching { executor.execute { relay(client) } }.onFailure { sockets.remove(client); client.close(); permits.release() }
            }
        }
    }
    fun select(port: Int) { require(port in 1024..65535); backend.set(port) }
    private fun relay(client: Socket) {
        var upstream: Socket? = null
        try {
            val selected = backend.get(); if (selected == 0) return
            upstream = Socket().apply { connect(java.net.InetSocketAddress("127.0.0.1", selected), 1500); tcpNoDelay = true }
            val remote = upstream; sockets.add(remote); client.tcpNoDelay = true
            executor.execute { runCatching { client.getInputStream().copyTo(remote.getOutputStream(), 16384) }; runCatching { remote.shutdownOutput() } }
            runCatching { remote.getInputStream().copyTo(client.getOutputStream(), 16384) }
        } finally {
            upstream?.let { sockets.remove(it); runCatching { it.close() } }
            sockets.remove(client); runCatching { client.close() }; permits.release()
        }
    }
    fun dropSockets() {
        sockets.forEach { runCatching { it.close() } }; sockets.clear()
    }
    fun clear() {
        backend.set(0)
        dropSockets()
    }
    override fun close() {
        runCatching { server.close() }
        clear()
        executor.shutdownNow()
    }
}
