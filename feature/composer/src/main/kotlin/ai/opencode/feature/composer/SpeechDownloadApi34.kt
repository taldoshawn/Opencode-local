package ai.opencode.feature.composer

import ai.opencode.core.log.AppLog
import android.content.Intent
import android.os.Build
import android.speech.ModelDownloadListener
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.Executor

/** API 34+ model download listener, kept out of callers that run on Android 10-13. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal object SpeechDownloadApi34 {
    suspend fun awaitDownload(recognizer: SpeechRecognizer, intent: Intent, executor: Executor): Boolean? =
        awaitModelDownload { listener -> recognizer.triggerModelDownload(intent, executor, listener) }

    /** The service can retain the listener after destroy(). Detach the waiting press even if it never calls back. */
    suspend fun awaitModelDownload(trigger: (ModelDownloadListener) -> Unit): Boolean? {
        val result = CompletableDeferred<Boolean?>(currentCoroutineContext()[Job])
        try {
            trigger(object : ModelDownloadListener {
                override fun onProgress(completedPercent: Int) = Unit
                override fun onSuccess() { result.complete(true) }
                override fun onScheduled() { result.complete(null) }
                override fun onError(error: Int) {
                    if (result.complete(false)) AppLog.voice.error("Couldn’t install the dictation language ($error)")
                }
            })
            return result.await()
        } finally {
            result.cancel()
        }
    }
}
