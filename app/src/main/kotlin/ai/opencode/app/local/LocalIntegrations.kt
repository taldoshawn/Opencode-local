package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.strings.localized
import androidx.compose.ui.res.stringResource

import ai.opencode.core.ui.*
import ai.opencode.feature.settings.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

internal class LocalIntegrations(private val files: LocalFiles) {
    private val path = "home/.config/opencode/opencode.json"
    fun read(): JSONObject = files.read(path).text.let { if(it.isBlank()) JSONObject() else JSONObject(it) }
    private fun update(block: (JSONObject) -> Unit) {
        require(!files.resolve("home/.config/opencode/opencode.jsonc").exists()) { localized(R.string.local_ui_jsonc_edit_first) }
        val document = files.read(path)
        val value = if(document.text.isBlank()) JSONObject() else JSONObject(document.text)
        block(value)
        files.save(document,value.toString(2))
    }
    fun remote(name: String, url: String, token: String) {
        require(name.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) && name!="android_device")
        if (name.equals("github",true)) require(name == "github" && url.trimEnd('/') in setOf("https://api.githubcopilot.com/mcp/x/all", "https://api.githubcopilot.com/mcp"))
        val uri=URI(url)
        require(uri.scheme=="https" && !uri.host.isNullOrBlank() && uri.userInfo==null && uri.fragment==null)
        require(token.none { it=='\r' || it=='\n' })
        update { config ->
            require(!config.has("mcp") || config.optJSONObject("mcp")!=null)
            val mcp=config.optJSONObject("mcp") ?: JSONObject()
            require(!mcp.has("servers") || mcp.optJSONObject("servers")!=null)
            val servers=mcp.optJSONObject("servers") ?: JSONObject()
            val existing = servers.optJSONObject(name)
            val github = name == "github" && url.trimEnd('/') in setOf("https://api.githubcopilot.com/mcp/x/all", "https://api.githubcopilot.com/mcp")
            if (github) require(token.matches(Regex("[a-zA-Z0-9_.-]+")))
            if (github && existing != null && existing.optString("type") == "remote" &&
                existing.optString("url").trimEnd('/') in setOf("https://api.githubcopilot.com/mcp/x/all", "https://api.githubcopilot.com/mcp")) {
                val headers = existing.optJSONObject("headers") ?: JSONObject()
                if (!headers.has("X-MCP-Toolsets")) headers.put("X-MCP-Toolsets","context,repos,issues,pull_requests,actions")
                existing.put("url", url).put("enabled", true).put("oauth", false)
                    .put("headers", headers.put("Authorization", "Bearer " + token))
                return@update
            }
            require(!servers.has(name)) { localized(R.string.local_ui_server_name_taken) }
            val server=JSONObject().put("type","remote").put("url",url)
            if(token.isNotBlank()) server.put("oauth",false).put("headers",JSONObject().put("Authorization","Bearer "+token))
            if (github) server.getJSONObject("headers").put("X-MCP-Toolsets","context,repos,issues,pull_requests,actions")
            servers.put(name,server); config.put("mcp",mcp.put("servers",servers))
        }
    }
    fun addPlugin(name: String) {
        require(name.matches(Regex("(@[a-zA-Z0-9_-]+/)?[a-zA-Z0-9_-]+(@[a-zA-Z0-9._+-]+)?")))
        update { config ->
            require(!config.has("plugins") || config.optJSONArray("plugins")!=null)
            val plugins=config.optJSONArray("plugins") ?: JSONArray()
            require((0 until plugins.length()).none { plugins.optString(it)==name }) { localized(R.string.local_ui_plugin_already) }
            plugins.put(name);config.put("plugins",plugins)
        }
    }
}

