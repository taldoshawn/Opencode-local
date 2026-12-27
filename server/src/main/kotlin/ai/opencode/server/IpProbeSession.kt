package ai.opencode.server

/**
 * The local WARP/IP probe runs as an ordinary session on the same server. The app hides it from
 * lists, active status, events and notifications, and never reads its metadata or transcript.
 */
object IpProbeSession {
    const val PREFIX = "ses_probe"

    fun matches(sessionID: String?): Boolean = sessionID != null && sessionID.startsWith(PREFIX)
}
