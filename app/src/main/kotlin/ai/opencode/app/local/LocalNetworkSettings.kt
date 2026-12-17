package ai.opencode.app.local

import ai.opencode.core.sharing.SharedKey
import ai.opencode.core.sharing.shared
import java.net.URI

object LocalNetworkSettings {
    private val proxyKey = SharedKey.keychain("standalone-network-proxy-v1", "")
    private val warpEnabledKey = SharedKey.keychain("standalone-warp-enabled-v1", "0")
    private val warpTermsKey = SharedKey.keychain("standalone-warp-terms-v1", "0")
    fun warpEnabled(): Boolean = shared(warpEnabledKey).value == "1"
    fun setWarpEnabled(value: Boolean) = shared(warpEnabledKey).set(if (value) "1" else "0")
    fun warpTermsAccepted(): Boolean = shared(warpTermsKey).value == "1"
    fun acceptWarpTerms() = shared(warpTermsKey).set("1")
    fun proxy(): String = shared(proxyKey).value
    fun setProxy(value: String) {
        val proxy = value.trim()
        if (proxy.isNotEmpty()) {
            val uri = URI(proxy)
            require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.fragment == null && uri.query == null && uri.path.orEmpty() in setOf("", "/"))
            require(uri.port in 1..65535)
        }
        shared(proxyKey).set(proxy)
    }
}
