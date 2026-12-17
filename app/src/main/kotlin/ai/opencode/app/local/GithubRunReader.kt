package ai.opencode.app.local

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
    suspend fun read(resource: String): String = withContext(Dispatchers.IO) {
        require(Regex("/repos/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*/actions/runs/[0-9]{1,20}(/jobs\\?per_page=25&page=[1-4])?").matches(resource))
        val server = LocalIntegrations(files).read().optJSONObject("mcp")?.optJSONObject("servers")?.optJSONObject("github")
        val auth = server?.takeIf {
            it.optString("type") == "remote" && it.optBoolean("enabled",true) &&
                it.optString("url").trimEnd('/') in setOf("https://api.githubcopilot.com/mcp/x/all","https://api.githubcopilot.com/mcp")
        }?.optJSONObject("headers")?.optString("Authorization")?.takeIf { it.matches(Regex("Bearer [a-zA-Z0-9_.-]+")) }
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
                401 -> throw RunReadException("Autenticação do GitHub recusada.")
                403 -> {
                    val retry = retryAfter(request)
                    throw RunReadException(
                        if (retry == null) "Acesso negado pelo GitHub." else "Limite de consultas do GitHub atingido.",
                        retry,
                    )
                }
                429 -> throw RunReadException("Limite de consultas do GitHub atingido.", retryAfter(request) ?: 60_000L)
                404 -> throw RunReadException("Execução ausente ou privada. Confira o acesso de leitura a Actions.")
                in 500..599 -> throw RunReadException("GitHub temporariamente indisponível.", retryAfter(request) ?: 15_000L)
                else -> throw RunReadException("Falha ao consultar o GitHub.")
            }
            val bytes = request.inputStream.use { it.readNBytes(512001) }
            require(bytes.size <= 512000) { "Resposta grande demais. Abra a execução no GitHub." }
            bytes.toString(Charsets.UTF_8)
        } catch (_: IOException) {
            throw RunReadException("Falha de conexão com o GitHub.", 15_000L)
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
