package ai.opencode.feature.session

import ai.opencode.core.sharing.*
import ai.opencode.core.dependencies.dependency
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import ai.opencode.core.store.StoreOf
import ai.opencode.core.store.observe
import ai.opencode.core.ui.*
import ai.opencode.feature.composer.ComposerAutocompleteAction
import ai.opencode.feature.session.SessionFeature.Action
import ai.opencode.feature.session.SessionFeature.State
import ai.opencode.feature.transcript.list.TranscriptJump
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.*
import androidx.compose.foundation.layout.*
import ai.opencode.core.haptics.HapticsClient
import ai.opencode.core.haptics.Haptic
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import ai.opencode.feature.transcript.MessageMarks
import java.util.UUID

object SessionTools {
    data class Local(
        val accepts:(OpenCodeServer)->Boolean,
        val vision:(String)->Unit = {},
        val visionActive: kotlinx.coroutines.flow.StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false),
        val harnessEffort: kotlinx.coroutines.flow.StateFlow<ai.opencode.server.model.HarnessEffort>,
        val setHarnessEffort: suspend (ai.opencode.server.model.HarnessEffort) -> Unit,
        val vault: ai.opencode.server.project.ProjectVault? = null,
        val setOutput: (String,android.net.Uri?) -> Unit = { _,_ -> error("Unavailable") },
        val syncFiles: (String,String) -> Int = { _,_ -> error("Unavailable") },
        val folders: () -> List<OpenCodeProject> = { emptyList() },
        val deviceFolder: (android.net.Uri) -> OpenCodeProject = { error("Not available") },
        val privateFolder: (String,String) -> OpenCodeProject = { _,_ -> error("Not available") },
        val importFolder: (android.net.Uri) -> OpenCodeProject = { error("Not available") },
        val browserHeartbeat: () -> Unit = {},
        val grants:()->Map<String,Boolean>,
        val revoke:(String)->Unit,
        val archive:(String,String,String)->Unit
    )
    @Volatile var local:Local?=null
    private val sensitive=Regex("""(?i)(?:authorization|cookie|password|passwd|secret|token|api[-_]?key|private[-_]?key|bearer|sk-[a-z0-9]|https?://[^/\s]*@)""")
    fun safeLog(text:String):String {
        val bounded=text.take(16384)
        if(bounded.contains("PRIVATE KEY",true)) return "•••"
        return bounded.lineSequence().joinToString("\n") { if(sensitive.containsMatchIn(it)) "•••" else it }
    }
    val tasks=listOf("assembleDebug","test","lint")
    fun gradle(task:String,workers:Int):String {
        require(task in tasks && workers in 1..8)
        return "./gradlew $task --max-workers=$workers"
    }
}

internal object ChatWorkspace {
    fun outline(family: Map<String,String?>, local: Map<String,String>): List<Pair<String,Int>> {
        val parents = family.toMutableMap()
        val byParent = local.keys.groupBy { local[it] }
        val queue = ArrayDeque(family.keys)
        // Include only branches connected to the currently loaded family.
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val parent = parents[id] ?: local[id]
            if (parent != null && parent != id && local[id] == parent) {
                parents[id] = parent
                if (parent !in parents) {
                    parents[parent] = null
                    queue.addLast(parent)
                }
            }
            for (child in byParent[id].orEmpty()) {
                if (child !in parents) {
                    parents[child] = id
                    queue.addLast(child)
                }
            }
        }
        val children = parents.keys.groupBy { parents[it] }
        val result = mutableListOf<Pair<String,Int>>()
        val stack = ArrayDeque<Pair<String,Int>>()
        val seen = hashSetOf<String>()
        // Second pass covers cycles without recursion or duplicate rows.
        for (root in parents.keys.filter { parents[it] !in parents } + parents.keys) {
            if (root in seen) continue
            stack.addLast(root to 0)
            while (stack.isNotEmpty()) {
                val (id, depth) = stack.removeLast()
                if (!seen.add(id)) continue
                result.add(id to depth)
                children[id].orEmpty().asReversed().forEach { stack.addLast(it to depth + 1) }
            }
        }
        return result
    }

    val branches = SharedKey.fileStorage<Map<String,List<String>>>(FileDirectory.Documents,"chat-branches-v1.json",emptyMap())
    val marks = MessageMarks.flags
    val prompts = SharedKey.fileStorage<Map<String,List<String>>>(FileDirectory.Documents,"chat-prompts-v1.json",emptyMap())
    val notes = SharedKey.fileStorage<Map<String,String>>(FileDirectory.Documents,"project-notes-v1.json",emptyMap())
    val enabled = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents,"project-context-v1.json",emptySet())
    val temporary = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents,"temporary-sessions-v1.json",emptySet())
    val exclude = SharedKey.fileStorage<Set<String>>(FileDirectory.Documents,"session-exclusions-v1.json",emptySet())

    fun key(vararg parts: String) = MessageMarks.key(*parts)

    fun headings(body: String): List<String> {
        var fence: String? = null
        val result = mutableListOf<String>()
        for (raw in body.take(65536).lineSequence()) {
            val line = raw.trimStart()
            if (line.startsWith("```") || line.startsWith("~~~")) {
                if (fence == null) fence = line.take(3) else if (line.startsWith(fence)) fence = null
                continue
            }
            if (fence != null) continue
            val depth = line.takeWhile { it == '#' }.length
            if (depth in 1..6 && line.getOrNull(depth) == ' ') {
                line.drop(depth).trim().take(128).takeIf { it.isNotEmpty() }?.let { result.add(it) }
                if (result.size == 16) break
            }
        }
        return result
    }

    private val inlineTerm = Regex("""`([\p{L}][\p{L}\p{N}._-]{1,47})`""")
    fun terms(body:String):List<String> = inlineTerm.findAll(body.take(4096)).map { it.groupValues[1] }.distinct().take(4).toList()

    fun select(text: String, query: String): String {
        val words = Regex("[\\p{L}\\p{N}]{3,}")
        val terms = words.findAll(query.take(2048).lowercase()).map { it.value }.take(64).toSet()
        return text.take(8192).lineSequence().filter { it.isNotBlank() }.take(128)
            .sortedByDescending { line -> words.findAll(line.lowercase()).count { it.value in terms } }
            .take(8).joinToString("\n").take(1536)
    }

    suspend fun context(server: OpenCodeServer, id: String, query: String, client: OpenCodeClient): String {
        val enabledProjects = shared(enabled)
        if (enabledProjects.value.isEmpty()) return ""
        val exclusion = key(server.persistenceID,id)
        if (exclusion in shared(exclude).value || exclusion in shared(temporary).value) return ""
        val session = client.getSession(server,id)
        if (session.id != id || session.directory.isBlank()) return ""
        val project = key(server.persistenceID, session.directory)
        if (project !in enabledProjects.value || exclusion in shared(exclude).value) return ""
        val text = shared(notes).value[project] ?: return ""
        val value = select(text,query)
        return if (value.isBlank()) "" else "\n\n[Project notes provided by user]\n$value"
    }
}

