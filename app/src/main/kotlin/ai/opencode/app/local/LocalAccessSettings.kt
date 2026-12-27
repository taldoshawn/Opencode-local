package ai.opencode.app.local

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import java.io.File

/** Entry points to the Android screens and root managers used by local device features. */
internal object LocalAccessSettings {
    private val rootManagers = listOf(
        "com.rifsxd.ksunext",
        "com.topjohnwu.magisk",
        "me.weishu.kernelsu",
        "me.bmax.apatch",
        "eu.chainfire.supersu",
        "com.koushikdutta.superuser",
    )
    private val suPaths = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/data/adb/magisk/magisk64",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
    )
    fun allFilesGranted(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    fun needsAllFilesPrompt(context: Context): Boolean = !allFilesGranted(context)

    fun rootDetected(context: Context): Boolean {
        if (rootManagers.any { packageName ->
                runCatching { context.packageManager.getApplicationInfo(packageName, 0) }.isSuccess ||
                    context.packageManager.getLaunchIntentForPackage(packageName) != null
            }) return true
        return suPaths.any { File(it).exists() }
    }

    fun rootManagerIntent(context: Context): Intent? =
        rootManagers.firstNotNullOfOrNull { packageName ->
            context.packageManager.getLaunchIntentForPackage(packageName)
        }

    fun openAllFilesSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            androidx.core.app.ActivityCompat.requestPermissions(
                activity, arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 2901,
            )
            return
        }
        val app = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${activity.packageName}"))
        if (launch(activity, app)) return
        if (launch(activity, Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))) return
        launch(activity, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
    }

    /** Opens the installed root manager, or this app's details when no manager is visible. */
    fun openRootSettings(activity: Activity) {
        val manager = rootManagerIntent(activity)
        if (manager != null && launch(activity, manager)) return
        launch(activity, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
    }

    fun openRootAccess(activity: Activity) {
        launch(activity, Intent(activity, LocalSettingsActivity::class.java).putExtra("localPage", 3))
    }

    private fun launch(activity: Activity, intent: Intent): Boolean =
        runCatching { activity.startActivity(intent) }.isSuccess
}