@Composable internal fun IntegrationSettings(device: LocalDeviceSettings, edit: (String) -> Unit) {
    val service=remember { LocalIntegrations(device.files) }
    val context=androidx.compose.ui.platform.LocalContext.current
    val scope=rememberCoroutineScope()
    val copy=mapOf(
        "integration_copy_1" to stringResource(R.string.integration_copy_1),
        "integration_copy_2" to stringResource(R.string.integration_copy_2),
        "integration_copy_3" to stringResource(R.string.integration_copy_3),
        "integration_copy_4" to stringResource(R.string.integration_copy_4),
        "integration_copy_5" to stringResource(R.string.integration_copy_5),
        "integration_copy_6" to stringResource(R.string.integration_copy_6),
        "integration_copy_7" to stringResource(R.string.integration_copy_7),
        "integration_copy_8" to stringResource(R.string.integration_copy_8),
        "integration_copy_9" to stringResource(R.string.integration_copy_9),
        "integration_copy_10" to stringResource(R.string.integration_copy_10),
        "integration_copy_11" to stringResource(R.string.integration_copy_11),
        "integration_copy_12" to stringResource(R.string.integration_copy_12),
        "integration_copy_13" to stringResource(R.string.integration_copy_13),
        "integration_copy_14" to stringResource(R.string.integration_copy_14),
        "integration_copy_15" to stringResource(R.string.integration_copy_15),
        "integration_copy_16" to stringResource(R.string.integration_copy_16),
        "integration_copy_17" to stringResource(R.string.integration_copy_17)
    )
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    val routingPrefs = remember { context.getSharedPreferences("local-routing", android.content.Context.MODE_PRIVATE) }
    var routing by remember { mutableStateOf(routingPrefs.getBoolean("enabled", false)) }
    var backupProvider by remember { mutableStateOf(routingPrefs.getString("fallback","").orEmpty()) }
    var backupSaved by remember { mutableStateOf(true) }
    var repository by remember { mutableStateOf("") }
    var plugin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun save(action: () -> Unit) {
        if(busy)return
        busy=true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                token=""
                message = try {
                    if(ai.opencode.core.dependencies.dependency(LocalEngineClient).reload()) copy.getValue("integration_copy_1")
                    else localized(R.string.local_ui_saved_engine_stopped)
                } catch(e: CancellationException) { throw e }
                catch(_: Exception) { localized(R.string.local_ui_saved_reload_pending) }
            }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { message=copy.getValue("integration_copy_2") }
            finally { busy=false }
        }
    }
    LazyColumn(contentPadding=PaddingValues(bottom=24.dp)) {
        item { SettingsSection(header=copy.getValue("integration_copy_3"),description=copy.getValue("integration_copy_4")) {
            SettingsButtonRow(title=copy.getValue("integration_copy_5"),enabled=!busy,onClick={name="github";url="https://api.githubcopilot.com/mcp/";token="";message=""})
            SettingsButtonRow(title=copy.getValue("integration_copy_6"),enabled=!busy,onClick={
                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse("https://github.com/settings/personal-access-tokens/new")))
            })
            SettingsRow(title=copy.getValue("integration_copy_7"),symbol=null,showsChevron=false)
            OpenCodeTextField(name,{name=it},label=copy.getValue("integration_copy_8"),modifier=Modifier.fillMaxWidth().padding(16.dp))
            OpenCodeTextField(url,{url=it},label=copy.getValue("integration_copy_9"),modifier=Modifier.fillMaxWidth().padding(16.dp))
            OpenCodeTextField(token,{token=it},label=copy.getValue("integration_copy_10"),visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth().padding(16.dp))
            SettingsRow(title=copy.getValue("integration_copy_11"),symbol=null,showsChevron=false)
            SettingsButtonRow(title=copy.getValue("integration_copy_12"),enabled=!busy&&name.isNotBlank()&&url.isNotBlank(),onClick={val n=name.trim();val u=url.trim();val t=token.trim().removePrefix("Bearer ").trim();save { service.remote(n,u,t) }})
        } }
        item { SettingsSection(header=stringResource(R.string.local_ui_auto_model_title), description=stringResource(R.string.local_ui_auto_model_desc)) {
            SettingsButtonRow(title=if (routing) stringResource(R.string.local_ui_routing_disable) else stringResource(R.string.local_ui_routing_enable),enabled=!busy,onClick={
                routing = !routing
                routingPrefs.edit().putBoolean("enabled", routing).apply()
                ai.opencode.feature.session.LocalModelRouter.enabled = routing
            })
            SettingsRow(title=stringResource(R.string.local_ui_fallback_note),symbol=null,showsChevron=false)
            OpenCodeTextField(backupProvider,{backupProvider=it;backupSaved=false},label=stringResource(R.string.local_ui_fallback_provider_label),modifier=Modifier.fillMaxWidth().padding(16.dp))
            SettingsButtonRow(title=if(backupSaved) stringResource(R.string.local_ui_provider_saved) else stringResource(R.string.local_ui_save_fallback_provider),enabled=!busy && !backupSaved && backupProvider.trim().matches(Regex("[A-Za-z0-9_.-]{0,100}")),onClick={
                routingPrefs.edit().putString("fallback", backupProvider.trim()).apply()
                ai.opencode.feature.session.LocalModelRouter.fallbackProvider = backupProvider.trim()
                backupSaved = true
            })
        } }
        item { SettingsSection(header="GitHub",description=stringResource(R.string.local_ui_github_renew_desc)) {
            OpenCodeTextField(repository,{repository=it},label=stringResource(R.string.local_ui_repo_label),modifier=Modifier.fillMaxWidth().padding(16.dp))
            SettingsButtonRow(title=stringResource(R.string.local_ui_test_repo_access),enabled=!busy && repository.isNotBlank(),onClick={
                val target = repository.trim()
                busy = true
                message = localized(R.string.local_ui_consulting_github)
                scope.launch {
                    try {
                        message = withContext(Dispatchers.IO) { GithubRunReader(device.files).checkRepository(target) }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = localized(R.string.local_ui_connection_failed_retry) }
                    finally { busy = false }
                }
            })
            if(message.isNotBlank()) SettingsRow(title=message,symbol=null,showsChevron=false)
        } }
        item { SettingsSection(header=copy.getValue("integration_copy_13"),description=copy.getValue("integration_copy_14")) {
            OpenCodeTextField(plugin,{plugin=it},label=copy.getValue("integration_copy_15"),modifier=Modifier.fillMaxWidth().padding(16.dp))
            SettingsButtonRow(title=copy.getValue("integration_copy_16"),enabled=!busy&&plugin.isNotBlank(),onClick={val p=plugin;save { service.addPlugin(p) }})
            SettingsButtonRow(title=copy.getValue("integration_copy_17"),enabled=!busy,onClick={edit(device.globalConfig())})

        } }
    }
}