private fun OpenCodeTranscriptItem.prose(): String? = when(this) {
    is OpenCodeTranscriptItem.UserText -> text
    is OpenCodeTranscriptItem.AssistantMarkdown -> if (inProgress) null else text
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatWorkspaceSheet(store: StoreOf<State,Action>, initial:Pair<String,String>?=null, close: () -> Unit) {
    val state by store.observe { it }
    val session = state.session ?: return
    val server = state.server.persistenceID
    val local=SessionTools.local?.takeIf { it.accepts(state.server) }
    val project = remember(server,session.directory) { ChatWorkspace.key(server,session.directory) }
    val chat = remember(server,session.id) { ChatWorkspace.key(server,session.id) }
    val scope = rememberCoroutineScope()
    val links = remember { shared(ChatWorkspace.branches) }
    val temporary = remember { shared(ChatWorkspace.temporary) }
    val isolated by temporary.flow.collectAsState()
    var confirmEnd by remember(chat) { mutableStateOf(false) }
    if (confirmEnd && chat in isolated) AlertDialog(
        onDismissRequest={confirmEnd=false},
        title={ Text(stringResource(R.string.lab_end)) },
        text={Text(stringResource(R.string.lab_retention))},
        confirmButton={
            TextButton(enabled=session.id !in state.activeFamilySessionIDs,onClick={
                if(store.state.session?.id==session.id && store.state.server.persistenceID==server) {
                    store.send(Action.Delegate(SessionFeature.Delegate.DeleteSession(session.id)))
                    close()
                }
            }) { Text(stringResource(R.string.lab_delete)) }
        },
        dismissButton={TextButton(onClick={confirmEnd=false}) { Text(stringResource(R.string.lab_cancel)) }}
    )
    var creating by remember(chat) { mutableStateOf(false) }
    var problem by remember(chat) { mutableStateOf(false) }
    var passage by remember(chat) { mutableStateOf<Pair<String,String>?>(initial) }
    passage?.let { (source,excerpt) ->
        AlertDialog(onDismissRequest = { if (!creating) passage = null },
            title = { Text(stringResource(R.string.lab_branch)) },
            text = {
                Column {
                    OpenCodeTextField(excerpt,{passage = source to it.take(4096)},label = stringResource(R.string.lab_excerpt),
                        modifier=Modifier.fillMaxWidth().heightIn(max=220.dp))
                    if (creating) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (problem) Text(stringResource(R.string.lab_problem))
                }
            },
            confirmButton = {
                TextButton(enabled = excerpt.isNotBlank() && !creating,onClick = {
                    creating = true
                    problem = false
                    val client = dependency(OpenCodeClient)
                    val expected = store.state.taskIdentity
                    scope.launch {
                        try {
                            val child = client.createSession(state.server,session.directory,null)
                            require(child.id != session.id && (local != null || child.directory == session.directory))
                            val key = ChatWorkspace.key(server,child.id)
                            links.update { old -> old.entries.toList().takeLast(511).associate { it.toPair() } +
                                (key to listOf(chat,session.id,source,child.id,project)) }
                            if (expected == store.state.taskIdentity) {
                                val draft = "> " + excerpt.replace("\n","\n> ") + "\n\n"
                                store.send(Action.Delegate(SessionFeature.Delegate.OpenSubagent(child,draft)))
                                close()
                            }
                        } catch(e:CancellationException) { throw e }
                        catch(_:Exception) { problem = true }
                        finally { creating = false }
                    }
                }) { Text(stringResource(R.string.lab_create)) }
            },
            dismissButton = { TextButton(enabled=!creating,onClick={passage=null}) { Text(stringResource(R.string.lab_cancel)) } })
    }
    var page by remember(chat) { mutableIntStateOf(0) }
    var query by remember(chat,page) { mutableStateOf("") }
    val tabs = listOf(R.string.lab_search,R.string.lab_saved,R.string.lab_prompts,R.string.lab_family,R.string.lab_activity,R.string.lab_tasks,R.string.lab_usage,R.string.lab_memory,ai.opencode.feature.transcript.R.string.card_library,R.string.lab_access_scope,R.string.lab_team,R.string.lab_workers)
    fun insert(value: String) {
        val latest = store.state
        if (latest.taskIdentity != state.taskIdentity || latest.isAnsweringRequest) return
        val draft = if (latest.draft.isBlank()) value else latest.draft + "\n" + value
        store.send(Action.Autocomplete(ComposerAutocompleteAction.TextEdited(draft, ComposerAutocompleteAction.CaretUpdate.Moved(draft.length))))
        close()
    }
    ModalBottomSheet(onDismissRequest = close, containerColor = OpenCodeTheme.colors.canvas,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.91f).imePadding().padding(horizontal = 16.dp)) {
            if(chat in isolated) TextButton(onClick={confirmEnd=true}) { Text(stringResource(R.string.lab_end)) }
            Text(stringResource(R.string.lab_title), style = OpenCodeTextStyles.headline)
            if (local != null) TextButton(onClick = { local.vision(session.id) }) { Text(stringResource(R.string.session_screen_vision)) }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                items(tabs.size) { index ->
                    TextButton(onClick = { page = index }) {
                        Text(stringResource(tabs[index]),color = if (page == index) OpenCodeTheme.colors.text else OpenCodeTheme.colors.secondaryText)
                    }
                }
            }
            if (page <= 2) OpenCodeTextField(query, { query = it.take(256) }, label = stringResource(R.string.lab_search),
                singleLine = true, modifier = Modifier.fillMaxWidth())
            when (page) {
                0,1 -> {
                    var expandedID by remember(chat) { mutableStateOf<String?>(null) }
                    var readerID by remember(chat) { mutableStateOf<String?>(null) }
                    val selected = readerID?.let { id -> state.items.find { it.id == id } }
                    if (selected != null) ReaderControls(selected.id,selected.prose().orEmpty())
                    val marks = remember { shared(ChatWorkspace.marks) }
                    val flags by marks.flow.collectAsState()
                    val markedOnly = page == 1
                    val favorites by remember { shared(MessageMarks.favorites) }.flow.collectAsState()
                    val other = remember(favorites,project,chat,markedOnly) {
                        if(!markedOnly) emptyList() else favorites.values.filter { it.size==3 && it[0]==project && it[1]!=session.id }
                    }
                    val missing = remember(flags,state.items,chat,markedOnly) {
                        if(!markedOnly) emptyList() else {
                            val loaded = state.items.mapTo(hashSetOf()) { it.id }
                            flags.keys.filter { it.startsWith("$chat:") && it.substringAfter(':') !in loaded }
                        }
                    }
                    var headingsOnly by remember(chat,page) { mutableStateOf(false) }
                    var termContext by remember(chat,page) { mutableStateOf<Pair<String,String>?>(null) }
                    termContext?.let { (term, explanation) ->
                        val prompt = stringResource(R.string.lab_explain)
                        AlertDialog(onDismissRequest = { termContext = null }, title = { Text(term) }, text = {
                            Column {
                                val definition = when(term.lowercase()) {
                                    "lazycolumn","lazyrow" -> R.string.lab_lazy
                                    "pss" -> R.string.lab_pss
                                    "adb" -> R.string.lab_adb
                                    "gradle","gradlew" -> R.string.lab_gradle
                                    "mcp" -> R.string.lab_mcp
                                    "abi" -> R.string.lab_abi
                                    else -> null
                                }
                                if(definition!=null) Text(stringResource(definition),Modifier.padding(bottom=12.dp))
                                Text(stringResource(R.string.lab_context), style=OpenCodeTextStyles.footnote)
                                SelectionContainer { Text(explanation) }
                            }
                        }, confirmButton = {
                            TextButton(onClick = { termContext=null; insert("$prompt `$term`") }) { Text(prompt) }
                        }, dismissButton = {
                            TextButton(onClick = { termContext=null }) { Text(stringResource(ai.opencode.core.R.string.common_close)) }
                        })
                    }
                    val results by produceState<List<Pair<String,String>>>(emptyList(),query,state.items,flags,markedOnly,chat,headingsOnly) {
                        value = emptyList()
                        delay(180)
                        value = withContext(Dispatchers.Default) {
                            state.items.asReversed().asSequence().mapNotNull { item ->
                                ensureActive()
                                val original = item.prose() ?: return@mapNotNull null
                                val body = if (headingsOnly) ChatWorkspace.headings(original).joinToString("\n").ifBlank { return@mapNotNull null } else original
                                if (markedOnly && flags["$chat:${item.id}"] == null) return@mapNotNull null
                                val match = body.indexOf(query,ignoreCase=true)
                                if (match < 0) null else item.id to body.substring((match-80).coerceAtLeast(0), (match+512).coerceAtMost(body.length))
                            }.take(300).toList()
                        }
                    }
                    Text(stringResource(R.string.lab_results, results.size), style = OpenCodeTextStyles.footnote)
                    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                    var cursor by remember(query,chat,page,headingsOnly) { mutableIntStateOf(0) }
                    LaunchedEffect(query,headingsOnly,page) { listState.scrollToItem(0) }
                    LazyRow {
                        if (results.isNotEmpty()) {
                            item { Text("${cursor.coerceAtMost(results.lastIndex)+1}/${results.size}", Modifier.padding(12.dp)) }
                            items(2) { i ->
                                TextButton(onClick = {
                                    cursor = (cursor + if (i==0) -1 else 1).mod(results.size)
                                    scope.launch { listState.scrollToItem(cursor+if(query.isEmpty()) listOf(other.isNotEmpty(),missing.isNotEmpty()).count { it } else 0) }
                                }) { Text(stringResource(if(i==0) R.string.lab_prev else R.string.lab_next)) }
                            }
                        }
                        item { TextButton(onClick={headingsOnly=!headingsOnly}) { Text((if(headingsOnly) "✓ " else "")+stringResource(R.string.lab_heads)) } }
                        if (state.hasEarlierItems) item {
                            TextButton(enabled=!state.isLoadingEarlier,onClick={store.send(Action.ShowEarlierTapped)}) { Text(stringResource(R.string.lab_more)) }
                        }
                    }
                    LazyColumn(Modifier.weight(1f),state=listState) {
                        if(other.isNotEmpty() && query.isEmpty()) item {
                            Text(stringResource(R.string.lab_other),style=OpenCodeTextStyles.headline)
                            LazyRow {
                                items(other) { row ->
                                    TextButton(onClick={TranscriptJump.onOpen(server,row[1],row[2]); store.send(Action.Delegate(SessionFeature.Delegate.OpenSessionLink(row[1])));close()}) {
                                        Text(row[1].takeLast(12)+" · "+row[2].takeLast(12))
                                    }
                                }
                            }
                        }
                        if(missing.isNotEmpty() && query.isEmpty()) item {
                            Text(stringResource(R.string.lab_unloaded)+" · "+missing.size)
                            LazyRow {
                                items(missing) { key ->
                                    TextButton(onClick={
                                        val target=MessageMarks.Target(server,session.id,session.directory,key.substringAfter(':'))
                                        if(target.mask() and 1 != 0) target.toggle(1)
                                        if(target.mask() and 2 != 0) target.toggle(2)
                                    }) { Text(stringResource(R.string.lab_delete)+" · "+key.takeLast(12)) }
                                }
                            }
                        }
                        items(results,key={ it.first }) { (id,body) ->
                            val key = "$chat:$id"
                            val flag = flags[key] ?: 0
                            val highlighted = remember(query,body) {
                                buildAnnotatedString {
                                    append(body)
                                    if (query.isNotEmpty()) {
                                        var start = body.indexOf(query,ignoreCase=true)
                                        while (start >= 0) {
                                            addStyle(SpanStyle(fontWeight=FontWeight.Bold, textDecoration=androidx.compose.ui.text.style.TextDecoration.Underline),start,start+query.length)
                                            start = body.indexOf(query,start+query.length,ignoreCase=true)
                                        }
                                    }
                                }
                            }
                            SelectionContainer { Text(highlighted, style = OpenCodeTextStyles.footnote, modifier = Modifier.padding(vertical = 10.dp)) }
                            LazyRow {
                                items(2) { index ->
                                    val bit = 1 shl index
                                    val active = flag and bit != 0
                                    TextButton(enabled = active || flag != 0 || flags.size < 2048, onClick = {
                                        dependency(HapticsClient).play(Haptic.tap)
                                        MessageMarks.Target(server,session.id,session.directory,id).toggle(bit)
                                    }) { Text((if (active) "✓ " else "") + stringResource(if (index == 0) R.string.lab_pin else R.string.lab_favorite)) }
                                }
                                item { TextButton(onClick = { expandedID=if(expandedID==id) null else id }) { Text(stringResource(R.string.lab_explore)) } }
                                item { TextButton(onClick = { problem=false;passage=id to body }) { Text(stringResource(R.string.lab_branch)) } }
                                item { TextButton(onClick = { readerID = if (readerID == id) null else id }) { Text(stringResource(R.string.reader_title)) } }
                                item { TextButton(onClick = { TranscriptJump.request(server,session.id,id);close() }) { Text(stringResource(R.string.lab_jump)) } }
                                item { TextButton(onClick = { insert("> " + body.replace("\n","\n> ") + "\n") }) { Text(stringResource(R.string.lab_quote)) } }
                                item { TextButton(onClick = { store.send(Action.CopyTextTapped(body)) }) { Text(stringResource(ai.opencode.core.R.string.common_copy)) } }
                            }
                            if (expandedID==id) {
                                val row = state.items.firstOrNull { it.id==id } as? OpenCodeTranscriptItem.AssistantMarkdown
                                val message = id.substringBeforeLast("-text-",id)
                                val calls = state.items.filterIsInstance<OpenCodeTranscriptItem.Tool>().filter { it.call.messageID==message }
                                val facts = listOfNotNull(
                                    row?.recordedModel?.let { "${it.providerID}/${it.id}" },
                                    row?.recordedTokens?.let { "$it tokens" },
                                    row?.recordedDurationMs?.let { "$it ms" },
                                    row?.generationRate?.let { stringResource(R.string.session_generation_rate, String.format(java.util.Locale.getDefault(),"%.1f",it)) }
                                )
                                Text(facts.joinToString(" · ").ifEmpty { stringResource(R.string.lab_no_metrics) },style=OpenCodeTextStyles.footnote)
                                for (tool in calls.take(12)) {
                                    val input=tool.call.input.obj
                                    val file=(input?.get("filePath") ?: input?.get("path"))?.string?.take(256)
                                    Text(listOfNotNull(tool.call.name,tool.call.status.rawValue,file).joinToString(" · "),style=OpenCodeTextStyles.footnote)
                                }

                                val terms = remember(body) { ChatWorkspace.terms(body) }
                                LazyRow {
                                    items(terms) { term ->
                                        TextButton(onClick={ termContext = term to body.lineSequence().firstOrNull { it.contains("`$term`") }.orEmpty().take(360) }) { Text(term) }
                                    }
                                }
                                if (row!=null) {
                                    val summary=stringResource(R.string.lab_summarize)
                                    val verify=stringResource(R.string.lab_verify)
                                    val investigate=stringResource(R.string.lab_investigate)
                                    val hints = listOfNotNull(if(calls.any { it.call.error!=null }) investigate else null,
                                        if(row.text.length>400) summary else null,verify)
                                    LazyRow {
                                        items(hints) { hint ->
                                            TextButton(onClick={insert(hint+"\n> "+body.replace("\n","\n> "))}) { Text(hint) }
                                        }
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                2 -> PromptLibrary(project,query,::insert)
                3 -> {
                    TextButton(onClick = { store.send(Action.FamilyRefreshRequested) }) { Text(stringResource(R.string.lab_refresh)) }
                    val family = (state.familySessions + session).distinctBy { it.id }
                    val tree = family.associateBy { it.id }
                    val branchMap by links.flow.collectAsState()
                    val local = remember(branchMap,project) {
                        branchMap.values.filter { it.size == 5 && it[4] == project && it[1] != it[3] }.associateBy { it[3] }
                    }
                    val outline = remember(family,local) {
                        ChatWorkspace.outline(family.associate { it.id to it.parentID }, local.mapValues { it.value[1] })
                    }
                    LazyColumn {
                        items(outline,key={ it.first }) { (id,depth) ->
                            val member = tree[id]
                            val source = local[id]?.takeIf { member?.parentID == null || member.parentID == it[1] }
                            TextButton(
                                modifier = Modifier.padding(start = (depth.coerceAtMost(6)*12).dp),
                                enabled = id != session.id,
                                onClick = {
                                    if (member != null) store.send(Action.FamilyPicked(id))
                                    else store.send(Action.Delegate(SessionFeature.Delegate.OpenSessionLink(id)))
                                    close()
                                }
                            ) {
                                val label = listOfNotNull(member?.title ?: id, source?.get(2)?.takeLast(12),
                                    member?.agent, member?.model?.id,
                                    if (id in state.activeFamilySessionIDs) stringResource(R.string.lab_running) else null)
                                Text((if (depth > 0) "↳ " else "") + label.joinToString(" · "))
                            }
                        }
                    }
                }
                4,5 -> {
                    val calls = remember(state.items) { state.items.asReversed().filterIsInstance<OpenCodeTranscriptItem.Tool>().distinctBy { it.call.callID }.take(256) }
                    if (page == 4) {
                        val timeline = calls.asReversed()
                        var cursor by remember(calls.size) { mutableIntStateOf(timeline.lastIndex.coerceAtLeast(0)) }
                        if (timeline.isEmpty()) Text(stringResource(R.string.lab_empty))
                        else Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                            TextButton(enabled=cursor>0,onClick={cursor--}) { Text(stringResource(R.string.lab_prev)) }
                            Text("${cursor+1}/${timeline.size}")
                            TextButton(enabled=cursor<timeline.lastIndex,onClick={cursor++}) { Text(stringResource(R.string.lab_next)) }
                        }
                        if (calls.size > 1) Slider(cursor.toFloat(), { cursor = Math.round(it) }, valueRange = 0f..calls.lastIndex.toFloat(),steps=calls.size-2)
                        LazyColumn {
                            items(timeline.take(cursor+1).asReversed(),key = { it.call.callID }) { row ->
                                val call = row.call
                                val error = call.error?.take(1024)?.let(SessionTools::safeLog)
                                val elapsed = if (call.startedAt != null && call.completedAt != null)
                                    java.time.Duration.between(call.startedAt,call.completedAt).toMillis().takeIf { it >= 0 } else null
                                var details by remember(call.callID) { mutableStateOf(false) }
                                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                    androidx.compose.animation.Crossfade(call.status,label="tool status") { status ->
                                        when(status) {
                                            OpenCodeToolCall.Status.Completed -> OpenCodeIcon(SFSymbol.CheckmarkCircle,null)
                                            OpenCodeToolCall.Status.Error -> OpenCodeIcon(SFSymbol.ExclamationmarkTriangle,null)
                                            OpenCodeToolCall.Status.Running -> CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                                            OpenCodeToolCall.Status.Streaming, OpenCodeToolCall.Status.Waiting ->
                                                OpenCodeIcon(SFSymbol.Clock, null)
                                            OpenCodeToolCall.Status.Interrupted, OpenCodeToolCall.Status.Unverified, OpenCodeToolCall.Status.Unknown ->
                                                OpenCodeIcon(SFSymbol.ExclamationmarkTriangle, null)
                                        }
                                    }
                                    TextButton(onClick={details=!details}) {
                                        Text(listOfNotNull(call.name,call.status.rawValue,elapsed?.let { "$it ms" }).joinToString(" · "),style=OpenCodeTextStyles.headline)
                                    }
                                }
                                androidx.compose.animation.AnimatedVisibility(visible=details) {
                                    Column {
                                        val params=call.input.obj
                                        if(call.isShell || call.name.endsWith("_shell")) {
                                            val log = remember(call) {
                                                val lines=buildString {
                                                    appendLine(params?.get("workdir")?.string ?: session.directory)
                                                    params?.get("command")?.string?.let { appendLine(it.take(4096)) }
                                                    (call.metadata["exit"] ?: call.metadata["exitCode"])?.let { appendLine("exit = "+it.displayText.take(32)) }
                                                    for (chunk in call.output) {
                                                        if(length>=16384) break
                                                        appendLine(chunk.take(16384-length))
                                                    }
                                                }
                                                SessionTools.safeLog(lines)
                                            }
                                            var window by remember(call.callID) { mutableIntStateOf(0) }
                                            val end=(window+2048).coerceAtMost(log.length)
                                            val visible=log.substring(window.coerceAtMost(end),end)
                                            SelectionContainer { Text(visible,style=OpenCodeTextStyles.footnote) }
                                            LazyRow {
                                                item { TextButton(enabled=window>0,onClick={window-=2048}) { Text(stringResource(R.string.lab_prev)) } }
                                                item { TextButton(enabled=end<log.length,onClick={window+=2048}) { Text(stringResource(R.string.lab_next)) } }
                                                item { TextButton(onClick={store.send(Action.CopyTextTapped(visible))}) { Text(stringResource(ai.opencode.core.R.string.common_copy)) } }
                                            }
                                        }
                                        (params?.get("filePath") ?: params?.get("path"))?.string?.let { path ->
                                            Text(path.take(512))
                                            if(local!=null && call.status==OpenCodeToolCall.Status.Completed) {
                                                var result by remember(path) { mutableIntStateOf(0) }
                                                TextButton(enabled=result!=1 && result!=2,onClick={
                                                    result=1
                                                    scope.launch {
                                                        try {
                                                            withContext(Dispatchers.IO) {
                                                                check(local.accepts(state.server))
                                                                local.archive(session.directory,session.id,path)
                                                            }
                                                            result=2
                                                        } catch(e:CancellationException) { throw e }
                                                        catch(_:Exception) { result=3 }
                                                    }
                                                }) { Text(stringResource(if(result==2) R.string.lab_archived else R.string.lab_archive)) }
                                                if(result==3) Text(stringResource(R.string.lab_problem))
                                            }
                                        }
                                        Text(call.callID,style=OpenCodeTextStyles.footnote)
                                        TextButton(onClick={TranscriptJump.request(server,session.id,row.id);close()}) { Text(stringResource(R.string.lab_jump)) }
                                    }
                                }
                                Text(call.startedAt?.toString() ?: call.callID,style=OpenCodeTextStyles.footnote)
                                if (error != null) {
                                    SelectionContainer { Text(error) }
                                    val hint = when {
                                        error.contains("EACCES",true) || error.contains("Permission denied",true) -> R.string.lab_access
                                        error.contains("ENOENT",true) -> R.string.lab_missing
                                        error.contains("EADDRINUSE",true) || error.contains("already in use",true) -> R.string.lab_port
                                        error.contains("ENOSPC",true) || error.contains("no space left",true) -> R.string.lab_full_disk
                                        error.contains("429") -> R.string.lab_limit
                                        else -> null
                                    }
                                    if (hint != null) Text(stringResource(hint),style=OpenCodeTextStyles.footnote)
                                    TextButton(onClick = { insert("> " + error.replace("\n","\n> ")) }) { Text(stringResource(R.string.lab_insert)) }
                                }
                                HorizontalDivider(Modifier.padding(vertical=10.dp))
                            }
                        }
                    } else {
                        val last = calls.firstOrNull { it.call.name.equals("todowrite",true) && it.call.status.rawValue == "completed" }
                        val todos = (last?.call?.input?.obj?.get("todos") as? OpenCodeJSONValue.Array)?.values.orEmpty()
                        if (todos.isEmpty()) Text(stringResource(R.string.lab_empty))
                        else {
                            val completed=todos.count { it.obj?.get("status")?.string=="completed" }
                            Text("$completed / ${todos.size}")
                            LinearProgressIndicator(progress={completed.toFloat()/todos.size},modifier=Modifier.fillMaxWidth())
                        }
                        LazyColumn { items(todos.take(200)) { todo ->
                            var show by remember(todo) { mutableStateOf(false) }
                            TextButton(onClick={show=!show}) {
                                Text(listOfNotNull(todo.obj?.get("status")?.string,todo.obj?.get("content")?.string?.take(if(show) 2048 else 96),
                                    if(show) todo.obj?.get("priority")?.string else null).joinToString(" · "))
                            }
                        } }
                    }
                }
                6 -> {
                    val usage = state.contextUsage
                    val limit = SessionHeaderModel.from(state).contextLimit?.takeIf { it > 0 &&
                        (usage==null || (usage.model.id==state.currentModel?.id && usage.model.providerID==state.currentModel?.providerID)) }
                    if(usage!=null && limit!=null) {
                        LinearProgressIndicator(progress={(usage.tokens.toFloat()/limit).coerceIn(0f,1f)},modifier=Modifier.fillMaxWidth().padding(vertical=12.dp))
                    }
                    SelectionContainer {
                        Text(listOfNotNull(session.title, session.agent, state.currentModel?.let { "${it.providerID}/${it.id}" },
                            usage?.let { it.model.providerID+"/"+it.model.id+" · "+stringResource(R.string.lab_tokens,it.tokens) },
                            limit?.let { stringResource(R.string.lab_window,it) },
                            if (usage != null && limit != null) stringResource(R.string.lab_remaining,(limit-usage.tokens).coerceAtLeast(0)) else null,
                            session.cost?.let { "USD $it" },stringResource(R.string.lab_unknown)).joinToString("\n\n"))
                    }
                }
                11 -> {
                    var task by remember { mutableStateOf(SessionTools.tasks.first()) }
                    var workers by remember { mutableIntStateOf(2) }
                    val command=SessionTools.gradle(task,workers)
                    LazyRow {
                        items(SessionTools.tasks) { name ->
                            TextButton(onClick={task=name}) { Text(if(task==name) "✓ "+name else name) }
                        }
                    }
                    Text(stringResource(R.string.lab_workers)+" · "+workers)
                    Slider(workers.toFloat(),{workers=Math.round(it)},valueRange=1f..8f,steps=6)
                    SelectionContainer { Text(command) }
                    Row {
                        TextButton(onClick={store.send(Action.CopyTextTapped(command))}) { Text(stringResource(ai.opencode.core.R.string.common_copy)) }
                        TextButton(enabled=!state.isAnsweringRequest,onClick={insert(command)}) { Text(stringResource(R.string.lab_insert)) }
                    }
                }
                10 -> {
                    val members = state.familySessions.associateBy { it.id }
                    val tasks = remember(state.items) {
                        state.items.filterIsInstance<OpenCodeTranscriptItem.Tool>().map { it.call }
                            .filter { it.name == "task" || it.name == "subagent" }.asReversed().distinctBy { it.callID }
                    }
                    if (tasks.isEmpty()) Text(stringResource(R.string.lab_empty))
                    LazyColumn {
                        items(tasks,key={it.callID}) { call ->
                            val child = members[call.metadata["sessionID"]?.string]
                            val input = call.input.obj
                            var expanded by remember(call.callID) { mutableStateOf(false) }
                            val elapsed = if (call.startedAt != null && call.completedAt != null)
                                java.time.Duration.between(call.startedAt,call.completedAt).toMillis().takeIf { it>=0 } else null
                            Text(child?.agent ?: input?.get("subagent_type")?.string ?: call.name,style=OpenCodeTextStyles.headline)
                            Text(listOfNotNull(child?.model?.id,call.status.rawValue,elapsed?.let { "$it ms" }).joinToString(" · "))
                            (input?.get("description")?.string ?: child?.title)?.let { Text(it.take(512)) }
                            Row {
                                if (child != null) TextButton(onClick={store.send(Action.FamilyPicked(child.id));close()}) { Text(stringResource(R.string.lab_jump)) }
                                if (call.output.isNotEmpty() || call.error!=null) TextButton(onClick={expanded=!expanded}) { Text(stringResource(R.string.lab_result)) }
                            }
                            if (expanded) SelectionContainer { Text(SessionTools.safeLog(call.error?.take(4096) ?: call.output.take(8).joinToString("\n"){it.take(512)})) }
                            HorizontalDivider(Modifier.padding(vertical=12.dp))
                        }
                    }
                }
                9 -> {
                    val requests=state.permissionRequests.filter { it.sessionID==session.id }
                    LazyColumn {
                        item {
                            Text(session.directory,style=OpenCodeTextStyles.headline)
                            Text(session.id,style=OpenCodeTextStyles.footnote)
                            Text(stringResource(R.string.lab_pending,requests.size),modifier=Modifier.padding(vertical=12.dp))
                        }
                        if(local!=null) item {
                            var grants by remember(local) { mutableStateOf(local.grants()) }
                            Text(stringResource(R.string.lab_permissions_info),style=OpenCodeTextStyles.footnote)
                            grants.forEach { (name,allowed) ->
                                Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                                    Text(name+" · "+stringResource(if(allowed) R.string.lab_allowed else R.string.lab_denied),Modifier.weight(1f))
                                    if(allowed) TextButton(onClick={
                                        if(local.accepts(state.server)) local.revoke(name)
                                        grants=local.grants()
                                    }) { Text(stringResource(R.string.lab_revoke)) }
                                }
                            }
                            TextButton(onClick={grants=local.grants()}) { Text(stringResource(R.string.lab_refresh)) }
                        }
                        items(requests,key={it.id}) { request ->
                            Text(request.action,style=OpenCodeTextStyles.headline)
                            SelectionContainer { Text(request.resources.take(50).joinToString("\n") { it.take(256) }) }
                            request.filePreview?.let { (file,patch) ->
                                Text(file)
                                SelectionContainer { Text(patch.take(4096),style=OpenCodeTextStyles.footnote) }
                            }
                            HorizontalDivider(Modifier.padding(vertical=12.dp))
                        }
                    }
                }
                7 -> {
                    if(chat in isolated) {
                        Text(stringResource(R.string.lab_retention))
                        TextButton(onClick={confirmEnd=true}) { Text(stringResource(R.string.lab_end)) }
                    } else {
                        TextButton(enabled=!creating && isolated.size<256,onClick={
                            creating=true
                            problem=false
                            val client=dependency(OpenCodeClient)
                            val expected=state.taskIdentity
                            scope.launch {
                                try {
                                    val temp=client.createSession(state.server,session.directory,null)
                                    require(temp.id!=session.id && (local!=null || temp.directory==session.directory))
                                    temporary.update { it + ChatWorkspace.key(server,temp.id) }
                                    if(store.state.taskIdentity==expected) {
                                        store.send(Action.Delegate(SessionFeature.Delegate.OpenSession(temp)))
                                        close()
                                    }
                                } catch(e:CancellationException) { throw e }
                                catch(_:Exception) { problem=true }
                                finally { creating=false }
                            }
                        }) { Text(stringResource(R.string.lab_temp)) }
                        if(problem) Text(stringResource(R.string.lab_problem))
                        ProjectNotes(project,chat)
                    }
                }
                8 -> ai.opencode.feature.transcript.markdown.ui.CardLibrary(server,session.directory,session.id,::insert) {
                    store.send(Action.CopyTextTapped(it))
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.PromptLibrary(project: String, query: String, insert: (String) -> Unit) {
    val store = remember { shared(ChatWorkspace.prompts) }
    val saved by store.flow.collectAsState()
    var id by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var tags by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var global by remember { mutableStateOf(false) }
    fun load(key: String, data: List<String>) {
        id = key; title = data[1]; tags = data[2]; body = data[3]; global = data[0] == "*"
    }
    LazyColumn(Modifier.weight(1f)) {
        item {
            OpenCodeTextField(title,{ title = it.take(96) },label=stringResource(R.string.lab_name))
            OpenCodeTextField(tags,{ tags = it.take(128) },label=stringResource(R.string.lab_tags))
            OpenCodeTextField(body,{ body = it.take(8192) },label=stringResource(R.string.lab_content),maxLines=5)
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(global,{global=it});Text(stringResource(R.string.lab_global))
            }
            Row {
                TextButton(enabled=title.isNotBlank() && body.isNotBlank() && (id.isNotBlank() || saved.size < 128),onClick={
                    val key = id.ifBlank { UUID.randomUUID().toString() }
                    store.update { it + (key to listOf(if (global) "*" else project,title,tags,body)) }
                    load("",listOf(project,"","",""))
                }) { Text(stringResource(ai.opencode.core.R.string.common_save)) }
                TextButton(enabled=body.isNotBlank(),onClick={insert(body)}) { Text(stringResource(R.string.lab_insert)) }
                if (id.isNotBlank()) TextButton(onClick={store.update { it-id };load("",listOf(project,"","",""))}) { Text(stringResource(R.string.lab_delete)) }
            }
        }
        items(saved.entries.filter { (_,value) -> value.size == 4 && value[0] in setOf("*",project) && value.drop(1).any { it.contains(query,true) } }, key={it.key}) { (key,value) ->
            Text(value[1]+" · "+value[2])
            Row {
                TextButton(onClick={load(key,value)}) { Text(stringResource(ai.opencode.core.R.string.common_edit)) }
                TextButton(onClick={load("",value)}) { Text(stringResource(R.string.lab_duplicate)) }
                TextButton(onClick={insert(value[3])}) { Text(stringResource(R.string.lab_insert)) }
            }
        }
    }
}

@Composable
private fun ColumnScope.ProjectNotes(project: String, chat: String) {
    val notes = remember { shared(ChatWorkspace.notes) }
    val enabled = remember { shared(ChatWorkspace.enabled) }
    val exclude = remember { shared(ChatWorkspace.exclude) }
    val active by enabled.flow.collectAsState()
    val blocked by exclude.flow.collectAsState()
    var draft by remember(project) { mutableStateOf(notes.value[project].orEmpty()) }
    Text(stringResource(R.string.lab_warning),style=OpenCodeTextStyles.footnote)
    OpenCodeTextField(draft,{draft = it.take(8192)},modifier=Modifier.fillMaxWidth().weight(1f),label=stringResource(R.string.lab_memory))
    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
        Switch(project in active,{ on -> enabled.update { if (on) it+project else it-project } },enabled = project in active || active.size < 128)
        Text(stringResource(R.string.lab_enable))
    }
    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
        Switch(chat in blocked,{ on -> exclude.update { if (on) it+chat else it-chat } },enabled = chat in blocked || blocked.size < 2048)
        Text(stringResource(R.string.lab_exclude))
    }
    Row {
        TextButton(enabled = project in notes.value || notes.value.size < 128, onClick={notes.update { it + (project to draft) }}) { Text(stringResource(ai.opencode.core.R.string.common_save)) }
        TextButton(onClick={draft=notes.value[project].orEmpty()}) { Text(stringResource(R.string.lab_refresh)) }
        TextButton(onClick={enabled.update { it-project };notes.update { it-project };draft=""}) { Text(stringResource(R.string.lab_delete)) }
    }
}

// Only called after the server confirms deletion. Failed deletes preserve references.
fun removeDeletedChatReferences(server:String, session:String, directory:String) {
    val id=ChatWorkspace.key(server,session)
    shared(ChatWorkspace.temporary).update { it-id }
    shared(ChatWorkspace.exclude).update { it-id }
    shared(ChatWorkspace.marks).update { rows -> rows.filterKeys { !it.startsWith("$id:") } }
    shared(MessageMarks.favorites).update { rows -> rows.filterKeys { !it.startsWith("$id:") } }
    shared(ChatWorkspace.branches).update { rows -> rows.filter { (key,row) -> key!=id && row.firstOrNull()!=id } }
    ai.opencode.feature.transcript.markdown.ui.removeDeletedCards(server,directory,session)
}
