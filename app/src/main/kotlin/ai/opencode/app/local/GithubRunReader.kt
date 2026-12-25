package ai.opencode.app.local

import ai.opencode.app.R
import ai.opencode.core.io.readUpToCompat
import ai.opencode.core.strings.localized

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import ai.opencode.feature.transcript.rows.GitHubRunMonitor
import ai.opencode.feature.transcript.rows.RunReadException
import java.io.IOException
import java.net.URL
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext

internal class GithubRunReader(private val files: LocalFiles) {
    fun authorization(): String? {
        val server = LocalIntegrations(files).read().optJSONObject("mcp")?.optJSONObject("servers")?.optJSONObject("github")
        return server?.takeIf {
            it.optString("type") == "remote" && it.optBoolean("enabled",true) &&
                it.optString("url").trimEnd('/') in setOf("https://api.githubcopilot.com/mcp/x/all","https://api.githubcopilot.com/mcp")
        }?.optJSONObject("headers")?.optString("Authorization")?.takeIf { it.matches(Regex("Bearer [a-zA-Z0-9_.-]+")) }
    }

    fun checkRepository(input: String): String {
        val repo = input.removePrefix("https://github.com/").trimEnd('/').removeSuffix(".git")
        if (!Regex("[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,99}/[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,99}").matches(repo))
            return localized(R.string.local_github_enter_repo)
        val auth = authorization() ?: return localized(R.string.local_github_save_token_first)
        val request = URL("https://api.github.com/repos/$repo").openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = 8000
            request.readTimeout = 12000
            request.setRequestProperty("Accept","application/vnd.github+json")
            request.setRequestProperty("Authorization",auth)
            return when (request.responseCode) {
                200 -> {
                    val bytes = request.inputStream.use { it.readUpToCompat(262144) }
                    val data = org.json.JSONObject(bytes.toString(Charsets.UTF_8))
                    localized(R.string.local_github_metadata, data.getString("full_name"), data.optString("default_branch", "—"))
                }
                301, 302, 307, 308 -> localized(R.string.local_github_moved)
                401 -> localized(R.string.local_github_token_invalid)
                403, 429 -> retryAfter(request)?.let { localized(R.string.local_github_rate_limited, it / 1000) }
                    ?: localized(R.string.local_github_access_denied)
                404 -> localized(R.string.local_github_check_name)
                else -> localized(R.string.local_github_http_status, request.responseCode)
            }
        } finally { request.disconnect() }
    }

    suspend fun read(resource: String): String = withContext(Dispatchers.IO) {
        require(Regex("/repos/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*/actions/runs/[0-9]{1,20}(/(?:jobs|artifacts)\\?per_page=25&page=[1-8])?").matches(resource))
        val auth = authorization()
        val request = URL("https://api.github.com$resource").openConnection() as HttpsURLConnection
        try {
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.connectTimeout = 8000
            request.readTimeout = 12000
            request.setRequestProperty("Accept","application/vnd.github+json")
            if (auth != null) request.setRequestProperty("Authorization",auth)
            when (request.responseCode) {
                200 -> Unit
                401 -> throw RunReadException(localized(R.string.local_github_auth_refused))
                403 -> {
                    val retry = retryAfter(request)
                    throw RunReadException(
                        if (retry == null) localized(R.string.local_github_access_denied_short) else localized(R.string.local_github_query_limit),
                        retry,
                    )
                }
                429 -> throw RunReadException(localized(R.string.local_github_query_limit), retryAfter(request) ?: 60_000L)
                404 -> throw RunReadException(localized(R.string.local_github_run_missing))
                in 500..599 -> throw RunReadException(localized(R.string.local_github_unavailable), retryAfter(request) ?: 15_000L)
                else -> throw RunReadException(localized(R.string.local_github_query_failed))
            }
            val bytes = request.inputStream.use { it.readUpToCompat(512001) }
            require(bytes.size <= 512000) { localized(R.string.local_github_response_too_large) }
            bytes.toString(Charsets.UTF_8)
        } catch (_: IOException) {
            throw RunReadException(localized(R.string.local_github_connection_failed), 15_000L)
        } finally {
            request.disconnect()
        }
    }

    private fun retryAfter(request: HttpsURLConnection): Long? {
        val now = Instant.now().epochSecond
        val header = request.getHeaderField("Retry-After")?.trim()
        val seconds = header?.toLongOrNull()
            ?: header?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() - now }.getOrNull() }
            ?: if (request.getHeaderField("X-RateLimit-Remaining") == "0") {
                request.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()?.minus(now) ?: 60L
            } else null
        return seconds?.coerceIn(1, Long.MAX_VALUE / 1000)?.times(1000)
    }
}

internal object LocalGithubRuns : DependencyKey<GitHubRunMonitor> {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var monitor: GitHubRunMonitor? = null

    override val liveValue: GitHubRunMonitor
        get() = monitor ?: synchronized(this) {
            monitor ?: run {
                val context = dependency(AppContext)
                val prefs = context.getSharedPreferences("github-run-monitor", android.content.Context.MODE_PRIVATE)
                val saved = prefs.getStringSet("active-runs", emptySet()).orEmpty().take(3)
                val reader = GithubRunReader(LocalDeviceSettings(context).files)
                GitHubRunMonitor(
                    scope,
                    onActiveChanged = { active -> prefs.edit().putStringSet("active-runs", active).apply() },
                    read = reader::read,
                ).also { monitor ->
                    for (link in saved) monitor.start(link)
                    this.monitor = monitor
                }
            }
        }

    override val testValue = GitHubRunMonitor(scope) { error("Fixture GitHub reader not installed") }
}
