package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.R as CoreR
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.core.ui.OpenCodeShape
import ai.opencode.core.ui.OpenCodeTextField
import ai.opencode.core.ui.*
import ai.opencode.feature.settings.*
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.lazy.rememberLazyListState
import android.app.ActivityManager
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ToolsState(val sessions: Map<Int,String> = emptyMap(), val busy: Boolean = false, val output: String = "", val active: Int = 0, val status: Int = R.string.app_local_idle)

class LocalToolsActivity : ComponentActivity() {
    private val state = MutableStateFlow(ToolsState())
    private val importer = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) lifecycleScope.launch {
            state.update { it.copy(busy = true) }
            runCatching { withContext(Dispatchers.IO) { SafProjectImport(this@LocalToolsActivity).copy(uri) } }
                .onSuccess { append(it.path + "\n"); state.update { value -> value.copy(status = R.string.app_local_done) } }
                .onFailure { state.update { value -> value.copy(status = R.string.app_local_action_failed) } }
            state.update { it.copy(busy = false) }
        }
    }
    private val adb by lazy { dependency(WirelessAdb) }
    private val discovery by lazy { AdbDiscovery(this) { type, port -> append("$type 127.0.0.1:$port\n") } }
    private val buffers = Array(3) { StringBuilder() }
    private val terminals = List(3) { slot -> LocalTerminal { text -> append(text,slot) } }
    private val terminal get() = terminals[state.value.active]
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, LocalEngineService::class.java))
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        lifecycleScope.launch {
            for (signal in outputSignal) {
                kotlinx.coroutines.delay(80)
                state.update { current -> current.copy(output = synchronized(buffers) { buffers[current.active].toString() }) }
            }
        }
        setContent {
            val value by state.collectAsState()
            OpenCodeAppTheme { ToolsView(value, ::action) }
        }
    }
    private val outputSignal = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val controlCodes = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001A\\u001C-\\u001F]")
    private fun append(text: String, slot:Int=state.value.active) {
        val limit=(MemoryBudget.level.value.previewBytes/3).coerceIn(4096,65536)
        val cleaned=text.takeLast(limit).replace(controlCodes,"").replace("\r","")
        synchronized(buffers) {
            val buffer=buffers[slot]
            buffer.append(cleaned)
            if(buffer.length>limit) buffer.delete(0,buffer.length-limit)
        }
        outputSignal.trySend(Unit)
    }
    private fun action(name: String, first: String, second: String) {
        if (name == "tab" && !state.value.busy) {
            val index=first.toInt().coerceIn(0,2)
            state.update { it.copy(active=index,output=synchronized(buffers) { buffers[index].toString() }) }
            return
        }
        if (name == "import") { importer.launch(null); return }
        if (name == "settings") { startActivity(Intent(this, LocalSettingsActivity::class.java)); return }
        if (name == "back") { finish(); return }
        if (name == "interrupt") { runCatching { terminal.write("\u0003") }; return }
        if (name == "adb-disconnect") { stopService(Intent(this, LocalDeviceService::class.java)); adb.disconnect(); return }
        if (state.value.busy) return
        state.update { it.copy(busy = true, status = R.string.app_local_working) }
        lifecycleScope.launch {
            try {
                when (name) {
                    "terminal" -> {
                        val index = state.value.active
                        if (first != "Android") withContext(Dispatchers.IO) {
                            Toolbox.install(applicationContext)
                            Toolbox.updateDns(applicationContext)
                        }
                        terminal.open(dependency(LocalEngineClient).start(), first)
                        state.update { it.copy(sessions = it.sessions + (index to first)) }
                    }
                    "close" -> {
                        terminal.close()
                        state.update { it.copy(sessions = it.sessions - it.active) }
                    }
                    "send" -> terminal.write(first + "\n")
                    "resize" -> terminal.resize(first.toInt(), second.toInt())
                    "proxy" -> {
                        withContext(Dispatchers.IO) { LocalNetworkSettings.setProxy(first) }
                        dependency(LocalEngineClient).stop()
                        dependency(LocalEngineClient).start()
                    }
                    "discover" -> { discovery.start(); lifecycleScope.launch { kotlinx.coroutines.delay(10000); discovery.stop() } }
                    "pair" -> check(adb.pair(first.toInt(), second))
                    "connect" -> {
                        try { check(adb.connect(first.toInt())); androidx.core.content.ContextCompat.startForegroundService(this@LocalToolsActivity, Intent(this@LocalToolsActivity, LocalDeviceService::class.java)); append(adb.identity() + "\n") }
                        catch (e: WirelessAdb.TrustRequired) {
                            startActivity(Intent(this@LocalToolsActivity, LocalSettingsActivity::class.java).putExtra("localPage", 3).putExtra("connectPort", first))
                        }
                    }
                    "adb-shell" -> append(adb.shell(first) + "\n")
                    "memory" -> withContext(Dispatchers.IO) {
                        val engine = dependency(LocalEngineClient).pid()
                        val ids = listOfNotNull(android.os.Process.myPid(), engine?.toInt()).toIntArray()
                        val manager = getSystemService(ActivityManager::class.java)
                        val info = manager.getProcessMemoryInfo(ids)
                        for (i in ids.indices) {
                            append("pid=${ids[i]} PSS=${info[i].totalPss} KiB\n")
                            val status = java.io.File("/proc/${ids[i]}/status")
                            runCatching { status.readLines().filter { it.startsWith("VmRSS:") || it.startsWith("Threads:") }.forEach { append(it + "\n") } }
                        }
                    }
                    "stop" -> { stopService(Intent(this@LocalToolsActivity, LocalEngineService::class.java)); dependency(LocalEngineClient).stop() }
                }
                state.update { it.copy(status = R.string.app_local_done) }
            } catch (_: Exception) { state.update { it.copy(status = R.string.app_local_action_failed) } }
            finally { state.update { it.copy(busy = false) } }
        }
    }
    override fun onDestroy() {
        discovery.stop()
        // Cleanup uses a short independent scope so closing the activity also removes its PTY.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO).launch { terminals.forEach { it.close() } }
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolsView(state: ToolsState, action: (String, String, String) -> Unit) {
    var command by remember(state.active) { mutableStateOf("") }
    val mode = state.sessions[state.active]
    var advanced by remember { mutableStateOf(false) }
    var cols by remember { mutableStateOf("80") }
    var rows by remember { mutableStateOf("24") }
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var attempt by remember { mutableStateOf(0) }
    var toolStatus by remember { mutableStateOf(Toolbox.status()) }
    var checking by remember { mutableStateOf(true) }
    LaunchedEffect(attempt) {
        checking = true
        withContext(Dispatchers.IO) { Toolbox.prepare(context) }
        toolStatus = Toolbox.status()
        checking = false
    }
    val list = rememberLazyListState()
    val scroll = rememberOpenCodeLargeTopBarScrollBehavior(list)
    val lines = remember(state.output) { state.output.lines().takeLast(500) }
    MaterialTheme(typography = SettingsText.typography) {
        Scaffold(containerColor = OpenCodeTheme.colors.groupedCanvas,
            modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
            topBar = { OpenCodeLargeTopBar(title = stringResource(R.string.app_local_terminal), scrollBehavior = scroll,
                navigation = { OpenCodeTopBarBackButton(onClick = { action("back", "", "") }) }, containerColor = OpenCodeTheme.colors.groupedCanvas) },
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                    LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                        item {
                            SettingsSection {
                                SettingsRow(title = stringResource(R.string.local_settings_title), symbol = null, onClick = { action("settings", "", "") })
                                SettingsDivider()
                                SettingsRow(title = stringResource(state.status), symbol = null)
                                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                                Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceEvenly) {
                                    repeat(3) { index ->
                                        TextButton(enabled=!state.busy, onClick={ action("tab",index.toString(),"") }) {
                                            Text((if (index==state.active) "● " else "")+"Shell "+(index+1))
                                        }
                                    }
                                }
                                if (mode == null) {
                                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(stringResource(R.string.local_ui_bash_linux_note), style = MaterialTheme.typography.bodyMedium)
                                        Text(stringResource(R.string.local_ui_linux_work_note), style = MaterialTheme.typography.bodySmall)
                                        Text(stringResource(R.string.local_ui_linux_chat_note), style = MaterialTheme.typography.bodySmall)
                                    }
                                    SettingsButtonRow(title = stringResource(R.string.local_ui_open_linux), enabled = !checking && !state.busy, onClick = { action("terminal", "Linux", "") })
                                    SettingsButtonRow(title = stringResource(R.string.local_ui_open_bash), enabled = !checking && !state.busy, onClick = { action("terminal", "Bash", "") })
                                    SettingsButtonRow(title = stringResource(R.string.local_ui_open_android_shell), enabled = !state.busy, onClick = { action("terminal", "Android", "") })
                                } else {
                                    SettingsRow(title = mode, symbol = null)
                                    OpenCodeTextField(value = command, onValueChange = { command = it }, label = stringResource(R.string.app_local_command), modifier = Modifier.fillMaxWidth().padding(16.dp))
                                    SettingsButtonRow(title = stringResource(R.string.app_local_execute), enabled = !state.busy && command.isNotBlank(), onClick = { action("send", command, ""); command = "" })
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                        TextButton(onClick = { action("interrupt", "", "") }) { Text(stringResource(R.string.local_ui_interrupt)) }
                                        TextButton(enabled = !state.busy, onClick = { action("close", "", "") }) { Text(stringResource(CoreR.string.common_close)) }
                                        TextButton(onClick = { advanced = !advanced }) { Text(stringResource(R.string.local_ui_terminal_size)) }
                                    }
                                    if (advanced) {
                                        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OpenCodeTextField(value = cols, onValueChange = { cols = it }, label = stringResource(R.string.app_local_columns), modifier = Modifier.weight(1f))
                                            OpenCodeTextField(value = rows, onValueChange = { rows = it }, label = stringResource(R.string.app_local_rows), modifier = Modifier.weight(1f))
                                        }
                                        SettingsButtonRow(title = stringResource(R.string.app_local_resize), enabled = !state.busy, onClick = { action("resize", cols, rows) })
                                    }
                                }
                            }
                        }
                        item { SettingsSection { LogPanel() } }
                        items(lines.size) { index ->
                            SelectionContainer {
                                Text(remember(lines[index]) { coloredLine(lines[index]) }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp))
                            }
                        }
                        item {
                            SettingsSection {
                                SettingsRow(title = stringResource(R.string.app_local_tools), symbol = null)
                                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Bash · jq · SQLite · ZIP\nPython 3.14 e pip · Node.js e npm · Java 21 e javac", style = MaterialTheme.typography.bodyMedium)
                                    Text("Android · APKTool, JADX, AAPT, AAPT2, D8, R8, zipalign e apksigner", style = MaterialTheme.typography.bodyMedium)
                                    Text(if (checking) stringResource(R.string.local_ui_tools_preparing) else toolStatus, style = MaterialTheme.typography.bodySmall)
                                    if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
                                }
                                SettingsButtonRow(title = stringResource(R.string.local_ui_verify_install), enabled = !checking, onClick = { attempt++ })
                            }
                        }
                    }
                }
            }
        }
    }
}
