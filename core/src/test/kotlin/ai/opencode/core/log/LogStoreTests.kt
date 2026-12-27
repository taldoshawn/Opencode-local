package ai.opencode.core.log

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LogStoreTests {
    private fun temporaryDirectory(): File = Files.createTempDirectory("log-store-test-").toFile()

    @Test
    fun exportsAppendedLinesInOrderWithHeader() {
        val dir = temporaryDirectory()
        LogStore.install(dir) { it }
        LogStore.append("2026-01-01T00:00:00Z info app: first")
        LogStore.append("2026-01-01T00:00:01Z error app: second")
        val text = LogStore.exportText("OpenCode Local - app log")
        assertTrue(text.startsWith("OpenCode Local - app log"))
        assertTrue(text.contains("--- app.log ---"))
        assertTrue(text.indexOf("first") < text.indexOf("second"))
        assertTrue(File(dir, "app.log").isFile)
    }

    @Test
    fun rotatesOlderLinesIntoNumberedFiles() {
        val dir = temporaryDirectory()
        LogStore.install(dir) { it }
        val chunk = "x".repeat(1000) + "\n"
        val line = "2026-01-01T00:00:00Z info app: "
        // ~1.6 MB: more than one 1.5 MB segment, so app.log and app.1.log both exist.
        repeat(1700) { index -> LogStore.append(line + index + " " + chunk) }
        LogStore.flush()
        val current = File(dir, "app.log")
        val first = File(dir, "app.1.log")
        assertTrue(current.isFile)
        assertTrue(first.isFile)
        assertTrue(current.length() <= 1_500_000)
        assertTrue(first.length() <= 1_500_000)
        val text = LogStore.exportText("header")
        // The oldest rotated segment is listed before the current one.
        assertTrue(text.indexOf("--- app.1.log ---") < text.indexOf("--- app.log ---"))
        assertTrue(text.contains("info app: 1699"))
        assertTrue(text.indexOf("info app: 0 ") < text.indexOf("info app: 1699"))
    }

    @Test
    fun redactsExportedTextAndCrashRecord() {
        val dir = temporaryDirectory()
        LogStore.install(dir) { it.replace("segredo", "[oculto]") }
        LogStore.append("2026-01-01T00:00:00Z info app: token=segredo")
        LogStore.recordCrash(Thread.currentThread(), IllegalStateException("falha segredo"), listOf("linha com segredo"))
        val text = LogStore.exportText("header")
        assertFalse(text.contains("segredo"))
        assertTrue(text.contains("[oculto]"))
        assertTrue(File(dir, "crash.log").readText().contains("IllegalStateException"))
        assertTrue(text.contains("--- crash.log ---"))
    }

    @Test
    fun crashRecordKeepsStackAndRecentLines() {
        val dir = temporaryDirectory()
        LogStore.install(dir) { it }
        val error = runCatching { throw NullPointerException("boom") }.exceptionOrNull()!!
        val thread = Thread.currentThread()
        LogStore.recordCrash(thread, error, listOf("recent-line-1", "recent-line-2"))
        val crash = File(dir, "crash.log").readText()
        assertTrue(crash.contains("==== crash "))
        assertTrue(crash.contains("NullPointerException: boom"))
        assertTrue(crash.contains("recent-line-1"))
        assertTrue(crash.contains("recent-line-2"))
        assertTrue(crash.contains("LogStoreTests"))
        assertTrue(crash.contains("thread=" + thread.name))
    }
}
