package ai.opencode.app.local

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalDefaultCommandsTests {
    private fun fixture(block: (LocalFiles) -> Unit) {
        val directory = Files.createTempDirectory("local-commands-test").toFile()
        try { block(LocalFiles(directory)) } finally { directory.deleteRecursively() }
    }

    @Test fun seedsEditableCommandsWithFrontmatterAndArguments() = fixture { files ->
        LocalDefaultCommands(files).seed()
        assertEquals(listOf("plan", "fix", "check", "explain"), LocalDefaultCommands.defaults.map { it.name })
        for (command in LocalDefaultCommands.defaults) {
            val text = files.read("home/.config/opencode/command/${command.name}.md").text
            assertTrue(command.name, text.startsWith("---\n"))
            assertTrue(command.name, text.contains("description: \""))
            assertTrue(command.name, text.contains("\n---\n"))
            assertTrue(command.name, text.contains("\$ARGUMENTS"))
            assertFalse(command.name, text.contains("!" + '`'))
            assertFalse(command.name, text.contains("agent: ") && command.name != "plan")
        }
        assertTrue(files.read("home/.config/opencode/command/plan.md").text.contains("agent: plan"))
        val marker = files.resolve("command-defaults.json").readText()
        for (name in listOf("plan", "fix", "check", "explain")) assertTrue(marker.contains("\"$name\""))
    }

    @Test fun preservesExistingFilesEditsAndUserDeletions() = fixture { files ->
        val plan = "home/.config/opencode/command/plan.md"
        val custom = "---\ndescription: \"Meu plano\"\n---\nNunca sobrescreva\n"
        files.save(files.read(plan), custom)
        val commands = LocalDefaultCommands(files)
        commands.seed()
        assertEquals(custom, files.read(plan).text)

        val fix = "home/.config/opencode/command/fix.md"
        val edited = files.read(fix).text.replace("Fluxo:", "Fluxo personalizado:")
        files.save(files.read(fix), edited)
        val check = files.resolve("home/.config/opencode/command/check.md")
        assertTrue(check.delete())
        commands.seed()
        assertEquals(edited, files.read(fix).text)
        assertFalse(check.exists())
        assertEquals(3, files.resolve("home/.config/opencode/command").listFiles()!!.count { it.name.endsWith(".md") })
    }

    @Test fun skipsSymlinksOutsideRootAndRetriesAfterRemoval() = fixture { files ->
        val outside = Files.createTempDirectory("local-commands-outside").toFile()
        try {
            val directory = files.resolve("home/.config/opencode/command").apply { mkdirs() }
            val link = directory.toPath().resolve("plan.md")
            Files.createSymbolicLink(link, outside.toPath().resolve("escaped.md"))
            LocalDefaultCommands(files).seed()
            assertFalse(outside.resolve("escaped.md").exists())
            assertFalse(Files.isRegularFile(link))
            assertTrue(files.resolve("home/.config/opencode/command/fix.md").exists())
            Files.delete(link)
            LocalDefaultCommands(files).seed()
            assertTrue(files.resolve("home/.config/opencode/command/plan.md").exists())
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test fun preservesLegacyPluralCommandWithoutCreatingDuplicate() = fixture { files ->
        val legacy = "home/.config/opencode/commands/plan.md"
        files.save(files.read(legacy), "plano do usuário")
        LocalDefaultCommands(files).seed()
        assertEquals("plano do usuário", files.read(legacy).text)
        assertFalse(files.resolve("home/.config/opencode/command/plan.md").exists())
        assertTrue(files.resolve("home/.config/opencode/command/fix.md").exists())
        assertTrue(files.resolve("command-defaults.json").readText().contains("\"plan\""))
    }

    @Test fun repairsCorruptMarkerWithoutOverwritingCommands() = fixture { files ->
        val marker = files.resolve("command-defaults.json")
        marker.writeText("not json")
        val plan = "home/.config/opencode/command/plan.md"
        files.save(files.read(plan), "keep me")
        LocalDefaultCommands(files).seed()
        assertEquals("keep me", files.read(plan).text)
        assertTrue(files.resolve("home/.config/opencode/command/fix.md").exists())
        assertTrue(marker.readText().contains("\"plan\""))
    }
}
