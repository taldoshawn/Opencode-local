package ai.opencode.app.local

import ai.opencode.core.dependencies.withDependencies
import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalInstructionsTests {
    @Test fun prepareInstructionsWritesProgrammingWorkflowWithoutDuplicatingBodyInEnvironment() {
        val context = RuntimeEnvironment.getApplication()
        val bridge = LocalDeviceBridge(context, WirelessAdb())
        try {
            val settings = LocalDeviceSettings(context)
            settings.responseLanguage = "Português (Brasil)"
            val workspace = WorkspaceRoot(settings.files.resolve("projects")).project("instructions-test")
            // Robolectric starts with no external dirs; Android 15 indexes the first one in isExternalStorageManager().
            ShadowEnvironment.addExternalDir("storage")
            val config = withDependencies({ this[LocalDeviceBridge] = bridge }) {
                settings.prepareInstructions(workspace, lowMemory = true)
            }
            val text = settings.files.resolve("runtime-access.md").readText()
            assertTrue(text.contains("## Programação, contexto e comunicação"))
            assertTrue(text.contains("## Ferramentas e execução"))
            assertTrue(text.contains("O modo Build não transforma uma explicação em pedido de alteração"))
            assertTrue(text.contains("sem exigir “continue”"))
            assertTrue(text.contains("não altere IP, cadastro ou identidade"))
            assertTrue(text.contains("Pedidos explícitos de outro idioma prevalecem"))
            assertTrue(text.contains("## Ambiente e permissões Android"))
            for (needle in listOf(
                "Antes de editar",
                "comando /plan",
                "task_checks",
                "android-review",
                "fullOutputPath",
                "code_intel",
                "não afirme ter testado",
                "adb_root_shell",
                "browser_open",
                "apklint_decompile",
                "Permission denied",
            )) assertTrue(needle, text.contains(needle))
            assertFalse(text.contains("\$ARGUMENTS"))

            val json = JSONObject(config)
            assertTrue(json.getJSONArray("instructions").toString().contains("runtime-access.md"))
            assertTrue(json.getJSONObject("mcp").getJSONObject("servers").has("android_device"))
            assertFalse(json.getBoolean("warming"))
            assertEquals("2 minutes", json.getJSONObject("experimental").getString("location_idle_timeout"))
            assertFalse("Instruction body must stay out of the environment JSON", config.contains("Programação, contexto e comunicação"))
        } finally {
            bridge.close()
        }
    }
}
