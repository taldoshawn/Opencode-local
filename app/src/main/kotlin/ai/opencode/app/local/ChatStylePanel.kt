package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.feature.session.WallpaperImage
import ai.opencode.feature.session.WallpaperStore
import ai.opencode.feature.session.WallpaperStyle
import ai.opencode.feature.settings.SettingsButtonRow
import ai.opencode.feature.settings.SettingsText
import ai.opencode.feature.settings.SettingsToggleRow
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun ChatStylePanel() {
    val context = LocalContext.current
    val store = remember(context) { WallpaperStore(context) }
    val scope = rememberCoroutineScope()
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var replacement by remember { mutableStateOf(false) }
    var style by remember { mutableStateOf(WallpaperStyle()) }
    var message by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(true) }

    suspend fun update(block: suspend () -> Unit) {
        busy = true
        message = 0
        try {
            block()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            message = R.string.app_wallpaper_error
        } finally {
            busy = false
        }
    }

    LaunchedEffect(store) {
        update {
            style = store.style()
            image = store.read()
        }
    }
    val select = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            update {
                image = store.read(uri) ?: throw java.io.IOException()
                replacement = true
            }
        }
    }
    SettingsButtonRow(title = stringResource(R.string.app_wallpaper_pick), enabled = !busy, onClick = { select.launch("image/*") })
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    val source = image
    if (source != null) {
        val blur = style.blur
        val preview by produceState(source, source, blur) {
            if (blur == 0f) value = source else {
                delay(120)
                value = withContext(Dispatchers.Default) {
                    val scale = maxOf(1f + blur * 38f, maxOf(source.width, source.height) / 640f)
                    Bitmap.createScaledBitmap(
                        source, maxOf(1, (source.width / scale).toInt()), maxOf(1, (source.height / scale).toInt()), true,
                    )
                }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp)) {
            WallpaperImage(preview, style, Modifier.fillMaxWidth().height(148.dp).clip(OpenCodeShape.control).background(OpenCodeTheme.colors.canvas))
            Adjustment(R.string.app_wallpaper_opacity, style.opacity, !busy) { style = style.copy(opacity = it) }
            Adjustment(R.string.app_wallpaper_brightness, style.brightness, !busy, .1f..1.5f) { style = style.copy(brightness = it) }
            Adjustment(R.string.app_wallpaper_blur, style.blur, !busy) { style = style.copy(blur = it) }
            Adjustment(R.string.app_wallpaper_dim, style.dim, !busy) { style = style.copy(dim = it) }
        }
        SettingsToggleRow(stringResource(R.string.app_wallpaper_glass), style.glass, { style = style.copy(glass = it) }, enabled = !busy)
        if (style.glass) {
            SettingsToggleRow(stringResource(R.string.app_wallpaper_tint), style.automaticColor, { style = style.copy(automaticColor = it) }, enabled = !busy)
        }
        Text(stringResource(R.string.app_wallpaper_contrast), style = SettingsText.summary, modifier = Modifier.padding(horizontal = 16.dp))
    }
    if (message != 0) Text(stringResource(message), style = SettingsText.summary, modifier = Modifier.padding(16.dp))
    SettingsButtonRow(title = stringResource(R.string.app_wallpaper_apply), enabled = !busy && source != null, onClick = {
        scope.launch {
            update {
                store.save(style, if (replacement) source else null)
                replacement = false
                message = R.string.app_wallpaper_saved
            }
        }
    })
    SettingsButtonRow(title = stringResource(R.string.app_wallpaper_remove), enabled = !busy, onClick = {
        scope.launch {
            update {
                store.remove()
                image = null
                replacement = false
                style = WallpaperStyle()
                message = R.string.app_wallpaper_restored
            }
        }
    })
}

@Composable
private fun Adjustment(label: Int, value: Float, enabled: Boolean, range: ClosedFloatingPointRange<Float> = 0f..1f, change: (Float) -> Unit) {
    val title = stringResource(label, (value * 100).toInt())
    Text(title)
    Slider(value, change, Modifier.semantics { contentDescription = title }, enabled = enabled, valueRange = range)
}
