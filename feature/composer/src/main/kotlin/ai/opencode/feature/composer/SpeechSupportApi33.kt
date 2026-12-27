package ai.opencode.feature.composer

import ai.opencode.core.log.AppLog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import kotlin.coroutines.resume

internal data class SpeechSupportInfo(
    val onlineLanguages: List<String>,
    val installedOnDeviceLanguages: List<String>,
    val pendingOnDeviceLanguages: List<String>,
    val supportedOnDeviceLanguages: List<String>,
)

/** API 33+ recognition support query, kept out of callers that run on Android 10-12. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object SpeechSupportApi33 {
    suspend fun query(context: Context, onDevice: Boolean, mainExecutor: Executor): SpeechSupportInfo? =
        withContext(Dispatchers.Main) {
            try {
                val recognizer = if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
                try {
                    suspendCancellableCoroutine { continuation ->
                        recognizer.checkRecognitionSupport(
                            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH),
                            mainExecutor,
                            object : RecognitionSupportCallback {
                                override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                                    if (continuation.isActive) continuation.resume(recognitionSupport.toInfo())
                                }

                                override fun onError(error: Int) {
                                    if (continuation.isActive) continuation.resume(null)
                                }
                            },
                        )
                    }
                } finally {
                    recognizer.destroy()
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Throwable) {
                AppLog.voice.notice("dictation_support_unavailable ${error::class.java.simpleName}")
                null
            }
        }

    private fun RecognitionSupport.toInfo() = SpeechSupportInfo(
        onlineLanguages = onlineLanguages,
        installedOnDeviceLanguages = installedOnDeviceLanguages,
        pendingOnDeviceLanguages = pendingOnDeviceLanguages,
        supportedOnDeviceLanguages = supportedOnDeviceLanguages,
    )
}
