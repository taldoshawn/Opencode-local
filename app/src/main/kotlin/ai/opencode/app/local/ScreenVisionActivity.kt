package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.model.OpenCodeTranscriptItem
import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.view.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.*

class ScreenVisionActivity : ComponentActivity() {
    private val runtime get() = dependency(ScreenVision)
    private var session by mutableStateOf("")
    private var sessions by mutableStateOf<List<LocalSessionFiles.Session>>(emptyList())
    private var problem by mutableStateOf("")
    private var overlay: ComposeView? = null
    private class OverlayLifecycle : androidx.lifecycle.LifecycleOwner {
        override val lifecycle = androidx.lifecycle.LifecycleRegistry(this)
    }
    private var overlayLifecycle: OverlayLifecycle? = null
    private var selection: View? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var size by mutableIntStateOf(1)
    private var alpha by mutableFloatStateOf(1f)
    private var answer by mutableStateOf("")
    private var sending by mutableStateOf(false)
    private var draft by mutableStateOf("")
    private val windows get() = getSystemService(WindowManager::class.java)
    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            androidx.core.content.ContextCompat.startForegroundService(this,
                Intent(this, ScreenCaptureService::class.java).putExtra("consent", result.data))
            moveTaskToBack(true)
        } else { runtime.stop(); problem = getString(R.string.vision_denied) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        runtime.indicator = { active ->
            val manager = app.getSystemService(android.app.NotificationManager::class.java)
            if (active) {
                manager.createNotificationChannel(android.app.NotificationChannel("screen-reading",app.getString(R.string.vision_title),android.app.NotificationManager.IMPORTANCE_LOW))
                val stop = android.app.PendingIntent.getService(app, 0, Intent(app, ScreenCaptureService::class.java).setAction("stop"),android.app.PendingIntent.FLAG_IMMUTABLE)
                manager.notify(732,android.app.Notification.Builder(app,"screen-reading").setSmallIcon(ai.opencode.app.R.drawable.ic_notification)
                    .setContentTitle(app.getString(R.string.vision_active)).setOngoing(true)
                    .addAction(android.app.Notification.Action.Builder(null,app.getString(R.string.vision_stop),stop).build()).build())
            } else manager.cancel(732)
        }
        runtime.highlight = { rect -> runOnUiThread { showHighlight(rect) } }
        session = intent.getStringExtra("session_id").orEmpty()
        lifecycleScope.launch {
            try { sessions = LocalSessionFiles(dependency(LocalEngineClient).start()).list() }
            catch (error: Exception) { problem = error.message.orEmpty().take(200) }
        }
        setContent { OpenCodeAppTheme { Surface(color = OpenCodeTheme.colors.groupedCanvas) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
                Text(stringResource(R.string.vision_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.vision_privacy))
                val state by runtime.state.collectAsState()
                Text(if (state.active) stringResource(R.string.vision_active) else stringResource(R.string.vision_idle))
                if (problem.isNotEmpty()) Text(problem)
                sessions.forEach { item ->
                    TextButton(onClick = { if (session != item.id) runtime.stop(); session = item.id }) {
                        Text((if (session == item.id) "✓ " else "") + item.title)
                    }
                }
                ScreenVision.Mode.entries.forEach { mode ->
                    TextButton(enabled = session.isNotBlank(), onClick = {
                        runtime.enable(session, mode)
                    }) { Text((if (state.mode == mode) "✓ " else "") + getString(modeLabel(mode))) }
                }
                Row {
                    Checkbox(state.active && runtime.externalImages, onCheckedChange = { checked -> runtime.externalImages = checked })
                    Text(stringResource(R.string.vision_external))
                }
                TextButton(enabled = session.isNotBlank(), onClick = {
                    runtime.enable(session, state.mode)
                    capture.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
                }) { Text(stringResource(R.string.vision_capture)) }
                TextButton(onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) { Text(stringResource(R.string.vision_accessibility)) }
                TextButton(onClick = { floating() }) { Text(stringResource(R.string.vision_floating)) }
                TextButton(onClick = { selectRegion() }) { Text(stringResource(R.string.vision_region)) }
                TextButton(onClick = { runtime.stop(); stopService(Intent(this@ScreenVisionActivity, ScreenCaptureService::class.java)) }) { Text(stringResource(R.string.vision_stop)) }
                Row {
                    var keep by remember { mutableStateOf(runtime.retainHistory) }
                    Checkbox(keep, onCheckedChange = { keep = it; runtime.retainHistory = it; if (!it) runtime.clearHistory() })
                    Text(stringResource(R.string.vision_history))
                }
                if (runtime.retainHistory) {
                    var oldReading by remember { mutableStateOf<ScreenVision.HistoryReading?>(null) }
                    runtime.historyReadings().forEach { old ->
                        TextButton(onClick = { oldReading = old }) { Text("${old.state.packageName} · ${old.state.revision}") }
                    }
                    oldReading?.let { old ->
                        val bitmap = remember(old) { old.thumbnail?.let { android.graphics.BitmapFactory.decodeByteArray(it,0,it.size) } }
                        DisposableEffect(bitmap) { onDispose { bitmap?.recycle() } }
                        if (bitmap != null) Image(bitmap.asImageBitmap(),contentDescription = null,modifier = Modifier.fillMaxWidth().heightIn(max=240.dp))
                        Text(old.state.elements.joinToString("\n") { it.text }.take(4000) + "\n" + old.state.ocr.take(4000))
                    }
                }
                Text(state.warning)
                Text(state.elements.joinToString("\n") { it.text }.take(5000) + "\n" + state.ocr.take(5000))
            }
        } } }
    }
    private fun modeLabel(mode: ScreenVision.Mode): Int = when(mode) {
        ScreenVision.Mode.Auto -> R.string.vision_auto
        ScreenVision.Mode.Once -> R.string.vision_once
        ScreenVision.Mode.Continuous -> R.string.vision_continuous
        ScreenVision.Mode.Region -> R.string.vision_region
        ScreenVision.Mode.Text -> R.string.vision_text
        ScreenVision.Mode.Detailed -> R.string.vision_detailed
    }
    private fun overlayPermission(): Boolean {
        if (Settings.canDrawOverlays(this)) return true
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
        return false
    }
    private fun floating() {
        if (!overlayPermission() || overlay != null || session.isBlank()) return
        val view = ComposeView(this)
        val owner = OverlayLifecycle()
        overlayLifecycle = owner
        view.setViewTreeLifecycleOwner(owner)
        view.setViewTreeSavedStateRegistryOwner(this)
        overlay = view
        val preferences = getSharedPreferences("screen-window", MODE_PRIVATE)
        val params = WindowManager.LayoutParams(280, 240, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_SECURE,
            android.graphics.PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = preferences.getInt("x", 0); y = preferences.getInt("y", 100)
        }
        windowParams = params
        view.setContent { OpenCodeAppTheme { Surface(color = OpenCodeTheme.colors.groupedCanvas) {
            Column(Modifier.fillMaxSize().padding(if (size == 3) 4.dp else 8.dp)) {
                if (size == 3) TextButton(onClick = { size = 1; resize() }) { Text("↗") }
                else Row {
                    TextButton(onClick = { size = (size + 1) % 4; resize() }) { Text("↔") }
                    TextButton(onClick = {
                        windows.removeView(view); overlay = null; finish()
                        startActivity(Intent(this@ScreenVisionActivity, ai.opencode.app.MainActivity::class.java)
                            .setAction(Intent.ACTION_VIEW).setData(android.net.Uri.parse("opencode://session/$session")))
                    }) { Text("↗") }
                    TextButton(onClick = { runtime.stop(); windows.removeView(view); overlay = null; finish() }) { Text("×") }
                }
                if (size == 0) Text(answer.takeLast(300), maxLines = 2)
                if (size == 1 || size == 2) {
                    if (size == 2) Slider(alpha, onValueChange = { alpha = it; params.alpha = alpha; windows.updateViewLayout(view, params) }, valueRange = .4f..1f)
                    Text(answer.takeLast(8000), modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()))
                    OutlinedTextField(draft, onValueChange = { draft = it }, label = { Text(stringResource(R.string.vision_message)) }, maxLines = 2, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = !sending && draft.isNotBlank(), onClick = { send() }) { Text(stringResource(R.string.vision_send)) }
                    Text("↘", Modifier.size(48.dp).pointerInput(Unit) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            val bounds = windows.currentWindowMetrics.bounds
                            params.width = (params.width + drag.x.toInt()).coerceIn((180 * resources.displayMetrics.density).toInt(), maxOf((180 * resources.displayMetrics.density).toInt(), (bounds.width()*.7f).toInt()))
                            params.height = (params.height + drag.y.toInt()).coerceIn((100 * resources.displayMetrics.density).toInt(), maxOf((100 * resources.displayMetrics.density).toInt(), (bounds.height()*.7f).toInt()))
                            clamp(); windows.updateViewLayout(view, params)
                            preferences.edit().putInt("width",params.width).putInt("height",params.height).apply()
                        }
                    })
                    }
                }
            }
        } } }
        var startX = 0; var startY = 0; var downX = 0f; var downY = 0f
        view.setOnTouchListener { _, event ->
            if (event.y > 30 * resources.displayMetrics.density) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startX = params.x; startY = params.y; downX = event.rawX; downY = event.rawY; true }
                MotionEvent.ACTION_MOVE -> { params.x = startX + (event.rawX-downX).toInt(); params.y = startY + (event.rawY-downY).toInt(); clamp(); windows.updateViewLayout(view,params); true }
                MotionEvent.ACTION_UP -> { preferences.edit().putInt("x", params.x).putInt("y", params.y).apply(); true }
                else -> false
            }
        }
        windows.addView(view, params)
        owner.lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        size = preferences.getInt("size", 1).coerceIn(0,3); resize()
        if (preferences.contains("width")) {
            params.width = preferences.getInt("width",params.width).coerceAtMost(windows.currentWindowMetrics.bounds.width())
            params.height = preferences.getInt("height",params.height).coerceAtMost(windows.currentWindowMetrics.bounds.height())
            clamp(); windows.updateViewLayout(view,params)
        }
        lifecycleScope.launch {
            while (overlay != null) {
                try {
                    val server = dependency(LocalEngineClient).start()
                    val items = dependency(OpenCodeClient).transcript(server, session, 24)
                    answer = items.mapNotNull { when(it) {
                        is OpenCodeTranscriptItem.UserText -> it.text
                        is OpenCodeTranscriptItem.AssistantMarkdown -> it.text
                        else -> null
                    } }.joinToString("\n\n").takeLast(8000)
                } catch (error: Exception) { answer = error.message.orEmpty().take(200) }
                delay(if (sending) 1000 else 3000)
            }
        }
        moveTaskToBack(true)
    }
    private fun resize() {
        val params = windowParams ?: return
        val bounds = windows.currentWindowMetrics.bounds
        val density = resources.displayMetrics.density
        val sizes = listOf(180 to 100,280 to 240, (bounds.width()*.7f/density).toInt() to (bounds.height()*.7f/density).toInt(),56 to 56)
        params.width = (sizes[size].first*density).toInt().coerceAtMost(bounds.width())
        params.height = (sizes[size].second*density).toInt().coerceAtMost(bounds.height())
        clamp(); overlay?.let { windows.updateViewLayout(it,params) }
        getSharedPreferences("screen-window",MODE_PRIVATE).edit().putInt("size",size).apply()
    }
    private fun clamp() {
        val params = windowParams ?: return
        val bounds = windows.currentWindowMetrics.bounds
        params.x = params.x.coerceIn(0, (bounds.width()-params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (bounds.height()-params.height).coerceAtLeast(0))
    }
    private fun send() {
        val text = draft; draft = ""; sending = true
        lifecycleScope.launch {
            try { dependency(OpenCodeClient).sendDeliveredPrompt(dependency(LocalEngineClient).start(),session,text,null) }
            catch (error: Exception) { answer = error.message.orEmpty().take(200); draft = text }
            finally { sending = false }
        }
    }
    private fun selectRegion() {
        if (!overlayPermission() || selection != null) return
        val view = object : View(this) {
            private val paint = android.graphics.Paint().apply { color = android.graphics.Color.WHITE; style = android.graphics.Paint.Style.STROKE; strokeWidth = 2f }
            private var x0 = 0f; private var y0 = 0f; private var x1 = 0f; private var y1 = 0f
            override fun onDraw(canvas: android.graphics.Canvas) { canvas.drawRect(minOf(x0,x1), minOf(y0,y1), maxOf(x0,x1), maxOf(y0,y1),paint) }
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_DOWN) { x0 = event.x; y0 = event.y }
                x1 = event.x; y1 = event.y; invalidate()
                if (event.action == MotionEvent.ACTION_UP) {
                    if (kotlin.math.abs(x1-x0)>16 && kotlin.math.abs(y1-y0)>16) runtime.region = Rect((minOf(x0,x1)*10000/width).toInt(), (minOf(y0,y1)*10000/height).toInt(),(maxOf(x0,x1)*10000/width).toInt(),(maxOf(y0,y1)*10000/height).toInt())
                    windows.removeView(this); selection = null
                }
                return true
            }
        }
        selection = view
        windows.addView(view, WindowManager.LayoutParams(-1,-1,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,android.graphics.PixelFormat.TRANSLUCENT))
        moveTaskToBack(true)
    }
    private fun showHighlight(rect: Rect) {
        if (!Settings.canDrawOverlays(this) || !runtime.state.value.active) return
        val view = object : View(this) {
            override fun onDraw(canvas: android.graphics.Canvas) {
                canvas.drawRect(rect, android.graphics.Paint().apply { color = android.graphics.Color.WHITE; style = android.graphics.Paint.Style.STROKE; strokeWidth = 3f })
            }
        }
        windows.addView(view, WindowManager.LayoutParams(-1,-1,WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            android.graphics.PixelFormat.TRANSLUCENT))
        lifecycleScope.launch { try { delay(1200) } finally { runCatching { windows.removeView(view) } } }
    }
    override fun onConfigurationChanged(config: android.content.res.Configuration) { super.onConfigurationChanged(config); resize() }
    override fun onDestroy() {
        runtime.highlight = null
        overlayLifecycle?.lifecycle?.currentState = androidx.lifecycle.Lifecycle.State.DESTROYED
        overlay?.let { windows.removeView(it) }; selection?.let { windows.removeView(it) }
        super.onDestroy()
    }
}
