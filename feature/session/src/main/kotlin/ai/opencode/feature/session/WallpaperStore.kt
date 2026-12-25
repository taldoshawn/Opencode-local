package ai.opencode.feature.session

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class WallpaperStyle(
    val opacity: Float = .24f,
    val brightness: Float = 1f,
    val blur: Float = 0f,
    val dim: Float = 0f,
    val glass: Boolean = false,
    val automaticColor: Boolean = false,
)

class WallpaperStore(context: Context) {
    private val app = context.applicationContext
    private val prefs by lazy { app.getSharedPreferences("chat-style", Context.MODE_PRIVATE) }
    private val file by lazy { File(app.noBackupFilesDir, "wallpaper.jpg") }

    internal val revisions = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            trySend(p.getLong("revision", 0))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(prefs.getLong("revision", 0))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    suspend fun style() = withContext(Dispatchers.IO) {
        WallpaperStyle(
            prefs.getFloat("opacity", .24f).coerceIn(0f, 1f),
            prefs.getFloat("brightness", 1f).coerceIn(.1f, 1.5f),
            prefs.getFloat("blur", 0f).coerceIn(0f, 1f),
            prefs.getFloat("dim", 0f).coerceIn(0f, 1f),
            prefs.getBoolean("glass", false),
            prefs.getBoolean("automaticColor", false),
        )
    }

    suspend fun read(uri: Uri? = null, blur: Float = 0f): Bitmap? = withContext(Dispatchers.IO) {
        val source = when {
            uri != null -> ImageDecoder.createSource(app.contentResolver, uri)
            !file.isFile -> return@withContext null
            else -> ImageDecoder.createSource(file)
        }
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val size = info.size
            val factor = minOf(1.0, 1280.0 / maxOf(size.width, size.height)) / (1 + blur * 38)
            decoder.setTargetSize(maxOf(1, (size.width * factor).toInt()), maxOf(1, (size.height * factor).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
        }
    }

    suspend fun save(style: WallpaperStyle, replacement: Bitmap?) = withContext(Dispatchers.IO) {
        if (replacement != null) {
            val tmp = File.createTempFile("wall", ".jpg", file.parentFile)
            try {
                tmp.outputStream().use {
                    if (!replacement.compress(Bitmap.CompressFormat.JPEG, 90, it)) throw IOException()
                }
                if (!tmp.renameTo(file)) throw IOException()
            } finally {
                tmp.delete()
            }
        }
        if (!file.isFile) throw IOException()
        prefs.edit().putFloat("opacity", style.opacity).putFloat("brightness", style.brightness)
            .putFloat("blur", style.blur).putFloat("dim", style.dim)
            .putBoolean("glass", style.glass).putBoolean("automaticColor", style.automaticColor)
            .putLong("revision", prefs.getLong("revision", 0) + 1).apply()
    }

    suspend fun remove() = withContext(Dispatchers.IO) {
        if (file.exists() && !file.delete()) throw IOException()
        prefs.edit().clear().putLong("revision", 0).apply()
    }
}

internal fun dominantColor(bitmap: Bitmap): Int {
    val frequencies = IntArray(512)
    var winner = 0
    for (y in 0 until bitmap.height step maxOf(1, bitmap.height / 32)) {
        for (x in 0 until bitmap.width step maxOf(1, bitmap.width / 32)) {
            val rgb = bitmap.getPixel(x, y)
            val bin = ((rgb shr 15) and 448) or ((rgb shr 10) and 56) or ((rgb shr 5) and 7)
            if (++frequencies[bin] > frequencies[winner]) winner = bin
        }
    }
    return android.graphics.Color.rgb((winner shr 6) * 32 + 16, ((winner shr 3) and 7) * 32 + 16, (winner and 7) * 32 + 16)
}
