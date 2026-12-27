package ai.opencode.app.local

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.io.readUpToCompat
import ai.opencode.core.log.AppLog
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Android-native port of the wgcf/wireproxy WARP adapter embedded in instalar-termux. */
class LocalWarpManager(private val context: Context) : QuotaWarpRecovery {
    enum class Phase { Off, Registering, Connecting, Connected, Rotating, Waiting, Failed }
    data class State(val phase: Phase = Phase.Off, val ip: String = "", val detail: String = "")
    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    private val mutex = Mutex()
    private val proxyPassword = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) })
    private val epoch = AtomicInteger()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processes = ConcurrentHashMap.newKeySet<Process>()
    private val directory = File(context.noBackupFilesDir, "standalone/warp-wg").apply { mkdirs(); android.system.Os.chmod(path, 448) }
    private val profileFile = File(directory, "wgcf-profile.conf")
    private val usedFile = File(directory, "used64")
    private val registrationAttempt = File(directory, "registration-attempt")
    private var proof: File? = null
    private var monitoring: Job? = null
    private var endpointIndex = 0
    @Volatile private var requestID = ""
    @Volatile private var requestedAt = 0L
    @Volatile private var front: WarpSwitchboard? = null
    @Volatile private var current: Slot? = null
    private var retired: Slot? = null
    private var retireJob: Job? = null
    private var watchJob: Job? = null
    private var recoveryJob: Job? = null
    private val recoveryWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile override var lastFlipMs: Long = 0; private set
    @Volatile override var lastRotationMs: Long = 0; private set
    @Volatile private var tracePort = 0
    private val runtimeAbi: String? = localEngineAbi(ai.opencode.app.BuildConfig.STANDALONE_ABI, android.os.Process.is64Bit(), android.os.Build.SUPPORTED_ABIS)
    val available: Boolean by lazy {
        val abi = runtimeAbi ?: return@lazy false
        runCatching {
            val manifest = Properties().apply { context.assets.open("standalone/runtime-$abi.properties").use { load(it) } }
            manifest.containsKey("libocwgcf.so") && manifest.containsKey("libocwireproxy.so") &&
                File(context.applicationInfo.nativeLibraryDir, "libocwgcf.so").canExecute() &&
                File(context.applicationInfo.nativeLibraryDir, "libocwireproxy.so").canExecute()
        }.getOrDefault(false)
    }
    private val binary by lazy { mapOf("wgcf" to executable("libocwgcf.so"), "wireproxy" to executable("libocwireproxy.so")) }
    private data class Slot(val process: Process, val port: Int, val config: File, val ip: String)

    private val traceClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(okhttp3.Dispatcher().apply { maxRequests = 2; maxRequestsPerHost = 1 })
            .proxySelector(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    val port = tracePort
                    return if (port in 1..65535) listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))) else listOf(Proxy.NO_PROXY)
                }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) {}
            })
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(false).retryOnConnectionFailure(false)
            .proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null else response.request.newBuilder()
                    .header("Proxy-Authorization", okhttp3.Credentials.basic("opencode", proxyPassword)).build()
            }.build()
    }

    private fun clearProof() {
        proof?.let { file ->
            listOf("", ".request", ".new").forEach { suffix -> File(file.path + suffix).delete() }
        }
        requestID = ""
        requestedAt = 0L
    }

    @Synchronized private fun challenge() {
        val file = proof ?: return
        val nonce = java.util.UUID.randomUUID().toString()
        writePrivate(File(file.path + ".request"), nonce)
        requestID = nonce
        requestedAt = android.os.SystemClock.elapsedRealtime()
        mutable.value = State(Phase.Connecting, current?.ip.orEmpty())
    }

    suspend fun verifyNow() = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(current?.process?.isAlive == true && monitoring?.isActive == true && proof != null) { "Reconecte o WARP para testar a rota." }
            challenge()
        }
    }

    @Synchronized fun startVerification(): String {
        monitoring?.cancel()
        clearProof()
        val file = File(directory, "route-" + java.util.UUID.randomUUID().toString())
        proof = file
        challenge()
        monitoring = cleanup.launch {
            while (isActive) {
                delay(5000)
                val endpoint = current
                val expected = requestID
                val stamp = file.lastModified()
                val result = if (file.isFile && file.length() in 1L..112L && System.currentTimeMillis() - stamp in 0L..90000L)
                    runCatching { file.readText().trim() }.getOrNull()
                        ?.takeIf { it.startsWith(expected + " ") }?.substringAfter(' ') else null
                val valid = endpoint != null && endpoint.process.isAlive && result != null && result == endpoint.ip
                synchronized(this@LocalWarpManager) {
                    if (endpoint === current && proof === file && requestID == expected &&
                        mutable.value.phase !in setOf(Phase.Rotating, Phase.Registering, Phase.Waiting)) {
                        mutable.value = when {
                            valid -> State(Phase.Connected, result.orEmpty())
                            result == null && android.os.SystemClock.elapsedRealtime() - requestedAt < 30000L -> State(Phase.Connecting, endpoint?.ip.orEmpty())
                            else -> State(Phase.Failed, endpoint?.ip.orEmpty(), "engine-route")
                        }
                    }
                }
            }
        }
        return file.path
    }

    fun hasProfile(): Boolean = profileFile.isFile

    override fun waiting(milliseconds: Long) {
        synchronized(this@LocalWarpManager) {
            if (current != null) mutable.value = State(Phase.Waiting, current?.ip.orEmpty(), "${milliseconds / 1000}s")
        }
    }

    override fun recoveryFailed() {
        synchronized(this@LocalWarpManager) {
            if (current != null) mutable.value = State(Phase.Failed, current?.ip.orEmpty(), "recovery")
        }
    }

    suspend fun ensureConnected(): String = withContext(Dispatchers.IO) {
        val generation = epoch.incrementAndGet()
        mutex.withLock {
            val slot = current
            val healthy = slot != null && slot.process.isAlive && front != null && probe(slot.port) != null
            if (!healthy) connectLocked(generation)
            synchronized(this@LocalWarpManager) {
                check(epoch.get() == generation) { "Conexão cancelada" }
                startRecovery(generation)
                "http://opencode:$proxyPassword@127.0.0.1:${checkNotNull(front).port}"
            }
        }
    }

    suspend fun enable(): Unit = withContext(Dispatchers.IO) {
        val generation = epoch.incrementAndGet()
        mutex.withLock {
            connectLocked(generation)
            synchronized(this@LocalWarpManager) {
                check(epoch.get() == generation) { "Conexão cancelada" }
                LocalNetworkSettings.setWarpEnabled(true)
                startRecovery(generation)
            }
        }
    }

    suspend fun rotate(): Boolean = rotate(quota = false)

    override suspend fun rotate(quota: Boolean): Boolean = withContext(Dispatchers.IO) {
        val generation = epoch.incrementAndGet()
        try {
            mutex.withLock { connectLocked(generation, rotation = true, quota = quota) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            synchronized(this@LocalWarpManager) {
                if (epoch.get() == generation && current != null && front != null) startRecovery(generation)
            }
            throw e
        }
        synchronized(this@LocalWarpManager) {
            if (epoch.get() == generation && current != null && front != null) startRecovery(generation)
        }
        true
    }

    suspend fun disable() = withContext(Dispatchers.IO) {
        LocalNetworkSettings.setWarpEnabled(false)
        stop()
    }

    @Synchronized fun stop() {
        epoch.incrementAndGet()
        monitoring?.cancel(); monitoring = null
        clearProof(); proof = null
        recoveryJob?.cancel(); recoveryJob = null
        watchJob?.cancel(); watchJob = null
        front?.close(); front = null; current?.config?.delete(); retired?.config?.delete(); current = null
        retireJob?.cancel(); retireJob = null; retired = null
        processes.toList().forEach { it.destroy(); if (it.isAlive) it.destroyForcibly() }; processes.clear()
        lastFlipMs = 0
        lastRotationMs = 0
        tracePort = 0
        mutable.value = State()
    }

    suspend fun importProfile(text: String) = withContext(Dispatchers.IO) {
        val normalized = InstallerWarpPolicy.profile(text)
        val generation = epoch.incrementAndGet()
        mutex.withLock {
            check(epoch.get() == generation) { "Importação cancelada" }
            val temporary = File.createTempFile("profile-", ".conf", directory)
            try {
                writePrivate(temporary, InstallerWarpPolicy.withEndpoint(normalized, InstallerWarpPolicy.endpoints[0], 40011))
                command("wireproxy", listOf("-n", "-c", temporary.path), directory, generation)
                synchronized(this@LocalWarpManager) {
                    check(epoch.get() == generation) { "Importação cancelada" }
                    stop()
                    writePrivate(profileFile, normalized)
                }
            } finally { temporary.delete() }
        }
    }

    private suspend fun enroll(generation: Int) {
        check(LocalNetworkSettings.warpTermsAccepted()) { "Confirme os termos WARP ou importe um perfil" }
        synchronized(this@LocalWarpManager) {
            check(epoch.get() == generation)
            mutable.value = State(Phase.Registering)
        }
        val temporary = File(directory, "registration-${System.nanoTime()}").apply { mkdir(); android.system.Os.chmod(path, 448) }
        try {
            val account = File(directory, "wgcf-account.toml")
            if (account.isFile) {
                check(account.length() < 65536)
                writePrivate(File(temporary, account.name), account.readText())
            } else {
                val last = registrationAttempt.takeIf { it.isFile && it.length() <= 64 }?.readText()?.toLongOrNull() ?: 0L
                synchronized(this@LocalWarpManager) {
                    check(epoch.get() == generation)
                    check(System.currentTimeMillis() - last >= 900000L) { "Cadastro WARP pausado por 15 minutos; aguarde ou importe um perfil" }
                    writePrivate(registrationAttempt, System.currentTimeMillis().toString())
                }
                command("wgcf", listOf("register", "--accept-tos"), temporary, generation)
                val created = File(temporary, account.name)
                check(created.isFile && created.length() < 65536)
                synchronized(this@LocalWarpManager) {
                    check(epoch.get() == generation)
                    writePrivate(account, created.readText())
                }
            }
            currentCoroutineContext().ensureActive(); check(epoch.get() == generation)
            command("wgcf", listOf("generate"), temporary, generation)
            val file = File(temporary, "wgcf-profile.conf")
            check(file.isFile && file.length() <= 16384)
            val normalized = InstallerWarpPolicy.profile(file.readText())
            synchronized(this@LocalWarpManager) {
                check(epoch.get() == generation)
                writePrivate(profileFile, normalized)
            }
        } finally { temporary.deleteRecursively() }
    }

    private suspend fun connectLocked(generation: Int, rotation: Boolean = false, quota: Boolean = false) {
        currentCoroutineContext().ensureActive(); check(epoch.get() == generation)
        check(available) { "WARP indisponível nesta ABI" }
        synchronized(this@LocalWarpManager) {
            retired?.let(::closeSlot); retired = null; retireJob?.cancel(); retireJob = null
        }
        var candidate: Slot? = null
        val previousFront = front
        val old = current
        try {
            if (!profileFile.exists()) enroll(generation)
            check(profileFile.length() <= 16384)
            val profile = InstallerWarpPolicy.profile(profileFile.readText())
            synchronized(this@LocalWarpManager) {
                check(epoch.get() == generation)
                if (front == null) front = try { WarpSwitchboard() } catch (_: java.net.BindException) { WarpSwitchboard(0) }
                mutable.value = State(if (old != null || rotation) Phase.Rotating else Phase.Connecting, old?.ip.orEmpty())
            }
            val oldKey = old?.ip?.takeIf { it.isNotBlank() }?.let { InstallerWarpPolicy.networkKey(it) }
            val used = if (rotation) readUsed().toMutableMap() else mutableMapOf()
            if (rotation && quota && oldKey != null) {
                used[oldKey] = System.currentTimeMillis()
                saveUsed(used)
            }
            repeat(8) {
                currentCoroutineContext().ensureActive(); check(epoch.get() == generation)
                val endpoint = InstallerWarpPolicy.endpoints[Math.floorMod(endpointIndex++, InstallerWarpPolicy.endpoints.size)]
                val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
                val config = File.createTempFile("wireproxy-", ".conf", directory)
                writePrivate(config, InstallerWarpPolicy.withEndpoint(profile, endpoint, port, proxyPassword))
                val process = try {
                    synchronized(this@LocalWarpManager) {
                        check(epoch.get() == generation)
                        spawn("wireproxy", listOf("-s", "-c", config.path), directory)
                    }
                } catch (e: Exception) { config.delete(); throw e }
                candidate = Slot(process, port, config, "")
                var ip: String? = null
                repeat(3) {
                    if (ip == null && process.isAlive) {
                        delay(1000)
                        ip = probe(port)
                    }
                }
                val address = ip
                if (address != null) {
                    val key = InstallerWarpPolicy.networkKey(address)
                    val acceptable = !rotation || (key != oldKey && key !in used)
                    if (acceptable) {
                        val ready = candidate!!.copy(ip = address)
                        val relay = synchronized(this@LocalWarpManager) {
                            check(epoch.get() == generation)
                            checkNotNull(front)
                        }
                        relay.select(port)
                        val confirmed = try { trace(relay.port) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        if (confirmed == ready.ip) {
                            synchronized(this@LocalWarpManager) {
                                check(epoch.get() == generation)
                                relay.select(port)
                                relay.dropSockets()
                                current = ready; candidate = null
                                lastFlipMs = System.currentTimeMillis()
                                if (rotation) lastRotationMs = lastFlipMs
                                challenge()
                                mutable.value = State(Phase.Connecting, ready.ip)
                                watchJob?.cancel()
                                watchJob = cleanup.launch {
                                    runInterruptible(Dispatchers.IO) { ready.process.waitFor() }
                                    synchronized(this@LocalWarpManager) {
                                        if (current === ready) {
                                            front?.clear(); current = null
                                            closeSlot(ready)
                                            mutable.value = State(Phase.Failed, detail = "process")
                                            AppLog.network.notice { "WARP: processo encerrado; recuperação agendada" }
                                            recoveryWake.trySend(Unit)
                                        }
                                    }
                                }
                                retired = old
                                if (old != null) retireJob = cleanup.launch { delay(15000); synchronized(this@LocalWarpManager) { if (retired === old) { closeSlot(old); retired = null } } }
                            }
                            AppLog.network.info { "WARP: rota ativa rotação=$rotation" }
                            return
                        }
                        old?.let { relay.select(it.port) } ?: relay.clear()
                        AppLog.network.notice { "WARP: relay não confirmou a nova rota; tentando próximo endpoint" }
                    } else {
                        AppLog.network.info { "WARP: endpoint repetiu IP já usado; tentando próximo" }
                    }
                }
                closeSlot(candidate!!); candidate = null
            }
            error(if (rotation) "Nenhum endpoint WARP forneceu um IP público diferente e não usado" else "Nenhum endpoint WARP forneceu uma rota válida")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            old?.let { slot -> runCatching { if (current === slot) front?.select(slot.port) } }
            synchronized(this@LocalWarpManager) {
                if (epoch.get() == generation) {
                    mutable.value = State(Phase.Failed, current?.ip.orEmpty(), if (current == null) "connect" else "rotation")
                    if (current == null && previousFront == null) { front?.close(); front = null }
                }
            }
            throw e
        } finally { candidate?.let(::closeSlot) }
    }

    @Synchronized private fun startRecovery(generation: Int) {
        check(epoch.get() == generation)
        recoveryJob?.cancel()
        while (recoveryWake.tryReceive().isSuccess) Unit
        recoveryJob = cleanup.launch {
            var failures = 0
            while (isActive && epoch.get() == generation) {
                val wait = if (failures == 0) 120000L else InstallerWarpPolicy.recoveryDelay(failures)
                withTimeoutOrNull(wait) { recoveryWake.receive() }
                mutex.withLock {
                    ensureActive()
                    if (epoch.get() != generation) return@launch
                    val slot = current
                    val healthy = slot != null && slot.process.isAlive && probe(slot.port) != null
                    if (epoch.get() != generation) return@launch
                    if (healthy) {
                        failures = 0
                        synchronized(this@LocalWarpManager) {
                            if (epoch.get() == generation && current === slot && mutable.value.phase == Phase.Failed) {
                                mutable.value = State(Phase.Connected, slot?.ip.orEmpty())
                                AppLog.network.info { "WARP: rota voltou a responder; conexão preservada" }
                            }
                        }
                    } else {
                        failures++
                        if (slot?.process?.isAlive == true && failures < 2) return@withLock
                        if (!hasProfile()) {
                            AppLog.network.notice { "WARP: recuperação suspensa; perfil ausente" }
                            return@launch
                        }
                        AppLog.network.notice { "WARP: falha de conectividade; tentativa=$failures" }
                        try {
                            connectLocked(generation)
                            failures = 0
                            AppLog.network.info { "WARP: conexão recuperada; sessão e histórico preservados" }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) {
                            AppLog.network.notice { "WARP: reconexão falhou; esperaMs=${InstallerWarpPolicy.recoveryDelay(failures)}" }
                        }
                    }
                }
            }
        }
    }

    private suspend fun probe(port: Int): String? = try {
        trace(port)
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }

    private suspend fun trace(port: Int): String = runInterruptible(Dispatchers.IO) {
        tracePort = port
        traceClient.connectionPool.evictAll()
        traceClient.newCall(Request.Builder().url("https://www.cloudflare.com/cdn-cgi/trace").build()).execute().use { response ->
            check(response.isSuccessful)
            val bytes = response.body.byteStream().readUpToCompat(8193)
            check(bytes.size <= 8192)
            val fields = bytes.toString(Charsets.UTF_8).lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            check(fields["warp"] in setOf("on", "plus"))
            fields.getValue("ip").also { InstallerWarpPolicy.networkKey(it) }
        }
    }

    @Synchronized override fun permitAutomaticRotation(): Boolean {
        val file = File(directory, "auto-attempts")
        val now = System.currentTimeMillis()
        val recent = if (file.isFile && file.length() < 4096) file.readLines().mapNotNull { it.toLongOrNull() }.filter { now - it in 0..ROTATION_WINDOW_MS } else emptyList()
        if (recent.size >= ROTATION_BUDGET) return false
        writePrivate(file, (recent + now).joinToString("\n"))
        return true
    }

    private fun readUsed(): Map<String, Long> = runCatching {
        check(!usedFile.exists() || usedFile.length() < 65536)
        usedFile.takeIf { it.exists() }?.readLines()?.takeLast(256)?.mapNotNull { line ->
            val parts = line.split(' ')
            val time = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            val key = parts.getOrNull(1) ?: return@mapNotNull null
            if (System.currentTimeMillis() - time in 0 until 86400000L && key.matches(Regex("[0-9a-f]{8,32}"))) key to time else null
        }?.toMap().orEmpty()
    }.getOrDefault(emptyMap())

    private fun saveUsed(value: Map<String, Long>) =
        writePrivate(usedFile, value.entries.toList().takeLast(256).joinToString("\n") { "${it.value} ${it.key}" })

    private fun closeSlot(slot: Slot) {
        slot.process.destroy(); if (slot.process.isAlive) slot.process.destroyForcibly()
        processes.remove(slot.process); slot.config.delete()
    }

    private fun spawn(tool: String, args: List<String>, cwd: File): Process {
        val process = ProcessBuilder(listOf(binary.getValue(tool).path) + args).directory(cwd).redirectErrorStream(true).redirectOutput(File("/dev/null")).apply {
            environment().clear()
            environment().putAll(mapOf("HOME" to cwd.path, "TMPDIR" to context.cacheDir.path, "PATH" to "/system/bin", "ANDROID_ROOT" to "/system", "ANDROID_DATA" to "/data", "GOMAXPROCS" to "2", "GOMEMLIMIT" to "48MiB", "GOGC" to "75"))
        }.start()
        processes.add(process); return process
    }

    private suspend fun command(tool: String, args: List<String>, cwd: File, generation: Int? = null) {
        val process = synchronized(this@LocalWarpManager) {
            if (generation != null) check(epoch.get() == generation)
            spawn(tool, args, cwd)
        }
        try {
            val exit = withTimeout(90000) { runInterruptible(Dispatchers.IO) { process.waitFor() } }
            check(exit == 0) { "$tool falhou (exit=$exit); verifique conectividade ou importe seu perfil WARP" }
        } finally { if (process.isAlive) process.destroyForcibly(); processes.remove(process) }
    }

    private fun executable(name: String): File {
        val manifest = Properties().apply { context.assets.open("standalone/runtime-${runtimeAbi ?: error("WARP unavailable for this ABI")}.properties").use { load(it) } }
        val file = File(context.applicationInfo.nativeLibraryDir, name)
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val bytes = ByteArray(65536); while (true) { val n = input.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) } }
        check(file.canExecute() && digest.digest().joinToString("") { "%02x".format(it) } == manifest.getProperty(name)) { "WARP runtime integrity failure" }
        return file
    }

    private fun writePrivate(file: File, value: String) {
        val temporary = File.createTempFile("warp-", ".tmp", file.parentFile)
        try {
            android.system.Os.chmod(temporary.path, 384)
            java.io.FileOutputStream(temporary).use { it.write(value.toByteArray()); it.fd.sync() }
            android.system.Os.rename(temporary.path, file.path)
        } finally { temporary.delete() }
    }

    companion object Key : DependencyKey<LocalWarpManager> {
        private const val ROTATION_WINDOW_MS = 30 * 60_000L
        private const val ROTATION_BUDGET = InstallerWarpPolicy.DEFAULT_ATTEMPTS * (InstallerWarpPolicy.LIMIT_RETRIES + 1)
        override val liveValue get() = LocalWarpManager(dependency(AppContext))
        override val testValue get(): LocalWarpManager = error("WARP is disabled in JVM tests")
    }
}
