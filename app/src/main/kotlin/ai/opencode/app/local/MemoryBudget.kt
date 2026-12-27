package ai.opencode.app.local

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import ai.opencode.feature.media.DecodedImageCache
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class ResourceLevel(val cacheMiB: Int, val previewBytes: Int, val codeKiB: Int) {
    Critical(0, 8192, 0), Economy(4, 32768, 1024), Balanced(8, 49152, 2048), Wide(16, 65536, 4096)
}

/** Immediate backoff, recovery one level at a time. The caller owns the clock. */
internal class PressurePolicy {
    private var level: ResourceLevel? = null
    private var stableSince: Long? = null
    private var overBudget = 0
    private var lastPssAt = Long.MIN_VALUE

    fun observe(
        now: Long, totalMiB: Long, lowDevice: Boolean, economy: Boolean, low: Boolean,
        headroomMiB: Long, powerSaver: Boolean, hot: Boolean, pssKiB: Long? = null,
    ): ResourceLevel {
        if (pssKiB != null) {
            overBudget = if (pssKiB > 360L * 1024) (overBudget + 1).coerceAtMost(2) else 0
            lastPssAt = now
        }
        if (lastPssAt != Long.MIN_VALUE && now - lastPssAt > 30_000) overBudget = 0
        val target = when {
            low || headroomMiB <= 32 -> ResourceLevel.Critical
            economy || lowDevice || totalMiB <= 3072 || powerSaver || hot ||
                headroomMiB < 256 || overBudget >= 2 -> ResourceLevel.Economy
            totalMiB <= 6144 || headroomMiB < 512 -> ResourceLevel.Balanced
            else -> ResourceLevel.Wide
        }
        val previous = level
        if (previous == null || target <= previous) {
            stableSince = null
            level = target
        } else {
            val start = stableSince ?: now.also { stableSince = it }
            if (now - start >= 30_000L) {
                level = ResourceLevel.entries[previous.ordinal + 1]
                stableSince = null
            }
        }
        return checkNotNull(level)
    }
}

/** Runs on the engine health check or an explicit sample, without starting an extra polling loop. */
internal object MemoryBudget {
    private val policy = PressurePolicy()
    private val current = MutableStateFlow(ResourceLevel.Economy)
    val level = current.asStateFlow()
    fun location(context: Context) = File(context.noBackupFilesDir, "oc-resource-level")
    private var published: ResourceLevel? = null

    /** PSS of this app plus the engine process when the caller did not measure it already. */
    private fun measurePss(am: ActivityManager, enginePid: Long?): Long? {
        val own = android.os.Process.myPid()
        val engine = enginePid?.takeIf { it in 1..Int.MAX_VALUE.toLong() && it != own.toLong() }?.toInt()
        val pids = if (engine == null) intArrayOf(own) else intArrayOf(own, engine)
        val total = runCatching { am.getProcessMemoryInfo(pids).sumOf { it.totalPss.toLong() } }.getOrNull()
        return total?.takeIf { it > 0 }
    }

    @Synchronized
    fun refresh(context: Context, pssKiB: Long? = null, enginePid: Long? = null) {
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val power = context.getSystemService(PowerManager::class.java)
        val next = policy.observe(
            SystemClock.elapsedRealtime(), info.totalMem shr 20, am.isLowRamDevice,
            LocalPerformance(context).lowMemory, info.lowMemory, (info.availMem - info.threshold) shr 20,
            power?.isPowerSaveMode == true,
            (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE,
            pssKiB ?: measurePss(am, enginePid),
        )
        current.value = next
        DecodedImageCache.trimLoaded(next.cacheMiB)
        val file = location(context)
        if (published == next && file.isFile) return
        val temp = File.createTempFile("oc-level-", ".tmp", context.noBackupFilesDir)
        try {
            temp.writeText(next.name.lowercase())
            android.system.Os.rename(temp.path, file.path)
            published = next
            context.sendBroadcast(android.content.Intent(LocalPerformance.POLICY_CHANGED)
                .setPackage(context.packageName).putExtra("low-memory", next <= ResourceLevel.Economy))
        } finally { temp.delete() }
    }
}
