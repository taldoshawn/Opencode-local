package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.strings.localized
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

class LocalFiles(directory: File) {
    val root: File = directory.apply { mkdirs() }.canonicalFile
    data class Entry(val relative: String, val name: String, val directory: Boolean, val bytes: Long)
    data class TextFile(val relative: String, val text: String, val digest: String?)

    fun resolve(relative: String): File {
        require(!File(relative).isAbsolute && '\u0000' !in relative)
        val target = File(root, relative).canonicalFile
        require(target.toPath().startsWith(root.toPath())) { localized(R.string.local_files_path_outside) }
        return target
    }

    fun list(relative: String): List<Entry> {
        val directory = resolve(relative)
        require(directory.isDirectory) { localized(R.string.local_files_folder_missing) }
        val children = directory.listFiles() ?: error(localized(R.string.local_files_list_denied))
        return children.filter { runCatching { resolve(it.relativeTo(root).path) }.isSuccess }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .take(1000).map { Entry(it.relativeTo(root).path, it.name, it.isDirectory, it.length()) }
    }

    fun editable(relative: String): Boolean {
        val target = resolve(relative)
        val path = target.relativeTo(root).invariantSeparatorsPath
        return (path.startsWith("projects/") || path.startsWith("home/.config/opencode/")) &&
            !path.endsWith(".db") && !path.endsWith(".sqlite") && !path.endsWith("-wal") && !path.endsWith("-shm") &&
            !target.isDirectory
    }

    fun read(relative: String): TextFile {
        require(editable(relative)) { localized(R.string.local_files_read_only) }
        val file = resolve(relative)
        if (!file.exists()) return TextFile(relative, "", null)
        require(file.length() <= MAX_TEXT_BYTES) { localized(R.string.local_files_too_large) }
        val bytes = file.readBytes()
        require(0.toByte() !in bytes) { localized(R.string.local_files_binary) }
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        return TextFile(relative, text, digest(bytes))
    }

    @Synchronized fun save(document: TextFile, text: String) {
        require(editable(document.relative))
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_TEXT_BYTES && '\u0000' !in text)
        val target = resolve(document.relative)
        require(!target.exists() || target.length() <= MAX_TEXT_BYTES) { localized(R.string.local_files_changed_or_too_large) }
        require((if (target.exists()) digest(target.readBytes()) else null) == document.digest) {
            localized(R.string.local_files_changed_reopen)
        }
        target.parentFile!!.mkdirs()
        if (target.exists()) {
            val backups = File(root, "editor-backups").apply { mkdirs() }
            Files.copy(target.toPath(), File(backups, digest(document.relative.toByteArray()) + ".previous").toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        val temporary = File.createTempFile(".edit-", ".tmp", target.parentFile)
        try {
            java.io.FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
    }

    @Synchronized fun restore(relative: String): TextFile {
        val current = read(relative)
        val backup = java.io.File(root, "editor-backups/" + digest(relative.toByteArray()) + ".previous")
        require(backup.isFile && backup.length() <= MAX_TEXT_BYTES) { localized(R.string.local_files_no_previous) }
        val text = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(backup.readBytes())).toString()
        save(current, text)
        return read(relative)
    }

    fun createFolder(relative: String, name: String): String {
        require(name.matches(Regex("[\\p{L}\\p{N}_. -]{1,80}")) && name !in setOf(".", ".."))
        val parent = resolve(relative)
        val allowed = resolve("projects")
        require(parent.toPath().startsWith(allowed.toPath()))
        val target = resolve(File(parent, name).relativeTo(root).path)
        require(!target.exists() && target.mkdir()) { localized(R.string.local_files_create_failed) }
        return target.relativeTo(root).path
    }

    companion object {
        const val MAX_TEXT_BYTES = 1048576
        fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
