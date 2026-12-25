package ai.opencode.app.local

import org.junit.Test
import org.junit.Assert.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Application

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
class LocalIntegrationsTests {
    @get:Rule val folder=TemporaryFolder()
    @Test fun integrationsPreserveExistingToolsAndModels() {
        val files=LocalFiles(folder.newFolder())
        val path="home/.config/opencode/opencode.json"
        files.save(files.read(path),"""{"model":"fixture/model","mcp":{"servers":{"existing":{"type":"remote","url":"https://example.com"}}},"plugins":["original"]}""")
        val service=LocalIntegrations(files)
        service.remote("github","https://api.githubcopilot.com/mcp/","synthetic-not-a-real-token")
        service.addPlugin("@fixture/plugin@1.0.0")
        val config=service.read()
        assertEquals("fixture/model",config.getString("model"))
        assertTrue(config.getJSONObject("mcp").getJSONObject("servers").has("existing"))
        val github=config.getJSONObject("mcp").getJSONObject("servers").getJSONObject("github")
        assertFalse(github.getBoolean("oauth"))
        assertEquals("Bearer synthetic-not-a-real-token",github.getJSONObject("headers").getString("Authorization"))
        assertEquals("original",config.getJSONArray("plugins").getString(0))
        assertEquals("@fixture/plugin@1.0.0",config.getJSONArray("plugins").getString(1))
        assertThrows(IllegalArgumentException::class.java) { service.remote("github","https://example.com","") }
        assertThrows(IllegalArgumentException::class.java) { service.remote("android_device","https://example.com","") }
        assertEquals(2,service.read().getJSONObject("mcp").getJSONObject("servers").length())
    }
    @Test fun renewGithubWithoutDestroyingTools() {
        val files = LocalFiles(folder.newFolder())
        val service = LocalIntegrations(files)
        service.remote("github","https://api.githubcopilot.com/mcp/x/all","fixture-one")
        service.remote("github","https://api.githubcopilot.com/mcp/","fixture-two")
        val reader = GithubRunReader(files)
        assertEquals("Bearer fixture-two",reader.authorization())
        assertFalse(service.read().toString().contains("fixture-one"))
        assertThrows(IllegalArgumentException::class.java) { service.remote("github","https://example.org","fixture-three") }
        assertEquals("Bearer fixture-two",reader.authorization())
        assertTrue(reader.checkRepository("https://example.org/a/b").startsWith("Enter"))
        assertThrows(IllegalArgumentException::class.java) { GithubArtifact.signedTarget("https://example.org/zip") }
    }

    @Test fun journalIsolationAndRecovery() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val projects = java.io.File(context.noBackupFilesDir,"standalone/projects")
        val first = java.io.File(projects,"alpha").apply { mkdirs() }
        val second = java.io.File(projects,"bravo").apply { mkdirs() }
        val args = org.json.JSONObject().put("project_directory",first.path).put("action","failure").put("note","Teste 73 falhou")
        val journal = ProjectJournal(context)
        assertTrue(org.json.JSONObject(journal.execute(args)).getBoolean("saved"))
        assertTrue(org.json.JSONObject(journal.execute(args)).getBoolean("changeStrategy"))
        args.put("action","recall")
        assertTrue(ProjectJournal(context).execute(args).contains("Teste 73"))
        assertFalse(journal.execute(args.put("project_directory",second.path)).contains("Teste 73"))
        java.io.File(first,"SessionState.kt").writeText("class SessionState")
        assertTrue(journal.execute(args.put("project_directory",first.path).put("action","index").put("query","conversa")).contains("SessionState.kt"))
        assertThrows(IllegalStateException::class.java) { journal.execute(args.put("project_directory",folder.newFolder().path)) }
    }

    @Test fun invalidInputsNeverWriteConfiguration() {
        val files=LocalFiles(folder.newFolder());val service=LocalIntegrations(files)
        assertThrows(IllegalArgumentException::class.java) { service.remote("github","http://example.com","") }
        assertThrows(IllegalArgumentException::class.java) { service.remote("github","https://user:pass@example.com","") }
        assertThrows(IllegalArgumentException::class.java) { service.remote("github","https://example.com","abc\r\nx: y") }
        assertThrows(IllegalArgumentException::class.java) { service.addPlugin("x; touch file") }
        assertEquals(0,service.read().length())
    }
}
