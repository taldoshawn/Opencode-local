package ai.opencode.app.local

import ai.opencode.core.io.readUpToCompat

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

private val SECRET_KEY = Regex("(?i)authorization|token|secret|passw|api[-_]?key|cookie|credential|private[-_]?key|access[-_]?key|session[-_]?id")
private val SECRET_SCOPES = setOf("headers", "env", "environment", "credentials", "auth")
private const val AGENT_PLUGIN_ID = "opencode.config.agent"

private fun ByteArray.containsAscii(token: String): Boolean {
    val needle = token.toByteArray(Charsets.US_ASCII)
    if (needle.size > size) return false
    outer@ for (i in 0..size - needle.size) {
        for (j in needle.indices) if (this[i + j] != needle[j]) continue@outer
        return true
    }
    return false
}

fun OpenCodeServer.isManagedLocalEngine(): Boolean =
    persistenceID == "opencode-standalone-local-v1"

internal fun localEngineAbi(configuredAbi: String, process64: Boolean, supportedAbis: Array<String>): String? =
    when (configuredAbi) {
        "arm64-v8a" -> when {
            process64 && "arm64-v8a" in supportedAbis -> "arm64-v8a"
            !process64 && "armeabi-v7a" in supportedAbis -> "armeabi-v7a"
            else -> null
        }
        "x86_64" -> if (process64 && "x86_64" in supportedAbis) "x86_64" else null
        else -> null
    }

class LocalEngineClient(
    val start: suspend () -> OpenCodeServer,
    val stop: () -> Unit,
    val pid: () -> Long?,
    val available: Boolean = true,
    val checkHealth: suspend () -> Unit = {},
    val reload: suspend () -> Boolean = { false },
    val restartNetwork: suspend () -> OpenCodeServer? = { null },
    val testCodex: suspend () -> String = { "" },
) {
    companion object Key : DependencyKey<LocalEngineClient> {
        override val liveValue: LocalEngineClient
            get() {
                if (localEngineAbi(ai.opencode.app.BuildConfig.STANDALONE_ABI, android.os.Process.is64Bit(), android.os.Build.SUPPORTED_ABIS) == null) {
                    return LocalEngineClient(
                        start = { error("Local engine unavailable for this ABI") },
                        stop = {}, pid = { null }, available = false,
                    )
                }
                val owner = EngineOwner(dependency(AppContext))
                return LocalEngineClient(owner::start, owner::stop, owner::pid, checkHealth = owner::checkHealth, reload = owner::reload, restartNetwork = { owner.restartNetwork() }, testCodex = owner::testCodex)
            }
        override val testValue = LocalEngineClient(
            start = { error("Local engine is disabled under tests") }, stop = {}, pid = { null }, available = false,
        )
    }
}

private class EngineOwner(private val context: Context) {
    private val mutex = Mutex()
    private val effortMutex = Mutex()
    private val stopGeneration = java.util.concurrent.atomic.AtomicLong()
    private var codexId: String? = null
    private val harnessEffort = kotlinx.coroutines.flow.MutableStateFlow(ai.opencode.server.model.HarnessEffort.Standard)
    private val readers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var child: Process? = null
    @Volatile private var endpoint: OpenCodeServer? = null
    @Volatile private var enginePid: Long? = null
    private var failedAt = 0L
    private var lastProbeAt = 0L
    private var failedProbes = 0
    private val diagnostics = EngineDiagnostics(context)
    private val warp by lazy { dependency(LocalWarpManager) }
    @Volatile private var quotaWatcher: LocalQuotaWatcher? = null
    fun pid(): Long? = enginePid?.takeIf { child?.isAlive == true }

