package ai.opencode.app.local

import ai.opencode.core.io.readUpToCompat

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.OpenCodeAppTheme
import ai.opencode.core.ui.*
import ai.opencode.feature.settings.*
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.lazy.rememberLazyListState
import android.Manifest
import kotlinx.coroutines.ensureActive
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class LocalSettingsActivity : ComponentActivity() {
    private val device by lazy { LocalDeviceSettings(this) }
    private var lowMemory by mutableStateOf(true)
    private var busy by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var output by mutableStateOf("")
    private var storageGranted by mutableStateOf(false)
    private var grants by mutableStateOf<List<Uri>>(emptyList())
    private var location by mutableStateOf("")
    private var entries by mutableStateOf<List<LocalFiles.Entry>>(emptyList())
    private var document by mutableStateOf<LocalFiles.TextFile?>(null)
    private var draft by mutableStateOf("")
    private var discard by mutableStateOf(false)
    private var editorReload by mutableStateOf<String?>(null)
    private var responseLanguage by mutableStateOf("")
    private var project by mutableStateOf("default")
    private var projects by mutableStateOf<List<String>>(emptyList())
    private var projectConfig by mutableStateOf(false)
    private var confirmProjectConfig by mutableStateOf(false)
    private var sessions by mutableStateOf<List<LocalSessionFiles.Session>>(emptyList())
    private var pendingExport: File? = null
    private val sampleExporter = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) operation(manual = true) {
            val history = ForegroundMemoryMonitor.history.value
            withContext(Dispatchers.IO) {
                checkNotNull(contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(history.csv()) }
            }
            output = getString(R.string.oc_memory_saved, history.points.size)
        }
    }
    private var runUrl by mutableStateOf("")
    private var artifacts by mutableStateOf<List<GithubArtifact>>(emptyList())
    private var selectedArtifact: GithubArtifact? = null
    private val artifactExporter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val selected = selectedArtifact
        selectedArtifact = null
        if (uri != null && selected != null) operation(manual = true) {
            withContext(Dispatchers.IO) {
                val temp = selected.download(GithubRunReader(device.files),cacheDir)
                try {
                    val job = kotlinx.coroutines.currentCoroutineContext()
                    checkNotNull(contentResolver.openOutputStream(uri,"wt")).use { stream ->
                        temp.inputStream().use { input ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                job.ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                stream.write(buffer,0,n)
                            }
                        }
                    }
                } finally { temp.delete() }
            }
            output = getString(R.string.oc_artifact_saved, selected.digest)
        }
    }
    private val adb by lazy { dependency(WirelessAdb) }
    private val warp by lazy { dependency(LocalWarpManager) }
    private var warpReady by mutableStateOf(false)
    private var warpTerms by mutableStateOf(false)
    private var warpAuto by mutableStateOf(LocalNetworkSettings.warpAuto())
    private val warpImporter = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) operation {
            val text = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)!!.use { input ->
                    val bytes = input.readUpToCompat(16385); require(bytes.size <= 16384)
                    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                }
            }
            warp.importProfile(text)
            if (LocalNetworkSettings.warpSetupPending()) warp.enable()
            if (LocalNetworkSettings.warpEnabled()) restart()
            output = getString(R.string.local_warp_imported)
        }
    }
    private var connected by mutableStateOf(false)
    private val bridge by lazy { dependency(LocalDeviceBridge) }
    private var codexReport by mutableStateOf("")
    private var adbChat by mutableStateOf(false)
    private var rootChat by mutableStateOf(false)
    private var defaultModel by mutableStateOf("")
    private var defaultAgent by mutableStateOf("")
    private var loadedAt by mutableStateOf("")
    private var filterModels by mutableStateOf("")
    private var models by mutableStateOf<List<ai.opencode.server.model.OpenCodeModel>>(emptyList())
    private fun retainAdb() { androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, LocalDeviceService::class.java)) }
    private var trustRequest by mutableStateOf<WirelessAdb.TrustRequest?>(null)
    private var adbProof by mutableIntStateOf(-1)
    private var adbRootChat by mutableStateOf(false)
    private var rootVerified by mutableStateOf(false)
    private var pairPort by mutableStateOf("")
    private var connectPort by mutableStateOf("")
    private val discovery by lazy { AdbDiscovery(this) { kind, port -> runOnUiThread {
        if (kind.contains("pairing")) pairPort = port.toString() else connectPort = port.toString()
        output = "$kind 127.0.0.1:$port"
    } } }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = getString(if (granted) R.string.local_settings_granted else R.string.local_settings_denied)
    }
    private val nearby = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = getString(if (granted) R.string.local_settings_granted else R.string.local_settings_denied)
    }
    private val storage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refreshAccess()
        status = getString(if (granted) R.string.local_settings_granted else R.string.local_settings_denied)
    }
    private val folder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) operation {
            withContext(Dispatchers.IO) {
                val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                runCatching { contentResolver.takePersistableUriPermission(uri, readWrite) }
                    .getOrElse { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
            refreshAccess()
        }
    }
    private val importer = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) operation {
            val result = withContext(Dispatchers.IO) { SafProjectImport(this@LocalSettingsActivity).copy(uri) }
            output = result.path
            projects = withContext(Dispatchers.IO) { device.projects() }
            loadFolder("projects")
        }
    }
    private val exporter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val file = pendingExport; pendingExport = null
        if (file != null) {
            if (uri == null) file.delete() else operation {
                try { withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri, "w")!!.use { destination -> file.inputStream().use { it.copyTo(destination) } }
                } } finally { file.delete() }
            }
        }
    }
    private val saveBundle = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) operation {
            val client=LocalSessionFiles(dependency(LocalEngineClient).start())
            val ids=client.list().map { it.id }
            check(ids.isNotEmpty()) { "Nenhuma conversa encontrada." }
            withContext(Dispatchers.IO) {
                contentResolver.openOutputStream(uri,"wt")?.use { out ->
                    SessionBundle.export(out,ids) { id -> client.export(id,cacheDir) }
                } ?: error("Não foi possível gravar o backup.")
            }
            output="Conversas exportadas: ${ids.size}"
        }
    }
    private val restoreBundle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) operation {
            val engine=dependency(LocalEngineClient).start()
            val api=dependency(OpenCodeClient)
            val selected=project
            var count=0
            var skipped=0
            withContext(Dispatchers.IO) {
                val dir=WorkspaceRoot(device.files.resolve("projects")).project(selected).path
                fun payload(f:File)=LocalSessionImport.json(f.inputStream().use(LocalSessionImport::read),dir)
                contentResolver.openInputStream(uri)?.use { src ->
                    SessionBundle.restore(src,cacheDir,{ payload(it) }) { file ->
                        try { api.importSession(engine,payload(file)); count++ }
                        catch(e:OpenCodeClientError) { if(e.statusCode==409) skipped++ else throw e }
                    }
                } ?: error("Não foi possível abrir o backup.")
            }
            output="Importadas: $count · Já existentes: $skipped"
            sessions=LocalSessionFiles(engine).list()
        }
    }
    private val jsonSessionImporter = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importConversation(uri, markdown = false)
    }
    private val markdownSessionImporter = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importConversation(uri, markdown = true)
    }

    private fun importConversation(uri: Uri, markdown: Boolean) = operation {
        val selectedProject = project
        val payload = try {
            withContext(Dispatchers.IO) {
                val text = contentResolver.openInputStream(uri)?.use(LocalSessionImport::read)
                    ?: throw LocalSessionImport.Invalid()
                val directory = WorkspaceRoot(device.files.resolve("projects")).project(selectedProject).path
                if (markdown) {
                    val title = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0)?.substringBeforeLast('.') else null }
                    LocalSessionImport.markdown(
                        text, title.orEmpty().ifBlank { getString(R.string.local_settings_import_markdown) },
                        directory, System.currentTimeMillis(),
                    )
                } else {
                    LocalSessionImport.json(text, directory)
                }
            }
        } catch (_: LocalSessionImport.Invalid) {
            throw IllegalArgumentException(getString(R.string.local_settings_import_invalid))
        } catch (_: LocalSessionImport.TooLarge) {
            throw IllegalArgumentException(getString(R.string.local_settings_import_size))
        }
        val engine = dependency(LocalEngineClient).start()
        val imported = try {
            dependency(OpenCodeClient).importSession(engine, payload)
        } catch (error: OpenCodeClientError) {
            if (error.statusCode == 409) throw IllegalStateException(getString(R.string.local_settings_import_duplicate))
            if (error.statusCode == 400) throw IllegalArgumentException(getString(R.string.local_settings_import_invalid))
            throw error
        }
        sessions = listOf(LocalSessionFiles.Session(imported.id, imported.title)) + sessions.filter { it.id != imported.id }
        output = getString(R.string.local_settings_import_done, imported.title, selectedProject)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (!dependency(LocalEngineClient).available) {
            finish()
            return
        }
        connectPort = intent.getStringExtra("connectPort").orEmpty()
        lifecycleScope.launch { runCatching { withContext(Dispatchers.IO) { warp.available } }.onSuccess { warpReady = it }.onFailure { status = getString(R.string.local_settings_error) } }
        responseLanguage = device.responseLanguage
        lowMemory = LocalPerformance(this).lowMemory
        project = device.project; projectConfig = device.projectConfiguration
        status = ""
        lifecycleScope.launch { projects = withContext(Dispatchers.IO) { device.projects() }; loadFolder("") }
        lifecycleScope.launch { adb.state.collect { connected = it } }
        intent.getStringExtra("editPath")?.let { path -> openEditor(path) }
        setContent { OpenCodeAppTheme { SettingsContent() } }
    }
    private var rootRefresh: kotlinx.coroutines.Job? = null

    override fun onResume() {
        super.onResume()
        refreshAccess()
        connected = adb.connected
        adbChat = bridge.allowAdb
        adbRootChat = bridge.allowAdbRoot
        rootChat = bridge.allowRoot
        if (rootRefresh?.isActive != true && !busy) {
            rootRefresh = lifecycleScope.launch {
                rootVerified = bridge.refreshRoot()
                rootChat = bridge.allowRoot
            }
        }
    }
    private fun refreshAccess() {
        storageGranted = LocalAccessSettings.allFilesGranted(this)
        grants = contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }
    }
    private var manualTask by mutableStateOf<kotlinx.coroutines.Job?>(null)
    private fun operation(manual:Boolean=false, block: suspend () -> Unit) {
        if (busy) return
        busy = true; status = getString(R.string.local_settings_busy)
        lifecycleScope.launch {
            if (manual) manualTask = coroutineContext[kotlinx.coroutines.Job]
            try { block(); status = getString(R.string.local_settings_done) }
            catch (e: WirelessAdb.TrustRequired) { connected = false; trustRequest = e.request; status = "" }
            catch (e: kotlinx.coroutines.CancellationException) { status = getString(R.string.flow_cancel); throw e }
            catch (e: Exception) { status = getString(R.string.local_settings_error) + ": " + (e.message ?: e.javaClass.simpleName).take(300) }
            finally { manualTask=null; busy = false }
        }
    }
    private suspend fun loadFolder(path: String) {
        entries = withContext(Dispatchers.IO) { device.files.list(path) }; location = path
    }
    private fun openEditor(path: String) = operation { showEditor(path) }
    private suspend fun showEditor(path: String) {
        val value = withContext(Dispatchers.IO) { device.files.read(path) }
        document = value
        draft = value.text
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    private fun closeEditor() {
        document = null; draft = ""; discard = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    private fun leaveEditor() { if (document?.text != draft) discard = true else closeEditor() }
    private fun launchSettings(intent: Intent, fallback: Intent? = null) {
        runCatching { startActivity(intent) }.onFailure {
            if (fallback != null) runCatching { startActivity(fallback) }.onFailure { status = getString(R.string.local_settings_error) }
            else status = getString(R.string.local_settings_error)
        }
    }
    private suspend fun restart() {
        dependency(LocalEngineClient).restartNetwork()
        androidx.core.content.ContextCompat.startForegroundService(this, Intent(this, LocalEngineService::class.java))
    }
    private fun openDocuments() {
        val uri = DocumentsContract.buildRootUri("$packageName.local.documents", "projects")
        launchSettings(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri("$packageName.local.documents", "projects:")))
    }
    private fun validName(name: String): String {
        require(name.matches(Regex("[\\p{L}\\p{N}_. -]{1,80}")) && name !in setOf(".", ".."))
        return (location.trimEnd('/') + "/" + name).trimStart('/')
    }
    @Composable private fun Action(label: Int, enabled: Boolean = !busy, onClick: () -> Unit) {
        SettingsButtonRow(title = getString(label), onClick = onClick, enabled = enabled)
        SettingsDivider()
    }
    @Composable private fun Note(label: Int) { Text(getString(label), style = SettingsText.summary, color = OpenCodeTheme.colors.secondaryText, modifier = Modifier.padding(16.dp)) }
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun SettingsContent() {
        var page by rememberSaveable { mutableIntStateOf(intent.getIntExtra("localPage", -1).takeIf { it in -1..14 } ?: -1) }
        var advancedAdb by rememberSaveable { mutableStateOf(false) }
        var rootReceipt by remember(page, rootChat) { mutableStateOf("") }
        val research = remember { Research(this) }
        var researchEnabled by remember { mutableStateOf(research.enabled) }
        var english by remember { mutableStateOf(research.language == "en") }
        var name by remember { mutableStateOf("") }
        var newProject by remember { mutableStateOf("") }
        var code by remember { mutableStateOf("") }
        var command by remember { mutableStateOf("") }
        var proxy by remember { mutableStateOf("") }
        val warpState by if (warpReady) warp.state.collectAsState() else remember { mutableStateOf(LocalWarpManager.State()) }
        val listState = key(page) { rememberLazyListState() }
        val catalog = if (page == 7) models else emptyList()
        val query = if (page == 7) filterModels.trim().lowercase() else ""
        val indexed = remember(catalog) {
            catalog.map { model -> model to listOf(model.name, model.id, model.modelID, model.contextLimit,
                model.inputs.joinToString(" ")).joinToString(" ").lowercase() }
        }
        val matches = remember(indexed, query) {
            if (query.isBlank()) catalog else {
                val words = query.take(256).split(Regex("\\s+")).filter { it.isNotEmpty() }
                indexed.asSequence().filter { (_, label) -> words.all { it in label } }.map { it.first }.toList()
            }
        }
        val scroll = rememberOpenCodeLargeTopBarScrollBehavior(listState)
        LaunchedEffect(page) {
            listState.scrollToItem(0)
            if (page == 7) {
                val config = withContext(Dispatchers.IO) { device.nativeConfiguration() }
                defaultModel = config.optString("model"); defaultAgent = config.optString("default_agent")
            }
        }
        fun back() { if (document != null) leaveEditor() else if (page >= 0) { page = -1; output = ""; status = "" } else finish() }
        BackHandler { back() }
        val labels = listOf(R.string.local_settings_storage, R.string.local_settings_files, R.string.local_settings_agents, R.string.local_settings_access, R.string.local_settings_engine, R.string.local_memory_title, R.string.local_warp_title, R.string.local_config_models, R.string.providers_title, R.string.auto_title, R.string.picture_title, R.string.archive_title, R.string.flow_title, R.string.integrations_title, R.string.chat_style_title)
        MaterialTheme(typography = SettingsText.typography) {
        Scaffold(
            containerColor = OpenCodeTheme.colors.groupedCanvas,
            modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
            topBar = {
                OpenCodeLargeTopBar(
                    title = if (document != null) document!!.relative.substringAfterLast('/') else getString(labels.getOrNull(page) ?: R.string.local_settings_title),
                    scrollBehavior = scroll,
                    navigation = { OpenCodeTopBarBackButton(onClick = { back() }) },
                    containerColor = OpenCodeTheme.colors.groupedCanvas,
                )
            },
        ) { insets ->
            Box(Modifier.fillMaxSize().padding(insets).imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                    if (status.isNotEmpty()) Text(status, style = SettingsText.summary, modifier = Modifier.padding(horizontal = 32.dp, vertical = 8.dp))
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    val editing = document
                    DisposableEffect(page, editing != null) {
                        if (page in listOf(7,8,10,13) || editing != null) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                    }
                    if (page == 14 && editing == null) {
                        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) { ChatStylePanel() }
                    } else if (page == 12 && editing == null) {
                        WorkflowView(device,project)
                    } else if (page == 11 && editing == null) {
                        ArchiveView(device,project) { openEditor(it) }
                    } else if (page == 13 && editing == null) {
                        IntegrationSettings(device) { openEditor(it) }
                    } else if (page == 9) {
                        AutomationSettings()
                    } else if (page == 8 || page == 10) {
                        if (page == 8) ProviderSettings(listState) else RemotePictures(device,project)
                    } else if (editing != null) {
                        SelectionContainer { Text(device.files.resolve(editing.relative).path, style = MaterialTheme.typography.bodySmall) }
                        if (editing.relative == "runtime-effective.json") {
                            SelectionContainer(Modifier.weight(1f).verticalScroll(rememberScrollState())) { Text(draft, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(16.dp)) }
                        } else {
                            if (editing.digest == null) Note(R.string.local_file_missing)
                            OpenCodeTextField(value = draft, onValueChange = { draft = it }, modifier = Modifier.weight(1f).fillMaxWidth(), textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                        }
                        Column {
                            Action(R.string.local_settings_save, !busy && editing.relative != "runtime-effective.json") { operation {
                                val text = draft
                                if (editing.relative in setOf("home/.config/opencode/opencode.json", "home/.config/opencode/android-settings.json")) {
                                    runCatching { JSONObject(text) }.getOrElse { throw IllegalArgumentException("JSON inválido. Corrija a sintaxe antes de salvar.") }
                                }
                                if (editing.relative == "home/.config/opencode/android-settings.json") require(text.toByteArray().size <= 65536) { "Configuração Android excede 64 KiB" }
                                if (editing.relative.startsWith("home/.config/opencode/project-briefs/")) {
                                    require(text.toByteArray().size <= 8192) { getString(R.string.oc_brief_size) }
                                }
                                if (editing.relative.matches(Regex("projects/[a-zA-Z0-9_-]{1,64}/AGENTS[.]md"))) {
                                    require(text.toByteArray().size<=16384) { "Instruções de projeto excedem 16 KiB." }
                                }
                                val builtInPrompt = editing.relative.startsWith(LocalAgentFiles.PROMPT_DIRECTORY + "/")
                                withContext(Dispatchers.IO) {
                                    if (builtInPrompt) LocalAgentFiles(device.files).savePromptDocument(editing, text)
                                    else device.files.save(editing, text)
                                }
                                closeEditor(); loadFolder(location); output = getString(R.string.local_settings_saved)
                                if (builtInPrompt || editing.relative.endsWith("/AGENTS.md", true) || editing.relative == device.globalConfig() ||
                                    editing.relative.endsWith("/.opencode/opencode.json") || editing.relative.endsWith("/.opencode/opencode.jsonc")) {
                                    if (dependency(LocalEngineClient).reload()) output = "Salvo e recarregado"
                                }
                            } }
                            Action(R.string.local_reload) { editorReload = "reload" }
                            Action(R.string.local_restore, !busy && editing.relative != "runtime-effective.json") { editorReload = "restore" }
                            Action(R.string.local_settings_cancel) { leaveEditor() }
                        }
                    } else {
                        LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(bottom = 24.dp)) {
                            if (page == -1) {
                                item(key = "first-steps") {
                                    SettingsSection(header = "Primeiros passos") {
                                        Text("Escolha o serviço de IA e depois o modelo. Para começar, basta abrir um projeto e escrever no chat.",style=SettingsText.summary,modifier=Modifier.padding(16.dp))
                                        SettingsButtonRow(title="1. Configurar provedor de IA",onClick={ page=8 })
                                        SettingsButtonRow(title="2. Escolher modelo e agente",onClick={ page=7 })
                                        SettingsButtonRow(title="Shizuku e root · opcional",onClick={ page=3 })
                                        SettingsButtonRow(title=getString(R.string.chat_style_title),onClick={ page=14 })
                                    }
                                }
                                val groups = listOf(
                                    R.string.oc_group_agent to listOf(2),
                                    R.string.oc_group_phone to listOf(4, 5, 6),
                                    R.string.oc_group_projects to listOf(1, 0, 11),
                                    R.string.oc_group_services to listOf(9, 12, 13, 10),
                                )
                                val icons = listOf("folder.fill", "doc.fill", "person.fill", "key.fill", "cpu", "chart.bar.fill", "globe", "sparkles", "key.fill", "clock", "photo", "folder.fill", "terminal", "key.fill")
                                val tints = listOf(SettingsTint.Teal, SettingsTint.Blue, SettingsTint.Purple, SettingsTint.Orange,
                                    SettingsTint.Gray, SettingsTint.Green, SettingsTint.Blue, SettingsTint.Indigo, SettingsTint.Indigo,
                                    SettingsTint.Teal, SettingsTint.Purple, SettingsTint.Blue, SettingsTint.Teal, SettingsTint.Indigo)
                                groups.forEach { (header, indices) ->
                                    item(key = header, contentType = "group") {
                                        SettingsSection(header = getString(header)) {
                                            indices.forEachIndexed { offset, index ->
                                                if (offset > 0) SettingsDivider(inset = true)
                                                val summary = when (index) {
                                                    7 -> defaultModel.ifBlank { null }
                                                    2 -> project
                                                    5 -> MemoryBudget.level.value.name
                                                    else -> null
                                                }
                                                SettingsRow(title = getString(labels[index]), symbol = icons[index], tint = tints[index],
                                                    value = summary, onClick = { page = index; output = ""; status = "" })
                                            }
                                        }
                                    }
                                }
                                item {
                                    SettingsSection {
                                        Action(R.string.local_browser_title) { startActivity(Intent(this@LocalSettingsActivity, LocalBrowserActivity::class.java)) }
                                        Action(R.string.task_center) { startActivity(Intent(this@LocalSettingsActivity, LocalTransfersActivity::class.java)) }
                                        Action(R.string.local_settings_tools) { startActivity(Intent(this@LocalSettingsActivity, LocalToolsActivity::class.java)) }
                                        Action(R.string.local_settings_close) { finish() }
                                    }
                                }
                            } else item {
                                SettingsSection {
                                    when (page) {
                                        7 -> {
                                            Note(R.string.local_config_note)
                                            OpenCodeTextField(defaultModel, { defaultModel = it }, label = getString(R.string.local_config_default_model), modifier = Modifier.fillMaxWidth().padding(16.dp))
                                            OpenCodeTextField(defaultAgent, { defaultAgent = it }, label = getString(R.string.local_config_default_agent), modifier = Modifier.fillMaxWidth().padding(16.dp))
                                            Action(R.string.local_config_apply) { val model = defaultModel.trim(); val agent = defaultAgent.trim(); operation { withContext(Dispatchers.IO) { device.saveNativeConfiguration(model, agent) }; restart() } }
                                            Action(R.string.local_config_catalog) { operation { val engine = dependency(LocalEngineClient).start()
                                                val path = device.files.resolve("projects/$project").canonicalPath
                                                val result = ai.opencode.server.live.reloadModelCatalog(engine, path)
                                                models = withContext(Dispatchers.Default) { result.models.distinctBy { it.id } }
                                                loadedAt = java.text.DateFormat.getDateTimeInstance().format(java.util.Date()) } }
                                            var advanced by rememberSaveable { mutableStateOf(false) }
                                            SettingsRow(title = getString(R.string.oc_more_model_options), symbol = null,
                                                value = getString(if (advanced) R.string.oc_less else R.string.oc_more),
                                                onClick = { advanced = !advanced })
                                            if (advanced) {
                                                Action(R.string.local_settings_config) { openEditor(device.globalConfig()) }
                                                Action(R.string.local_config_advanced) { openEditor("home/.config/opencode/android-settings.json") }
                                                Action(R.string.oc_project_brief) { openEditor(device.briefPath()) }
                                                Note(R.string.oc_project_brief_note)
                                                Action(R.string.local_settings_global_agents) { openEditor("home/.config/opencode/AGENTS.md") }
                                                Action(R.string.local_settings_project_agents) { openEditor("projects/$project/AGENTS.md") }
                                                Note(R.string.local_config_catalog_note)
                                                SettingsToggleRow(title=getString(R.string.archive_web),checked=researchEnabled,onCheckedChange={researchEnabled=it;research.enabled=it})
                                                if (researchEnabled) SettingsToggleRow(title="Wikipedia · English",checked=english,onCheckedChange={english=it;research.language=if(it)"en" else "pt"})
                                                Note(R.string.archive_web_note)
                                                Note(R.string.research_terms)
                                                var brave by remember { mutableStateOf("") }
                                                var configured by remember { mutableStateOf(research.configured()) }
                                                if(configured) Action(R.string.research_clear) { research.saveKey("");configured=false }
                                                else {
                                                    OpenCodeTextField(brave,{ brave=it.take(256).filter { ch -> ch.code in 33..126 } },
                                                        label=getString(R.string.oc_brave_label),singleLine=true,
                                                        keyboardOptions=androidx.compose.foundation.text.KeyboardOptions(keyboardType=androidx.compose.ui.text.input.KeyboardType.Password),
                                                        visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                                        modifier=Modifier.fillMaxWidth().padding(16.dp))
                                                    if(brave.isNotBlank()) Action(R.string.research_save) { research.saveKey(brave);brave="";configured=research.configured() }
                                                }
                                            }
                                        }
                                        0 -> {
                                            SettingsRow(title = getString(R.string.local_settings_all_files), symbol = null, value = getString(if (storageGranted) R.string.local_settings_granted else R.string.local_settings_denied))
                                            Note(R.string.local_settings_all_files_note)
                                            Action(R.string.local_settings_grant_storage) {
                                                if (android.os.Build.VERSION.SDK_INT >= 30) LocalAccessSettings.openAllFilesSettings(this@LocalSettingsActivity)
                                                else storage.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                            }
                                            Action(R.string.local_settings_app_permissions) { launchSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
                                            if (android.os.Build.VERSION.SDK_INT >= 33) Action(R.string.local_settings_notifications) { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
                                            Action(R.string.local_settings_diagnose) { operation {
                                                val result = ManualShell.run("id; printf '\\n'; ls -ld /storage/emulated/0 /storage/emulated/0/Download; printf '\\n'; ls -la /storage/emulated/0/Download | head -n 25")
                                                output = "all-files=$storageGranted\n${result.text}\nexit=${result.exit}"
                                            } }
                                            Note(R.string.local_settings_saf_note)
                                            Action(R.string.local_settings_saf) { folder.launch(null) }
                                            Action(R.string.local_settings_import) { importer.launch(null) }
                                            grants.forEach { uri ->
                                                Text(uri.toString(), style = MaterialTheme.typography.bodySmall)
                                                Action(R.string.local_settings_revoke) { operation {
                                                    val flags = contentResolver.persistedUriPermissions.first { it.uri == uri }.let { (if (it.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or (if (it.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0) }
                                                    contentResolver.releasePersistableUriPermission(uri, flags); refreshAccess()
                                                } }
                                            }
                                            Note(R.string.local_settings_restart_note)
                                            Action(R.string.local_settings_restart) { operation { restart() } }
                                        }
                                        1 -> {
                                            Note(R.string.local_settings_files_note)
                                            OpenCodeTextField(runUrl, {
                                                runUrl = it.trim().take(256)
                                                artifacts = emptyList()
                                            }, label = getString(R.string.oc_run_url), modifier = Modifier.fillMaxWidth().padding(16.dp))
                                            Action(R.string.oc_lookup, !busy && runUrl.isNotEmpty()) { operation {
                                                val target = runUrl
                                                val list = GithubArtifact.list(target, GithubRunReader(device.files)::read)
                                                if (runUrl == target) {
                                                    artifacts = list
                                                    output = getString(R.string.oc_artifacts_found, list.size)
                                                }
                                            } }
                                            if (artifacts.isNotEmpty()) {
                                                Note(R.string.oc_artifact_note)
                                                var pageIndex by remember(artifacts) { mutableIntStateOf(0) }
                                                artifacts.drop(pageIndex*5).take(5).forEach { record ->
                                                    SettingsRow(title = record.name, symbol = null,
                                                        value = "#${record.id} · ${record.commit.take(8)}", onClick = {
                                                            if (!busy && selectedArtifact == null) {
                                                                selectedArtifact = record
                                                                artifactExporter.launch("artifact-${record.id}.zip")
                                                            }
                                                        })
                                                }
                                                if (pageIndex > 0) Action(R.string.oc_previous) { pageIndex-- }
                                                if ((pageIndex+1)*5 < artifacts.size) Action(R.string.oc_next) { pageIndex++ }
                                            }
                                            SelectionContainer { Text(device.files.resolve(location).path, style = MaterialTheme.typography.bodySmall) }
                                            Action(R.string.local_settings_android_files) { openDocuments() }
                                            Column {
                                                Action(R.string.local_settings_parent, !busy && location.isNotEmpty()) { operation { loadFolder(location.substringBeforeLast('/', "")) } }
                                                Action(R.string.local_settings_refresh) { operation { loadFolder(location) } }
                                            }
                                            OpenCodeTextField(name, { name = it }, label = getString(R.string.local_settings_filename), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                            Column {
                                                Action(R.string.local_settings_new_file) { operation {
                                                    val path = validName(name)
                                                    require(!device.files.resolve(path).exists()) { "O arquivo já existe" }
                                                    showEditor(path)
                                                } }
                                                Action(R.string.local_settings_new_folder) { operation { withContext(Dispatchers.IO) { device.files.createFolder(location, name) }; name = ""; loadFolder(location) } }
                                            }
                                            Action(R.string.vision_title) { startActivity(Intent(this@LocalSettingsActivity, ScreenVisionActivity::class.java)) }
                                            Text("Guarde até 50 conversas recentes em um ZIP sem criptografia. O filtro pode deixar dados pessoais. Arquivos dos projetos e credenciais de acesso não fazem parte do backup.",style=SettingsText.summary,modifier=Modifier.padding(16.dp))
                                            SettingsButtonRow(title="Exportar conversas recentes",enabled=!busy,onClick={ saveBundle.launch("OpenCode-conversas.zip") })
                                            SettingsButtonRow(title="Importar ZIP para $project",enabled=!busy,onClick={ restoreBundle.launch(arrayOf("application/zip","application/x-zip-compressed")) })
                                            Note(R.string.local_settings_export_note)
                                            Action(R.string.local_settings_sessions) { operation { sessions = LocalSessionFiles(dependency(LocalEngineClient).start()).list() } }
                                            Action(R.string.local_settings_import_json) {
                                                jsonSessionImporter.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
                                            }
                                            Action(R.string.local_settings_import_markdown) {
                                                markdownSessionImporter.launch(arrayOf("text/markdown", "text/plain", "application/octet-stream"))
                                            }
                                        }
                                        2 -> {
                                            Action(R.string.local_agents_title) { startActivity(Intent(this@LocalSettingsActivity, LocalAgentsActivity::class.java)) }
                                            Action(R.string.local_config_files) { operation { loadFolder("home/.config/opencode"); page = 1 } }
                                            Action(R.string.local_effective_config) { operation {
                                                val text = LocalEffectiveConfiguration.read(dependency(LocalEngineClient).start())
                                                document = LocalFiles.TextFile("runtime-effective.json", text, "effective"); draft = text
                                                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                                            } }
                                            Note(R.string.local_settings_agents_note)
                                            SettingsRow(title = "Idioma das respostas", symbol = "globe", value = responseLanguage, onClick = {
                                                responseLanguage = device.languages[(device.languages.indexOf(responseLanguage)+1)%device.languages.size]
                                                device.responseLanguage = responseLanguage
                                            })
                                            SettingsRow(title = getString(R.string.local_settings_project), symbol = null, value = project)
                                            OpenCodeTextField(newProject, { newProject = it }, label = getString(R.string.local_settings_project_id), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                            Action(R.string.local_settings_create_project) { operation {
                                                withContext(Dispatchers.IO) { device.project = newProject.trim() }; project = device.project; projects = withContext(Dispatchers.IO) { device.projects() }; newProject = ""
                                            } }
                                            Action(R.string.oc_project_brief) { openEditor(device.briefPath()) }
                                            Note(R.string.oc_project_brief_note)
                                            Action(R.string.local_settings_global_agents) { openEditor("home/.config/opencode/AGENTS.md") }
                                            Action(R.string.local_settings_project_agents) { openEditor("projects/$project/AGENTS.md") }
                                            Action(R.string.local_settings_config) { openEditor(device.globalConfig()) }
                                            SettingsToggleRow(title = getString(R.string.local_settings_project_config), checked = projectConfig, enabled = !busy,
                                                onCheckedChange = { if (it) confirmProjectConfig = true else { device.projectConfiguration = false; projectConfig = false } })
                                            Action(R.string.local_agents_apply) { operation { output = if (dependency(LocalEngineClient).reload()) "Configuração recarregada" else "Motor parado" } }
                                        }
                                        3 -> {
                                            ShizukuPanel(bridge)
                                            DevicePowerStatus()
                                            SettingsDivider()
                                            SettingsRow(title = getString(R.string.local_settings_root), symbol = null)
                                            Note(R.string.local_settings_root_note)
                                            Text(getString(if (rootVerified) R.string.local_settings_root_verified else R.string.local_settings_root_unverified))
                                            Action(R.string.local_settings_root_open) { LocalAccessSettings.openRootSettings(this@LocalSettingsActivity) }
                                            Action(R.string.local_settings_request_root) { operation {
                                                rootRefresh?.cancel()
                                                rootVerified = bridge.refreshRoot(manual = true)
                                                check(rootVerified) { "Não foi possível confirmar o root. Verifique a autorização no gerenciador e tente novamente." }

                                                rootChat = bridge.allowRoot
                                                output = "Verificado. Ative a opção de root no chat se quiser permitir comandos."
                                            } }
                                            SettingsToggleRow(title = getString(R.string.local_device_root_chat), checked = rootChat, enabled = rootVerified || rootChat, onCheckedChange = { rootChat = it; bridge.allowRoot = it })
                                            Text("Root no chat também permite à IA executar comandos em um Alpine separado, com acesso real de administrador. Os pacotes e a pasta /work são exclusivos desse ambiente. Use apenas com projetos confiáveis.", style = SettingsText.summary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                                            Action(R.string.oc_test_root, !busy && rootChat) {
                                                rootReceipt = ""
                                                operation {
                                                    val response = bridge.dispatch(JSONObject().put("id", java.util.UUID.randomUUID().toString())
                                                        .put("method", "tools/call").put("params", JSONObject().put("name", "root_status")
                                                            .put("arguments", JSONObject()))).getJSONObject("result")
                                                    val receipt = if (response.optBoolean("isError")) JSONObject() else
                                                        JSONObject(response.getJSONArray("content").getJSONObject(0).getString("text"))
                                                    rootReceipt = getString(when {
                                                        !bridge.allowRoot || receipt.optString("status") == "disabled" -> R.string.oc_root_off
                                                        !receipt.optBoolean("rootVerified") -> R.string.oc_root_unknown
                                                        else -> R.string.oc_root_on
                                                    })
                                                }
                                            }
                                            SettingsButtonRow(title = "Testar Linux com root", enabled = !busy && rootChat && rootVerified, onClick = {
                                                operation {
                                                    rootReceipt = ""
                                                    val response = bridge.dispatch(JSONObject().put("id", java.util.UUID.randomUUID().toString())
                                                        .put("method", "tools/call").put("params", JSONObject().put("name", "root_shell")
                                                            .put("arguments", JSONObject().put("command", RootLinux.PREFIX + RootLinux.DIAGNOSTIC))))
                                                        .getJSONObject("result")
                                                    val raw = response.getJSONArray("content").getJSONObject(0).getString("text")
                                                    rootReceipt = RootLinux.describe(raw)
                                                }
                                            })
                                            if (rootReceipt.isNotEmpty() && rootChat) {
                                                Text(rootReceipt, style = SettingsText.summary,
                                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                                            }
                                            SettingsDivider()
                                            SettingsButtonRow(title = if (advancedAdb) "Ocultar ADB avançado" else "ADB avançado · pareamento por Wi-Fi", onClick = { advancedAdb = !advancedAdb })
                                            if (advancedAdb) {
                                            Note(R.string.local_settings_adb_note)
                                            Action(R.string.local_settings_nearby) {
                                                if (android.os.Build.VERSION.SDK_INT >= 37) nearby.launch(ai.opencode.server.LocalNetworkPermission.PERMISSION)
                                                else status = getString(R.string.local_settings_granted)
                                            }
                                            Action(R.string.local_settings_wireless) { launchSettings(Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"), Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                                            SettingsRow(title = getString(if (connected) R.string.local_settings_adb_connected else R.string.local_settings_adb_disconnected), symbol = null)
                                            SettingsToggleRow(title = getString(R.string.local_device_adb_chat), checked = adbChat, onCheckedChange = { adbChat = it; bridge.allowAdb = it; if (!it) { adbRootChat = false; adbProof = -1 } })
                                            Action(R.string.local_device_battery) { launchSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                                            Note(R.string.local_device_persistence)
                                            Action(R.string.app_local_discover) { operation { discovery.start(); lifecycleScope.launch { delay(10000); discovery.stop() } } }
                                            OpenCodeTextField(pairPort, { pairPort = it }, label = getString(R.string.local_settings_pair_port), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                            OpenCodeTextField(code, { code = it }, label = getString(R.string.app_local_pair_code), visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                            Action(R.string.app_local_pair) { val pairingCode = code; code = ""; operation { connected = false; check(adb.pair(pairPort.toInt(), pairingCode)) { "Pareamento recusado; confira porta e código" } } }
                                            OpenCodeTextField(connectPort, { connectPort = it }, label = getString(R.string.local_settings_connect_port), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                            Column {
                                                Action(R.string.app_local_connect) { operation { check(adb.connect(connectPort.toInt())) { "Conexão ADB recusada" }; connected = true; retainAdb(); output = adb.identity() } }
                                                Action(R.string.app_local_disconnect) { stopService(Intent(this@LocalSettingsActivity, LocalDeviceService::class.java)); adb.disconnect(); connected = false }
                                            }
                                            OpenCodeTextField(command, { command = it }, label = getString(R.string.app_local_command), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                            if (manualTask!=null) SettingsButtonRow(title=getString(R.string.local_settings_cancel),onClick={manualTask?.cancel()})
                                            Action(R.string.app_local_adb_execute, !busy && connected) { val submitted = command; operation(manual=true) { try { output = adb.shell(submitted).takeLast(65536) } catch (e: Exception) { connected = adb.connected; throw e } } }
                                            HorizontalDivider()
                                            Note(R.string.providers_adb_note)
                                            Action(R.string.providers_adb_root, connected && !busy) {
                                                operation {
                                                    adbProof = -1
                                                    adbProof = adb.verifyRoot()
                                                    // A verificação não concede acesso ao chat.
                                                    adbRootChat = bridge.allowAdbRoot
                                                    output = "ADB · UID 0"
                                                }
                                            }
                                            SettingsToggleRow(title = getString(R.string.providers_adb_grant), checked = adbRootChat,
                                                enabled = adbRootChat || (connected && adbChat && adbProof == adb.generation),
                                                onCheckedChange = { enabled ->
                                                    if (!enabled || (adb.connected && adbProof == adb.generation && bridge.allowAdb)) {
                                                        adbRootChat = enabled
                                                        bridge.allowAdbRoot = enabled
                                                    }
                                                })
                                            SettingsDivider()
                                            Action(R.string.local_settings_root_command, !busy && rootVerified) { val submitted = command; operation(manual=true) { val result = ManualShell.run(submitted, root = true); output = result.text + "\nexit=${result.exit}" } }
                                            }
                                            Action(R.string.vision_overview, !busy) {
                                                val report = DeviceCommand.overview(this@LocalSettingsActivity)
                                                output = getString(R.string.vision_resources, report.optLong("ramAvailableMiB"),
                                                    report.optLong("ramTotalMiB"),report.optLong("storageFreeMiB"),
                                                    report.optString("budget"),report.optString("batteryPercent","–"))
                                            }
                                            Action(R.string.vision_revoke) {
                                                bridge.allowShizuku = false
                                                bridge.allowAdb = false
                                                bridge.allowRoot = false
                                                adbChat = false
                                                adbRootChat = false
                                                rootChat = false
                                                rootVerified = false
                                                adbProof = -1
                                                dependency(ScreenVision).stop()
                                                status = getString(R.string.vision_revoked)
                                            }

                                        }
                                        4 -> {
                                            SelectionContainer { Text("UID=${android.os.Process.myUid()}\n${device.files.root.path}\nproject=$project\nengine PID=${dependency(LocalEngineClient).pid() ?: "—"}", fontFamily = FontFamily.Monospace) }
                                            Action(R.string.local_codex_test) {
                                                codexReport = ""
                                                operation { codexReport = dependency(LocalEngineClient).testCodex() }
                                            }
                                            if (codexReport.isNotBlank()) Text(codexReport, style = SettingsText.summary, modifier = Modifier.padding(16.dp))
                                            Action(R.string.local_engine_diagnostics) {
                                                output = EngineDiagnostics(this@LocalSettingsActivity).read()
                                                    .ifBlank { getString(R.string.local_engine_diagnostics_empty) }
                                            }
                                            Action(R.string.local_warp_title) { page = 6 }
                                            Note(R.string.local_warp_priority)
                                            Note(R.string.app_local_proxy_note)
                                            OpenCodeTextField(proxy, { proxy = it }, label = getString(R.string.app_local_proxy), visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                                            Action(R.string.app_local_proxy_apply) { val submitted = proxy; operation {
                                                withContext(Dispatchers.IO) { runCatching { LocalNetworkSettings.setProxy(submitted) }.getOrElse { throw IllegalArgumentException("Proxy inválido. Use uma URL HTTP(S) com porta explícita.") } }
                                                proxy = ""; restart()
                                            } }
                                            Note(R.string.local_settings_restart_note)
                                            Action(R.string.local_settings_restart) { operation { restart() } }
                                            Action(R.string.app_local_engine_stop) { operation { dependency(LocalEngineClient).stop(); stopService(Intent(this@LocalSettingsActivity, LocalEngineService::class.java)) } }
                                        }
                                        5 -> {
                                            SettingsToggleRow(title = getString(R.string.local_low_memory), checked = lowMemory, onCheckedChange = { lowMemory = it; LocalPerformance(this@LocalSettingsActivity).lowMemory = it; operation { withContext(Dispatchers.IO) { MemoryBudget.refresh(applicationContext) } } })
                                            Note(R.string.local_low_memory_note)
                                            val resourceLevel by MemoryBudget.level.collectAsState()
                                            val label = when (resourceLevel) {
                                                ResourceLevel.Economy -> R.string.oc_budget_economy
                                                ResourceLevel.Balanced -> R.string.oc_budget_balanced
                                                ResourceLevel.Wide -> R.string.oc_budget_wide
                                                ResourceLevel.Critical -> R.string.oc_budget_critical
                                            }
                                            SettingsRow(title = getString(R.string.oc_budget_title), symbol = null,
                                                value = getString(label), showsChevron = false)
                                            SettingsRow(title = getString(R.string.oc_budget_details), symbol = null,
                                                value = getString(R.string.oc_budget_bounds, resourceLevel.cacheMiB, resourceLevel.codeKiB),
                                                showsChevron = false)
                                            Action(R.string.local_settings_restart) { operation { restart() } }
                                            val monitor=ForegroundMemoryMonitor
                                            val tracking by monitor.running.collectAsState()
                                            val history by monitor.history.collectAsState()
                                            SettingsToggleRow(title = getString(R.string.local_memory_monitor), checked = tracking,
                                                onCheckedChange = { monitor.enable(applicationContext,it) })
                                            Note(R.string.local_memory_window)
                                            history.points.lastOrNull()?.let { point ->
                                                fun memorySize(value:Long?)=value?.let { String.format("%.1f MiB",it/1024.0) } ?: "—"
                                                val comparable=history.points.filter { it.comparable }
                                                val peak=comparable.maxOfOrNull { it.pss!! }
                                                SettingsRow(title=getString(R.string.local_memory_total,point.measured,point.observed),symbol=null,
                                                    value=memorySize(point.pss),showsChevron=false)
                                                SettingsRow(title=getString(R.string.local_settings_engine),symbol=null,value=memorySize(point.engine),showsChevron=false)
                                                SettingsRow(title=getString(R.string.local_memory_peak,comparable.size),symbol=null,value=memorySize(peak),showsChevron=false)
                                                val p95 = history.p95KiB()
                                                SettingsRow(title=getString(R.string.oc_memory_p95),symbol=null,
                                                    value=if (p95 == null) getString(R.string.oc_memory_collecting) else memorySize(p95),
                                                    showsChevron=false)
                                                androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(88.dp).padding(12.dp)) {
                                                    val points=history.points.takeLast(60)
                                                    val top=maxOf(300L*1024L,peak ?: 0L)
                                                    val step=size.width/60f
                                                    points.forEachIndexed { i,reading ->
                                                        if(reading.comparable) {
                                                            val amount=reading.pss!!
                                                            val height=size.height*amount.toFloat()/top
                                                            drawRect(if(amount>300L*1024) androidx.compose.ui.graphics.Color(0xFFE18748)
                                                                else androidx.compose.ui.graphics.Color(0xFF368B83),
                                                                androidx.compose.ui.geometry.Offset(step*i,size.height-height),
                                                                androidx.compose.ui.geometry.Size(step*.82f,height))
                                                        }
                                                    }
                                                }
                                                var details by remember { mutableStateOf(false) }
                                                SettingsButtonRow(title=getString(R.string.local_memory_details),onClick={details=!details})
                                                if(details) SelectionContainer { Text(history.details,style=SettingsText.summary,modifier=Modifier.padding(12.dp)) }
                                                SettingsButtonRow(title=getString(R.string.oc_memory_export), onClick={
                                                    sampleExporter.launch("OpenCode-PSS-" + System.currentTimeMillis() + ".csv")
                                                })
                                                SettingsButtonRow(title=getString(R.string.local_memory_clear),onClick={monitor.clear()})
                                            }
                                            Action(R.string.local_memory_cleanup) { operation { withContext(Dispatchers.IO) { LocalPerformance(this@LocalSettingsActivity).cleanup() }; output = getString(R.string.local_memory_cleaned) } }
                                            Note(R.string.local_memory_note)
                                            Action(R.string.local_memory_measure) { operation {
                                                monitor.measure(applicationContext)
                                            } }
                                            Action(R.string.app_local_engine_stop) { operation { dependency(LocalEngineClient).stop(); stopService(Intent(this@LocalSettingsActivity, LocalEngineService::class.java)) } }
                                        }
                                        6 -> {
                                            val phaseLabel = when (warpState.phase) {
                                                LocalWarpManager.Phase.Off -> R.string.local_warp_off
                                                LocalWarpManager.Phase.Registering -> R.string.local_warp_registering
                                                LocalWarpManager.Phase.Connecting -> R.string.local_warp_connecting
                                                LocalWarpManager.Phase.Connected -> R.string.local_warp_connected
                                                LocalWarpManager.Phase.Rotating -> R.string.local_warp_rotating
                                                LocalWarpManager.Phase.Waiting -> R.string.local_warp_waiting
                                                LocalWarpManager.Phase.Failed -> R.string.local_warp_failed
                                            }
                                            SettingsRow(title = getString(phaseLabel), symbol = null,
                                                value = listOf(warpState.ip, warpState.detail.takeIf { warpState.phase == LocalWarpManager.Phase.Waiting }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · "))
                                            if (LocalNetworkSettings.warpEnabled()) {
                                                Action(R.string.local_warp_recheck, !busy && warpReady && warpState.phase !in setOf(LocalWarpManager.Phase.Registering,LocalWarpManager.Phase.Connecting,LocalWarpManager.Phase.Rotating)) {
                                                    operation { warp.verifyNow() }
                                                }
                                            }
                                            Action(R.string.local_warp_connect, !busy && warpReady) {
                                                if (!LocalNetworkSettings.warpTermsAccepted() && !warp.hasProfile()) warpTerms = true
                                                else operation { warp.enable(); restart() }
                                            }
                                            Action(R.string.local_warp_import, !busy && warpReady) { warpImporter.launch(arrayOf("*/*")) }
                                            Action(R.string.local_warp_rotate, !busy && warpReady && LocalNetworkSettings.warpEnabled()) { operation { warp.rotate() } }
                                            Action(R.string.local_warp_disable, !busy && warpReady) { operation { warp.disable(); restart() } }
                                            SettingsToggleRow(title = getString(R.string.local_warp_auto), checked = warpAuto, onCheckedChange = { value -> LocalNetworkSettings.setWarpAuto(value); warpAuto = value }, enabled = !busy && warpReady)
                                            Note(R.string.local_warp_auto_note)
                                            Note(R.string.local_warp_description)
                                            Action(R.string.local_warp_terms_link) { launchSettings(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.cloudflare.com/application/terms/"))) }
                                            Note(R.string.local_settings_restart_note)
                                        }
                                    }
                                    if (output.isNotEmpty()) SelectionContainer { Text(output.takeLast(16384), style = SettingsText.summary, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(16.dp)) }
                                }
                            }
                            if (page == 7) {
                                item {
                                    OpenCodeTextField(filterModels, { filterModels = it }, singleLine = true,
                                        label = getString(R.string.local_config_models), supportingText = if (loadedAt.isEmpty()) null else "${matches.size} / ${models.size} · $loadedAt",
                                        modifier = Modifier.fillMaxWidth().padding(16.dp))
                                }
                                if (matches.isEmpty() && catalog.isNotEmpty()) item { Note(R.string.oc_no_model) }
                                items(matches, key = { "model:${it.id}" }, contentType = { "model" }) { model ->
                                    val selected = model.id == defaultModel
                                    SettingsSection {
                                        SettingsRow(title = model.name, symbol = if (selected) "checkmark" else null,
                                            tint = SettingsTint.Green,
                                            value = listOfNotNull(model.id, model.catalogStatus.takeUnless { it == "active" },
                                                getString(R.string.oc_inactive).takeUnless { model.catalogEnabled },
                                                model.inputs.takeIf { it.isNotEmpty() }?.joinToString(" / ")).joinToString(" · "),
                                            badge = model.contextLimit?.let { if (it >= 1000) "${it / 1000}k" else it.toString() },
                                            onClick = if (busy) null else { {
                                                defaultModel = model.id
                                                status = getString(R.string.oc_model_picked, model.name)
                                                lifecycleScope.launch { listState.scrollToItem(0) }
                                            } })
                                    }
                                }
                            }
                            if (page == 2) {
                                items(projects, key = { "project:$it" }) { id ->
                                    SettingsSection {
                                        SettingsRow(title = id, symbol = null, value = if (project == id) "✓" else null, onClick = if (busy) null else { { operation { withContext(Dispatchers.IO) { device.project = id }; project = id } } })
                                    }
                                }
                            }
                            if (page == 1) {
                                items(entries, key = { "file:" + it.relative }) { entry ->
                                    SettingsSection {
                                        SettingsRow(title = entry.name, symbol = null, value = if (entry.directory) "▸" else "${entry.bytes} bytes", onClick = if (busy) null else { { if (entry.directory) operation { loadFolder(entry.relative) } else openEditor(entry.relative) } })
                                    }
                                }
                                items(sessions, key = { "session:" + it.id }) { session ->
                                    Column {
                                        Text(session.title)
                                        Action(R.string.local_settings_export_session, !busy && pendingExport == null) { operation {
                                            pendingExport = LocalSessionFiles(dependency(LocalEngineClient).start()).export(session.id, cacheDir)
                                            exporter.launch("${session.id}.json")
                                        } }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
        if (warpTerms) OpenCodeAlertDialog(onDismissRequest = { warpTerms = false },
            title = { Text(getString(R.string.local_warp_terms_title)) },
            text = { Text(getString(R.string.local_warp_terms_note)) },
            confirmButton = { TextButton(onClick = {
                warpTerms = false; LocalNetworkSettings.acceptWarpTerms()
                operation { warp.enable(); restart() }
            }) { Text(getString(R.string.local_warp_terms_accept)) } },
            dismissButton = { TextButton(onClick = { warpTerms = false }) { Text(getString(R.string.local_settings_cancel)) } })
        trustRequest?.let { request ->
            OpenCodeAlertDialog(onDismissRequest = { trustRequest = null },
                title = { Text(getString(if (request.changed) R.string.local_adb_key_changed else R.string.local_adb_key_title)) },
                text = { SelectionContainer { Text(getString(R.string.local_adb_key_note, request.port, request.fingerprint.chunked(2).joinToString(":"))) } },
                confirmButton = { TextButton(onClick = {
                    trustRequest = null
                    operation { check(adb.approveAndConnect(request)) { "Conexão ADB recusada" }; connected = true; retainAdb(); output = adb.identity() }
                }) { Text(getString(R.string.local_adb_trust)) } },
                dismissButton = { TextButton(onClick = { trustRequest = null; adb.disconnect() }) { Text(getString(R.string.local_settings_cancel)) } })
        }
        editorReload?.let { action -> OpenCodeAlertDialog(onDismissRequest = { editorReload = null }, text = { Text(getString(R.string.local_restore_confirm)) },
            confirmButton = { TextButton(onClick = { editorReload = null; operation {
                val current = document ?: return@operation
                if (current.relative == "runtime-effective.json") {
                    val text = LocalEffectiveConfiguration.read(dependency(LocalEngineClient).start()); document = current.copy(text = text); draft = text
                } else {
                    val loaded = withContext(Dispatchers.IO) { if (action == "restore") device.files.restore(current.relative) else device.files.read(current.relative) }
                    document = loaded; draft = loaded.text
                }
            } }) { Text(getString(if (action == "restore") R.string.local_restore else R.string.local_reload)) } },
            dismissButton = { TextButton(onClick = { editorReload = null }) { Text(getString(R.string.local_settings_cancel)) } }) }
        if (discard) OpenCodeAlertDialog(onDismissRequest = { discard = false }, text = { Note(R.string.local_settings_unsaved) },
            confirmButton = { TextButton(onClick = { closeEditor() }) { Text(getString(R.string.local_settings_discard)) } }, dismissButton = { TextButton(onClick = { discard = false }) { Text(getString(R.string.local_settings_cancel)) } })
        if (confirmProjectConfig) OpenCodeAlertDialog(onDismissRequest = { confirmProjectConfig = false }, text = { Note(R.string.local_settings_project_warning) },
            confirmButton = { TextButton(onClick = { device.projectConfiguration = true; projectConfig = true; confirmProjectConfig = false }) { Text(getString(R.string.local_settings_enable)) } }, dismissButton = { TextButton(onClick = { confirmProjectConfig = false }) { Text(getString(R.string.local_settings_cancel)) } })
    }
    override fun onDestroy() {
        discovery.stop(); pendingExport?.delete(); pendingExport = null
        super.onDestroy()
    }
}
