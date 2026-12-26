package ai.opencode.feature.session

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.testing.diskTestStore
import ai.opencode.core.sharing.*
import ai.opencode.server.model.LocalAgentOrdering
import ai.opencode.server.model.OpenCodeAutocompleteAgent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ChatPersistenceTests {
    @get:Rule val isolation=TestIsolationRule()
    private fun reopen()=diskTestStore(RuntimeEnvironment.getApplication())

    @Test fun wallpaperIntensityRemainsResponsiveUpToTheContrastLimit() {
        for (cap in listOf(.08f, .32f, .36f, 1f)) {
            val values = (0..100).map { wallpaperAlpha(it / 100f, cap) }
            assertEquals(0f, values.first(), 0f)
            assertEquals(cap, values.last(), .00001f)
            assertTrue(values.zipWithNext().all { (a,b) -> b > a })
        }
    }

    @Test fun wallpaperUsesTheMostFrequentColorGroup() {
        val photo = android.graphics.Bitmap.createBitmap(3, 1, android.graphics.Bitmap.Config.ARGB_8888)
        photo.setPixel(0, 0, 0xfff01000.toInt())
        photo.setPixel(1, 0, 0xff0000ff.toInt())
        photo.setPixel(2, 0, 0xffff0000.toInt())
        assertEquals(0xfff01010.toInt(), dominantColor(photo))
    }

    @Test fun freshStoreRestoresScopePinsAndLastSliderValue() {
        val store=reopen()
        val chat=ChatWorkspace.key("server","session")
        val project=ChatWorkspace.key("server","directory")
        val pins=SharedKey.fileStorage<Map<String,List<String>>>(FileDirectory.Documents,"card-pins-v1.json",emptyMap())
        val values=SharedKey.fileStorage<Map<String,Map<String,String>>>(FileDirectory.Documents,"native-card-values-v1.json",emptyMap())
        val pinned=mapOf("id" to listOf(chat,"message","0","definition"))
        store.reference(pins).set(pinned)
        repeat(100) { store.reference(values).set(mapOf("id" to mapOf("slider" to it.toString(), "!scope" to chat))) }
        store.reference(ChatWorkspace.temporary).set(setOf(chat))
        store.reference(ChatWorkspace.enabled).set(setOf(project))
        store.reference(ChatWorkspace.notes).set(mapOf(project to "Português 🦊"))
        store.flush()
        val read=reopen()
        assertEquals(pinned,read.reference(pins).value)
        assertEquals("99",read.reference(values).value["id"]?.get("slider"))
        assertTrue(chat in read.reference(ChatWorkspace.temporary).value)
        assertEquals("Português 🦊",read.reference(ChatWorkspace.notes).value[project])
        assertTrue(project in read.reference(ChatWorkspace.enabled).value)
        read.remove(pins)
        read.flush()
        assertTrue(reopen().reference(pins).value.isEmpty())
    }

    @Test fun simultaneousWritersNeverUseAnExistingTempFile() {
        val context=RuntimeEnvironment.getApplication()
        val directory=java.io.File(context.filesDir,"documents").apply {mkdirs()}
        val unrelated=java.io.File(directory,"session-exclusions-v1.json.tmp").apply { writeText("untouched") }
        val first=reopen()
        val second=reopen()
        val key=ChatWorkspace.exclude
        val a=setOf("A".repeat(32000))
        val b=setOf("B".repeat(32000))
        repeat(30) {
            first.reference(key).set(a)
            second.reference(key).set(b)
        }
        first.flush()
        second.flush()
        assertTrue(reopen().reference(key).value in listOf(a,b))
        assertEquals("untouched",unrelated.readText())
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith(".oc-shared-") })
    }

    @Test fun agentOrderSurvivesFreshStoreNewModeAndRemoval() {
        val store=reopen()
        val preferred=listOf("review","build","plan","general")
        store.reference(LocalAgentOrdering.manual).set(preferred)
        store.reference(LocalAgentOrdering.order).set(listOf("review"))
        store.flush()
        val restored=reopen()
        fun order(ids:List<String>)=LocalAgentOrdering.ordered(ids.map {OpenCodeAutocompleteAgent.named(it)},
            restored.reference(LocalAgentOrdering.order).value,restored.reference(LocalAgentOrdering.manual).value).map { it.id }
        assertEquals(preferred,order(preferred.reversed()))
        restored.reference(LocalAgentOrdering.order).set(listOf("review","new"))
        assertEquals(preferred+"new",order(listOf("new")+preferred))
        assertEquals(listOf("build","plan","general","new"),order(listOf("new")+preferred.drop(1)))
    }
}
