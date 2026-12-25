package ai.opencode.feature.session

import ai.opencode.core.ui.ChatGlass
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.floating
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

internal data class ChatWallpaper(
    val bitmap: Bitmap,
    val style: WallpaperStyle,
    val tint: Color?,
) {
    @Composable
    fun glass(): ChatGlass? {
        val colors = OpenCodeTheme.colors
        if (!style.glass || colors.highContrast) return null
        fun toned(base: Color, amount: Float) = tint?.copy(alpha = amount)?.compositeOver(base) ?: base
        val surface = toned(colors.floating, .08f).copy(alpha = .74f + .18f * style.opacity)
        val bubble = toned(colors.userBubble.compositeOver(colors.canvas), .14f).copy(alpha = .91f)
        return ChatGlass(surface, bubble)
    }
}

@Composable
internal fun rememberChatWallpaper(): ChatWallpaper? {
    val app = LocalContext.current.applicationContext
    val wallpaper by produceState<ChatWallpaper?>(null, app) {
        val store = WallpaperStore(app)
        store.revisions.collectLatest { revision ->
            value = null
            if (revision == 0L) return@collectLatest
            val style = store.style()
            if (style.opacity <= 0f) return@collectLatest
            val bitmap = try {
                store.read(blur = style.blur)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            } ?: return@collectLatest
            val tint = if (style.glass && style.automaticColor) {
                withContext(Dispatchers.Default) { Color(dominantColor(bitmap)) }
            } else null
            value = ChatWallpaper(bitmap, style, tint)
        }
    }
    return wallpaper
}

@Composable
fun WallpaperImage(bitmap: Bitmap, style: WallpaperStyle, modifier: Modifier = Modifier) {
    val colors = OpenCodeTheme.colors
    val canvas = colors.canvas
    val brightness = style.brightness * (1f - style.dim)
    val filter = remember(brightness) {
        ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(brightness, brightness, brightness, 1f) })
    }
    val maxAlpha = when {
        colors.highContrast -> .08f
        colors.isDark -> .32f / brightness.coerceIn(.32f, 1f)
        else -> .36f
    }
    Image(
        bitmap = remember(bitmap) { bitmap.asImageBitmap() },
        contentDescription = null,
        modifier = modifier.drawWithCache {
            val shade = Brush.verticalGradient(
                0f to canvas.copy(alpha = .34f),
                .24f to Color.Transparent,
                .50f to Color.Transparent,
                1f to canvas.copy(alpha = .56f),
            )
            onDrawWithContent {
                drawContent()
                drawRect(shade)
            }
        },
        contentScale = ContentScale.Crop,
        colorFilter = filter,
        alpha = wallpaperAlpha(style.opacity, maxAlpha),
    )
}

internal fun wallpaperAlpha(intensity: Float, cap: Float): Float {
    val knee = minOf(.24f, cap / 2f)
    if (intensity <= knee) return intensity
    return knee + (intensity - knee) / (1f - knee) * (cap - knee)
}
