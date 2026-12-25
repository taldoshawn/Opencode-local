package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.ui.*
import ai.opencode.feature.settings.*
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*

class LocalAgentsActivity : ComponentActivity() {
    private val device by lazy { LocalDeviceSettings(this) }
    private val files by lazy { LocalAgentFiles(device.files) }
    private var agents by mutableStateOf<List<LocalAgentFiles.Agent>>(emptyList())
    private var editing by mutableStateOf<LocalAgentFiles.Agent?>(null)
    private var error by mutableStateOf("")
    private var notice by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var deleting by mutableStateOf<LocalAgentFiles.Agent?>(null)
    private val roles = mapOf(
        "android-investigator" to R.string.local_role_investigator,
        "android-programmer" to R.string.local_role_programmer,
        "android-tester" to R.string.local_role_tester,
        "android-optimizer" to R.string.local_role_optimizer,
        "android-review" to R.string.local_role_review,
    )
    private var modelFile by mutableStateOf<LocalFiles.TextFile?>(null)
    private var models by mutableStateOf<Map<String, String>>(emptyMap())
    private val promptRoles = linkedMapOf(LocalAgentFiles.COORDINATOR_ROLE to R.string.local_role_orchestrator).apply { putAll(roles) }
    private var promptEditing by mutableStateOf<LocalAgentFiles.PromptEdit?>(null)
    private var promptDraft by mutableStateOf("")

    private fun editPrompt(role: String) = operation {
        val edit = withContext(Dispatchers.IO) { files.readBuiltInPrompt(role) }
        promptDraft = edit.document.text
        promptEditing = edit
    }

