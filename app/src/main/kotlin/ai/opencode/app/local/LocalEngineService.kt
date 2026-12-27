package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive

class LocalEngineService : Service() {
    private val guard = CoroutineExceptionHandler { _, error ->
        AppLog.app.error { "Engine service coroutine failed: ${error.javaClass.simpleName}" }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + guard)
    private var watchdog: Job? = null
    override fun onCreate() {
        super.onCreate()
        if (!dependency(LocalEngineClient).available) return
        if (!bundledNodeWithoutToolbox()) scope.launch {
            try { Toolbox.prepare(applicationContext) } catch (cancel: CancellationException) { throw cancel } catch (error: Throwable) {
                AppLog.app.error { "Toolbox prepare failed: ${error.javaClass.simpleName}" }
            }
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.app_local_engine_channel), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, LocalEngineService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, ai.opencode.app.MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val tools = PendingIntent.getActivity(this, 3, Intent(this, LocalToolsActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        startForeground(4201, Notification.Builder(this, CHANNEL)
            .setSmallIcon(ai.opencode.app.R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_local_engine_channel))
            .setContentText(getString(R.string.app_local_engine_notification))
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.app_local_tools), tools).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.app_local_engine_stop), stop).build()).build())
    }
    private fun bundledNodeWithoutToolbox(): Boolean = runCatching {
        val abi = localEngineAbi(ai.opencode.app.BuildConfig.STANDALONE_ABI, android.os.Process.is64Bit(), android.os.Build.SUPPORTED_ABIS) ?: return@runCatching false
        val manifest = java.util.Properties().apply { assets.open("standalone/runtime-$abi.properties").use { load(it) } }
        manifest.containsKey("libnode.so") && !java.io.File(applicationInfo.nativeLibraryDir, "liboct_launch.so").canExecute()
    }.getOrDefault(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!dependency(LocalEngineClient).available) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == STOP) { watchdog?.cancel(); dependency(LocalEngineClient).stop(); stopSelf(); return START_NOT_STICKY }
        if (watchdog?.isActive != true) watchdog = scope.launch {
            val client = dependency(LocalEngineClient)
            var previous = ""
            var backoff = 3000L
            while (isActive) {
                try {
                    if (client.pid() == null) {
                        val server = client.start()
                        if (previous != server.url) {
                            previous = server.url
                            sendBroadcast(Intent(RECOVERED).setPackage(packageName))
                        }
                        backoff = 3000L
                    } else {
                        client.checkHealth()
                    }
                    delay(5000)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    // A startup timeout cancels only its own scope; an Error must not take the app down.
                    AppLog.app.notice { "Engine watchdog retry: ${error.javaClass.simpleName}" }
                    ensureActive()
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(60000L)
                }
            }
        }
        return START_STICKY
    }
    override fun onDestroy() { scope.cancel(); dependency(LocalEngineClient).stop(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
    companion object { const val RECOVERED = "ai.opencode.standalone.ENGINE_RECOVERED"; private const val CHANNEL = "local-engine"; private const val STOP = "local-engine.stop" }
}
