package ai.opencode.feature.system.intents

import ai.opencode.core.log.AppLog
import ai.opencode.core.strings.localized
import ai.opencode.feature.system.R
import ai.opencode.feature.system.SessionDirectory
import android.app.appsearch.AppSearchBatchResult
import android.app.appsearch.AppSearchManager
import android.app.appsearch.AppSearchResult
import android.app.appsearch.AppSearchSchema
import android.app.appsearch.AppSearchSession
import android.app.appsearch.BatchResultCallback
import android.app.appsearch.GenericDocument
import android.app.appsearch.PutDocumentsRequest
import android.app.appsearch.RemoveByDocumentIdRequest
import android.app.appsearch.SearchSpec
import android.app.appsearch.SetSchemaRequest
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** AppSearch storage for [SystemSearchIndex], loaded only on Android 12+. */
@RequiresApi(Build.VERSION_CODES.S)
internal object SystemSearchIndexPlatform {
    private const val DATABASE = "opencode-sessions"
    private const val THING = "builtin:Thing"
    private const val POTENTIAL_ACTION = "builtin:PotentialAction"

    private val executor: Executor = Executors.newSingleThreadExecutor { Thread(it, "SystemSearchIndex") }
    private var session: AppSearchSession? = null

    suspend fun index(context: Context, server: SessionDirectory.Server, previous: SessionDirectory.Server?) {
        val current = server.sessions.mapTo(HashSet()) { it.id }
        val removed = previous?.sessions.orEmpty().map { it.id }.filter { it !in current }
        val unchanged = previous?.sessions.orEmpty().toSet()
        val changed = server.sessions.filter { it !in unchanged }
        if (removed.isEmpty() && changed.isEmpty()) return
        val session = session(context) ?: return
        if (removed.isNotEmpty()) {
            val request = RemoveByDocumentIdRequest.Builder(server.key)
                .addIds(removed.map { SystemSearchIndex.identifier(server.key, it) })
                .build()
            batch("remove") { callback -> session.remove(request, executor, callback) }
        }
        if (changed.isEmpty()) return
        val request = PutDocumentsRequest.Builder()
            .addGenericDocuments(changed.map { document(it, server.key) })
            .build()
        batch("index") { callback -> session.put(request, executor, callback) }
        AppLog.app.debug { "System search indexed changed=${changed.size} removed=${removed.size}" }
    }

    suspend fun remove(context: Context, serverKey: String) {
        val session = session(context) ?: return
        val spec = SearchSpec.Builder().addFilterNamespaces(serverKey).build()
        val result = suspendCancellableCoroutine { continuation ->
            session.remove("", spec, executor) { result: AppSearchResult<Void> -> continuation.resume(result) }
        }
        if (!result.isSuccess) AppLog.app.debug { "System search removal failed code=${result.resultCode}" }
    }

    /** Titles and project names only. */
    internal fun document(session: SessionDirectory.Session, serverKey: String): GenericDocument {
        val url = SystemSearchIndex.url(serverKey, session.id)
        val open = GenericDocument.Builder<GenericDocument.Builder<*>>(serverKey, "${SystemSearchIndex.identifier(serverKey, session.id)}#open", POTENTIAL_ACTION)
            .setPropertyString("name", localized(R.string.system_open_session))
            .setPropertyString("uri", url)
            .build()
        return GenericDocument.Builder<GenericDocument.Builder<*>>(serverKey, SystemSearchIndex.identifier(serverKey, session.id), THING)
            .setPropertyString("name", session.title)
            .apply { session.projectName?.let { setPropertyString("description", it) } }
            .setPropertyString("url", url)
            .setPropertyDocument("potentialActions", open)
            .build()
    }

    private suspend fun session(context: Context): AppSearchSession? {
        session?.let { return it }
        val manager = context.getSystemService(AppSearchManager::class.java) ?: return null
        val created = suspendCancellableCoroutine { continuation ->
            manager.createSearchSession(AppSearchManager.SearchContext.Builder(DATABASE).build(), executor) { result ->
                continuation.resume(result)
            }
        }
        val opened = created.takeIf { it.isSuccess }?.resultValue ?: run {
            AppLog.app.debug { "System search unavailable code=${created.resultCode}" }
            return null
        }
        val schema = suspendCancellableCoroutine { continuation ->
            opened.setSchema(schemaRequest, executor, executor) { result -> continuation.resume(result) }
        }
        if (!schema.isSuccess) {
            AppLog.app.debug { "System search schema rejected code=${schema.resultCode}" }
            opened.close()
            return null
        }
        session = opened
        return opened
    }

    private val schemaRequest: SetSchemaRequest by lazy {
        fun string(name: String, indexed: Boolean, repeated: Boolean = false) =
            AppSearchSchema.StringPropertyConfig.Builder(name)
                .setCardinality(if (repeated) AppSearchSchema.PropertyConfig.CARDINALITY_REPEATED else AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                .setIndexingType(
                    if (indexed) AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES
                    else AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_NONE,
                )
                .setTokenizerType(
                    if (indexed) AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN
                    else AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_NONE,
                )
                .build()
        val action = AppSearchSchema.Builder(POTENTIAL_ACTION)
            .addProperty(string("name", indexed = false))
            .addProperty(string("description", indexed = false))
            .addProperty(string("uri", indexed = false))
            .build()
        val thing = AppSearchSchema.Builder(THING)
            .addProperty(string("name", indexed = true))
            .addProperty(string("alternateNames", indexed = true, repeated = true))
            .addProperty(string("description", indexed = true))
            .addProperty(string("image", indexed = false))
            .addProperty(string("url", indexed = false))
            .addProperty(
                AppSearchSchema.DocumentPropertyConfig.Builder("potentialActions", POTENTIAL_ACTION)
                    .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_REPEATED)
                    .setShouldIndexNestedProperties(false)
                    .build(),
            )
            .build()
        // Displayed by the system is the default; incompatible changes from an earlier build
        // drop the old documents, which the next publish indexes again.
        SetSchemaRequest.Builder().addSchemas(thing, action).setForceOverride(true).build()
    }

    private suspend fun batch(what: String, call: (BatchResultCallback<String, Void>) -> Unit) {
        val failures = suspendCancellableCoroutine { continuation ->
            call(object : BatchResultCallback<String, Void> {
                override fun onResult(result: AppSearchBatchResult<String, Void>) {
                    continuation.resume(result.failures.size)
                }

                override fun onSystemError(throwable: Throwable?) {
                    continuation.resume(-1)
                }
            })
        }
        if (failures != 0) AppLog.app.debug { "System search $what failed count=$failures" }
    }
}
