package ai.opencode.app.local

import android.content.Context
import java.io.File

/** Low-memory policy: never kills the engine, clears conversations or caps Java/native heaps. */
class LocalPerformance(private val context: Context) {
    private val preferences = context.getSharedPreferences("standalone-performance", Context.MODE_PRIVATE)
    var lowMemory: Boolean
        get() = preferences.getBoolean("low-memory", true)
        set(value) {
            preferences.edit().putBoolean("low-memory", value).apply()
            context.sendBroadcast(android.content.Intent(POLICY_CHANGED).setPackage(context.packageName).putExtra("low-memory", value))
        }
    companion object { const val POLICY_CHANGED = "ai.opencode.app.local.PERFORMANCE_CHANGED" }
    fun cleanup(): Long {
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        var bytes = 0L
        context.cacheDir.listFiles().orEmpty().filter {
            (it.name.startsWith("oc-command-") || it.name.startsWith("agent-browser-screen-") || it.name.startsWith("browser-upload-")) && it.isFile && it.lastModified() < cutoff
        }.forEach { val length = it.length(); if (it.delete()) bytes += length }
        return bytes
    }
}
