package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.*
import androidx.compose.ui.res.stringResource
import android.graphics.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.File

@Composable
internal fun ChatStylePanel() {
    val context=LocalContext.current
    val prefs=remember { context.getSharedPreferences("chat-style",0) }
    val file=remember { File(context.noBackupFilesDir,"wallpaper.jpg") }
    val scope=rememberCoroutineScope()
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var alpha by remember { mutableFloatStateOf(prefs.getFloat("opacity",.24f)) }
    var light by remember { mutableFloatStateOf(1f) }
    var blur by remember { mutableFloatStateOf(0f) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val select=rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if(uri!=null) scope.launch {
            busy=true
            try {
                preview=withContext(Dispatchers.IO) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver,uri)) { decoder,info,_ ->
                        val size=info.size
                        val factor=minOf(1.0,1440.0/maxOf(size.width,size.height))
                        decoder.setTargetSize(maxOf(1,(size.width*factor).toInt()),maxOf(1,(size.height*factor).toInt()))
                        decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
                message=localized(R.string.local_ui_adjust_and_apply)
            } catch (_: java.io.IOException) { message=localized(R.string.local_ui_image_open_failed) }
              catch (_: SecurityException) { message=localized(R.string.local_ui_image_pick_accessible) }
              catch (_: IllegalArgumentException) { message=localized(R.string.local_ui_image_format_invalid) }
            finally { busy=false }
        }
    }
    SettingsButtonRow(title=stringResource(R.string.local_ui_choose_device_photo),enabled=!busy,onClick={ select.launch("image/*") })
    val original=preview
    val filtered by produceState<Bitmap?>(null,original,blur,light) {
        value=null
        if(original!=null) {
            delay(120)
            val scale=1f+blur*38f
            val brightness=light
            value=withContext(Dispatchers.Default) {
                val small=Bitmap.createScaledBitmap(original,maxOf(1,(original.width/scale).toInt()),maxOf(1,(original.height/scale).toInt()),true)
                val result=Bitmap.createBitmap(original.width,original.height,Bitmap.Config.ARGB_8888)
                val paint=Paint(Paint.FILTER_BITMAP_FLAG)
                paint.colorFilter=ColorMatrixColorFilter(ColorMatrix().apply { setScale(brightness,brightness,brightness,1f) })
                Canvas(result).drawBitmap(small,null,Rect(0,0,result.width,result.height),paint)
                result
            }
        }
    }
    Column(Modifier.padding(16.dp)) {
        filtered?.let { androidx.compose.foundation.Image(it.asImageBitmap(),null,Modifier.fillMaxWidth().height(148.dp),alpha=alpha,contentScale=ContentScale.Crop) }
        Text(stringResource(R.string.local_ui_opacity_percent,(alpha*100).toInt()))
        Slider(value=alpha,onValueChange={alpha=it},enabled=!busy)
        if(original!=null) {
            Text(stringResource(R.string.local_ui_brightness_percent,(light*100).toInt()))
            Slider(value=light,onValueChange={light=it},valueRange=.1f..1.5f,enabled=!busy)
            Text(stringResource(R.string.local_ui_blur_percent,(blur*100).toInt()))
            Slider(value=blur,onValueChange={blur=it},enabled=!busy)
        }
        if(message.isNotEmpty()) Text(message,style=SettingsText.summary)
    }
    SettingsButtonRow(title=stringResource(R.string.local_ui_apply_to_chat),enabled=!busy && (filtered!=null || (original==null && file.exists())),onClick={
        val result=filtered
        scope.launch {
            busy=true
            try {
                if(result!=null) withContext(Dispatchers.IO) {
                    val tmp=File.createTempFile("wall",".jpg",file.parentFile)
                    try {
                        tmp.outputStream().use { if(!result.compress(Bitmap.CompressFormat.JPEG,90,it)) throw java.io.IOException() }
                        if(!tmp.renameTo(file)) throw java.io.IOException()
                    } finally { tmp.delete() }
                }
                prefs.edit().putFloat("opacity",alpha).putLong("revision",System.currentTimeMillis()).apply()
                message=localized(R.string.local_ui_background_applied)
            } catch (_: java.io.IOException) { message=localized(R.string.local_ui_image_save_failed) }
            finally { busy=false }
        }
    })
    SettingsButtonRow(title=stringResource(R.string.local_ui_remove_image),enabled=!busy,onClick={
        if(!file.exists() || file.delete()) {
            prefs.edit().clear().putLong("revision",0).apply()
            preview=null; alpha=.24f; light=1f; blur=0f; message=localized(R.string.local_ui_background_restored)
        } else message=localized(R.string.local_ui_image_remove_failed)
    })
}
