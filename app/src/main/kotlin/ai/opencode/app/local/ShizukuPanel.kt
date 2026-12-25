package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.strings.localized
import ai.opencode.feature.settings.*
import androidx.compose.ui.res.stringResource
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import rikka.shizuku.Shizuku

@Composable
internal fun ShizukuPanel(bridge: LocalDeviceBridge) {
    val context = LocalContext.current
    var state by remember { mutableIntStateOf(-1) }
    var enabled by remember { mutableStateOf(bridge.allowShizuku) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(bridge) {
        while (true) {
            state = runCatching {
                when {
                    !Shizuku.pingBinder() -> 0
                    Shizuku.checkSelfPermission() != 0 -> 1
                    Shizuku.getUid() != 2000 -> 2
                    else -> 3
                }
            }.getOrDefault(0)
            enabled = bridge.allowShizuku
            delay(1000)
        }
    }
    Text(stringResource(R.string.local_ui_device_access),modifier=Modifier.padding(16.dp))
    Text(stringResource(R.string.local_ui_device_access_note),style=SettingsText.summary,modifier=Modifier.padding(horizontal=16.dp))
    SettingsRow(title=stringResource(R.string.local_ui_shizuku_no_root_title),symbol=null)
    Text(when(state) {
        0 -> stringResource(R.string.local_ui_shizuku_state0)
        1 -> stringResource(R.string.local_ui_shizuku_state1)
        2 -> stringResource(R.string.local_ui_shizuku_state2)
        3 -> stringResource(R.string.local_ui_shizuku_state3)
        else -> stringResource(R.string.local_ui_shizuku_checking)
    },style=SettingsText.summary,modifier=Modifier.padding(16.dp))
    if (state in 0..2) SettingsButtonRow(title=if(state==1) stringResource(R.string.local_ui_request_permission) else stringResource(R.string.local_ui_open_shizuku),onClick={
        error=""
        runCatching {
            if(state==1) Shizuku.requestPermission(732)
            else context.startActivity(context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                ?: Intent(Intent.ACTION_VIEW,Uri.parse("https://shizuku.rikka.app/download/")))
        }.onFailure { error=localized(R.string.local_ui_shizuku_open_manual) }
    })
    if(error.isNotEmpty()) Text(error,modifier=Modifier.padding(16.dp))
    SettingsToggleRow(title=stringResource(R.string.local_ui_allow_shizuku_chat),checked=enabled,enabled=enabled || state==3,onCheckedChange={
        if(!it || ShizukuLink.ready()) { bridge.allowShizuku=it; enabled=it }
    })
}

@Composable
internal fun DevicePowerStatus() {
    val context = LocalContext.current
    var reading by remember { mutableStateOf("") }
    LaunchedEffect(context) {
        while (true) {
            val battery = context.registerReceiver(null,android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (battery != null) {
                val level = battery.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL,-1)
                val scale = battery.getIntExtra(android.os.BatteryManager.EXTRA_SCALE,0)
                val temp = battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE,Int.MIN_VALUE)
                reading = listOfNotNull(
                    if(level>=0 && scale>0) localized(R.string.local_ui_battery_percent, level*100/scale) else null,
                    if(temp != Int.MIN_VALUE) localized(R.string.local_ui_battery_temperature, (temp/10.0).toString()) else null
                ).joinToString("  ·  ")
            }
            delay(15000)
        }
    }
    if (reading.isNotEmpty()) Text(reading,style=SettingsText.summary,modifier=Modifier.padding(16.dp))
}
