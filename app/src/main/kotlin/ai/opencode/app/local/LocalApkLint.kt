package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.io.readUpToCompat
import ai.opencode.core.strings.localized

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import android.content.Context
import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.SharedStore
import android.content.Intent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class LocalApkLint(
    private val context: Context,
    private val network: OkHttpClient? = null,
    tokenStorage: SharedStore? = null,
) {
    data class JobInfo(val id: String, val file: String, val project: String, val size: Long, val sha256: String, val stage: String, val bytes: Long = 0, val total: Long = 0, val detail: String = "", val result: String = "", val remoteID: String = "", val resumeAllowed: Boolean = false, val started: Long = System.currentTimeMillis())
    // Keep the job bearer out of task records, tool outputs, cache and project files.
    private val tokenStore by lazy { tokenStorage ?: if (network == null) dependency(SharedStore) else SharedStore.inMemory() }
    private val secrets by lazy { tokenStore.reference(SharedKey.keychain("toolvito-job-tokens-v1", "{}")) }
    @Synchronized private fun rememberToken(id:String, value:String?) {
        val entries=JSONObject(secrets.value)
        val live=mutable.value.map { it.id }.toSet()
        entries.keys().asSequence().toList().filter { it !in live }.forEach { entries.remove(it) }
        if(value==null) entries.remove(id) else entries.put(id,value)
        secrets.set(entries.toString())
    }
    private fun readToken(id:String):String = JSONObject(secrets.value).optString(id)
        .also { check(it.isNotEmpty()) { localized(R.string.local_apklint_credential_unavailable) } }
    private val mutable = MutableStateFlow<List<JobInfo>>(emptyList())
    val state = mutable.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeCalls = ConcurrentHashMap<Job, Call>()
    private val tasks = ConcurrentHashMap<String, Job>()
    private val recoverableWaits = mutableSetOf<String>()
    private val folder = File(context.noBackupFilesDir, "standalone/apklint-jobs").apply { mkdirs() }
    private val http by lazy { network ?: OkHttpClient.Builder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).proxy(Proxy.NO_PROXY).connectTimeout(20, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).writeTimeout(90, TimeUnit.SECONDS).followRedirects(false).retryOnConnectionFailure(false).build() }
    private var lastProgress = 0L
    private fun track(id: String, task: Job) {
        tasks[id] = task
        task.invokeOnCompletion {
            if (task.isCancelled && tasks[id] === task && current(id).stage in setOf("preparing","uploading","processing","downloading","extracting"))
                fail(id, CancellationException(localized(R.string.local_apklint_cancelled)))
            activeCalls.remove(task)
            tasks.remove(id, task)
        }
    }
    init {
        mutable.value = folder.listFiles().orEmpty().filter { it.extension == "json" }
            .sortedByDescending { it.lastModified() }.take(16).mapNotNull { file -> runCatching {
                val record = JSONObject(file.readText())
                val id = record.getString("id")
                require(UUID.fromString(id).toString() == id && file.name == "$id.json")
                val stage = record.getString("stage")
                val remote = record.optString("remoteID")
                val canResume = record.optBoolean("resumeAllowed") && remote.matches(REMOTE_ID)
                val terminal = stage in terminalStages
                val info = JobInfo(id, record.getString("file"), record.getString("project"),
                    record.getLong("size"), record.getString("sha256"), if (terminal) stage else "interrupted",
                    detail = record.optString("detail"), result = record.optString("result"), remoteID = remote,
                    resumeAllowed = canResume, started = record.optLong("started", file.lastModified()))
                if (!terminal) {
                    File(folder, "$id.apk").delete()
                    File(folder, "$id.zip").delete()
                }
                if (canResume && stage in setOf("processing", "downloading")) recoverableWaits.add(id)
                info
            }.getOrNull() }.asReversed()
    }
    private fun publish(info: JobInfo, persist: Boolean = true) = synchronized(this) {
        if (persist) {
            val value = toJson(info).toString()
            val temp = File(folder, "${info.id}.new"); temp.writeText(value)
            java.nio.file.Files.move(temp.toPath(), File(folder, "${info.id}.json").toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
        mutable.value = (mutable.value.filterNot { it.id == info.id } + info).takeLast(16)
    }
    private fun current(id: String) = mutable.value.first { it.id == id }
    fun toJson(j: JobInfo): JSONObject = JSONObject().put("id", j.id).put("remoteID", j.remoteID).put("resumeAllowed", j.resumeAllowed).put("started",j.started).put("file", j.file).put("project", j.project).put("size", j.size).put("sha256", j.sha256).put("stage", j.stage).put("bytes", j.bytes).put("total", j.total).put("detail", j.detail).put("result", j.result)
    fun status(id: String?): String = if (id == null) JSONArray(mutable.value.map(::toJson)).toString() else toJson(current(id)).toString()
    suspend fun observe(id: String?, previous: String?): String {
        if (previous.isNullOrBlank()) return status(id)
        require(!id.isNullOrBlank()) { "Informe o id para acompanhar uma etapa" }
        val active = setOf("preparing", "uploading", "processing", "downloading", "extracting")
        if (previous in active && current(id).stage == previous) {
            withTimeoutOrNull(15000L) { state.first { jobs -> jobs.find { it.id == id }?.stage != previous } }
        }
        return status(id)
    }
    suspend fun awaitResult(id: String): String {
        reattachCommittedWait(id)
        val result = withTimeoutOrNull(90 * 60_000L) {
            state.first { jobs ->
                val job = jobs.firstOrNull { it.id == id }
                job == null || job.stage in terminalStages
            }.firstOrNull { it.id == id }
        }
        return if (result != null) toJson(result).toString()
        else toJson(current(id)).put("waitExpired", true).toString()
    }

    suspend fun request(path: String, projectDirectory: String): String = withContext(Dispatchers.IO) {
        val projects = File(context.noBackupFilesDir, "standalone/projects").canonicalFile
        val project = (if (projectDirectory == ".") File(projects, LocalDeviceSettings(context).project)
            else projects.resolve(projectDirectory)).canonicalFile
        require(project.isDirectory && project != projects && ChatDirectories(context).approved(project)) { localized(R.string.local_apklint_select_project_dir) }
        val file = ChatTransfer.source(project,path)
        require(file.toPath().startsWith(project.toPath())) {
            localized(R.string.local_apklint_select_apk_in_chat)
        }
        require(file.isFile && file.extension.equals("apk", true) && file.length() in 1..MAX_APK) { localized(R.string.local_apklint_select_valid_apk) }
        val id = UUID.randomUUID().toString()
        val initial = JobInfo(id, file.name, project.path, file.length(), "", "preparing", total = file.length())
        synchronized(this@LocalApkLint) {
            check(mutable.value.none { it.stage !in setOf("done", "failed", "denied", "interrupted") }) { localized(R.string.local_apklint_task_in_progress) }
            publish(initial)
        }
        track(id, scope.launch {
            try {
                val snapshot = File(folder, "$id.apk")
                require(folder.usableSpace > file.length() + 64L * 1024 * 1024) { localized(R.string.local_apklint_no_space_prepare) }
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                ChatTransfer.source(project,file.path).inputStream().use { input -> snapshot.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    while (true) { ensureActive(); val n = input.read(buffer); if (n < 0) break; copied += n; require(copied <= MAX_APK); digest.update(buffer, 0, n); output.write(buffer, 0, n); progress(id, copied, file.length()) }
                } }
                require(copied == initial.size) { localized(R.string.local_apklint_file_changed_preparing) }
                java.util.zip.ZipFile(snapshot).use { archive ->
                    val manifest = archive.getEntry("AndroidManifest.xml")
                    require(manifest != null && !manifest.isDirectory && manifest.size in 1..16777216) { localized(R.string.local_apklint_manifest_invalid) }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                publish(current(id).copy(stage = "awaiting_authorization", sha256 = hash, bytes = copied, detail = localized(R.string.local_apklint_authorize_detail)))
            } catch (e: Exception) { fail(id, e) }
        })
        runCatching { context.startActivity(Intent(context, LocalTransfersActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        toJson(initial.copy(detail = localized(R.string.local_apklint_open_transfers_detail))).toString()
    }
    @Synchronized fun authorize(id: String, allowed: Boolean) {
        val info = current(id)
        if (info.stage != "awaiting_authorization") return
        if (!allowed) { publish(info.copy(stage = "denied", detail = localized(R.string.local_apklint_upload_denied))); File(folder, "$id.apk").delete(); return }
        publish(info.copy(stage = "uploading", bytes = 0, total = info.size))
        track(id, scope.launch { try { execute(id) } catch (e: CancellationException) { fail(id, IllegalStateException(localized(R.string.local_apklint_interrupted_maybe_received))) } catch (e: Exception) { fail(id, e) } })
    }
    @Synchronized fun cancel(id: String) {
        val info = current(id)
        if (info.stage == "awaiting_authorization") { authorize(id, false); return }
        if (id in recoverableWaits) {
            publish(info.copy(detail = localized(R.string.local_apklint_cancelled)))
            recoverableWaits.remove(id)
            return
        }
        tasks[id]?.let { job ->
            job.cancel()
            activeCalls.remove(job)?.cancel()
        }
    }
    private fun fail(id: String, e: Exception) {
        val job = current(id)
        val message = when (e) {
            is ApiFailure -> e.message
            is java.net.SocketTimeoutException -> localized(R.string.local_apklint_timeout_label)
            is java.io.IOException -> e.javaClass.simpleName
            else -> e.message?.replace(Regex("https?://[^ ]+"), "[URL]")
        }
        val failed = job.copy(stage = if (tasks[id]?.isCancelled == true) "interrupted" else "failed", detail = (job.stage + " · " + (message ?: localized(R.string.local_apklint_error_fallback))).take(500)); runCatching { publish(failed) }.onFailure { publish(failed, persist = false) }; File(folder, "$id.apk").delete(); File(folder, "$id.zip").delete() }
    private fun progress(id: String, bytes: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - lastProgress < 250 && bytes != total) return
        lastProgress = now
        publish(current(id).copy(bytes = bytes, total = total), persist = false)
    }
    private suspend fun call(request: Request): Response {
        val job = currentCoroutineContext().job
        val call = http.newCall(request)
        activeCalls[job] = call

        job.ensureActive()
        return call.execute().also { if (!job.isActive) { it.close(); job.ensureActive() } }
    }
    private class ApiFailure(val code: Int, val retrySeconds: Long) : java.io.IOException("Toolvito HTTP $code. Aguarde $retrySeconds segundos. Nenhum processamento local foi iniciado.")
    private suspend fun json(url: String, body: JSONObject? = null, token:String?=null, key:String?=null): JSONObject {
        val request = Request.Builder().url(url).header("User-Agent", "OpenCode-Android/0.7 (+https://toolvito.com/developer-tools/android-and-apk/apk-decompiler/)")
        require(url.startsWith("$API/v1/"))
        if (token!=null) request.header("Authorization","Bearer $token")
        if (key!=null) request.header("Idempotency-Key",key)
        if (body != null) request.post(body.toString().toRequestBody("application/json".toMediaType()))
        call(request.build()).use { response ->
            if (!response.isSuccessful) throw ApiFailure(response.code, response.header("Retry-After")?.let { header -> header.toLongOrNull() ?: runCatching { java.time.Duration.between(java.time.Instant.now(), java.time.ZonedDateTime.parse(header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).seconds }.getOrNull() }?.coerceAtLeast(1) ?: 10)

            val bytes = response.body.byteStream().readUpToCompat(2 * 1024 * 1024 + 1); require(bytes.size <= 2 * 1024 * 1024)
            return JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }
    private fun checkedUrl(value:String,purpose:String):String {
        val uri=java.net.URI(API).resolve(value)
        require(uri.scheme=="https" && uri.rawUserInfo==null && uri.fragment==null && uri.port in listOf(-1,443))
        val own=uri.host=="api.toolvito.com" && uri.rawPath.matches(Regex("/v1/$purpose/[A-Za-z0-9._~%=-]+"))
        val bucket=purpose=="upload" && uri.host=="1af45d70c402307304b4e63099d11b86.r2.cloudflarestorage.com" && uri.path.length>1
        require(own || bucket) { localized(R.string.local_apklint_transfer_address_invalid) }
        return uri.toASCIIString()
    }
    private suspend fun execute(id:String) {
        val info=current(id)
        val snapshot=File(folder,"$id.apk")
        require(snapshot.isFile && snapshot.canonicalFile==snapshot && snapshot.length()==info.size)
        val hash=MessageDigest.getInstance("SHA-256")
        snapshot.inputStream().use { input ->
            val buffer=ByteArray(65536)
            while(true) {
                currentCoroutineContext().ensureActive()
                val n=input.read(buffer)
                if(n<0) break
                hash.update(buffer,0,n)
            }
        }
        require(hash.digest().joinToString("") { "%02x".format(it) }==info.sha256) { localized(R.string.local_apklint_file_changed_after_confirm) }
        val description=JSONObject().put("name",info.file).put("bytes",info.size).put("sha256",info.sha256)
        val prepared=json("$API/v1/jobs",JSONObject().put("mode","apk-decompiler").put("tool_id","T3015")
            .put("options",JSONObject().put("engine","jadx").put("deobfuscate",false))
            .put("files",JSONArray().put(description)),key=id)
        val remote=prepared.getString("job_id")
        require(remote.matches(REMOTE_ID))
        val token=prepared.getString("token")
        require(token.length in 1..1024 && token.all { it.code in 33..126 })
        rememberToken(id,token)
        tokenStore.flush()
        publish(current(id).copy(remoteID=remote))
        val uploads=prepared.getJSONArray("uploads")
        require(uploads.length()==1)
        val upload=uploads.getJSONObject(0)
        require(upload.getInt("idx")==0 && upload.getString("name")==info.file)
        val multi=upload.optString("method")=="MULTIPART"
        val partSize=if(multi) upload.getLong("part_bytes") else info.size
        if(multi) require(partSize in (5L shl 20)..(256L shl 20))
        val parts=if(multi) upload.getJSONArray("parts") else JSONArray().put(upload)
        require(parts.length().toLong()==(info.size+partSize-1)/partSize)
        for(i in 0 until parts.length()) {
            val part=parts.getJSONObject(i)
            val start=i*partSize
            val length=minOf(partSize,info.size-start)
            require(part.optString("method","PUT")=="PUT")
            if(multi) require(part.getInt("part_number")==i+1 && part.getLong("bytes")==length)
            val builder=Request.Builder().url(checkedUrl(part.getString("url"),"upload"))
            part.optJSONObject("headers")?.let { headers ->
                headers.keys().forEach { key ->
                    when(key.lowercase()) {
                        "content-length" -> require(headers.getLong(key)==length)
                        "content-type","x-amz-meta-toolvito-sha256","x-amz-checksum-sha256" -> builder.header(key,headers.getString(key))
                        else -> error(localized(R.string.local_apklint_upload_header_invalid))
                    }
                }
            }
            val task=currentCoroutineContext()[Job]!!
            val body=object:RequestBody() {
                override fun contentType():MediaType?=null
                override fun contentLength()=length
                override fun isOneShot()=true
                override fun writeTo(sink:BufferedSink) {
                    java.io.RandomAccessFile(snapshot,"r").use { file ->
                        file.seek(start)
                        val buf=ByteArray(65536)
                        var sent=0L
                        while(sent<length) {
                            if(!task.isActive) throw java.io.InterruptedIOException("Upload cancelado")
                            val n=file.read(buf,0,minOf(length-sent,buf.size.toLong()).toInt())
                            require(n>0)
                            sink.write(buf,0,n)
                            sent+=n
                            progress(id,start+sent,info.size)
                        }
                    }
                }
            }
            call(builder.put(body).build()).use { check(it.isSuccessful) { "Upload HTTP ${it.code}" } }
        }
        currentCoroutineContext().ensureActive()
        json("$API/v1/jobs/$remote/commit",JSONObject(),token)
        snapshot.delete()
        publish(current(id).copy(stage="processing",resumeAllowed=true))
        delay(prepared.optLong("poll_after_ms",1000).coerceAtLeast(1000))
        resumeRemote(id,remote)
    }
    @Synchronized private fun reattachCommittedWait(id: String) {
        val info = current(id)
        if (id !in recoverableWaits || !canStartTransfer()) return
        if (runCatching { readToken(id) }.isFailure) {
            publish(info.copy(detail = localized(R.string.local_apklint_credential_unavailable)))
            recoverableWaits.remove(id)
            return
        }
        resume(id)
    }
    private fun canStartTransfer() = tasks.isEmpty() && mutable.value.all { it.stage in terminalStages }

    @Synchronized fun resume(id: String) {
        val info = current(id)
        check(info.resumeAllowed && info.stage in setOf("failed","interrupted")) { localized(R.string.local_apklint_resume_not_allowed) }
        check(canStartTransfer()) { localized(R.string.local_apklint_another_transfer) }
        require(info.remoteID.matches(REMOTE_ID))
        publish(info.copy(stage = "processing", detail = ""))
        recoverableWaits.remove(id)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try { resumeRemote(id,info.remoteID) }
            catch (e: Exception) { fail(id,e) }
        }
        track(id, task)
        task.start()
    }
    private suspend fun resumeRemote(id: String, remote: String) {
        val coroutineJob = currentCoroutineContext()[Job]!!
        val info = current(id)
        val token=readToken(id)
        publish(info.copy(stage = "processing", bytes = 0, total = 0, detail = "", resumeAllowed = true))
        val deadline = System.currentTimeMillis() + 90L * 60 * 1000
        var result: JSONObject
        var failures = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            check(System.currentTimeMillis() < deadline) { "Tempo de processamento excedido; o Toolvito pode ainda estar processando. Nenhum JADX local foi iniciado." }
            val job = try { json("$API/v1/jobs/$remote",token=token).also { failures = 0 } } catch (e: ApiFailure) { if (++failures > 5 || (e.code in 400..499 && e.code !in listOf(408, 429))) throw e; if (e.retrySeconds > 86400) throw e; publish(current(id).copy(detail = "Toolvito pediu uma espera de ${e.retrySeconds}s; respeitando Retry-After")); delay(e.retrySeconds * 1000); continue } catch (e: java.io.IOException) { if (++failures > 5) throw e; delay(10000); continue }
            when (job.getString("status")) {
                "ready" -> { result = job.getJSONObject("result"); break }
                "failed","expired","cancelled" -> {
                    publish(current(id).copy(resumeAllowed=false))
                    rememberToken(id,null)
                    error("Toolvito · "+job.getString("status"))
                }
                "queued","processing","running","committed" -> { val percent = job.optJSONObject("progress")?.optDouble("pct", Double.NaN) ?: Double.NaN; if (percent.isFinite()) progress(id, percent.toLong(), 100) }
                else -> error("Estado desconhecido do Toolvito")
            }
            delay(5000)
        }
        val files=result.getJSONArray("files")
        val archive=(0 until files.length()).map { files.getJSONObject(it) }.single { it.getString("name").endsWith(".zip",true) }
        val index=archive.getInt("index")
        val expected=archive.getLong("bytes")
        require(index>=0 && expected in 1..1073741824L)
        val download=json("$API/v1/jobs/$remote/download?file=$index",token=token)
        val digest=MessageDigest.getInstance("SHA-256")
        val zip = File(folder, "$id.zip")
        publish(current(id).copy(stage = "downloading", bytes = 0, total = 0))
        call(Request.Builder().url(checkedUrl(download.getString("url"),"download")).build()).use { response ->
            check(response.isSuccessful) { localized(R.string.local_apklint_download_failed, response.code) }
            val total = expected; var received = 0L
            response.body.byteStream().use { input -> zip.outputStream().use { output ->
                val buffer = ByteArray(65536)
                while (true) { currentCoroutineContext().ensureActive(); val n = input.read(buffer); if (n < 0) break; received += n; require(received <= expected && folder.usableSpace > 32L * 1024 * 1024) { localized(R.string.local_apklint_zip_too_large_space) }; digest.update(buffer,0,n); output.write(buffer, 0, n); progress(id, received, total) }
            } }
        }
        require(zip.length()==expected && digest.digest().joinToString("") { "%02x".format(it) }==archive.getString("sha256")) { localized(R.string.local_apklint_zip_incomplete) }
        publish(current(id).copy(stage = "extracting", bytes = 0, total = 0))
        val project = File(info.project).canonicalFile
        require(ChatDirectories(context).approved(project)) { localized(R.string.local_apklint_project_dir_changed) }
        val partial = File(project, ".apklint-$id.partial")
        val destination = File(project, "decompiled-${id.take(8)}")
        try {
            SecureZipExtraction.extract(zip, partial) { bytes, entries ->
                check(coroutineJob.isActive) { localized(R.string.local_apklint_extract_cancelled) }; progress(id, bytes, 0)
            }
            var javaFiles = 0
            var example: String? = null
            for (source in partial.walkTopDown()) {
                coroutineJob.ensureActive()
                if (source.isFile && source.extension.equals("java",true) && source.length()>0) {
                    javaFiles++
                    if (example == null) example = source.relativeTo(partial).invariantSeparatorsPath
                }
            }
            require(javaFiles > 0) { localized(R.string.local_apklint_no_java_sources) }
            check(!destination.exists() && partial.renameTo(destination)) { localized(R.string.local_apklint_finish_failed) }
            rememberToken(id,null)
            publish(current(id).copy(stage = "done", resumeAllowed = false, result = destination.path, detail = localized(R.string.local_apklint_done_detail, javaFiles, example)))
        } finally { zip.delete(); if (partial.exists()) partial.deleteRecursively() }
    }
    companion object Key : DependencyKey<LocalApkLint> {
        private const val API = "https://api.toolvito.com"
        private val REMOTE_ID = Regex("[a-zA-Z0-9_-]{1,200}")
        private val terminalStages = setOf("done", "failed", "denied", "interrupted")
        const val MAX_APK = 500L * 1024 * 1024
        override val liveValue get() = LocalApkLint(dependency(AppContext))
        override val testValue get(): LocalApkLint = error("Toolvito requires explicit injection in tests")
    }
}
