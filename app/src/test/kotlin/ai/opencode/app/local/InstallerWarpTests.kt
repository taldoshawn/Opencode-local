package ai.opencode.app.local

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class InstallerWarpTests {
    @Test fun profileRejectsCommandsAndPublicListenersAndCanonicalizesIpv6() {
        val key = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        val profile = "[Interface]\nPrivateKey = $key\nAddress = 172.16.0.2/32\nDNS = 1.1.1.1\n[Peer]\nPublicKey = $key\nAllowedIPs = 0.0.0.0/0\nEndpoint = engage.cloudflareclient.com:2408\n"
        assertTrue(InstallerWarpPolicy.withEndpoint(InstallerWarpPolicy.profile(profile), InstallerWarpPolicy.endpoints[0], 40011).contains("BindAddress = 127.0.0.1:40011"))
        assertThrows(IllegalArgumentException::class.java) { InstallerWarpPolicy.profile(profile + "PostUp = sh bad.sh\n") }
        assertThrows(IllegalArgumentException::class.java) { InstallerWarpPolicy.profile(profile + "[http]\nBindAddress = 0.0.0.0:8080\n") }
        assertEquals(InstallerWarpPolicy.networkKey("2606:4700:0:1::123"), InstallerWarpPolicy.networkKey("2606:4700:0000:0001:0:0:0:456"))
        assertNotEquals(InstallerWarpPolicy.networkKey("2606:4700:0:1::123"), InstallerWarpPolicy.networkKey("2606:4700:0:2::123"))
    }
    @Test fun switchboardChangesNewConnectionsAndKeepsExistingOnes() {
        fun backend(letter: Int): Pair<ServerSocket, Thread> {
            val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val thread = Thread { server.accept().use { socket -> socket.soTimeout = 3000; repeat(2) { if (socket.getInputStream().read() >= 0) { socket.getOutputStream().write(letter); socket.getOutputStream().flush() } } } }
            thread.isDaemon = true; thread.start(); return server to thread
        }
        val (a, at) = backend(65); val (b, bt) = backend(66)
        try {
            WarpSwitchboard(0).use { front ->
                front.select(a.localPort)
                Socket("127.0.0.1", front.port).use { first ->
                    first.soTimeout = 3000; first.getOutputStream().write(1); assertEquals(65, first.getInputStream().read())
                    front.select(b.localPort)
                    Socket("127.0.0.1", front.port).use { second ->
                        second.soTimeout = 3000; second.getOutputStream().write(1); assertEquals(66, second.getInputStream().read())
                        first.getOutputStream().write(2); assertEquals(65, first.getInputStream().read())
                        second.getOutputStream().write(2); assertEquals(66, second.getInputStream().read())
                    }
                }
            }
        } finally { a.close(); b.close(); at.join(3500); bt.join(3500) }
    }

    @Test fun switchboardFailsClosedWithoutBackendAndClosesActiveSockets() {
        val backend = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            backend.accept().use { socket ->
                accepted.countDown()
                socket.soTimeout = 5000
                if (socket.getInputStream().read() == -1) closed.countDown()
            }
        }.apply { isDaemon = true; start() }
        val front = WarpSwitchboard(0)
        try {
            Socket("127.0.0.1", front.port).use { client ->
                client.soTimeout = 3000
                assertEquals(-1, client.getInputStream().read())
            }
            front.select(backend.localPort)
            Socket("127.0.0.1", front.port).use { client ->
                client.soTimeout = 3000
                assertTrue(accepted.await(3, java.util.concurrent.TimeUnit.SECONDS))
                front.clear()
                assertEquals(-1, client.getInputStream().read())
                assertTrue(closed.await(3, java.util.concurrent.TimeUnit.SECONDS))
                Socket("127.0.0.1", front.port).use { blocked ->
                    blocked.soTimeout = 3000
                    assertEquals(-1, blocked.getInputStream().read())
                }
            }
        } finally { front.close(); backend.close(); worker.join(3500) }
    }
}
