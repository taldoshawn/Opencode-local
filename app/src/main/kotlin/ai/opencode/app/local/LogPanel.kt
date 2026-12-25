package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.strings.localized
import ai.opencode.core.ui.OpenCodeTextField
import androidx.compose.ui.res.stringResource
import ai.opencode.feature.session.SecretFilter
import ai.opencode.feature.settings.*
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun LogPanel() {
    val context=LocalContext.current
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var crashes by remember { mutableStateOf(true) }
    var live by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf("") }
    SettingsButtonRow(title=if(open) stringResource(R.string.local_ui_close_logcat) else stringResource(R.string.local_ui_logcat_diagnostics),onClick={ open=!open; live=false; lines="" })
    if(!open) return
    LaunchedEffect(refresh,crashes,live) {
        do {
            lines=try {
                val buffer=if(crashes) "crash" else "main"
                val report=withTimeout(5000) {
                    ManualShell.execute(listOf("/system/bin/logcat","-d","-b",buffer,"--uid=${android.os.Process.myUid()}","-t","160","-v","threadtime"))
                }
                if(report.exit!=0) localized(R.string.local_ui_logcat_unavailable)
                else SecretFilter.clean(report.text.takeLast(24000)).lines().filterNot { it.startsWith("---------") }.joinToString("\n")
            } catch (_: TimeoutCancellationException) { localized(R.string.local_ui_logcat_timeout) }
              catch (e: CancellationException) { throw e }
              catch (_: Exception) { localized(R.string.local_ui_log_read_failed) }
            if(live) delay(3000)
        } while(live)
    }
    SettingsToggleRow(title=stringResource(R.string.local_ui_crashes_only),checked=crashes,onCheckedChange={crashes=it;lines=""})
    SettingsToggleRow(title=stringResource(R.string.local_ui_refresh_3s),checked=live,onCheckedChange={live=it})
    if(!live) SettingsButtonRow(title=stringResource(R.string.local_ui_refresh),onClick={refresh++})
    OpenCodeTextField(query,{query=it.take(120)},label=stringResource(R.string.local_ui_search_logs),modifier=Modifier.fillMaxWidth().padding(16.dp))
    val selected=remember(lines,query) { lines.lineSequence().filter { it.contains(query,true) }.joinToString("\n") }
    SelectionContainer { Text(selected.ifBlank { stringResource(R.string.local_ui_no_logs_found) },style=MaterialTheme.typography.bodySmall,modifier=Modifier.padding(16.dp)) }
    if(selected.isNotBlank()) {
        Text(stringResource(R.string.local_ui_log_share_warning),style=SettingsText.summary,modifier=Modifier.padding(16.dp))
        val shareDiagnosticTitle=stringResource(R.string.local_ui_share_diagnostic)
        SettingsButtonRow(title=stringResource(R.string.local_ui_share_visible_text),onClick={
            val intent=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"OpenCode Local · Android ${android.os.Build.VERSION.RELEASE}\n$selected")
            context.startActivity(Intent.createChooser(intent,shareDiagnosticTitle))
        })
    }
}
