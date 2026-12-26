package ai.opencode.core.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class ChatGlass(val surface: Color, val bubble: Color)

val LocalChatGlass = compositionLocalOf<ChatGlass?> { null }
