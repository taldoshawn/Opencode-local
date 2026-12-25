package ai.opencode.feature.session

import ai.opencode.core.sharing.shared
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeTheme
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.platform.LocalView
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],qualifiers="w360dp-h800dp")
class PromptRenderTests {
    @get:Rule val isolation=TestIsolationRule()
    @Test fun promptScopeDuplicationAndDraft() {
        val framesPaused = ShadowChoreographer.isPaused()
        ShadowChoreographer.setPaused(true)
        val controller=Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity=controller.get()
        val saved=shared(ChatWorkspace.prompts)
        saved.set(mapOf("a" to listOf("demo","Local prompt","demo","Insert this"),"b" to listOf("other","Private prompt","other","Never show")))
        var owner:SemanticsOwner?=null
        var draft=""
        fun descendants(node:SemanticsNode):List<SemanticsNode> = listOf(node)+node.children.flatMap(::descendants)
        fun nodes()=owner?.rootSemanticsNode?.let(::descendants).orEmpty()
        fun text(node:SemanticsNode)=node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
        fun pump() {
            Snapshot.sendApplyNotifications()
            repeat(4) { shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS) }
        }
        fun waitFor(label:String, ready: (SemanticsNode) -> Boolean = { true }):SemanticsNode {
            repeat(100) {
                pump()
                nodes().firstOrNull { text(it).contains(label) && ready(it) }?.let { return it }
                Thread.sleep(3)
            }
            error("Missing $label in "+nodes().map(::text))
        }
        fun scrollTo(index: Int) {
            val node = waitFor("") { it.config.contains(SemanticsActions.ScrollToIndex) }
            check(node.config.getOrNull(SemanticsActions.ScrollToIndex)?.action?.invoke(index) == true)
            pump()
        }
        fun waitForEditor(title: String, body: String) {
            repeat(100) {
                pump()
                val editable = owner?.unmergedRootSemanticsNode?.let(::descendants).orEmpty()
                    .mapNotNull { it.config.getOrNull(SemanticsProperties.EditableText)?.text }
                if (title in editable && body in editable) return
                Thread.sleep(3)
            }
            error("Duplicated prompt did not populate title and body")
        }
        fun click(label:String) {
            val node=waitFor(label) {
                !it.config.contains(SemanticsProperties.Disabled) && it.config.contains(SemanticsActions.OnClick)
            }
            check(Snapshot.withMutableSnapshot { node.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke() } == true)
            pump()
        }
        try {
            activity.setContent {
                val view=LocalView.current
                owner=view.javaClass.getMethod("getSemanticsOwner").invoke(view) as SemanticsOwner
                OpenCodeTheme(reduceMotion=true) {
                    Column(Modifier.fillMaxSize()) { PromptLibrary("demo","") {draft=it} }
                }
            }
            scrollTo(1)
            waitFor("Local prompt")
            Assert.assertTrue(nodes().none { text(it).contains("Private prompt") })
            click("Insert in draft")
            Assert.assertEquals("Insert this",draft)
            click("Duplicate")
            scrollTo(0)
            waitForEditor("Local prompt", "Insert this")
            Assert.assertEquals(1,saved.value.values.count { it[0]=="demo" })
            click("Save")
            Assert.assertEquals(2,saved.value.values.count { it == listOf("demo","Local prompt","demo","Insert this") })
            Assert.assertEquals(listOf("other","Private prompt","other","Never show"),saved.value["b"])
        } finally {
            saved.set(emptyMap())
            controller.pause().stop().destroy()
            ShadowChoreographer.setPaused(framesPaused)
        }
    }
}
