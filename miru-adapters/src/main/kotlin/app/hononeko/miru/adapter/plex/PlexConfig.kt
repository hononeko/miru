package app.hononeko.miru.adapter.plex

import app.hononeko.miru.config.MediaServersConfig

/**
 * Adapter-local connection configuration for [PlexMediaServerAdapter] and [PlexNotificationListener].
 */
data class PlexConfig(
    val baseUrl: String = "",
    val token: String = "",
    val pollIntervalSeconds: Int = MediaServersConfig.DEFAULT_POLL_INTERVAL_SECONDS,
    val requestTimeoutSeconds: Int = MediaServersConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val websocketEnabled: Boolean = true,
    val clientIdentifier: String? = null,
    val plexTvBaseUrl: String = DEFAULT_PLEX_TV_BASE_URL,
) {
    val isStaticConfigured: Boolean
        get() = baseUrl.isNotBlank() && token.isNotBlank()

    override fun toString(): String =
        "PlexConfig(baseUrl=$baseUrl, token=***, pollIntervalSeconds=$pollIntervalSeconds, " +
            "requestTimeoutSeconds=$requestTimeoutSeconds, websocketEnabled=$websocketEnabled, " +
            "clientIdentifier=$clientIdentifier, plexTvBaseUrl=$plexTvBaseUrl)"

    companion object {
        const val DEFAULT_PLEX_TV_BASE_URL = MediaServersConfig.DEFAULT_PLEX_TV_BASE_URL
    }
}
