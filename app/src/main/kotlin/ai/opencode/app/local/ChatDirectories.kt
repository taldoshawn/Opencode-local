package ai.opencode.app.local

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File
import java.util.UUID
import ai.opencode.server.model.OpenCodeProject

/** Chat roots are opaque siblings, never a shared checkout. Existing chats are not moved. */
internal class ChatDirectories(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = context.getSharedPreferences("chat-roots-v1", Context.MODE_PRIVATE)
    // Android 11+ grants shared storage with All files access; Android 10 (API 29) uses legacy storage and WRITE_EXTERNAL_STORAGE.
    private fun externalReady(): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else appContext.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    private val privateRoot = File(context.noBackupFilesDir,"standalone/projects").canonicalFile
    val vault = ai.opencode.server.project.ProjectVault(context.noBackupFilesDir.resolve("standalone"))
    private val marker = Regex("oc-chat-[a-f0-9]{32}")
    private fun root(parent: File, tag: String): File {
        val folder = File(parent,"oc-chat-$tag")
        check(folder.absoluteFile == folder.canonicalFile && parent.isDirectory && parent.canWrite())
        check(folder.mkdir() || folder.isDirectory)
        require(folder.canonicalFile == folder.absoluteFile && folder.canWrite())
        return folder
    }
    private fun parentFor(tree: Uri): File {
        require(tree.authority == "com.android.externalstorage.documents") { "Selecione o armazenamento interno." }
        check(externalReady()) { "Ative o acesso a arquivos em Armazenamento ou use Importar cópia." }
        val id = DocumentsContract.getTreeDocumentId(tree)
        val parts = id.substringAfter(':').split('/')
        require(id.startsWith("primary:") && parts.none { it.isBlank() || it=="." || it==".." || marker.matches(it) })
        require(!parts.first().equals("Android",true))
        val base = Environment.getExternalStorageDirectory().canonicalFile
        val parent = File(base,parts.joinToString("/"))
        check(parent.canonicalFile == parent.absoluteFile && parent.toPath().startsWith(base.toPath()))
        return parent
    }
    fun output(id:String,tree:Uri?) {
        vault.output(id,tree?.let { parentFor(it).path }.orEmpty())
    }
    fun device(tree:Uri):OpenCodeProject {
        val folder=root(parentFor(tree),tag(null))

        check(prefs.edit().putBoolean(folder.path,true).commit())
        return OpenCodeProject(folder.path,folder.name,folder.path)
    }
    fun approved(directory: File): Boolean {
        val dir=directory.canonicalFile
        return (dir!=privateRoot && dir.toPath().startsWith(privateRoot.toPath())) ||
            (marker.matches(dir.name) && prefs.getBoolean(dir.path,false) && externalReady())
    }
    fun approvedFile(file: File): Boolean = generateSequence(file.canonicalFile.parentFile) { it.parentFile }.any { approved(it) }
    fun prepare(directory: String, id: String?): String {
        val parent=File(directory).canonicalFile
        check(approved(parent) && parent.isDirectory) { "Pasta não autorizada." }
        val project=vault.member(parent.path)
        val imported=prefs.getBoolean("import:"+parent.path,false)
        if(project.isNotEmpty() && !imported) {
            val output=vault.output(project)
            val location=if(output.isBlank()) privateRoot else {
                val storage=Environment.getExternalStorageDirectory().canonicalFile
                val target=File(output)
                check(externalReady() && target.canonicalFile==target &&
                    target.toPath().startsWith(storage.toPath()) && storage!=target && target.isDirectory)
                target
            }
            val fresh=root(location,tag(id?.let { project+"/"+it }))
            if(location!=privateRoot) check(prefs.edit().putBoolean(fresh.path,true).commit())
            vault.attach(project,fresh)
            return fresh.path
        }
        // A fresh external slot or a one-off SAF import is already a distinct directory.
        if (prefs.getBoolean(parent.path,false) || imported) {
            if (id == null) {
                synchronized(lock) {
                    val key="owner:"+parent.path
                    if(!prefs.contains(key)) {
                        check(prefs.edit().putString(key,"anonymous:"+tag(null)).commit())
                        return parent.path
                    }
                }
                if(parent.parentFile==privateRoot) return root(privateRoot,tag(null)).path
                val fresh=root(requireNotNull(parent.parentFile),tag(null))
                check(prefs.edit().putBoolean(fresh.path,true).commit())
                return fresh.path
            }
            synchronized(lock) {
                val owner=prefs.getString("owner:"+parent.path,null)
                if(owner==null) check(prefs.edit().putString("owner:"+parent.path,id).commit())
                else if(owner!=id) {
                    if (parent.parentFile==privateRoot) return root(privateRoot,tag(id)).path
                    val fresh=root(requireNotNull(parent.parentFile),tag(id))
                    check(prefs.edit().putBoolean(fresh.path,true).putString("owner:"+fresh.path,id).commit())
                    return fresh.path
                }
            }
            return parent.path
        }
        // A legacy, unindexed chat must not be treated as a shared project.
        return root(privateRoot,tag(id?.let { parent.name+"/"+it })).path
    }
    fun imported(dir: File) { check(prefs.edit().putBoolean("import:"+dir.canonicalPath,true).commit()) }
    private fun tag(id: String?) = (id?.let { UUID.nameUUIDFromBytes(it.toByteArray()) } ?: UUID.randomUUID()).toString().replace("-","")
    companion object { private val lock=Any() }
}
