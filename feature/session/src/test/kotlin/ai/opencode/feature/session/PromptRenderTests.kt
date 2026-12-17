package ai.opencode.feature.session

import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp")
class PromptRenderTests {
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(TestIsolationRule()).around(compose)

    @Test fun promptScopeDuplicationAndDraft() {
        val saved = shared(ChatWorkspace.prompts)
        val original = listOf("demo", "Local prompt", "demo", "Insert this")
        val foreign = listOf("other", "Private prompt", "other", "Never show")
        saved.set(mapOf("a" to original, "b" to foreign))
        var draft = ""
        try {
            compose.setContent {
                OpenCodeTheme(reduceMotion = true) {
                    Column(Modifier.fillMaxSize()) { PromptLibrary("demo", "") { draft = it } }
                }
            }
            val library = compose.onNodeWithTag("prompt-library")
            library.performScrollToIndex(1)
            compose.onNodeWithTag("prompt-entry-b", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("prompt-insert-a").performClick()
            compose.runOnIdle { assertEquals("Insert this", draft) }
            compose.onNodeWithTag("prompt-duplicate-a").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("prompt-title").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("Local prompt")),
            )
            compose.onNodeWithTag("prompt-body").assert(
                SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("Insert this")),
            )
            compose.onNodeWithTag("prompt-save").assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals(2, saved.value.values.count { it == original })
                assertEquals(original, saved.value["a"])
                assertEquals(foreign, saved.value["b"])
            }
        } finally {
            compose.runOnIdle { saved.set(emptyMap()) }
        }
    }
}
