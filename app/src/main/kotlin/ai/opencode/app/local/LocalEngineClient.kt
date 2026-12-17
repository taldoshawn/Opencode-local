package ai.opencode.app.local

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeServer
import android.content.Intent
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Properties

fun OpenCodeServer.isManagedLocalEngine(): Boolean =
    headers.any { it.name.equals("X-OpenCode-Managed-Local", ignoreCase = true) && it.value == "1" }

class LocalEngineClient(
    val start: suspend () -> OpenCodeServer,
    val stop: () -> Unit,
    val pid: () -> Long?,
    val available: Boolean = true,
    val checkHealth: suspend () -> Unit = {},
) {
    companion object Key : DependencyKey<LocalEngineClient> {
        override val liveValue: LocalEngineClient
            get() {
                val owner = EngineOwner(dependency(AppContext))
                return LocalEngineClient(owner::start, owner::stop, owner::pid, checkHealth = owner::checkHealth)
            }
        override val testValue = LocalEngineClient(
            start = { error("Local engine is disabled under tests") }, stop = {}, pid = { null }, available = false,
        )
    }
}

private class EngineOwner(private val context: Context) {
    private val mutex = Mutex()
    private val effortMutex = Mutex()
    private val harnessEffort = kotlinx.coroutines.flow.MutableStateFlow(ai.opencode.server.model.HarnessEffort.Standard)
    private val sessionEfforts = kotlinx.coroutines.flow.MutableStateFlow<Map<String, ai.opencode.server.model.HarnessEffort>>(emptyMap())
    private val readers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var child: Process? = null
    @Volatile private var endpoint: OpenCodeServer? = null
    @Volatile private var enginePid: Long? = null
    private var failedAt = 0L
    private var lastProbeAt = 0L
    private var failedProbes = 0
    private val diagnostics = EngineDiagnostics(context)
    private val warp by lazy { dependency(LocalWarpManager) }
    fun pid(): Long? = enginePid?.takeIf { child?.isAlive == true }

