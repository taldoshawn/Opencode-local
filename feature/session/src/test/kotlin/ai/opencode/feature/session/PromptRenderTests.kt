package ai.opencode.feature.session

import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.core.ui.OpenCodeTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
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
    private val isolation = TestIsolationRule()
    private val compose = createComposeRule()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(isolation).around(compose)

    @Test fun promptScopeDuplicationAndDraft() {
        val local = listOf("demo", "Local prompt", "demo", "Insert this")
        val other = listOf("other", "Private prompt", "other", "Never show")
        val saved = compose.runOnUiThread {
            shared(ChatWorkspace.prompts).also { it.set(mapOf("a" to local, "b" to other)) }
        }
        var draft = ""
        try {
            compose.setContent {
                OpenCodeTheme(reduceMotion = true) {
                    Column(Modifier.fillMaxSize()) {
                        PromptLibrary("demo", "") { draft = it }
                    }
                }
            }
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
            compose.onNodeWithText("Local prompt · demo").assertExists()
            compose.onNodeWithText("Private prompt", substring = true).assertDoesNotExist()
            compose.onNode(hasText("Insert in draft") and isEnabled()).performClick()
            compose.runOnIdle { assertEquals("Insert this", draft) }

            compose.onNodeWithText("Duplicate").performClick()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            compose.onNode(hasSetTextAction() and hasText("Local prompt")).assertExists()
            compose.onNode(hasSetTextAction() and hasText("Insert this")).assertExists()
            compose.runOnIdle { assertEquals(1, saved.value.values.count { it == local }) }

            compose.onNodeWithText("Save").assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals(2, saved.value.values.count { it == local })
                assertEquals(other, saved.value["b"])
            }
        } finally {
            compose.runOnIdle { saved.set(emptyMap()) }
        }
    }
}