    private fun savePrompt(edit: LocalAgentFiles.PromptEdit) = operation {
        val text = promptDraft
        withContext(Dispatchers.IO) { files.saveBuiltInPrompt(edit, text) }
        promptEditing = null
        promptDraft = ""
        val reloaded = try { dependency(LocalEngineClient).reload() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
        notice = getString(if (reloaded) R.string.local_builtin_prompt_applied else R.string.local_builtin_prompt_saved)
    }

    private fun openInstructions(path: String) {
        startActivity(Intent(this, LocalSettingsActivity::class.java).putExtra("editPath", path))
    }

    private fun editModels() = operation {
        val document = withContext(Dispatchers.IO) { device.files.read(files.modelsPath) }
        val values = org.json.JSONObject(document.text.ifBlank { "{}" })
        models = roles.keys.associateWith { values.optString(it) }
        modelFile = document
    }

    private fun saveModels(document: LocalFiles.TextFile) = operation {
        val values = org.json.JSONObject(document.text.ifBlank { "{}" })
        for ((role, input) in models) {
            val value = input.trim()
            require(value.isEmpty() || value.matches(files.modelID)) { getString(R.string.local_role_help) }
            if (value.isEmpty()) values.remove(role) else values.put(role, value)
        }
        val json = values.toString(2)
        require(json.toByteArray().size <= 16384) { getString(R.string.local_role_help) }
        withContext(Dispatchers.IO) { device.files.save(document, json) }
        modelFile = null
        dependency(LocalEngineClient).reload()
    }

    private val templates=listOf(
        Triple("arquiteto","Arquitetura","Mapeie os módulos envolvidos, limites e dependências. Proponha etapas pequenas com critérios de aceitação e reversão. Não altere arquivos."),
        Triple("implementador","Implementação","Leia a implementação e os testes antes da menor mudança possível. Preserve as edições locais, confira o diff e verifique o resultado."),
        Triple("diagnostico","Depuração","Reproduza o sintoma em ambiente autorizado. Separe evidência de hipótese. Pare diante de permissões negadas e retorne a causa mais provável e uma prova."),
        Triple("pesquisa","Pesquisa","Compare a pergunta com os documentos disponíveis. Cite os arquivos ou fontes consultadas. Aponte incertezas. Não altere o projeto."),
        Triple("navegador","Navegador","Confira a página corrente e as permissões. Inspecione DOM, console, painel issues e imagem visível. Preserve o estado sem recarregar ou fechar a página."),
        Triple("qualidade","Qualidade","Teste o fluxo principal, erros e regressões. Registre os passos, resultados esperados e observados. Liste o que ficou sem validação.")
    )
    private fun operation(action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = ""; notice = ""
        lifecycleScope.launch { try { action(); refresh() } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message.orEmpty().take(500) } finally { busy = false } }
    }
    private suspend fun refresh() { agents = withContext(Dispatchers.IO) { files.listMetadata() } }
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(); super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (intent.getBooleanExtra("create", false)) editing = LocalAgentFiles.Agent("", "", "", "", "[]", "")
        operation { }
        setContent { OpenCodeAppTheme { Content() } }
    }
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun Content() {
        val list = rememberLazyListState(); val scroll = rememberOpenCodeLargeTopBarScrollBehavior(list)
        fun back() {
            if (busy) return
            if (promptEditing != null) { promptEditing = null; promptDraft = "" }
            else if (modelFile != null) modelFile = null
            else if (editing != null) editing = null
            else finish()
        }
        BackHandler { back() }
        MaterialTheme(typography = SettingsText.typography) {
            Scaffold(containerColor = OpenCodeTheme.colors.groupedCanvas, modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
                topBar = { OpenCodeLargeTopBar(title = getString(R.string.local_agents_title), scrollBehavior = scroll, navigation = { OpenCodeTopBarBackButton(onClick = { back() }) }, containerColor = OpenCodeTheme.colors.groupedCanvas) }) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
                    LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                        if (busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        if (error.isNotEmpty()) item { Text(error, Modifier.padding(24.dp)) }
                        if (notice.isNotEmpty()) item { Text(notice, Modifier.padding(24.dp)) }
                        val agent = editing
                        val document = modelFile
                        val prompt = promptEditing
                        if (prompt != null) {
                            item { SettingsSection(description = getString(R.string.local_builtin_prompt_help)) {
                                Text(getString(promptRoles.getValue(prompt.role)), modifier = Modifier.padding(16.dp))
                                OpenCodeTextField(value = prompt.base, onValueChange = {}, readOnly = true,
                                    label = getString(R.string.local_builtin_prompt_base), minLines = 4, maxLines = 12,
                                    modifier = Modifier.fillMaxWidth().padding(16.dp))
                            } }
                            item { SettingsSection(description = getString(R.string.local_builtin_prompt_storage)) {
                                OpenCodeTextField(value = promptDraft, onValueChange = { if (!busy) promptDraft = it },
                                    label = getString(R.string.local_builtin_prompt_extra), enabled = !busy, minLines = 5, maxLines = 14,
                                    modifier = Modifier.fillMaxWidth().padding(16.dp))
                                SettingsButtonRow(title = getString(R.string.local_settings_save), enabled = !busy,
                                    onClick = { savePrompt(prompt) })
                                SettingsButtonRow(title = getString(R.string.local_builtin_prompt_reset),
                                    enabled = !busy && promptDraft.isNotEmpty(), onClick = { promptDraft = "" })
                            } }
                        } else if (document != null) {
                            item { SettingsSection(description = getString(R.string.local_role_help)) {
                                for ((role, label) in roles) {
                                    Field(label, models[role].orEmpty()) { value ->
                                        if (!busy) models = models + (role to value)
                                    }
                                }
                                SettingsButtonRow(title = getString(R.string.local_settings_save), enabled = !busy,
                                    onClick = { saveModels(document) })
                            } }
                        } else if (agent == null) {
                            item { SettingsSection(description = getString(R.string.local_agents_note)) {
                                SettingsButtonRow(title = getString(R.string.local_agents_new), enabled = !busy, onClick = { editing = LocalAgentFiles.Agent("", "", "", "", "[]", "") })
                                SettingsButtonRow(title = getString(R.string.local_reload), enabled = !busy, onClick = { operation { } })
                                SettingsButtonRow(title = getString(R.string.local_role_models), enabled = !busy, onClick = ::editModels)
                                SettingsButtonRow(title = getString(R.string.local_agents_apply), enabled = !busy, onClick = { operation { dependency(LocalEngineClient).reload(); startActivity(Intent(this@LocalAgentsActivity, ai.opencode.app.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)); finish() } })
                            } }
                            item { SettingsSection(description = getString(R.string.local_builtin_prompt_help)) {
                                Text(getString(R.string.local_builtin_prompts), modifier = Modifier.padding(16.dp))
                                for ((role, label) in promptRoles) {
                                    val available = role == LocalAgentFiles.COORDINATOR_ROLE || agents.none { it.name.trim().equals(role, ignoreCase = true) }
                                    SettingsButtonRow(title = getString(label), enabled = !busy && available, onClick = { editPrompt(role) })
                                }
                                SettingsButtonRow(title = getString(R.string.local_settings_global_agents), enabled = !busy,
                                    onClick = { openInstructions("home/.config/opencode/AGENTS.md") })
                                SettingsButtonRow(title = getString(R.string.local_settings_project_agents) + " · " + device.project,
                                    enabled = !busy, onClick = { openInstructions("projects/${device.project}/AGENTS.md") })
                            } }
                            item {
                                var expanded by remember { mutableStateOf(false) }
                                SettingsSection(description="O revisor android-review já está disponível. Revise cada perfil antes de salvar.") {
                                    SettingsButtonRow(title="Modelos de subagente",enabled=!busy,onClick={expanded=!expanded})
                                    if(expanded) for((name,label,body) in templates) {
                                        val id="android-"+name
                                        SettingsButtonRow(title=label,enabled=!busy && agents.none {it.name==id},onClick={
                                            val rules="""[{"action":"*","resource":"*","effect":"ask"},{"action":"read","resource":"*.env*","effect":"deny"}]"""
                                            editing=LocalAgentFiles.Agent("",id,label,"",rules,
                                                body+" Trabalhe apenas no chat designado e relate as verificações reais.",LocalAgentFiles.Mode.Subagent)
                                        })
                                    }
                                }
                            }
                            items(agents, key = { it.file }) { item -> SettingsSection {
                                SettingsRow(title = item.name, symbol = null, value = item.description, onClick = { operation { editing = withContext(Dispatchers.IO) { files.read(item.file) } } })
                                SettingsButtonRow(title = getString(R.string.local_agents_duplicate), enabled = !busy, onClick = { operation { editing = withContext(Dispatchers.IO) { files.duplicate(item) } } })
                                SettingsButtonRow(title = getString(R.string.local_agents_up), enabled = !busy, onClick = { operation { withContext(Dispatchers.IO) { files.move(item, -1); saveOrder() } } })
                                SettingsButtonRow(title = getString(R.string.local_agents_down), enabled = !busy, onClick = { operation { withContext(Dispatchers.IO) { files.move(item, 1); saveOrder() } } })
                                SettingsButtonRow(title = getString(R.string.local_agents_delete), enabled = !busy, onClick = { deleting = item })
                            } }
                        } else {
                            item { SettingsSection {
                                Field(R.string.local_agents_name, agent.name) { editing = agent.copy(name = it) }
                                Field(R.string.local_agents_description, agent.description) { editing = agent.copy(description = it) }
                                Field(R.string.local_config_default_model, agent.model) { editing = agent.copy(model = it) }
                                var showModes by remember { mutableStateOf(false) }
                                Box {
                                    SettingsRow(
                                        title = getString(R.string.local_agents_mode),
                                        symbol = null,
                                        value = getString(agent.mode.label()),
                                        onClick = { showModes = true },
                                    )
                                    DropdownMenu(expanded = showModes, onDismissRequest = { showModes = false }) {
                                        LocalAgentFiles.Mode.entries.forEach { mode ->
                                            DropdownMenuItem(text = { Text(getString(mode.label())) }, onClick = {
                                                editing = agent.copy(mode = mode)
                                                showModes = false
                                            })
                                        }
                                    }
                                }
                                Field(R.string.local_agents_permissions, agent.permissions) { editing = agent.copy(permissions = it) }
                                Field(R.string.local_agents_instructions, agent.instructions) { editing = agent.copy(instructions = it) }
                                SettingsButtonRow(title = getString(R.string.local_settings_save), enabled = !busy, onClick = { operation { editing = withContext(Dispatchers.IO) { files.save(agent).also { saveOrder() } }; dependency(LocalEngineClient).reload() } })
                                SettingsButtonRow(title = getString(R.string.local_agents_markdown), enabled = !busy && agent.file.isNotEmpty(), onClick = { startActivity(Intent(this@LocalAgentsActivity, LocalSettingsActivity::class.java).putExtra("editPath", agent.file)) })
                            } }
                        }
                    }
                }
            }
        }
        deleting?.let { item -> OpenCodeAlertDialog(onDismissRequest = { deleting = null }, title = { Text(getString(R.string.local_agents_delete)) }, text = { Text(item.name) }, confirmButton = { TextButton(onClick = { deleting = null; operation { withContext(Dispatchers.IO) { files.delete(item); saveOrder() }; dependency(LocalEngineClient).reload() } }) { Text(getString(R.string.local_agents_delete)) } }, dismissButton = { TextButton(onClick = { deleting = null }) { Text(getString(R.string.local_settings_cancel)) } }) }
    }
    private fun LocalAgentFiles.Mode.label() = when (this) {
        LocalAgentFiles.Mode.Primary -> R.string.local_agents_mode_primary
        LocalAgentFiles.Mode.Subagent -> R.string.local_agents_mode_subagent
        LocalAgentFiles.Mode.All -> R.string.local_agents_mode_all
    }

    private fun saveOrder() { ai.opencode.core.sharing.shared(ai.opencode.server.model.LocalAgentOrdering.order).set(files.listMetadata().map { it.name }) }
    @Composable private fun Field(label: Int, value: String, change: (String) -> Unit) {
        OpenCodeTextField(value = value, onValueChange = change, label = getString(label), modifier = Modifier.fillMaxWidth().padding(16.dp))
    }
}
