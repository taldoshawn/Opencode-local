package ai.opencode.app.local

import ai.opencode.server.IpProbeSession
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Port of instalar-termux's PATTERNS and warp-cli adapter; no installer or shell evaluation. */
object InstallerWarpPolicy {
    enum class ErrorKind { Quota, RateLimit, Ignore, Other }
    data class RotationDecision(val run: Boolean, val waitMs: Long = 0, val pause: Boolean = false)

    const val DEFAULT_ATTEMPTS = 15
    const val MIN_ATTEMPTS = 15
    const val MAX_ATTEMPTS = 50
    const val PROBE_MODEL = "opencode/deepseek-v4.1-flash-free"
    const val PROBE_TITLE = "IP probe"
    const val PROBE_ID_PREFIX = IpProbeSession.PREFIX
    const val PROBE_PROMPT = "Reply with exactly the word: pong"
    const val LIMIT_ERROR = "provider.free-limit"
    const val LIMIT_FRESH_MS = 60_000L
    const val PROBE_DONE_MS = 5 * 60_000L
    const val LIMIT_RETRY_MS = 180_000L
    const val LIMIT_RETRIES = 3
    /** Consecutive probe limits after which a run stops rotating and waits for the next retry. */
    const val LIMIT_STOP_STREAK = 3
    const val COOLDOWN_MS = 3_000L
    const val PAUSE_AFTER_STREAK = 10
    const val PAUSE_MS = 180_000L
    const val WARP_MTU = 1280
    const val WARP_KEEPALIVE = 15

    private val noop = Regex("compaction|context length exceeded|context_length_exceeded|maximum context|model not found|invalid model|ProviderModelNotFound|content[-_ ]filter|content policy|content_policy|prompt is too long", RegexOption.IGNORE_CASE)
    private val rate = Regex("rate limit|rate_limit_exceeded|too many requests|status(Code)?[=: ]*429|HTTP 429|\\b429\\b", RegexOption.IGNORE_CASE)
    private val quota = Regex("free usage limit|free usage|used today.?s free messages|free messages.*reset|quota.?exceeded|quota (exceeded|reached|exhausted)|usage limit|out of usage|insufficient credits|payment required|ip (is )?blocked|blocked ip|403.*region|region.*403|free models work in opencode|subscribe to opencode go|opencode\\.ai/go|FreeUsageLimitError|daily (free )?(message|usage) limit|provider\\.free-limit|provider\\.quota|provider\\.go-limit", RegexOption.IGNORE_CASE)

    fun classify(error: String, status: Int? = null, type: String? = null): ErrorKind {
        if (type != null && type.equals(LIMIT_ERROR, true)) return ErrorKind.Quota
        val sample = ((type ?: "") + " " + error).take(16384)
        return when {
            noop.containsMatchIn(sample) -> ErrorKind.Ignore
            quota.containsMatchIn(sample) -> ErrorKind.Quota
            status == 429 || rate.containsMatchIn(sample) -> ErrorKind.RateLimit
            else -> ErrorKind.Other
        }
    }

    fun recoverable(kind: ErrorKind): Boolean = kind == ErrorKind.Quota || kind == ErrorKind.RateLimit

    fun attempts(value: Int?): Int = (value ?: DEFAULT_ATTEMPTS).coerceIn(MIN_ATTEMPTS, MAX_ATTEMPTS)

    fun decision(now: Long, last: Long, streak: Int, pending: Boolean, cooldownMs: Long = COOLDOWN_MS, pauseMs: Long = PAUSE_MS): RotationDecision {
        if (now - last < cooldownMs) return RotationDecision(false, if (pending) cooldownMs - (now - last) else 0)
        if (streak >= PAUSE_AFTER_STREAK) return RotationDecision(false, if (pending) pauseMs else 0, pause = true)
        return RotationDecision(true)
    }

    fun recoveryDelay(failures: Int): Long = minOf(300000L, 5000L shl (failures - 1).coerceIn(0, 6))

