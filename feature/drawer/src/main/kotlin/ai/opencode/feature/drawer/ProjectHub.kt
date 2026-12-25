package ai.opencode.feature.drawer

import ai.opencode.core.R as CoreR
import ai.opencode.core.strings.localized
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.SFSymbol
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import ai.opencode.feature.session.SessionTools
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.project.ProjectVault
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.*
import java.io.File

private val chalk=Color(0xFFF2F2F2)
private val gray=Color(0xFFA5A5A5)
private val line=Color(0xFF292929)
private val cell=Color(0xFF111111)

@Composable
private fun HubRow(icon:SFSymbol,title:String,detail:String="",end:SFSymbol=SFSymbol.ChevronRight,action:()->Unit) {
    Row(Modifier.fillMaxWidth().background(cell,RoundedCornerShape(14.dp)).clickable(onClick=action)
        .heightIn(min=58.dp).padding(horizontal=15.dp,vertical=12.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(13.dp)){
        OpenCodeIcon(icon,null,size=20.dp,tint=chalk)
        Column(Modifier.weight(1f)) {
            Text(title,color=chalk,fontWeight=FontWeight.Medium,fontSize=15.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
            if(detail.isNotBlank()) Text(detail,color=gray,fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
        OpenCodeIcon(end,null,size=16.dp,tint=gray)
    }
}

@Composable private fun HubField(value:String,hint:String,multi:Boolean=false,set:(String)->Unit) {
    OutlinedTextField(value=value,onValueChange=set,singleLine=!multi,minLines=if(multi) 6 else 1,
        maxLines=if(multi) 16 else 1,modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(13.dp),
        placeholder={Text(hint,color=gray)},colors=OutlinedTextFieldDefaults.colors(
            focusedTextColor=chalk,unfocusedTextColor=chalk,cursorColor=chalk,focusedBorderColor=gray,unfocusedBorderColor=line))
}

private enum class HubEditKind(@StringRes val titleRes:Int) {
    NewProject(R.string.drawer_hub_new_project),
    Rename(R.string.drawer_hub_rename),
    Instructions(R.string.drawer_hub_instructions),
    Memory(R.string.drawer_hub_memory),
    Skill(R.string.drawer_hub_skill),
    File(R.string.drawer_hub_file),
}

private data class HubEdit(val kind:HubEditKind,val name:String="", val text:String="",val enabled:Boolean=false)

@Composable
internal fun ProjectHub(
    local:SessionTools.Local, sessions:List<OpenCodeSession>, initial:String?,
    dismiss:()->Unit, choose:(ProjectVault.Entry?)->Unit, start:(ProjectVault.Entry)->Unit,
    open:(ProjectVault.Entry,String)->Unit
) {
    val vault=local.vault ?: return
    val ctx=LocalContext.current
    val scope=rememberCoroutineScope()
    var selected by remember { mutableStateOf(initial) }
    var tab by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    var edit by remember { mutableStateOf<HubEdit?>(null) }
    var confirm by remember { mutableStateOf<HubEdit?>(null) }
    var entries by remember { mutableStateOf<List<ProjectVault.Entry>>(emptyList()) }
    var detail by remember { mutableStateOf<ProjectVault.Snapshot?>(null) }
    var owners by remember { mutableStateOf<Map<String,String>>(emptyMap()) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val chats=remember(sessions){ sessions.filter { it.parentID==null && !it.isArchived }.sortedByDescending { it.updatedAt } }
    val dirs=remember(chats){chats.map { it.directory }.distinct()}
    LaunchedEffect(dirs,revision) {
        try { owners=withContext(Dispatchers.IO){dirs.associateWith { vault.member(it) }} }
        catch(e:CancellationException){throw e}
        catch(_:Exception){message=localized(R.string.drawer_hub_folders_check_failed)}
    }
    LaunchedEffect(selected,revision){
        val id=selected
        try {
            val pair=withContext(Dispatchers.IO){
                local.folders().map { vault.entry(File(it.directory).name) }.sortedBy { it.name.lowercase() } to id?.let { vault.snapshot(it) }
            }
            entries=pair.first
            detail=pair.second
        }catch(e:CancellationException){throw e}
        catch(_:Exception){message=localized(R.string.drawer_hub_project_unavailable)}
    }
    fun runTask(task:()->String,after:()->Unit={}) {
        if(busy)return
        busy=true
        message=""
        scope.launch {
            try {
                message=withContext(Dispatchers.IO){ task() }
                after()
                edit=null;confirm=null;revision++
            }catch(e:CancellationException){throw e}
            catch(e:Exception){message=e.message?.take(170) ?: localized(R.string.drawer_hub_operation_interrupted)}
            finally{busy=false}
        }
    }
    fun back(){
        if(busy)return
        message=""
        when {
            confirm!=null -> confirm=null
            edit!=null -> edit=null
            selected!=null -> {selected=null;tab=0;search="";detail=null}
            else -> dismiss()
        }
    }
    val filePicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        val id=selected
        if(uri!=null && id!=null)runTask({
            val resolver=ctx.contentResolver
            val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if(it.moveToFirst()) it.getString(0) else null
            } ?: error(localized(R.string.drawer_hub_file_no_name))
            checkNotNull(resolver.openInputStream(uri)).use { vault.add(id,name,it) }
            localized(R.string.drawer_hub_file_added)
        })
    }
    val folderPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()){uri->
        val id=selected
        if(uri!=null && id!=null) runTask({local.setOutput(id,uri);localized(R.string.drawer_hub_folder_set)})
    }
    val snap=detail?.takeIf { it.project.id==selected }
    val current=snap?.project
    val editor=edit
    val pending=confirm
    val visible=chats.filter { owners[it.directory]==selected && it.title.contains(search,true) }
    val title=when {
        pending!=null -> stringResource(R.string.drawer_hub_confirm_removal)
        editor!=null -> stringResource(editor.kind.titleRes)
        selected==null -> stringResource(R.string.drawer_hub_projects)
        else -> current?.name ?: stringResource(R.string.drawer_hub_project_fallback)
    }
    Dialog(onDismissRequest={back()},properties=DialogProperties(usePlatformDefaultWidth=false,
        dismissOnClickOutside=false,securePolicy=SecureFlagPolicy.SecureOn)){
        Surface(modifier=Modifier.fillMaxSize(),color=Color.Black,contentColor=chalk){
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal=16.dp)){
                Row(Modifier.fillMaxWidth().heightIn(min=60.dp),verticalAlignment=Alignment.CenterVertically){
                    IconButton(onClick={back()},enabled=!busy){
                        OpenCodeIcon(if(selected==null && editor==null)SFSymbol.Xmark else SFSymbol.ChevronLeft,stringResource(CoreR.string.common_back),size=21.dp)
                    }
                    Text(title,Modifier.weight(1f),fontSize=20.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(current!=null && editor==null && pending==null)
                        IconButton(onClick={edit=HubEdit(HubEditKind.Rename,current.name)},enabled=!busy){OpenCodeIcon(SFSymbol.Pencil,stringResource(CoreR.string.common_rename))}
                }
                if(busy)LinearProgressIndicator(Modifier.fillMaxWidth(),color=chalk,trackColor=line)
                if(message.isNotBlank()) Text(message,color=chalk,fontSize=13.sp,modifier=Modifier.padding(vertical=10.dp))
                if(busy && editor==null && pending==null) { Box(Modifier.weight(1f)) }
                else if(pending!=null && current!=null) {
                    Text(stringResource(R.string.drawer_hub_remove_confirm,pending.name),color=gray)
                    Row {
                        TextButton(onClick={confirm=null}){Text(stringResource(CoreR.string.common_cancel),color=chalk)}
                        TextButton(onClick={runTask({
                            if(pending.kind==HubEditKind.Skill)vault.removeSkill(current.id,pending.name) else vault.remove(current.id,pending.name)
                            localized(R.string.drawer_hub_removed)
                        })}){Text(stringResource(CoreR.string.common_remove),color=Color(0xFFFF8080))}
                    }
                } else if(editor!=null) key(editor) {
                    var name by remember { mutableStateOf(editor.name) }
                    var body by remember { mutableStateOf(editor.text) }
                    var enabled by remember { mutableStateOf(editor.enabled) }
                    val skill=editor.kind==HubEditKind.Skill
                    Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                        if(editor.kind==HubEditKind.NewProject || editor.kind==HubEditKind.Rename || (skill && editor.name.isBlank()))
                            HubField(name,if(skill)stringResource(R.string.drawer_hub_skill_example) else stringResource(R.string.drawer_hub_project_name_hint)){name=it}
                        if(skill || editor.kind==HubEditKind.Instructions || editor.kind==HubEditKind.Memory){
                            Text(if(skill)stringResource(R.string.drawer_hub_skill_hint)
                                else if(editor.kind==HubEditKind.Memory)stringResource(R.string.drawer_hub_memory_hint)
                                else stringResource(R.string.drawer_hub_instructions_hint),color=gray)
                            HubField(body,if(skill)stringResource(R.string.drawer_hub_skill_content_hint) else stringResource(R.string.drawer_hub_write_hint),true){body=it}
                        }
                        if(skill) Row(verticalAlignment=Alignment.CenterVertically){
                            Text(stringResource(R.string.drawer_hub_enable_in_project),Modifier.weight(1f))
                            Switch(checked=enabled,onCheckedChange={enabled=it})
                        }
                        HubRow(SFSymbol.Checkmark,stringResource(CoreR.string.common_save)){
                            val nextName=name;val nextBody=body;val toggle=enabled
                            var target=selected
                            runTask({
                                when(editor.kind){
                                    HubEditKind.NewProject -> target=vault.create(nextName).id
                                    HubEditKind.Rename -> vault.rename(requireNotNull(target),nextName)
                                    HubEditKind.Skill -> vault.saveSkill(requireNotNull(target),nextName,nextBody,toggle,editor.name.isEmpty())
                                    else -> vault.saveText(requireNotNull(target),editor.kind==HubEditKind.Memory,nextBody,editor.text)
                                }
                                localized(R.string.drawer_hub_saved)
                            },{selected=target})
                        }
                        if(skill && editor.name.isNotBlank()) TextButton(onClick={confirm=editor}){Text(stringResource(R.string.drawer_hub_remove_skill),color=Color(0xFFFF8080))}
                    }
                } else if(selected==null) {
                    LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(vertical=8.dp)){
                        item { HubRow(SFSymbol.FolderBadgePlus,stringResource(R.string.drawer_hub_new_project),stringResource(R.string.drawer_hub_new_project_detail),SFSymbol.Plus){ edit=HubEdit(HubEditKind.NewProject) } }
                        item { HubRow(SFSymbol.TextBubble,stringResource(R.string.drawer_hub_all_conversations)){choose(null)} }
                        item { HubField(search,stringResource(R.string.drawer_hub_search_project)){search=it} }
                        items(entries.filter { it.name.contains(search,true) },key={it.id}) { project ->
                            val total=chats.count { owners[it.directory]==project.id }
                            HubRow(SFSymbol.Folder,project.name,pluralStringResource(R.plurals.drawer_hub_conversations,total,total)){
                                search="";message="";selected=project.id
                            }
                        }
                    }
                } else if(current!=null && snap!=null) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical=8.dp),horizontalArrangement=Arrangement.spacedBy(7.dp)){
                        listOf(stringResource(R.string.drawer_hub_tab_chats),stringResource(R.string.drawer_hub_tab_files),stringResource(R.string.drawer_hub_instructions),stringResource(R.string.drawer_hub_tab_skills)).forEachIndexed { index,label ->
                            Text(label,color=if(index==tab)Color.Black else chalk,fontSize=14.sp,fontWeight=FontWeight.Medium,
                                modifier=Modifier.background(if(index==tab)chalk else cell,RoundedCornerShape(12.dp))
                                    .clickable { tab=index;message="";search="" }.padding(horizontal=15.dp,vertical=13.dp))
                        }
                    }
                    key(tab,current.id) {
                        LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(vertical=8.dp)) {
                            when(tab){
                                0 -> {
                                    item {HubRow(SFSymbol.SquareAndPencil,stringResource(R.string.drawer_hub_new_chat),current.name){start(current)}}
                                    item {HubRow(SFSymbol.TextBubble,stringResource(R.string.drawer_hub_filter_sidebar),stringResource(R.string.drawer_hub_filter_sidebar_detail)){choose(current)}}
                                    item {HubField(search,stringResource(R.string.drawer_hub_search_this_list)){search=it}}
                                    if(visible.isEmpty())item {Text(stringResource(R.string.drawer_hub_no_conversations),color=gray)}
                                    items(visible,key={it.id}) { chat ->
                                        HubRow(SFSymbol.TextBubble,chat.title){open(current,chat.id)}
                                    }
                                }
                                1 -> {
                                    item {HubRow(SFSymbol.Folder,stringResource(R.string.drawer_hub_folder_new_chats),snap.output.ifEmpty{stringResource(R.string.drawer_hub_private_storage)}){folderPicker.launch(null)}}
                                    if(snap.output.isNotEmpty())item { TextButton(onClick={runTask({local.setOutput(current.id,null);localized(R.string.drawer_hub_private_folder_selected)})}){Text(stringResource(R.string.drawer_hub_use_private_folder),color=chalk)} }
                                    item {HubRow(SFSymbol.Plus,stringResource(R.string.drawer_hub_add_file),stringResource(R.string.drawer_hub_add_file_detail)){filePicker.launch(arrayOf("*/*"))}}
                                    item {Text(stringResource(R.string.drawer_hub_files_note),color=gray,fontSize=13.sp)}
                                    items(snap.files,key={it.path}) { file ->
                                        HubRow(SFSymbol.DocOnDoc,file.name,""+((file.length()+1023)/1024)+" KiB",SFSymbol.Trash){confirm=HubEdit(HubEditKind.File,file.name)}
                                    }
                                }
                                2 -> {
                                    item {HubRow(SFSymbol.Pencil,stringResource(R.string.drawer_hub_instructions),snap.instructions.ifBlank{stringResource(R.string.drawer_hub_instructions_placeholder)}){edit=HubEdit(HubEditKind.Instructions,text=snap.instructions)}}
                                    item {HubRow(SFSymbol.DocOnDoc,stringResource(R.string.drawer_hub_memory),snap.notes.ifBlank{stringResource(R.string.drawer_hub_memory_placeholder)}){edit=HubEdit(HubEditKind.Memory,text=snap.notes)}}
                                    item {Text(stringResource(R.string.drawer_hub_memory_note),color=gray,fontSize=13.sp)}
                                }
                                3 -> {
                                    item {HubRow(SFSymbol.Plus,stringResource(R.string.drawer_hub_create_skill),stringResource(R.string.drawer_hub_create_skill_detail)){edit=HubEdit(HubEditKind.Skill)}}
                                    items(snap.skills,key={it.name}) { item ->
                                        HubRow(if(item.enabled)SFSymbol.CheckmarkCircleFill else SFSymbol.Circle,item.name,
                                            if(item.enabled)stringResource(R.string.drawer_hub_enabled) else stringResource(R.string.drawer_hub_disabled),SFSymbol.Pencil){edit=HubEdit(HubEditKind.Skill,item.name,item.body,item.enabled)}
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
