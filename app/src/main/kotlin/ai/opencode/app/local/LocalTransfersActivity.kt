package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.*
import ai.opencode.feature.settings.*
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp

class LocalTransfersActivity : ComponentActivity() {
    private val jobs by lazy { dependency(LocalApkLint) }
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(); super.onCreate(savedInstanceState)
        setContent { OpenCodeAppTheme { Content() } }
    }
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun Content() {
        val history by LocalTaskHistory.tasks.collectAsState()
        val items by jobs.state.collectAsState()
        var confirm by remember { mutableStateOf<String?>(null) }
        val list = rememberLazyListState(); val scroll = rememberOpenCodeLargeTopBarScrollBehavior(list)
        MaterialTheme(typography = SettingsText.typography) {
            Scaffold(containerColor = OpenCodeTheme.colors.groupedCanvas, modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
                topBar = { OpenCodeLargeTopBar(title = getString(R.string.task_center), scrollBehavior = scroll, navigation = { OpenCodeTopBarBackButton(onClick = { finish() }) }, containerColor = OpenCodeTheme.colors.groupedCanvas) }) { padding ->
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                    LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize(), state = list) {
                        item {
                            SettingsSection(header = getString(R.string.task_center)) {
                                SettingsRow(getString(R.string.local_browser_title), "globe", SettingsTint.Blue) {
                                    startActivity(android.content.Intent(this@LocalTransfersActivity, LocalBrowserActivity::class.java))
                                }
                                SettingsDivider(inset = true)
                                SettingsRow(getString(R.string.local_settings_access), "key.fill", SettingsTint.Orange) {
                                    startActivity(android.content.Intent(this@LocalTransfersActivity, LocalSettingsActivity::class.java).putExtra("localPage", 3))
                                }
                            }
                        }
                        item { SettingsSection(header = getString(R.string.local_apklint_title), description = getString(R.string.local_apklint_note)) { } }
                        items(items, key = { it.id }) { item -> SettingsSection(header = item.file, description = item.project) {
                            val label = when (item.stage) {
                                "preparing" -> R.string.local_apklint_preparing
                                "awaiting_authorization" -> R.string.local_apklint_awaiting
                                "uploading" -> R.string.local_apklint_uploading
                                "processing" -> R.string.local_apklint_processing
                                "downloading" -> R.string.local_apklint_downloading
                                "extracting" -> R.string.local_apklint_extracting
                                "done" -> R.string.local_apklint_done
                                "denied" -> R.string.local_apklint_denied
                                "interrupted" -> R.string.local_apklint_interrupted
                                else -> R.string.local_apklint_failed
                            }
                            SettingsRow(title = getString(label), symbol = null, value = if (item.total > 0) "${item.bytes} / ${item.total}" else null)
                            if (item.stage in listOf("preparing", "uploading", "downloading", "extracting", "processing")) {
                                if (item.total > 0) LinearProgressIndicator(progress = { (item.bytes.toDouble() / item.total).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                                else LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            if (item.remoteID.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer {
                                SettingsRow(title = "Toolvito · ID", symbol = null, value = item.remoteID, showsChevron = false)
                            }
                            if (item.detail.isNotBlank()) Text(item.detail, style = SettingsText.summary, modifier = Modifier.padding(16.dp))
                            if (item.result.isNotBlank()) Text(item.result, style = SettingsText.summary, modifier = Modifier.padding(16.dp))
                            if (item.resumeAllowed && item.stage in setOf("failed","interrupted")) {
                                var failure by remember(item.id) { mutableStateOf<String?>(null) }
                                val busy = items.any { it.stage !in setOf("failed","done","denied","interrupted") }
                                SettingsButtonRow(title = getString(R.string.task_resume), enabled = !busy, onClick = {
                                    failure = try { jobs.resume(item.id); null }
                                    catch (e: Exception) { e.message ?: "Falha ao retomar a transferência" }
                                })
                                failure?.let { Text(it,style=SettingsText.summary,color=OpenCodeTheme.colors.danger,modifier=Modifier.padding(16.dp)) }
                            }
                            if (item.stage == "awaiting_authorization" && confirm != item.id) {
                                SettingsRow(getString(R.string.task_method),null,showsChevron = false)
                                SettingsRow(getString(R.string.task_cloud),"globe",SettingsTint.Blue, value = "Toolvito · jadx · ZIP") { confirm = item.id }
                                SettingsButtonRow(title = getString(R.string.local_settings_cancel), onClick = { jobs.authorize(item.id,false) })
                            }
                            if (item.stage == "awaiting_authorization" && confirm == item.id) {
                                Text(getString(R.string.local_apklint_consent, item.file, item.size, item.sha256), style = SettingsText.summary, modifier = Modifier.padding(16.dp))
                                SettingsButtonRow(title = getString(R.string.local_apklint_allow), onClick = { jobs.authorize(item.id, true) })
                                SettingsButtonRow(title = getString(R.string.local_apklint_deny), onClick = { jobs.authorize(item.id, false) })
                            }
                            if (item.stage in listOf("preparing", "uploading", "processing", "downloading", "extracting")) SettingsButtonRow(title = getString(R.string.local_apklint_cancel), onClick = { jobs.cancel(item.id) })
                        } }
                        items(history, key = { it.id }) { task ->
                            val stateLabel = getString(when {
                                task.interrupted -> R.string.local_task_interrupted
                                task.cancelled -> R.string.flow_cancel
                                task.completed == true -> R.string.task_returned
                                task.completed == false -> R.string.local_apklint_failed
                                else -> R.string.local_settings_busy
                            })
                            val time = java.text.DateFormat.getTimeInstance().format(java.util.Date(task.at))
                            val duration = task.duration?.let { " · $it ms" }.orEmpty()
                            SettingsSection {
                                SettingsRow(title = task.name, symbol = if (task.name.startsWith("browser_")) "globe" else "terminal",
                                    tint = SettingsTint.Indigo, value = "$time · $stateLabel$duration", showsChevron = false)
                                if (task.completed==null && task.name in setOf("adb_shell","adb_root_shell","root_shell","workflow"))
                                    SettingsButtonRow(title=getString(R.string.local_settings_cancel),onClick={LocalTaskHistory.cancel(task.id)})
                            }
                        }
                    }
                }
            }
        }
    }
}
