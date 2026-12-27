package ai.opencode.core.log

import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * On-disk copy of [AppLog] lines plus crash records, so the app log survives the process and can be
 * exported from the session menu after a crash. Bounded: at most three 1.5 MB `app` files and two
 * 512 KB `crash` files. [redact] runs over everything written to a crash file and everything
 * exported; plain log lines are stored as [AppLog] emitted them.
 */
object LogStore {
    private const val MAX_LOG_BYTES = 1_500_000
    private const val MAX_LOG_FILES = 3
    private const val MAX_CRASH_BYTES = 512 * 1024
    private const val BATCH_SIZE = 64
    private const val QUEUE_CAPACITY = 8192
    private const val CHUNK_CHARS = 64_000

    private val lock = ReentrantLock()
    private val queued = lock.newCondition()
    private val queue = LinkedBlockingQueue<String>(QUEUE_CAPACITY)
    @Volatile private var installed = false
    private var directory: File? = null
    private var redact: (String) -> String = { it }
    private var appSize = 0L
    private var crashSize = 0L
    private var worker: Thread? = null

    /** Starts writing to [directory]. Calling again with a new directory switches the sink. */
    fun install(directory: File, redact: (String) -> String = { it }) {
        lock.withLock {
            val changed = this.directory != directory
            this.directory = directory
            this.redact = redact
            runCatching { directory.mkdirs() }
            if (changed) {
                queue.clear()
                appSize = File(directory, "app.log").let { if (it.isFile) it.length() else 0L }
                crashSize = File(directory, "crash.log").let { if (it.isFile) it.length() else 0L }
            }
            installed = true
            if (worker == null) {
                worker = Thread({ drainForever() }, "oc-log").apply { isDaemon = true; start() }
            }
        }
    }

    /** True after [install]; [AppLog] then mirrors every recorded line to disk. */
    val isInstalled: Boolean get() = installed

    fun append(line: String) {
        if (!installed) return
        // Drop the oldest queued line when the disk worker cannot keep up: the log is a diagnostic,
        // never a reason to stall the caller.
        lock.withLock {
            if (!queue.offer(line)) {
                queue.poll()
                queue.offer(line)
            }
            queued.signal()
        }
    }

    /** Writes a crash record synchronously (the process is dying) with the recent [recent] lines. */
    fun recordCrash(thread: Thread, error: Throwable, recent: List<String>) {
        if (!installed) return
        val stamp = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
        val text = buildString {
            append("==== crash ").append(stamp).append(" ====\n")
            append("thread=").append(thread.name).append('\n')
            append(error.stackTraceToString())
            if (!endsWith("\n")) append('\n')
            if (recent.isNotEmpty()) {
                append("--- recent log ---\n")
                for (line in recent) append(line).append('\n')
            }
            append('\n')
        }
        val clean = runCatching { redact(text) }.getOrDefault(text)
        flush()
        lock.withLock {
            val dir = directory ?: return
            try {
                val file = File(dir, "crash.log")
                if (crashSize + clean.toByteArray().size > MAX_CRASH_BYTES) {
                    val older = File(dir, "crash.1.log")
                    older.delete()
                    if (file.isFile && !file.renameTo(older)) file.delete()
                    crashSize = 0L
                }
                appendBytesLocked(file, clean.toByteArray())
                crashSize += clean.toByteArray().size
            } catch (_: Exception) {
                // Nothing left to report to: a failing crash sink must not mask the original crash.
            }
        }
    }

    /** Drains lines queued by [append] into `app.log` before an export or a crash record. */
    fun flush() {
        if (!installed) return
        lock.withLock {
            if (queue.isEmpty()) return
            val batch = ArrayList<String>()
            queue.drainTo(batch)
            appendLinesLocked(batch)
        }
    }

    /**
     * Everything on disk, oldest first, with a header. Applies [redact] over the final text so an
     * exported copy never carries a credential a log line picked up.
     */
    fun exportText(header: String): String {
        flush()
        val body = lock.withLock {
            val dir = directory ?: return@withLock ""
            readOldestFirst(dir, "app", MAX_LOG_FILES) + readOldestFirst(dir, "crash", 2)
        }
        val text = buildString {
            append(header)
            if (!header.endsWith("\n")) append('\n')
            append('\n')
            append(body)
            if (body.isEmpty() || !body.endsWith("\n")) append('\n')
        }
        return runCatching { redact(text) }.getOrDefault(text)
    }

    private fun readOldestFirst(dir: File, prefix: String, count: Int): String {
        val out = StringBuilder()
        // app.2.log, app.1.log, app.log: the rotated files hold the older lines.
        for (index in count - 1 downTo 1) {
            val file = File(dir, "$prefix.$index.log")
            if (file.isFile && file.length() > 0) out.append("--- ").append(file.name).append(" ---\n").append(file.readText()).append('\n')
        }
        val current = File(dir, "$prefix.log")
        if (current.isFile && current.length() > 0) out.append("--- ").append(current.name).append(" ---\n").append(current.readText()).append('\n')
        return out.toString()
    }

    // A worker takes and writes a batch under the lock, so a flush can never put newer lines ahead
    // of lines already in flight. Waiting for work releases the lock.
    private fun drainForever() {
        while (true) {
            lock.withLock {
                if (queue.isEmpty()) {
                    try {
                        queued.awaitNanos(100_000_000L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
                if (!queue.isEmpty()) {
                    val batch = ArrayList<String>(BATCH_SIZE)
                    queue.drainTo(batch, BATCH_SIZE)
                    appendLinesLocked(batch)
                }
            }
        }
    }

    /** Caller holds [lock]. Writes in ~64 KB chunks so a large flush rotates instead of overshooting. */
    private fun appendLinesLocked(lines: List<String>) {
        val dir = directory ?: return
        try {
            val chunk = StringBuilder()
            for (line in lines) {
                if (chunk.length + line.length + 1 > CHUNK_CHARS) writeChunkLocked(dir, chunk)
                chunk.append(line).append('\n')
            }
            if (chunk.isNotEmpty()) writeChunkLocked(dir, chunk)
        } catch (_: Exception) {
            // Disk full or unwritable: keep the in-memory ring serving reports.
        }
    }

    private fun writeChunkLocked(dir: File, chunk: StringBuilder) {
        val bytes = chunk.toString().toByteArray()
        chunk.setLength(0)
        val file = File(dir, "app.log")
        if (appSize + bytes.size > MAX_LOG_BYTES) {
            val oldest = File(dir, "app.${MAX_LOG_FILES - 1}.log")
            oldest.delete()
            for (index in MAX_LOG_FILES - 2 downTo 1) {
                val from = File(dir, "app.$index.log")
                if (from.isFile) {
                    val to = File(dir, "app.${index + 1}.log")
                    to.delete()
                    if (!from.renameTo(to)) from.delete()
                }
            }
            if (file.isFile) {
                val first = File(dir, "app.1.log")
                first.delete()
                if (!file.renameTo(first)) file.delete()
            }
            appSize = 0L
        }
        appendBytesLocked(file, bytes)
        appSize += bytes.size
    }

    private fun appendBytesLocked(file: File, bytes: ByteArray) {
        FileOutputStream(file, true).use { stream ->
            stream.write(bytes)
            stream.flush()
        }
    }
}
