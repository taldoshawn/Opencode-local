package ai.opencode.feature.session

import android.content.SharedPreferences
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun ChatWallpaper() {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { context.getSharedPreferences("chat-style",0) }
    var revision by remember { mutableLongStateOf(prefs.getLong("revision",0)) }
    var opacity by remember { mutableFloatStateOf(prefs.getFloat("opacity",.24f)) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p,_ ->
            revision=p.getLong("revision",0)
            opacity=p.getFloat("opacity",.24f)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    if(revision==0L || opacity<=0f) return
    val bitmap by produceState<android.graphics.Bitmap?>(null,revision) {
        value=withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(File(context.noBackupFilesDir,"wallpaper.jpg").path)
        }
    }
    bitmap?.let { image ->
        Image(
            bitmap = remember(image) { image.asImageBitmap() },
            contentDescription = null,
            modifier = Modifier.fillMaxSize().drawWithCache {
                val shade = Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = .34f),
                    .24f to Color.Transparent,
                    .50f to Color.Transparent,
                    1f to Color.Black.copy(alpha = .68f),
                )
                onDrawWithContent {
                    drawContent()
                    drawRect(shade)
                }
            },
            contentScale = ContentScale.Crop,
            alpha = opacity.coerceIn(0f, 1f),
        )
    }
}
