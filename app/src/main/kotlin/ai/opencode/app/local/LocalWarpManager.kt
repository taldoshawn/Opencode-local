package ai.opencode.app.local

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Android-native port of the wgcf/wireproxy WARP adapter embedded in instalar-termux. */
class LocalWarpManager(private val context: Context) {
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
    private val registrationAttempt = File(directory, "registration-attempt")
    private var endpointIndex = 0
    @Volatile private var front: WarpSwitchboard? = null
    @Volatile private var current: Slot? = null
    private var retired: Slot? = null
    private var retireJob: Job? = null
    private var watchJob: Job? = null
    private val binary by lazy { mapOf("wgcf" to executable("libocwgcf.so"), "wireproxy" to executable("libocwireproxy.so")) }
    private data class Slot(val process: Process, val port: Int, val config: File, val ip: String)
    fun hasProfile(): Boolean = profileFile.isFile

    suspend fun ensureConnected(): String = withContext(Dispatchers.IO) {
        val generation = epoch.incrementAndGet()
        mutex.withLock {
            val slot = current
            val healthy = slot?.process?.isAlive == true && front != null &&
                probe(slot.port) != null
            if (!healthy) connectLocked(generation)
            synchronized(this@LocalWarpManager) {
                check(epoch.get() == generation) { "Conexão cancelada" }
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
            }
        }
    }
    suspend fun reconnect(): Unit = withContext(Dispatchers.IO) {
        val generation = epoch.incrementAndGet()
        mutex.withLock { connectLocked(generation) }
    }
    suspend fun disable() = withContext(Dispatchers.IO) {
        LocalNetworkSettings.setWarpEnabled(false)
        stop()
    }
    @Synchronized fun stop() {
        epoch.incrementAndGet()
        watchJob?.cancel(); watchJob = null
        front?.close(); front = null; current?.config?.delete(); retired?.config?.delete(); current = null
        retireJob?.cancel(); retireJob = null; retired = null
        processes.toList().forEach { it.destroy(); if (it.isAlive) it.destroyForcibly() }; processes.clear()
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
                check(System.currentTimeMillis() - last >= 900000L) { "Cadastro WARP pausado por 15 minutos; aguarde ou importe um perfil" }
                synchronized(this@LocalWarpManager) {
                    check(epoch.get() == generation)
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
    private suspend fun connectLocked(generation: Int) {
        currentCoroutineContext().ensureActive(); check(epoch.get() == generation)
        synchronized(this@LocalWarpManager) {
            retired?.let(::closeSlot); retired = null; retireJob?.cancel(); retireJob = null
        }
        var candidate: Slot? = null
        val previousFront = front
        try {
            if (!profileFile.exists()) enroll(generation)
            check(profileFile.length() <= 16384)
            val profile = InstallerWarpPolicy.profile(profileFile.readText())
            synchronized(this@LocalWarpManager) {
                check(epoch.get() == generation)
                if (front == null) front = try { WarpSwitchboard() } catch (_: java.net.BindException) { WarpSwitchboard(0) }
            }
            val old = current
            synchronized(this@LocalWarpManager) {
                check(epoch.get() == generation)
                mutable.value = State(if (old != null) Phase.Rotating else Phase.Connecting, old?.ip.orEmpty())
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
                if (ip != null) {
                    run {
                        val ready = candidate!!.copy(ip = ip!!)
                        synchronized(this) {
                            check(epoch.get() == generation)
                            checkNotNull(front).select(port)
                            current = ready; candidate = null
                            mutable.value = State(Phase.Connected, ready.ip)
                            watchJob?.cancel()
                            watchJob = cleanup.launch {
                                runInterruptible(Dispatchers.IO) { ready.process.waitFor() }
                                synchronized(this@LocalWarpManager) {
                                    if (current === ready) {
                                        front?.clear(); current = null
                                        closeSlot(ready)
                                        mutable.value = State(Phase.Failed, detail = "process")
                                    }
                                }
                            }
                            retired = old
                            if (old != null) retireJob = cleanup.launch { delay(15000); synchronized(this@LocalWarpManager) { if (retired === old) { closeSlot(old); retired = null } } }
                        }
                        return
                    }
                }
                closeSlot(candidate!!); candidate = null
            }
            error("Nenhum endpoint WARP forneceu uma rota válida")
        } catch (e: Exception) {
            synchronized(this@LocalWarpManager) {
                if (epoch.get() == generation) {
                    mutable.value = State(Phase.Failed, current?.ip.orEmpty(), "connect")
                    if (current == null && previousFront == null) { front?.close(); front = null }
                }
            }
            throw e
        } finally { candidate?.let(::closeSlot) }
    }
    private suspend fun probe(port: Int): String? = try {
        trace(port)
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { null }

    private suspend fun trace(port: Int): String = runInterruptible(Dispatchers.IO) {
        val client = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)))
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS)
            .followRedirects(false).proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null else response.request.newBuilder()
                    .header("Proxy-Authorization", okhttp3.Credentials.basic("opencode", proxyPassword)).build()
            }.build()
        try {
            client.newCall(Request.Builder().url("https://www.cloudflare.com/cdn-cgi/trace").build()).execute().use { response ->
                check(response.isSuccessful)
                val bytes = response.body?.byteStream()?.readNBytes(8193) ?: error("trace missing")
                check(bytes.size <= 8192)
                val fields = bytes.toString(Charsets.UTF_8).lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
                check(fields["warp"] in setOf("on", "plus"))
                fields.getValue("ip").also { InstallerWarpPolicy.networkKey(it) }
            }
        } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
    }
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
        val manifest = Properties().apply { context.assets.open("standalone/runtime-${ai.opencode.app.BuildConfig.STANDALONE_ABI}.properties").use { load(it) } }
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
        override val liveValue get() = LocalWarpManager(dependency(AppContext))
        override val testValue get(): LocalWarpManager = error("WARP is disabled in JVM tests")
    }
}
