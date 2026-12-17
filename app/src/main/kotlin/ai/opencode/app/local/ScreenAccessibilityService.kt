package ai.opencode.app.local

import ai.opencode.core.dependencies.dependency
import ai.opencode.feature.session.SessionTools
import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.os.Handler
import android.os.Looper

class ScreenAccessibilityService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private val scan = Runnable { read() }
    override fun onServiceConnected() {
        dependency(ScreenVision).requestHierarchy = { handler.post(scan) }
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        handler.removeCallbacks(scan)
        if (dependency(ScreenVision).state.value.active) handler.postDelayed(scan, 180)
    }
    private fun read() {
        val runtime = dependency(ScreenVision)
        if (!runtime.state.value.active) return
        val root = rootInActiveWindow ?: return
        try {
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg == packageName) return
            val elements = mutableListOf<ScreenVision.Element>()
            var count = 0
            var sensitive = false
            fun visit(node: AccessibilityNodeInfo, id: String, parent: String?, depth: Int) {
                if (count++ >= 300 || depth >= 24 || !node.isVisibleToUser) return
                if (node.isPassword || (android.os.Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)) { sensitive = true; return }
                val bounds = Rect().also(node::getBoundsInScreen)
                if (node.isEditable) { sensitive = true; return }
                val text = (node.text ?: node.contentDescription)?.toString().orEmpty().take(1000)
                elements.add(ScreenVision.Element(id, SessionTools.safeLog(text), bounds, parent, node.className?.toString().orEmpty()))
                for (i in 0 until node.childCount.coerceAtMost(100)) {
                    val child = node.getChild(i) ?: continue
                    try { visit(child, "$id.$i", id, depth + 1) } finally { child.recycle() }
                }
            }
            visit(root, "0", null, 0)
            val metrics = resources.displayMetrics
            runtime.hierarchy(pkg, elements, sensitive, metrics.widthPixels, metrics.heightPixels)
        } finally { root.recycle() }
    }
    override fun onInterrupt() { dependency(ScreenVision).stop() }
    override fun onUnbind(intent: android.content.Intent?): Boolean { dependency(ScreenVision).stop(); return super.onUnbind(intent) }
    override fun onDestroy() { dependency(ScreenVision).requestHierarchy = null; handler.removeCallbacks(scan); dependency(ScreenVision).stop(); super.onDestroy() }
}
