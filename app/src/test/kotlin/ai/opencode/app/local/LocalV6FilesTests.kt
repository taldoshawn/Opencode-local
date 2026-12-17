package ai.opencode.app.local

import android.app.Application
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalV6FilesTests {
    @Test fun memoryHistoryNeverTreatsPartialSamplesAsComplete() {
        val sample=org.json.JSONObject("""{"timestampMs":1,"processes":[{"role":"ui","pssKiB":100},{"role":"engine","pssKiB":220}],"partialPssKiB":320,"measuredPssProcesses":2,"observedProcesses":2}""")
        var history=ForegroundMemoryMonitor.History()
        repeat(70) { history=history.append(sample.put("timestampMs",it)) }
        assertEquals(60,history.points.size)
        assertEquals(10L,history.points.first().time)
        assertTrue(history.points.last().comparable)
        assertFalse(history.append(sample.put("observedProcesses",3)).points.last().comparable)
        sample.getJSONArray("processes").getJSONObject(1).put("role","app-or-engine-child")
        assertFalse(history.append(sample.put("observedProcesses",2)).points.last().comparable)
    }

    @Test fun firstScheduleHandlesMidnightAndDst() {
        val now=java.time.ZonedDateTime.parse("2026-03-07T23:55:00-05:00[America/New_York]")
        assertEquals(15_000L,ScheduledMaintenance.firstDelay(-1,now))
        assertEquals(10*60_000L,ScheduledMaintenance.firstDelay(5,now))
        assertEquals(130*60_000L,ScheduledMaintenance.firstDelay(185,now))
        assertThrows(IllegalArgumentException::class.java) { ScheduledMaintenance.firstDelay(1440,now) }
    }

    private fun fixture(block: (File, LocalFiles) -> Unit) {
        val root = Files.createTempDirectory("v6-files").toFile()
        try { block(root, LocalFiles(root)) } finally { root.deleteRecursively() }
    }
    @Test fun restoresActualPreviousTextAndKeepsCurrentAsNextBackup() = fixture { _, files ->
        val path = "home/.config/opencode/AGENTS.md"
        files.save(files.read(path), "# Regras\nTexto real ç")
        files.save(files.read(path), "# Novas regras")
        assertEquals("# Regras\nTexto real ç", files.restore(path).text)
        assertEquals("# Novas regras", files.restore(path).text)
        assertThrows(IllegalArgumentException::class.java) { files.restore("projects/missing.md") }
    }
    @Test fun agentsRoundTripInstructionsModelPermissionsAndOrder() = fixture { _, files ->
        val store = LocalAgentFiles(files)
        val agent = store.save(LocalAgentFiles.Agent("", "Revisor Java", "Inspeciona Java", "opencode/test-model", "[{\"action\":\"bash\",\"resource\":\"*\",\"effect\":\"ask\"}]", "# Java\nPreserve o código original 🦊"))
        assertEquals(agent, store.read(agent.file))
        assertEquals("", store.listMetadata().single().instructions)
        val runtimeAgents = org.json.JSONObject(store.writeRuntimeConfiguration().readText()).getJSONObject("agents")
        val reviewer = runtimeAgents.getJSONObject("android-review")
        assertEquals("subagent", reviewer.getString("mode"))
        val reviewerRules = reviewer.getJSONArray("permissions")
        assertEquals("deny", reviewerRules.getJSONObject(0).getString("effect"))
        assertFalse(reviewerRules.toString().contains("shell"))
        val duplicate = store.duplicate(agent)
        assertNotEquals(agent.file, duplicate.file)
        store.move(duplicate, -1)
        assertEquals(duplicate.name, store.list().first().name)
        val edited = store.save(agent.copy(instructions = "Instruções editadas", mode = LocalAgentFiles.Mode.Subagent))
        assertEquals(LocalAgentFiles.Mode.Primary, duplicate.mode)
        assertEquals(LocalAgentFiles.Mode.Subagent, store.listMetadata().last().mode)
        assertEquals("subagent", org.json.JSONObject(store.writeRuntimeConfiguration().readText()).getJSONObject("agents").getJSONObject(edited.name).getString("mode"))
        assertEquals("Instruções editadas", org.json.JSONObject(store.writeRuntimeConfiguration().readText()).getJSONObject("agents").getJSONObject(edited.name).getString("system"))
        assertEquals("ask", org.json.JSONObject(store.writeRuntimeConfiguration().readText()).getJSONObject("agents").getJSONObject(edited.name).getJSONArray("permissions").getJSONObject(0).getString("effect"))
        store.delete(duplicate)
        assertEquals(listOf(edited), store.list())
        assertTrue(files.resolve("agent-trash").listFiles()!!.isNotEmpty())
        assertThrows(IllegalArgumentException::class.java) { store.save(agent.copy(file = "", name = "Build")) }
        assertThrows(IllegalArgumentException::class.java) { store.save(agent.copy(file = "")) }
    }
    private fun zip(root: File, name: String, entries: List<Pair<String, String>>): File = File(root, name).apply {
        ZipOutputStream(outputStream()).use { stream -> entries.forEach { (path, text) -> stream.putNextEntry(ZipEntry(path)); stream.write(text.toByteArray()); stream.closeEntry() } }
    }
    @Test fun extractsJavaIntoFreshProjectAndReportsRealProgress() = fixture { root, _ ->
        val archive = zip(root, "code.zip", listOf("sources/Main.java" to "class Main {}", "README.md" to "fixture"))
        var seen = 0L
        val destination = File(root, "project/decompiled")
        val result = SecureZipExtraction.extract(archive, destination) { bytes, _ -> seen = bytes }
        assertEquals("class Main {}", File(destination, "sources/Main.java").readText())
        assertEquals(2, result.second); assertEquals(result.first, seen)
        assertThrows(IllegalArgumentException::class.java) { SecureZipExtraction.extract(archive, destination) { _, _ -> } }
    }
    @Test fun rejectsTraversalAndDeletesAllPartialOutput() = fixture { root, _ ->
        for ((i, bad) in listOf("../escape.java", "/absolute.java", "C:/bad.java", "path\\bad.java").withIndex()) {
            val archive = zip(root, "bad$i.zip", listOf("valid.java" to "first", bad to "bad"))
            val destination = File(root, "extract$i")
            assertThrows(IllegalArgumentException::class.java) { SecureZipExtraction.extract(archive, destination) { _, _ -> } }
            assertFalse(destination.exists()); assertFalse(File(root, "escape.java").exists())
        }
    }
    @Test fun browserUrlPolicyRejectsLocalFileAndInsecureRemoteUrls() {
        for (value in listOf("file:///etc/passwd", "content://private", "javascript:alert(1)", "http://example.com", "https://user:password@example.com")) assertThrows(IllegalArgumentException::class.java) { LocalBrowserRuntime.checkedUrl(value) }
        assertEquals("https://example.com/docs", LocalBrowserRuntime.checkedUrl("https://example.com/docs"))
        assertEquals("http://127.0.0.1:8080/", LocalBrowserRuntime.checkedUrl("http://127.0.0.1:8080/"))
    }
}
