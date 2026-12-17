package ai.opencode.app.local

import ai.opencode.core.dependencies.dependency
import android.app.*
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.*

/** Connection ownership outlives settings/tools screens. Explicit Stop always remains available. */
class LocalDeviceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val adb by lazy { dependency(WirelessAdb) }
    private var monitor: Job? = null
    private var discovery: AdbDiscovery? = null
    @Volatile private var port = 0
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("local-device", getString(ai.opencode.app.R.string.local_device_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 4, Intent(this, LocalSettingsActivity::class.java).putExtra("localPage", 3), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 5, Intent(this, LocalDeviceService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        startForeground(4202, Notification.Builder(this, "local-device").setSmallIcon(ai.opencode.app.R.drawable.ic_notification).setContentTitle(getString(ai.opencode.app.R.string.local_device_channel))
            .setContentText(getString(ai.opencode.app.R.string.local_device_notification)).setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(ai.opencode.app.R.string.app_local_disconnect), stop).build()).build())
        port = getSharedPreferences("standalone-device-tools", MODE_PRIVATE).getInt("port", 0)
        discovery = AdbDiscovery(this) { kind, foundPort -> if (kind.contains("connect")) port = foundPort }.also { runCatching { it.start() } }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        if (adb.lastPort > 0) { port = adb.lastPort; getSharedPreferences("standalone-device-tools", MODE_PRIVATE).edit().putInt("port", port).apply() }
        if (monitor == null) monitor = scope.launch {
            while (isActive) {
                delay(15000)
                if (!adb.connected && port in 1..65535) {
                    // Pinned identity only. A changed key is never approved in the background.
                    try { adb.connect(port) } catch (_: Exception) { /* User can inspect/re-pair in settings. */ }
                }
            }
        }
        return START_STICKY
    }
    override fun onDestroy() { discovery?.stop(); scope.cancel(); adb.disconnect(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
    companion object { const val STOP = "local-device.stop" }
}