    val endpoints = listOf(
        "162.159.192.1:2408",
        "162.159.195.1:2408",
        "162.159.192.1:4198",
        "162.159.192.1:1701",
        "188.114.97.1:4500",
        "162.159.192.1:4500",
        "162.159.193.1:2408",
        "188.114.96.1:2408",
        "162.159.192.1:500",
        "162.159.193.1:500",
        "162.159.193.1:4500",
        "162.159.192.1:854",
        "188.114.97.1:2408",
        "188.114.99.1:2408",
        "188.114.98.1:2408",
        "engage.cloudflareclient.com:2408",
    )

    fun probeSessionId(random: SecureRandom = SecureRandom()): String {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val id = StringBuilder(PROBE_ID_PREFIX)
        while (id.length < 30) id.append(alphabet[random.nextInt(alphabet.length)])
        return id.toString()
    }

    fun recoveryMessageId(event: String): String = "msg_warp_" + MessageDigest.getInstance("SHA-256").digest(event.toByteArray()).take(16).joinToString("") { "%02x".format(it) }

    fun networkKey(ip: String): String {
        require(ip.length <= 64 && ip.matches(Regex("[0-9a-fA-F:.]+")))
        val bytes = InetAddress.getByName(ip).address
        return bytes.take(if (bytes.size == 16) 8 else bytes.size).joinToString("") { "%02x".format(it) }
    }

    /** WireGuard data only: never import PostUp, commands, extra proxy listeners, or arbitrary config sections. */
    fun profile(text: String): String {
        require(text.toByteArray().size <= 16384 && '\u0000' !in text)
        val allowed = mapOf("Interface" to setOf("PrivateKey", "Address", "DNS", "MTU"), "Peer" to setOf("PublicKey", "AllowedIPs", "Endpoint", "PersistentKeepalive", "Reserved"))
        val seen = mutableSetOf<String>(); var section = ""; val keys = mutableMapOf<String, String>(); val output = StringBuilder()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isBlank() || line.startsWith('#') || line.startsWith(';')) continue
            if (line.startsWith('[')) {
                section = line.removePrefix("[").removeSuffix("]")
                require(section in allowed && seen.add(section))
                output.append("[$section]\n"); continue
            }
            require(section.isNotBlank() && '=' in line)
            val key = line.substringBefore('=').trim(); val value = line.substringAfter('=').trim()
            require(key in allowed.getValue(section) && keys.put("$section.$key", value) == null && value.length <= 1024)
            output.append("$key = $value\n")
        }
        for (key in listOf("Interface.PrivateKey", "Peer.PublicKey")) require(Base64.getDecoder().decode(keys.getValue(key)).size == 32)
        require(!keys["Interface.Address"].isNullOrBlank() && !keys["Peer.Endpoint"].isNullOrBlank())
        return output.toString()
    }

    fun withEndpoint(profile: String, endpoint: String, port: Int, proxyPassword: String? = null): String {
        require(endpoint in endpoints && port in 1024..65535)
        require(proxyPassword == null || proxyPassword.matches(Regex("[A-Za-z0-9_-]{16,128}")))
        val output = StringBuilder()
        var section = ""
        var mtu = false
        var keepalive = false
        fun closeSection() {
            if (section == "Interface" && !mtu) { output.append("MTU = $WARP_MTU\n"); mtu = true }
            if (section == "Peer" && !keepalive) { output.append("PersistentKeepalive = $WARP_KEEPALIVE\n"); keepalive = true }
        }
        for (line in profile.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith('[')) {
                closeSection()
                section = line.removePrefix("[").removeSuffix("]")
                output.append(line).append('\n')
                continue
            }
            when {
                section == "Interface" && line.startsWith("MTU =") -> if (!mtu) { output.append("MTU = $WARP_MTU\n"); mtu = true }
                section == "Peer" && line.startsWith("PersistentKeepalive =") -> if (!keepalive) { output.append("PersistentKeepalive = $WARP_KEEPALIVE\n"); keepalive = true }
                section == "Peer" && line.startsWith("Endpoint =") -> output.append("Endpoint = $endpoint\n")
                else -> output.append(line).append('\n')
            }
        }
        closeSection()
        output.append("[http]\nBindAddress = 127.0.0.1:$port\n")
        if (proxyPassword != null) output.append("Username = opencode\nPassword = $proxyPassword\n")
        return output.toString()
    }
}
