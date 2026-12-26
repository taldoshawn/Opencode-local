package ai.opencode.app.local

import ai.opencode.core.dependencies.dependency
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.Base64
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class EngineInstrumentedTest {
    @Test fun remoteEngineSession() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("remoteFixture") == "true"
        )
        val server = ai.opencode.server.OpenCodeServer(
            url = "http://127.0.0.1:44117", username = "opencode", password = "fixture-only"
        )
        val connection = URL(server.url + "/api/session").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        val id = try {
            connection.connectTimeout = 10000
            connection.readTimeout = 60000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            val auth = Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray())
            connection.setRequestProperty("Authorization", "Basic $auth")
            connection.outputStream.use { it.write("{}".toByteArray()) }
            assertEquals(200, connection.responseCode)
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getJSONObject("data").getString("id")
        } finally { connection.disconnect() }
        assertTrue(id.startsWith("ses_"))
        assertTrue(LocalSessionFiles(server).list().any { it.id == id })
    }

    @Test fun selectEachAvailableChatModelWithoutSending() = runBlocking<Unit> {
        val engine = dependency(LocalEngineClient)
        try {
            val server = engine.start()
            fun request(path:String, body:JSONObject? = null):JSONObject {
                val connection=URL(server.url+"/api/"+path).openConnection(Proxy.NO_PROXY) as HttpURLConnection
                try {
                    connection.connectTimeout=15000
                    connection.readTimeout=90000
                    connection.setRequestProperty("Authorization","Basic "+Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray()))
                    if (body!=null) {
                        connection.requestMethod="POST"
                        connection.doOutput=true
                        connection.setRequestProperty("Content-Type","application/json")
                        connection.outputStream.use { it.write(body.toString().toByteArray()) }
                    }
                    check(connection.responseCode in 200..299) { "API HTTP ${connection.responseCode}" }
                    val content=connection.inputStream.bufferedReader().use { it.readText() }
                    return if(content.startsWith("{")) JSONObject(content) else JSONObject()
                } finally {connection.disconnect()}
            }
            val id=request("session",JSONObject()).getJSONObject("data").getString("id")
            val models=kotlinx.coroutines.withTimeout(120000) {
                var data=request("model").getJSONArray("data")
                while(data.length()==0) {
                    kotlinx.coroutines.delay(1500)
                    data=request("model").getJSONArray("data")
                }
                data
            }
            val failures=mutableListOf<String>()
            var count=0
            for(i in 0 until models.length()) {
                val entry=models.getJSONObject(i)
                if(entry.optString("type")!="chat") continue
                val model=entry.getString("id")
                val provider=entry.getString("providerID")
                val ref=JSONObject().put("providerID",provider).put("id",model)
                val success=runCatching {
                    request("session/$id/model",JSONObject().put("model",ref))
                    val selected=request("session/$id").getJSONObject("data").getJSONObject("model")
                    selected.getString("providerID")==provider && selected.getString("id")==model
                }.getOrDefault(false)
                count++
                if(!success) failures.add(model)
                android.util.Log.i("CatalogFixture","$provider/$model selected=$success")
            }
            assertTrue(count>0)
            assertTrue(failures.toString(),failures.isEmpty())
            repeat(3) {
                kotlinx.coroutines.delay(2000)
                val context=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
                android.util.Log.i("MemoryFixture",LocalMemorySnapshot.capture(context,engine.pid()).toString())
            }
        } finally { engine.stop() }
    }
    @Test fun longRunningDeviceCommand() = runBlocking<Unit> {
        val result = kotlinx.coroutines.withTimeout(90000) { ManualShell.run("sleep 33; printf after-thirty; exit 7") }
        assertEquals("after-thirty",result.text)
        assertEquals(7,result.exit)
    }
    @Test fun wirelessPairAndConnectOnlyOnExplicitFixture() = runBlocking<Unit> {
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        org.junit.Assume.assumeTrue(args.getString("standaloneAdbProbe") == "true")
        val adb = dependency(WirelessAdb)
        try {
            adb.forget()
            assertTrue(adb.pair(args.getString("pairPort")!!.toInt(), args.getString("pairCode")!!))
            val port = args.getString("connectPort")!!.toInt()
            val request = try {
                adb.connect(port)
                fail("First connection must require confirmation")
                error("unreachable")
            } catch (e: WirelessAdb.TrustRequired) { e.request }
            assertFalse(request.changed)
            assertEquals(64, request.fingerprint.length)
            assertTrue(adb.approveAndConnect(request))
            assertTrue(adb.identity().contains("uid=2000"))
            assertEquals("adb-fixture-visible", adb.shell("printf adb-fixture-visible").trim())
            kotlinx.coroutines.coroutineScope {
                val begin = android.os.SystemClock.elapsedRealtime()
                val results = (1..3).map { index -> async(kotlinx.coroutines.Dispatchers.IO) { adb.shell("sleep 2; printf concurrent-$index").trim() } }.awaitAll()
                assertEquals(listOf("concurrent-1", "concurrent-2", "concurrent-3"), results)
                assertTrue("Three ADB commands must overlap", android.os.SystemClock.elapsedRealtime() - begin < 5500)
            }
            val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            val context = instrumentation.targetContext
            androidx.core.content.ContextCompat.startForegroundService(context, android.content.Intent(context, LocalDeviceService::class.java))
            val activity = instrumentation.startActivitySync(android.content.Intent(context, LocalSettingsActivity::class.java).putExtra("localPage", 3).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync { activity.finish() }
            kotlinx.coroutines.delay(3000)
            assertTrue("Leaving settings must retain ADB", adb.connected)
            val bridge = dependency(LocalDeviceBridge)
            val result = bridge.dispatch(JSONObject().put("id", 1).put("method", "tools/call").put("params", JSONObject().put("name", "adb_shell").put("arguments", JSONObject().put("command", "printf chat-adb-fixture")))).getJSONObject("result")
            assertFalse(result.getBoolean("isError"))
            assertEquals("chat-adb-fixture", result.getJSONArray("content").getJSONObject(0).getString("text"))
            adb.disconnect()
            assertTrue(adb.connect(port))
            assertTrue(adb.identity().contains("uid=2000"))
        } finally {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.stopService(android.content.Intent(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext, LocalDeviceService::class.java))
            adb.forget()
        }
    }
    @Test fun installerWarpToolsRunNativelyAndProxyBindsWithoutRoot() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val directory = java.io.File(context.cacheDir, "warp-fixture").apply { mkdirs() }
        val native = java.io.File(context.applicationInfo.nativeLibraryDir)
        val tool = java.io.File(native, "libocwgcf.so")
        val help = ProcessBuilder(tool.path, "--help").directory(directory).redirectErrorStream(true).start()
        try {
            assertTrue(help.waitFor(20, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(0, help.exitValue())
            assertTrue(help.inputStream.bufferedReader().readText().contains("wgcf"))
        } finally { help.destroyForcibly() }
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val key = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
        val profile = java.io.File(directory, "fixture.conf")
        profile.writeText("[Interface]\nPrivateKey = $key\nAddress = 172.16.0.2/32\nDNS = 1.1.1.1\nMTU = 1280\n[Peer]\nPublicKey = $key\nAllowedIPs = 0.0.0.0/0\nEndpoint = 127.0.0.1:9\n[http]\nBindAddress = 127.0.0.1:$port\nUsername = fixture\nPassword = local-only\n")
        val binary = java.io.File(native, "libocwireproxy.so")
        val check = ProcessBuilder(binary.path, "-n", "-c", profile.path).redirectErrorStream(true).start()
        try { assertTrue(check.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)); assertEquals(0, check.exitValue()) } finally { check.destroyForcibly() }
        val process = ProcessBuilder(binary.path, "-s", "-c", profile.path).redirectErrorStream(true).redirectOutput(java.io.File(directory, "fixture.log")).start()
        try {
            val end = android.os.SystemClock.elapsedRealtime() + 20000
            var bound = false
            while (!bound && android.os.SystemClock.elapsedRealtime() < end && process.isAlive) {
                bound = runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 500) }; true }.getOrDefault(false)
                if (!bound) android.os.SystemClock.sleep(100)
            }
            assertTrue("Native wireproxy did not bind its private HTTP listener", bound)
            assertTrue(process.isAlive)
            java.net.Socket("127.0.0.1", port).use { anonymous ->
                anonymous.soTimeout = 5000
                anonymous.getOutputStream().write("CONNECT example.invalid:443 HTTP/1.1\r\nHost: example.invalid:443\r\n\r\n".toByteArray())
                assertTrue(anonymous.getInputStream().bufferedReader().readLine().contains("407"))
            }
        } finally { process.destroyForcibly(); process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS); directory.deleteRecursively() }
    }
    @Test fun engineDiscoversAuthenticatedAndroidDeviceTools() = runBlocking<Unit> {
        val engine = dependency(LocalEngineClient)
        try {
            val server = engine.start()
            val config = URL("${server.url}/api/config").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                config.connectTimeout = 15000; config.readTimeout = 60000
                config.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray()))
                assertEquals(200, config.responseCode)
                val loaded = config.inputStream.bufferedReader().readText()
                assertTrue("Runtime configuration must include Android MCP", loaded.contains("android_device"))
            } finally { config.disconnect() }
            val session = URL("${server.url}/api/session").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                session.requestMethod = "POST"; session.doOutput = true; session.connectTimeout = 15000; session.readTimeout = 60000
                session.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray()))
                session.setRequestProperty("Content-Type", "application/json")
                session.outputStream.use { it.write("{}".toByteArray()) }
                assertEquals(200, session.responseCode)
                session.inputStream.close()
            } finally { session.disconnect() }
            val connection = URL("${server.url}/api/mcp").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.connectTimeout = 15000; connection.readTimeout = 60000
                connection.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray()))
                assertEquals(200, connection.responseCode)
                val result = connection.inputStream.bufferedReader().readText()
                assertTrue(result, result.contains("android_device"))
                assertTrue(result, result.contains("connected"))
            } finally { connection.disconnect() }
        } finally { engine.stop() }
    }

    @Test fun customAgentMarkdownIsLoadedByActualEngine() = runBlocking<Unit> {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val files = LocalDeviceSettings(context).files
        val agents = LocalAgentFiles(files)
        val name = "Native Fixture 6 " + java.util.UUID.randomUUID().toString().take(8)
        val saved = agents.save(LocalAgentFiles.Agent("", name, "Real Android agent fixture", "", "[]", "# Owned fixture\nAlways inspect Java carefully.\nLiteral {env:HOME} {file:/not-a-real-fixture-file}.\n" + "Long fixture instructions.\n".repeat(6000)))
        val engine = dependency(LocalEngineClient)
        try {
            engine.stop()
            val server = engine.start()
            val document = JSONObject(LocalEffectiveConfiguration.read(server))
            val loaded = document.getJSONObject("agents").getJSONArray("data")
            assertEquals("Expected one actual custom agent", 1, (0 until loaded.length()).count { loaded.getJSONObject(it).optString("name") == name })
            val agent = (0 until loaded.length()).map { loaded.getJSONObject(it) }.first { it.optString("name") == name }
            assertEquals("primary", agent.getString("mode"))
            assertEquals("Real Android agent fixture", agent.getString("description"))
            assertTrue(agent.getString("system").contains("Always inspect Java carefully."))
            assertTrue(agent.getString("system").contains("{env:HOME}"))
            assertTrue(agent.getString("system").contains("{file:/not-a-real-fixture-file}"))
            assertTrue(files.read(saved.file).text.contains("Always inspect Java carefully."))
        } finally { engine.stop(); agents.delete(saved) }
    }

    @Test fun foregroundEngineRecoversAfterCrashPreservingFilesAndSessions() = runBlocking<Unit> {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val engine = dependency(LocalEngineClient)
        val service = android.content.Intent(context, LocalEngineService::class.java)
        val original = engine.start()
        val connection = URL("${original.url}/api/session").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        val session = try {
            connection.requestMethod = "POST"; connection.doOutput = true; connection.connectTimeout = 15000; connection.readTimeout = 60000
            connection.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:${original.password}".toByteArray()))
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write("{}".toByteArray()) }
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getJSONObject("data").getString("id")
        } finally { connection.disconnect() }
        val fixture = java.io.File(context.noBackupFilesDir, "standalone/projects/default/recovery-fixture-${java.util.UUID.randomUUID()}.txt").apply { writeText("preserved fixture") }
        androidx.core.content.ContextCompat.startForegroundService(context, service)
        try {
            kotlinx.coroutines.delay(1000)
            val old = engine.pid()!!
            android.os.Process.killProcess(old.toInt())
            kotlinx.coroutines.withTimeout(90000) { while (engine.pid() == null || engine.pid() == old) kotlinx.coroutines.delay(500) }
            val recovered = engine.start()
            assertNotEquals(old, engine.pid())
            val request = URL("${recovered.url}/api/session/$session").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                request.connectTimeout = 15000; request.readTimeout = 60000
                request.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:${recovered.password}".toByteArray()))
                assertEquals(200, request.responseCode); request.inputStream.close()
            } finally { request.disconnect() }
            assertEquals("preserved fixture", fixture.readText())
            val snapshot = LocalMemorySnapshot.capture(context, engine.pid())
            assertTrue(snapshot.getInt("observedProcesses") >= 2)
            assertTrue(snapshot.getInt("measuredPssProcesses") > 0)
        } finally { context.stopService(service); engine.stop(); fixture.delete() }
    }

    @Test fun nativeSpakePeersAgree() {
        val role = io.github.muntashirakon.crypto.spake2.Spake2Role.Alice
        val alice = io.github.muntashirakon.crypto.spake2.Spake2Context(role, "client".toByteArray(), "server".toByteArray())
        val bob = io.github.muntashirakon.crypto.spake2.Spake2Context(io.github.muntashirakon.crypto.spake2.Spake2Role.Bob, "server".toByteArray(), "client".toByteArray())
        try {
            val a = alice.generateMessage("fixture-only".toByteArray())
            val b = bob.generateMessage("fixture-only".toByteArray())
            assertArrayEquals(alice.processMessage(b), bob.processMessage(a))
        } finally { alice.destroy(); bob.destroy() }
    }

    @Test fun packagedEngineAuthenticatesAndCreatesSession() = runBlocking<Unit> {
        val engine = dependency(LocalEngineClient)
        try {
            val server = engine.start()
            assertTrue(server.url.startsWith("http://127.0.0.1:"))
            val info = URL("${server.url}/api/info").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            info.connectTimeout = 15000; info.readTimeout = 15000
            assertEquals(401, info.responseCode); info.disconnect()
            val connection = URL("${server.url}/api/session").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            connection.connectTimeout = 15000; connection.readTimeout = 15000
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray()))
            connection.outputStream.use { it.write("{}".toByteArray()) }
            assertEquals(200, connection.responseCode)
            val session = JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).getJSONObject("data")
            assertTrue(session.getString("id").startsWith("ses_"))
            connection.disconnect()
            assertNotNull(engine.pid())
            val config = URL("${server.url}/api/config").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            config.connectTimeout = 15000; config.readTimeout = 15000
            config.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray()))
            try {
                assertEquals(200, config.responseCode)
                assertTrue(config.inputStream.bufferedReader().use { it.readText() }.contains("runtime-access.md"))
            } finally { config.disconnect() }
            val sessions = LocalSessionFiles(server).list()
            assertTrue(sessions.any { it.id == session.getString("id") })
            val exported = LocalSessionFiles(server).export(session.getString("id"), androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
            try { assertEquals(session.getString("id"), JSONObject(exported.readText()).getJSONObject("data").getJSONObject("info").getString("id")) }
            finally { exported.delete() }
        } finally { engine.stop() }
    }
}
