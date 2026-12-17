package ai.opencode.app.local

import java.net.InetAddress
import java.util.Base64

/** Port of instalar-termux's warp-cli adapter; no installer or shell evaluation. */
object InstallerWarpPolicy {
    val endpoints = listOf("188.114.97.1:2408", "188.114.96.1:2408", "188.114.99.1:2408", "188.114.98.1:2408", "162.159.195.1:2408", "162.159.192.1:2408", "engage.cloudflareclient.com:2408")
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
        return profile.lineSequence().joinToString("\n") { if (it.startsWith("Endpoint =")) "Endpoint = $endpoint" else it } + "\n[http]\nBindAddress = 127.0.0.1:$port\n" +
            if (proxyPassword == null) "" else "Username = opencode\nPassword = $proxyPassword\n"
    }
}
