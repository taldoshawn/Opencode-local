package ai.opencode.feature.system.intents

import ai.opencode.core.log.AppLog
import ai.opencode.feature.system.SessionDirectory
import ai.opencode.feature.system.SystemAction
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URLEncoder

/**
 * Every published session, by title and project name only, in the platform's on-device search index
 * (AppSearch platform storage, Android 12+; older versions skip it).
 *
 * Documents use the shape of AndroidX's `builtin:Thing` (`name`, `alternateNames`,
 * `description`, `url`, `potentialActions`) and are displayed by the system, so system search
 * surfaces that read AppSearch (Pixel Launcher's on-device search, where the device offers it)
 * can find them; a result's `url` is the session's `opencode://session/<id>?server=<key>` link,
 * which the app routes like any link. Launchers without AppSearch search the quick actions.
 *
 * An item's ID is its session's scoped ID (`<serverKey>:<sessionID>`), its namespace (Spotlight's
 * domain) the server key; only what changed is indexed, sessions that left the list are removed,
 * and a forgotten server's whole namespace goes. Failures are logged and otherwise ignored.
 */
internal object SystemSearchIndex {
    private val lock = Mutex()

    /** Indexes what changed and removes what left the list (a deletion, or a session that aged out of it). */
    suspend fun index(context: Context, server: SessionDirectory.Server, previous: SessionDirectory.Server?) = lock.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@withLock
        try {
            SystemSearchIndexPlatform.index(context, server, previous)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            AppLog.app.debug { "System search skipped ${error::class.java.simpleName}" }
        }
    }

    /** Removes a forgotten server's sessions. */
    suspend fun remove(context: Context, serverKey: String) = lock.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return@withLock
        try {
            SystemSearchIndexPlatform.remove(context, serverKey)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            AppLog.app.debug { "System search skipped ${error::class.java.simpleName}" }
        }
    }

    /** The session's scoped ID. */
    fun identifier(serverKey: String, sessionID: String): String = "$serverKey:$sessionID"

    /** The link a search result opens (`SystemAction.fromUrl`'s `opencode://session/<id>?server=<key>`). */
    fun url(serverKey: String, sessionID: String): String =
        "${SystemAction.URL_SCHEME}://session/${encode(sessionID)}?server=${encode(serverKey)}"

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
}
