package ai.opencode.app.local

import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.feature.session.LogExport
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
    val exportScope=rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var crashes by remember { mutableStateOf(true) }
    var live by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf("") }
    SettingsButtonRow(title=if(open) "Fechar Logcat" else "Logcat · diagnóstico do app",onClick={ open=!open; live=false; lines="" })
    SettingsButtonRow(title=context.getString(ai.opencode.feature.session.R.string.session_export_log),onClick={
        exportScope.launch {
            runCatching { LogExport.share(context) }.onFailure {
                android.widget.Toast.makeText(context,ai.opencode.feature.session.R.string.session_export_log_failed,android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    })
    if(!open) return
    LaunchedEffect(refresh,crashes,live) {
        do {
            lines=try {
                val buffer=if(crashes) "crash" else "main"
                val report=withTimeout(5000) {
                    ManualShell.execute(listOf("/system/bin/logcat","-d","-b",buffer,"--uid=${android.os.Process.myUid()}","-t","160","-v","threadtime"))
                }
                if(report.exit!=0) "Logcat indisponível neste aparelho."
                else SecretFilter.clean(report.text.takeLast(24000)).lines().filterNot { it.startsWith("---------") }.joinToString("\n")
            } catch (_: TimeoutCancellationException) { "O Logcat demorou demais." }
              catch (e: CancellationException) { throw e }
              catch (_: Exception) { "Não foi possível ler os registros do app." }
            if(live) delay(3000)
        } while(live)
    }
    SettingsToggleRow(title="Somente falhas",checked=crashes,onCheckedChange={crashes=it;lines=""})
    SettingsToggleRow(title="Atualizar a cada 3 segundos",checked=live,onCheckedChange={live=it})
    if(!live) SettingsButtonRow(title="Atualizar",onClick={refresh++})
    OpenCodeTextField(query,{query=it.take(120)},label="Buscar nos registros",modifier=Modifier.fillMaxWidth().padding(16.dp))
    val selected=remember(lines,query) { lines.lineSequence().filter { it.contains(query,true) }.joinToString("\n") }
    SelectionContainer { Text(selected.ifBlank { "Nenhum registro encontrado." },style=MaterialTheme.typography.bodySmall,modifier=Modifier.padding(16.dp)) }
    if(selected.isNotBlank()) {
        Text("Revise antes de enviar. O filtro automático pode deixar dados pessoais nos registros.",style=SettingsText.summary,modifier=Modifier.padding(16.dp))
        SettingsButtonRow(title="Compartilhar texto visível",onClick={
            val intent=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,"OpenCode Local · Android ${android.os.Build.VERSION.RELEASE}\n$selected")
            context.startActivity(Intent.createChooser(intent,"Compartilhar diagnóstico"))
        })
    }
}
