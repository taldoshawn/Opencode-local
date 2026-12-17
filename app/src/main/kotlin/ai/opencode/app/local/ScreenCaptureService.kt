package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import android.app.*
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import kotlinx.coroutines.*

class ScreenCaptureService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: android.hardware.display.VirtualDisplay? = null
    private var consuming = false
    private var lastFrame = 0L
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var detailed = false
    private var currentWidth = 0
    private var currentHeight = 0
    private var frameLimit = 0
    private var completed = false
    private var shuttingDown = false
    private val runtime get() = dependency(ScreenVision)
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || intent?.getParcelableExtra("consent", Intent::class.java) == null) {
            runtime.stop(); stopSelf(); return START_NOT_STICKY
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(NotificationChannel("screen-vision", getString(R.string.vision_title), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, ScreenCaptureService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        startForeground(731, Notification.Builder(this, "screen-vision").setSmallIcon(ai.opencode.app.R.drawable.ic_notification)
            .setContentTitle(getString(R.string.vision_active)).setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.vision_stop), stop).build()).build(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (projection != null) { runtime.stop(); stopSelf(); return START_NOT_STICKY }
        try {
            projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, intent.getParcelableExtra("consent", Intent::class.java)!!)
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { if (!completed && !shuttingDown) runtime.stop(); stopSelf() }
                override fun onCapturedContentResize(width: Int, height: Int) { resize(width, height) }
                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    if (!isVisible) runtime.projection(true, "Captured app is hidden. Reading may be incomplete.")
                }
            }, Handler(Looper.getMainLooper()))
            runtime.stopProjection = { projection?.stop(); stopSelf() }
            val metrics = getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
            createReader(metrics.width(), metrics.height())
            display = projection!!.createVirtualDisplay("OpenCode screen vision", currentWidth, currentHeight, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, null)
            runtime.projection(true)
        } catch (error: Exception) { runtime.projection(false, error.javaClass.simpleName); stopSelf() }
        return START_NOT_STICKY
    }
    private fun resize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        createReader(width, height)
        display?.resize(currentWidth, currentHeight, resources.displayMetrics.densityDpi)
        display?.surface = reader?.surface
    }
    private fun createReader(width: Int, height: Int) {
        sourceWidth = width; sourceHeight = height
        detailed = runtime.state.value.mode == ScreenVision.Mode.Detailed
        val scale = minOf(1.0, (if (detailed) 2400.0 else 1600.0) / maxOf(width, height))
        currentWidth = (width * scale).toInt().coerceAtLeast(1)
        currentHeight = (height * scale).toInt().coerceAtLeast(1)
        reader?.close()
        reader = ImageReader.newInstance(currentWidth, currentHeight, PixelFormat.RGBA_8888, 2).also { source ->
            source.setOnImageAvailableListener({ available ->
                val image = available.acquireLatestImage() ?: return@setOnImageAvailableListener
                if (detailed != (runtime.state.value.mode == ScreenVision.Mode.Detailed)) {
                    image.close(); resize(sourceWidth,sourceHeight); return@setOnImageAvailableListener
                }
                val now = SystemClock.elapsedRealtime()
                val mode = runtime.state.value.mode
                val interval = if (runtime.idleFrames > 4) 3000L else 500L
                if (consuming || !runtime.state.value.active || (!runtime.forceFrame && now - lastFrame < interval)) { image.close(); return@setOnImageAvailableListener }
                lastFrame = now
                consuming = true
                val widthNow = image.width
                val heightNow = image.height
                var full: Bitmap? = null
                try {
                    val plane = image.planes[0]
                    val paddedWidth = plane.rowStride / plane.pixelStride
                    full = Bitmap.createBitmap(paddedWidth, heightNow, Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(plane.buffer)
                    val rect = runtime.region?.let { normalized -> android.graphics.Rect(
                        normalized.left * widthNow / 10000, normalized.top * heightNow / 10000,
                        normalized.right * widthNow / 10000, normalized.bottom * heightNow / 10000)
                    } ?: android.graphics.Rect(0, 0, widthNow, heightNow)
                    val cropped = Bitmap.createBitmap(full, rect.left, rect.top, rect.width(), rect.height())
                    if (cropped !== full) full.recycle()
                    full = null
                    scope.launch {
                        try { withContext(Dispatchers.Default) { runtime.frame(cropped) } }
                        catch (error: Exception) { runtime.projection(true, "OCR unavailable: ${error.javaClass.simpleName}") }
                        finally {
                            consuming = false
                            frameLimit++
                            if (mode == ScreenVision.Mode.Once && frameLimit >= 1) { completed = true; projection?.stop(); stopSelf() }
                        }
                    }
                } catch (error: Exception) { full?.recycle(); consuming = false; runtime.projection(true, error.javaClass.simpleName) }
                finally { image.close() }
            }, Handler(Looper.getMainLooper()))
        }
    }
    override fun onDestroy() {
        shuttingDown = true
        runtime.stopProjection = null
        display?.release(); display = null
        reader?.close(); reader = null
        val old = projection; projection = null; old?.stop()
        runtime.projection(false, preserveFrame = completed)
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
