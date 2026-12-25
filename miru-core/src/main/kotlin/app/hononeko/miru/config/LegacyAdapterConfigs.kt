package app.hononeko.miru.config

/**
 * Legacy adapter-specific configuration holders isolated out of `AppConfig.kt`.
 *
 * TODO(MRU-308): relocate [PlexConfig] and [JellyfinConfig] into adapter-local packages once
 * provider catalog adapter refactoring (MRU-303) lands.
 */
data class PlexConfig(
    val baseUrl: String = "",
    val token: String = "",
    val pollIntervalSeconds: Int = 20,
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

data class JellyfinConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val pollIntervalSeconds: Int = 20,
    val requestTimeoutSeconds: Int = MediaServersConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val websocketEnabled: Boolean = true,
    val clientIdentifier: String? = null,
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank()

    override fun toString(): String =
        "JellyfinConfig(baseUrl=$baseUrl, apiKey=***, pollIntervalSeconds=$pollIntervalSeconds, " +
            "requestTimeoutSeconds=$requestTimeoutSeconds, websocketEnabled=$websocketEnabled, " +
            "clientIdentifier=$clientIdentifier)"
}