    suspend fun checkHealth(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val server = endpoint ?: return@withLock
            val process = child?.takeIf { it.isAlive } ?: return@withLock
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastProbeAt < 15_000L) return@withLock
            lastProbeAt = now
            val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray())
            val code = try { probe(URL("${server.url}/api/info"), auth, 2000) }
                catch (_: java.io.IOException) { null }
            currentCoroutineContext().ensureActive()
            if (endpoint != server || child !== process || !process.isAlive) return@withLock
            if (code == 200) {
                failedProbes = 0
            } else {
                failedProbes++
                diagnostics.record("health_probe", "status=${code ?: "unreachable"} consecutive=$failedProbes")
                if (failedProbes >= 3) {
                    diagnostics.record("engine_unresponsive", "pid=${enginePid ?: 0}")
                    failedAt = now
                    stop()
                }
            }
        }
    }

    fun stop() {
        if (LocalNetworkSettings.warpEnabled()) warp.stop()
        child?.let {
            // Release the old observer sockets before a replacement engine reattaches the same jobs.
            LocalTaskHistory.revoke("github_action_wait", "apklint_wait")
            runCatching { it.outputStream.close() }
            it.destroy()
            readers.launch { delay(3000); if (it.isAlive) it.destroyForcibly() }
        }
        ai.opencode.feature.session.SessionTools.local=null
        endpoint = null
        enginePid = null
    }

    suspend fun start(): OpenCodeServer = withContext(Dispatchers.IO) {
        mutex.withLock {
            endpoint?.takeIf { child?.isAlive == true }?.let { return@withLock it }
            check(android.os.SystemClock.elapsedRealtime() - failedAt >= 3000 || failedAt == 0L) { "Engine backoff" }
            val previous = child
            stop()
            // A restart must not leave a second native engine alive beside the replacement.
            if (previous?.isAlive == true && !previous.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                previous.destroyForcibly()
                check(previous.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { "Previous engine did not terminate" }
            }
            val root = File(context.noBackupFilesDir, "standalone").apply { mkdirs() }.canonicalFile
            val home = File(root, "home").apply { mkdirs() }
            val settings = LocalDeviceSettings(context)
            val lowMemory = LocalPerformance(context).lowMemory
            harnessEffort.value = settings.readHarnessEffort()
            sessionEfforts.value = settings.readSessionEfforts()
            val workspace = WorkspaceRoot(File(root, "projects")).project(settings.project)
            LocalDefaultCommands(settings.files).seed()
            val instructionConfig = settings.prepareInstructions(workspace, lowMemory)
            val agentFiles = LocalAgentFiles(settings.files)
            val agentConfiguration = agentFiles.writeRuntimeConfiguration()
            val native = File(context.applicationInfo.nativeLibraryDir)
            val manifest = Properties().apply {
                context.assets.open("standalone/runtime-${ai.opencode.app.BuildConfig.STANDALONE_ABI}.properties").use { load(it) }
            }
            val executable = verified(native, "libopencode.so", manifest)
            val pty = verified(native, "libocpty.so", manifest)
            val bin = File(root, "bin").apply { mkdirs() }
            check(bin.canonicalFile == bin.absoluteFile) { "Unsafe tools directory" }
            for ((command, library) in mapOf("git" to "libgit.so", "rg" to "librg.so")) {
                if (manifest.containsKey(library)) {
                    val tool = verified(native, library, manifest)
                    val link = File(bin, command)
                    val temporary = File(bin, "$command.new")
                    temporary.delete()
                    android.system.Os.symlink(tool.path, temporary.path)
                    android.system.Os.rename(temporary.path, link.path)
                }
            }
            val templates = File(root, "git-templates").apply { mkdirs() }
            val password = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
            val selectedProxy = if (LocalNetworkSettings.warpEnabled()) warp.ensureConnected() else LocalNetworkSettings.proxy()
            val process = ProcessBuilder(executable.path, "serve", "--stdio", "--hostname", "127.0.0.1", "--port", "0")
                .directory(workspace)
                .apply {
                    environment().clear()
                    environment().putAll(mapOf(
                        "HOME" to home.path,
                        "PATH" to "${bin.path}:/system/bin",
                        "TMPDIR" to context.cacheDir.path,
                        "XDG_CONFIG_HOME" to File(home, ".config").path,
                        "XDG_DATA_HOME" to File(home, ".local/share").path,
                        "XDG_STATE_HOME" to File(home, ".local/state").path,
                        "XDG_CACHE_HOME" to File(context.cacheDir, "engine").path,
                        "SHELL" to "/system/bin/sh",
                        "GIT_EXEC_PATH" to bin.path,
                        "GIT_TEMPLATE_DIR" to templates.path,
                        "GIT_CONFIG_NOSYSTEM" to "1",
                        "OPENCODE_CONFIG_PROJECT_DISABLE" to if (settings.projectConfiguration) "0" else "1",
                        "OPENCODE_CONFIG_CONTENT" to instructionConfig,
                        "OPENCODE_CONFIG" to agentConfiguration.path,
                        "OPENCODE_FLAGS" to "compaction_jobs",
                        "TERM" to "xterm-256color",
                        "LANG" to "pt_BR.UTF-8",
                        "OC_ANDROID_MANAGED" to "1",
                        "OC_HARNESS_EFFORT_FILE" to settings.harnessEffortFile().path,
                        "OC_RECOVERY" to File(root, "editor-backups").absolutePath,
                        "ANDROID_ROOT" to "/system",
                        "ANDROID_DATA" to "/data",
                        "OPENCODE_PASSWORD" to password,
                        "OPENCODE_ANDROID_PTY" to pty.path,
                        "OPENCODE_DISABLE_FFF" to "1",
                        "OPENCODE_DISABLE_FILEWATCHER" to "1",
                    ))
                    environment().putAll(LocalEngineMemory.environment(lowMemory))
                    // Bun FFI uses the JIT for the Android terminal. The runtime already starts with --smol.
                    val proxy = selectedProxy
                    if (proxy.isNotEmpty()) { environment()["HTTPS_PROXY"] = proxy; environment()["HTTP_PROXY"] = proxy }
                    environment()["NO_PROXY"] = "127.0.0.1,localhost,::1"
                }.start()
            child = process
            val readyLine = readOutput(process)
            try {
                // Software-emulated x86 test devices may spend minutes decoding the bundle.
                val emulatedTest = ai.opencode.app.BuildConfig.STANDALONE_ABI == "x86_64"
                val server = withTimeout(if (emulatedTest) 480_000L else 90_000L) {
                    coroutineScope {
                        val ready = JSONObject(readyLine.await()).getString("url")
                        val url = URL(ready)
                        check(url.protocol == "http" && url.host == "127.0.0.1" && url.port in 1024..65535 && url.userInfo == null && url.path in listOf("", "/")) { "Invalid engine endpoint" }
                        val server = OpenCodeServer(url = "http://127.0.0.1:${url.port}", username = "opencode", password = password, name = "OpenCode Local", headers = listOf(OpenCodeServer.Header("X-OpenCode-Managed-Local", "1")))
                        val health = URL("${server.url}/api/info")
                        awaitProbe(health, null, 401)
                        val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:$password".toByteArray())
                        awaitProbe(health, auth, 200)
                        val info = (health.openConnection(Proxy.NO_PROXY) as HttpURLConnection).let { connection ->
                            try {
                                connection.connectTimeout = 5000; connection.readTimeout = 5000
                                connection.instanceFollowRedirects = false
                                connection.setRequestProperty("Authorization", auth)
                                JSONObject(connection.inputStream.bufferedReader().use { it.readText().take(65536) })
                            } finally { connection.disconnect() }
                        }
                        check(info.getString("version") == "2.5.1") { "Unexpected engine version" }
                        enginePid = info.getLong("pid")
                        // Register with this live location as well as the configuration overlay.
                        // The server's MCP listing can precede activation of config plugins.
                        val deviceConfig = dependency(LocalDeviceBridge).configuration()
                        val registration = URL("${server.url}/api/experimental/mcp/android_device").openConnection(Proxy.NO_PROXY) as HttpURLConnection
                        try {
                            registration.requestMethod = "PUT"; registration.doOutput = true
                            registration.connectTimeout = 5000; registration.readTimeout = if (emulatedTest) 120000 else 20000
                            registration.setRequestProperty("Authorization", auth)
                            registration.setRequestProperty("Content-Type", "application/json")
                            registration.outputStream.use { it.write(JSONObject().put("config", deviceConfig).toString().toByteArray()) }
                            check(registration.responseCode in 200..299) { "Android MCP registration failed" }
                        } finally { registration.disconnect() }
                        awaitAgentPlugin(server, auth, emulatedTest)
                        server
                    }
                }
                endpoint = server
                lastProbeAt = android.os.SystemClock.elapsedRealtime()
                failedProbes = 0
                diagnostics.record("engine_ready", "pid=${enginePid ?: 0} low_memory=$lowMemory")
                val bridge = dependency(LocalDeviceBridge)
                ai.opencode.feature.session.SessionTools.local=ai.opencode.feature.session.SessionTools.Local(
                    accepts={ candidate -> endpoint==candidate && child?.isAlive==true },
                    visionActive = dependency(ScreenVision).isActive,
                    vision={ session -> context.startActivity(Intent(context, ScreenVisionActivity::class.java)
                        .putExtra("session_id",session).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                    harnessEffort = harnessEffort,
                    sessionEfforts = sessionEfforts,
                    setHarnessEffort = { sessionID, effort ->
                        effortMutex.withLock {
                            if (sessionID == null) {
                                withContext(Dispatchers.IO) { settings.writeHarnessEffort(effort) }
                                harnessEffort.value = effort
                            } else {
                                sessionEfforts.value = withContext(Dispatchers.IO) { settings.writeSessionEffort(sessionID, effort) }
                            }
                        }
                    },
                    grants={ mapOf("ADB" to bridge.allowAdb, "ADB root" to bridge.allowAdbRoot, "su" to bridge.allowRoot) },
                    revoke={ name -> when(name) {
                        "ADB" -> { bridge.allowAdb=false; bridge.allowAdbRoot=false }
                        "ADB root" -> bridge.allowAdbRoot=false
                        "su" -> bridge.allowRoot=false
                    } },
                    archive={ directory,sessionID,path ->
                        val device=LocalDeviceSettings(context)
                        val project=device.project
                        val root=device.files.resolve("projects/$project")
                        require(File(directory).canonicalFile==root)
                        val file=File(path).let { if(it.isAbsolute) it else File(root,path) }
                        require(file.canonicalFile==file && file.toPath().startsWith(root.toPath()))
                        ProjectArchive(device,project).update(file.relativeTo(root).invariantSeparatorsPath,true,sessionID)
                    }
                )
                server
            } catch (error: Throwable) {
                diagnostics.record("engine_start_failed", "type=${error.javaClass.simpleName}")
                failedAt = android.os.SystemClock.elapsedRealtime()
                process.outputStream.close()
                process.destroyForcibly()
                process.inputStream.close()
                process.errorStream.close()
                child = null
                if (error is CancellationException) throw error
                throw IllegalStateException("Local engine startup failed", error)
            }
        }
    }

    /** Config plugins activate asynchronously after the location's HTTP services exist. */
    private suspend fun awaitAgentPlugin(server: OpenCodeServer, authorization: String, emulatedTest: Boolean) = withTimeout(if (emulatedTest) 180000L else 45000L) {
        while (true) {
            val connection = URL("${server.url}/api/plugin").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            val plugins = try {
                connection.connectTimeout = 5000; connection.readTimeout = if (emulatedTest) 90000 else 15000
                connection.setRequestProperty("Authorization", authorization)
                check(connection.responseCode == 200) { "Agent plugin inventory unavailable" }
                val bytes = connection.inputStream.use { it.readNBytes(2 * 1024 * 1024 + 1) }
                require(bytes.size <= 2 * 1024 * 1024)
                JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("data")
            } catch (_: java.net.SocketTimeoutException) {
                // GET is idempotent. A cold config plugin may take longer than one probe.
                delay(500)
                continue
            } finally { connection.disconnect() }
            for (i in 0 until plugins.length()) {
                val plugin = plugins.getJSONObject(i)
                if (plugin.optString("id") == "opencode.config.agent") {
                    check(plugin.getJSONObject("state").getString("status") == "active") { "Native agent configuration plugin failed" }
                    return@withTimeout
                }
            }
            delay(250)
        }
    }

    private fun verified(directory: File, name: String, manifest: Properties): File {
        val expected = manifest.getProperty(name) ?: error("Missing runtime checksum")
        val file = File(directory, name)
        check(file.isFile && file.canExecute()) { "Missing packaged executable" }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(65536)
            while (true) { val count = stream.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        check(actual == expected) { "Runtime integrity failure" }
        return file
    }

    private fun readOutput(process: Process): CompletableDeferred<String> {
        val ready = CompletableDeferred<String>()
        readers.launch {
            val buffer = ByteArray(4096)
            var bytes = 0L
            runCatching {
                process.errorStream.use { stream ->
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        bytes += count
                    }
                }
            }
            val exit = runCatching { process.exitValue() }.getOrNull()
            diagnostics.record("engine_stderr_closed", "bytes=$bytes exit=${exit ?: "unknown"}")
        }
        readers.launch {
            try {
                val result = StringBuilder()
                while (true) {
                    val next = process.inputStream.read()
                    check(next >= 0 && result.length < 8192) { "Engine readiness missing" }
                    if (next == 10) break
                    result.append(next.toChar())
                }
                ready.complete(result.toString())
                val buffer = ByteArray(4096)
                process.inputStream.use { stream -> while (stream.read(buffer) >= 0) Unit }
            } catch (error: Throwable) { ready.completeExceptionally(error) }
        }
        return ready
    }

    private suspend fun awaitProbe(url: URL, authorization: String?, expected: Int) {
        withTimeout(15000) {
            while (true) {
                val code = try { probe(url, authorization) } catch (_: java.io.IOException) { null }
                if (code == expected) return@withTimeout
                check(code == null || code == 503) { "Unexpected engine authentication response" }
                delay(250)
            }
        }
    }

    private fun probe(url: URL, authorization: String?, timeoutMs: Int = 5000): Int {
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            if (authorization != null) connection.setRequestProperty("Authorization", authorization)
            connection.responseCode
        } finally { connection.disconnect() }
    }
}

internal class EngineDiagnostics(context: Context) {
    private val prefs = context.getSharedPreferences("engine-diagnostics-v1", Context.MODE_PRIVATE)

    @Synchronized
    fun record(event: String, fields: String) {
        val line = "${java.time.Instant.now()} $event $fields"
        AppLog.app.info("$event $fields")
        runCatching {
            val rows = prefs.getString("events", "").orEmpty().lineSequence().filter { it.isNotBlank() }.toList()
            prefs.edit().putString("events", (rows + line).takeLast(24).joinToString("\n")).apply()
        }.onFailure { AppLog.app.notice("engine_diagnostics_store_failed") }
    }

    fun read(): String = prefs.getString("events", "").orEmpty()
}