    // Reload locations through the existing authenticated loopback API. Never kill an active process.
    suspend fun reload(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val settings = LocalDeviceSettings(context)
            LocalAgentFiles(settings.files).let { it.writeRuntimeConfiguration(codexId ?: it.codexId()) }
            refreshSecrets(settings)
            val server = endpoint ?: return@withLock false
            if (child?.isAlive != true) return@withLock false
            val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray())
            val link = URL(server.url + "/api/location/reload").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                link.connectTimeout = 5000
                link.readTimeout = 30000
                link.instanceFollowRedirects = false
                link.requestMethod = "POST"
                link.setRequestProperty("Authorization", auth)
                link.doOutput = true
                link.setFixedLengthStreamingMode(0)
                link.outputStream.close()
                val code = link.responseCode
                check(code == 204) { "Salvo. A recarga não foi confirmada (HTTP $code)." }
            } finally { link.disconnect() }
            awaitAgentPlugin(server, auth, false)
            check(endpoint === server && child?.isAlive == true)
            true
        }
    }

    private fun refreshSecrets(settings: LocalDeviceSettings) {
        val secrets = mutableSetOf<String>()
        fun visit(value: Any?, depth: Int, secretScope: Boolean = false) {
            if (depth > 32) return
            when (value) {
                is JSONObject -> value.keys().forEach { key ->
                    val item = value.opt(key)
                    if (item is String && (secretScope || SECRET_KEY.containsMatchIn(key))) {
                        secrets.add(item)
                        secrets.add(item.substringAfter(' '))
                    } else visit(item,depth+1,secretScope || key.lowercase() in SECRET_SCOPES)
                }
                is org.json.JSONArray -> for (i in 0 until value.length()) visit(value.opt(i),depth+1,secretScope)
            }
        }
        runCatching { visit(LocalIntegrations(settings.files).read(),0) }
        runCatching { visit(JSONObject(settings.files.read(settings.globalConfig()).text),0) }
        ai.opencode.feature.session.SecretFilter.register(secrets.toTypedArray())
    }

    suspend fun checkHealth(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val server = endpoint ?: return@withLock
            val process = child?.takeIf { it.isAlive } ?: return@withLock
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastProbeAt < 15_000L) return@withLock
            lastProbeAt = now
            runCatching { MemoryBudget.refresh(context, enginePid = pid()) }
            val auth = "Basic " + Base64.getEncoder().encodeToString("opencode:${server.password}".toByteArray())
            val code = try { probe(URL("${server.url}/api/info"), auth, 4000) }
                catch (_: java.io.IOException) { null }
            currentCoroutineContext().ensureActive()
            if (endpoint != server || child !== process || !process.isAlive) return@withLock
            if (code == 200) {
                failedProbes = 0
            } else {
                failedProbes++
                diagnostics.record("health_probe", "status=${code ?: "unreachable"} consecutive=$failedProbes")
                if (failedProbes >= 8) {
                    diagnostics.record("engine_unresponsive", "pid=${enginePid ?: 0}")
                    failedAt = now
                    stop()
                }
            }
        }
    }

    suspend fun restartNetwork(): OpenCodeServer {
        // Always replace the process (or cancel a start still in flight): WARP acceptance runs
        // right after boot, and reusing an engine started without the proxy would drop the decision.
        stopGeneration.incrementAndGet()
        withContext(Dispatchers.IO) {
            mutex.withLock {
                stopProcess()
                failedAt = 0L
            }
        }
        return startEngine()
    }

    fun stop() {
        stopGeneration.incrementAndGet()
        try {
            if (LocalNetworkSettings.warpEnabled()) warp.stop()
        } finally {
            stopProcess()
        }
    }

    private fun stopProcess() {
        quotaWatcher?.stop(); quotaWatcher = null
        child?.let {
            // Release the old observer sockets before a replacement engine reattaches the same jobs.
            LocalTaskHistory.revoke("github_action_wait", "apklint_wait")
            runCatching { it.outputStream.close() }
            it.destroy()
            readers.launch { delay(3000); if (it.isAlive) it.destroyForcibly() }
        }
        clearEndpoint()
    }

    private fun clearEndpoint() {
        ai.opencode.server.live.LocalDirectoryPolicy.prepare=null
        ai.opencode.feature.session.SessionTools.local=null
        endpoint = null
        enginePid = null
    }

    suspend fun start(): OpenCodeServer {
        // First-run WARP setup decides the proxy; booting before it would be restarted right away.
        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
        while (LocalNetworkSettings.warpSetupPending() && android.os.SystemClock.elapsedRealtime() < deadline) delay(200)
        return startEngine()
    }

    private suspend fun startEngine(): OpenCodeServer = withContext(Dispatchers.IO) {
        val generation = stopGeneration.get()
        mutex.withLock {
            check(generation == stopGeneration.get()) { "Engine stopped" }
            endpoint?.takeIf { child?.isAlive == true }?.let { return@withLock it }
            check(android.os.SystemClock.elapsedRealtime() - failedAt >= 3000 || failedAt == 0L) { "Engine backoff" }
            val previous = child
            stopProcess()
            // A restart must not leave a second native engine alive beside the replacement.
            if (previous?.isAlive == true && !previous.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                previous.destroyForcibly()
                check(previous.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) { "Previous engine did not terminate" }
            }
            val root = File(context.noBackupFilesDir, "standalone").apply { mkdirs() }.canonicalFile
            val home = File(root, "home").apply { mkdirs() }
            val settings = LocalDeviceSettings(context)
            refreshSecrets(settings)
            harnessEffort.value = settings.readHarnessEffort()
            val workspace = WorkspaceRoot(File(root, "projects")).project(settings.project)
            runCatching { MemoryBudget.refresh(context) }
            ai.opencode.feature.session.LocalModelRouter.enabled = context.getSharedPreferences("local-routing", Context.MODE_PRIVATE).getBoolean("enabled", false)
            ai.opencode.feature.session.LocalModelRouter.fallbackProvider = context.getSharedPreferences("local-routing", Context.MODE_PRIVATE).getString("fallback","").orEmpty()
            ai.opencode.feature.session.LocalModelRouter.economy = MemoryBudget.level.value <= ResourceLevel.Economy
            val instructionConfig = settings.prepareInstructions(workspace)
            val agentFiles = LocalAgentFiles(settings.files)
            val alias = agentFiles.codexId()
            val agentConfiguration = agentFiles.writeRuntimeConfiguration(alias)
            codexId = alias
            readers.launch {
                runCatching { CodexRuntime.cleanOrphans(context.cacheDir, System.currentTimeMillis()) }
            }
            val native = File(context.applicationInfo.nativeLibraryDir)
            val abi = localEngineAbi(ai.opencode.app.BuildConfig.STANDALONE_ABI, android.os.Process.is64Bit(), android.os.Build.SUPPORTED_ABIS)
                ?: error("Local engine unavailable for this ABI")
            val manifest = Properties().apply {
                context.assets.open("standalone/runtime-$abi.properties").use { load(it) }
            }
            val node = manifest.containsKey("libnode.so")
            val executable = verified(native, if (node) "libnode.so" else "libopencode.so", manifest)
            val bundle = if (node) unpackBundle(root) else null
            val pty = verified(native, "libocpty.so", manifest)
            val codex = if (!node && manifest.containsKey("libcodex.so")) {
                runCatching { verified(native, "libcodex.so", manifest) }.getOrNull()
            } else null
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
            var usingWarp = LocalNetworkSettings.warpEnabled()
            val selectedProxy = if (usingWarp) runCatching { warp.ensureConnected() }.getOrElse { error ->
                diagnostics.record("warp_unavailable", "type=${error.javaClass.simpleName}")
                runCatching { warp.stop() }
                usingWarp = false
                LocalNetworkSettings.proxy()
            } else LocalNetworkSettings.proxy()
            val proofFile = if (usingWarp) warp.startVerification() else null
            val caBundle = if (node) bundle?.parentFile?.let { File(it, "etc/tls/cert.pem") }?.takeIf { it.isFile } else null
            val command = if (node) {
                listOf(executable.path, "--no-warnings", "--max-old-space-size=${if (abi == "armeabi-v7a") 384 else 1024}", bundle!!.path,
                    "serve", "--stdio", "--hostname", "127.0.0.1", "--port", "0")
            } else {
                listOf(executable.path, "serve", "--stdio", "--hostname", "127.0.0.1", "--port", "0")
            }
            val process = ProcessBuilder(command)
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
                        "OC_RESOURCE_LEVEL_FILE" to MemoryBudget.location(context).path,
                        "OC_PROJECT_ROOT" to workspace.path,
                        "OC_PROJECT_BRIEF" to File(root, settings.briefPath()).path,
                        "OC_ANDROID_MANAGED" to "1",
                        "OC_CODEX_BIN" to codex?.path.orEmpty(),
                        "OC_CODEX_AGENT" to alias,
                        "OC_PROJECT_HUB" to File(root,"project-hub").path,
                        "OC_HARNESS_EFFORT_FILE" to settings.harnessEffortFile().path,
                        "OC_RECOVERY" to File(root, "editor-backups").absolutePath,
                        "ANDROID_ROOT" to "/system",
                        "ANDROID_DATA" to "/data",
                        "OPENCODE_PASSWORD" to password,
                        "OPENCODE_ANDROID_PTY" to pty.path,
                        "OPENCODE_DISABLE_FFF" to "1",
                        "OPENCODE_DISABLE_FILEWATCHER" to "1",
                    ))
                    // Bun FFI uses the JIT for the Android terminal. The runtime already starts with --smol.
                    val proxy = selectedProxy
                    if (proxy.isNotEmpty()) {
                        for (key in listOf("HTTPS_PROXY","HTTP_PROXY","http_proxy","https_proxy")) environment()[key] = proxy
                    }
                    if (node) environment()["NODE_USE_ENV_PROXY"] = "1"
                    if (caBundle != null) {
                        environment()["NODE_EXTRA_CA_CERTS"] = caBundle.path
                        environment()["SSL_CERT_FILE"] = caBundle.path
                    }
                    if (!node || File(native, "liboct_launch.so").canExecute()) Toolbox.configureEngine(environment(), context)
                    if (proofFile != null) environment()["OC_WARP_PROOF"] = proofFile
                    environment()["no_proxy"] = "127.0.0.1,localhost,::1"
                    environment()["NO_PROXY"] = "127.0.0.1,localhost,::1"
                }.start()
            child = process
            try {
                check(generation == stopGeneration.get()) { "Engine stopped" }
                val readyLine = readOutput(process)
                // Software-emulated x86 test devices may spend minutes decoding the bundle.
                val emulatedTest = ai.opencode.app.BuildConfig.STANDALONE_ABI == "x86_64"
                val startupTimeout = when {
                    emulatedTest -> 480_000L
                    abi == "armeabi-v7a" -> 180_000L
                    else -> 90_000L
                }
                val server = withTimeout(startupTimeout) {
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
                                val bytes = connection.inputStream.use { it.readUpToCompat(65537) }
                                check(bytes.size <= 65536) { "Engine metadata too large" }
                                JSONObject(bytes.toString(Charsets.UTF_8))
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
                diagnostics.record("engine_ready", "pid=${enginePid ?: 0}")
                val bridge = dependency(LocalDeviceBridge)
                val directories=ChatDirectories(context)
                ai.opencode.server.live.LocalDirectoryPolicy.prepare = { candidate, directory, session ->
                    check(endpoint==candidate && child?.isAlive==true)
                    directories.prepare(directory,session)
                }
                ai.opencode.feature.session.SessionTools.local=ai.opencode.feature.session.SessionTools.Local(
                    accepts={ candidate -> endpoint==candidate && child?.isAlive==true },
                    vault = directories.vault,
                    setOutput = directories::output,
                    syncFiles = { project, path ->
                        val cwd=File(path)
                        check(directories.approved(cwd))
                        directories.vault.sync(project,cwd)
                    },
                    folders = {
                        settings.projects().map { id ->
                            val directory = settings.files.resolve("projects/$id")
                            require(directory.toPath().startsWith(settings.files.resolve("projects").toPath()))
                            ai.opencode.server.model.OpenCodeProject(directory.path, directories.vault.entry(id).name, directory.path)
                        }
                    },
                    deviceFolder = directories::device,
                    privateFolder = { directory, id ->
                        val dir = File(directories.prepare(directory,id))
                        ai.opencode.server.model.OpenCodeProject(dir.path,dir.name,dir.path)
                    },
                    importFolder = { uri ->
                        val dir = SafProjectImport(context).copy(uri, privateChat=true)
                        directories.imported(dir)
                        ai.opencode.server.model.OpenCodeProject(dir.path, dir.name, dir.path)
                    },
                    browserHeartbeat = {
                        runCatching { java.io.File(context.cacheDir, "active-chat-stamp").writeText(android.os.SystemClock.elapsedRealtime().toString()) }
                    },
                    visionActive = dependency(ScreenVision).isActive,
                    vision={ session -> context.startActivity(Intent(context, ScreenVisionActivity::class.java)
                        .putExtra("session_id",session).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                    harnessEffort = harnessEffort,
                    setHarnessEffort = { effort ->
                        effortMutex.withLock {
                            withContext(Dispatchers.IO) { settings.writeHarnessEffort(effort) }
                            harnessEffort.value = effort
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
                        val root=File(directory)
                        val file=device.chatSource(directory,path)
                        val relative=file.relativeTo(root).invariantSeparatorsPath
                        val origin=if(root==device.files.resolve("projects/$project")) "" else root.path
                        ProjectArchive(device,project).update(relative,true,sessionID,origin)
                    }
                )
                currentCoroutineContext().ensureActive()
                check(generation == stopGeneration.get() && process.isAlive) { "Engine stopped" }
                if (usingWarp) {
                    val watcher = LocalQuotaWatcher(server, warp, readers)
                    quotaWatcher = watcher
                    watcher.start()
                    if (generation != stopGeneration.get() || !process.isAlive) {
                        watcher.stop()
                        if (quotaWatcher === watcher) quotaWatcher = null
                        check(generation == stopGeneration.get() && process.isAlive) { "Engine stopped" }
                    }
                }
                server
            } catch (error: Throwable) {
                clearEndpoint()
                runCatching { process.destroyForcibly() }
                runCatching { process.outputStream.close() }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                if (!process.isAlive) child = null
                quotaWatcher?.stop(); quotaWatcher = null
                if (usingWarp) runCatching { warp.stop() }
                val detail = runCatching {
                    ai.opencode.feature.session.SecretFilter.clean(error.message.orEmpty()).replace(Regex("\\s+"), " ").take(200)
                }.getOrDefault("")
                diagnostics.record("engine_start_failed", "type=${error.javaClass.simpleName}${if (detail.isEmpty()) "" else " detail=$detail"}")
                failedAt = android.os.SystemClock.elapsedRealtime()
                if (error is CancellationException) throw error
                throw IllegalStateException("Local engine startup failed", error)
            }
        }
    }

    /** Config plugins activate asynchronously after the location's HTTP services exist. */
    private suspend fun awaitAgentPlugin(server: OpenCodeServer, authorization: String, emulatedTest: Boolean) = withTimeout(if (emulatedTest) 180000L else 45000L) {
        while (true) {
            val connection = URL("${server.url}/api/plugin").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            val payload = try {
                connection.connectTimeout = 5000; connection.readTimeout = if (emulatedTest) 90000 else 15000
                connection.setRequestProperty("Authorization", authorization)
                check(connection.responseCode == 200) { "Agent plugin inventory unavailable" }
                val bytes = connection.inputStream.use { it.readUpToCompat(2 * 1024 * 1024 + 1) }
                require(bytes.size <= 2 * 1024 * 1024)
                bytes
            } catch (_: java.net.SocketTimeoutException) {
                // GET is idempotent. A cold config plugin may take longer than one probe.
                delay(500)
                continue
            } finally { connection.disconnect() }
            // While the plugin boots the inventory usually lacks it: skip decoding the JSON body.
            if (!payload.containsAscii(AGENT_PLUGIN_ID)) { delay(250); continue }
            val plugins = JSONObject(payload.toString(Charsets.UTF_8)).getJSONArray("data")
            for (i in 0 until plugins.length()) {
                val plugin = plugins.getJSONObject(i)
                if (plugin.optString("id") == AGENT_PLUGIN_ID) {
                    check(plugin.getJSONObject("state").getString("status") == "active") { "Native agent configuration plugin failed" }
                    return@withTimeout
                }
            }
            delay(250)
        }
    }

    suspend fun testCodex(): String = withContext(Dispatchers.IO) {
        val result = runCatching {
            val abi = localEngineAbi(ai.opencode.app.BuildConfig.STANDALONE_ABI, android.os.Process.is64Bit(), android.os.Build.SUPPORTED_ABIS)
                ?: error("Local engine unavailable for this ABI")
            val manifest = Properties().apply {
                context.assets.open("standalone/runtime-$abi.properties").use { load(it) }
            }
            check(!manifest.containsKey("libnode.so")) { "Codex runtime unavailable" }
            val native = File(context.applicationInfo.nativeLibraryDir)
            CodexRuntime.test(verified(native, "libcodex.so", manifest), context.cacheDir)
        }.getOrDefault(CodexRuntime.Status.INTEGRITY)
        val alias = mutex.withLock {
            codexId ?: runCatching { LocalAgentFiles(LocalDeviceSettings(context).files).codexId() }.getOrDefault("codex")
        }
        val key = when (result) {
            CodexRuntime.Status.OK -> ai.opencode.app.R.string.local_codex_ready
            CodexRuntime.Status.TIMEOUT -> ai.opencode.app.R.string.local_codex_timeout
            CodexRuntime.Status.INTEGRITY -> ai.opencode.app.R.string.local_codex_integrity
            else -> ai.opencode.app.R.string.local_codex_unsupported
        }
        context.getString(key, alias)
    }

    private fun unpackBundle(root: File): File {
        val expected = context.assets.open("standalone/node-engine.sha256").use { it.readBytes().toString(Charsets.US_ASCII).trim() }
        check(Regex("[0-9a-f]{64}").matches(expected)) { "Invalid engine bundle checksum" }
        val target = File(root, "engine-${expected.take(16)}")
        val entry = File(target, "main.mjs")
        if (entry.isFile && File(target, "shims/bun-ffi.mjs").isFile && File(target, "etc/tls/cert.pem").isFile) return entry
        val archive = File(context.cacheDir, "node-engine-$expected.zip")
        val digest = MessageDigest.getInstance("SHA-256")
        context.assets.open("standalone/node-engine.zip").use { input ->
            archive.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != expected) {
            archive.delete()
            error("Engine bundle integrity failure")
        }
        val staging = File(root, "engine-${expected.take(16)}.next")
        staging.deleteRecursively()
        check(staging.mkdirs() && staging.canonicalFile == staging.absoluteFile) { "Unsafe engine directory" }
        var total = 0L
        var entries = 0
        java.util.zip.ZipInputStream(java.io.BufferedInputStream(archive.inputStream())).use { zip ->
            while (true) {
                val item = zip.nextEntry ?: break
                entries += 1
                check(entries <= 512 && !item.isDirectory) { "Unexpected engine bundle entry" }
                val relative = item.name
                check(relative.isNotEmpty() && !relative.startsWith("/") && !relative.contains('\\') &&
                    relative.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Unsafe engine bundle entry" }
                val output = File(staging, relative)
                check(output.canonicalFile == File(staging.canonicalFile, relative)) { "Unsafe engine bundle entry" }
                output.parentFile?.mkdirs()
                output.outputStream().use { sink ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= 96L * 1024 * 1024) { "Engine bundle is too large" }
                        sink.write(buffer, 0, count)
                    }
                }
            }
        }
        archive.delete()
        check(File(staging, "main.mjs").isFile && File(staging, "shims/ws.mjs").isFile && File(staging, "etc/tls/cert.pem").isFile) { "Engine bundle is incomplete" }
        target.deleteRecursively()
        check(staging.renameTo(target)) { "Could not install engine bundle" }
        root.listFiles()?.forEach { sibling -> if (sibling != target && sibling.name.startsWith("engine-")) sibling.deleteRecursively() }
        return entry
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
            var tail = ""
            runCatching {
                process.errorStream.use { stream ->
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        bytes += count
                        tail = (tail + String(buffer, 0, count, Charsets.UTF_8)).takeLast(4096)
                    }
                }
            }
            val exit = runCatching { process.exitValue() }.getOrNull()
            val clean = runCatching {
                ai.opencode.feature.session.SecretFilter.clean(tail).trim().replace(Regex("\\s+"), " ").takeLast(2048)
            }.getOrDefault("")
            diagnostics.record("engine_stderr_closed", "bytes=$bytes exit=${exit ?: "unknown"}${if (clean.isEmpty()) "" else " tail=$clean"}")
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
