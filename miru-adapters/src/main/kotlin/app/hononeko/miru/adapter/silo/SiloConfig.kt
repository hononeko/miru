package app.hononeko.miru.adapter.silo

import app.hononeko.miru.config.MediaServersConfig

data class SiloConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val pollIntervalSeconds: Int = MediaServersConfig.DEFAULT_POLL_INTERVAL_SECONDS,
    val requestTimeoutSeconds: Int = MediaServersConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val websocketEnabled: Boolean = true,
    val clientIdentifier: String? = null,
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank()

    override fun toString(): String =
        "SiloConfig(baseUrl=$baseUrl, apiKey=***, pollIntervalSeconds=$pollIntervalSeconds, " +
            "requestTimeoutSeconds=$requestTimeoutSeconds, websocketEnabled=$websocketEnabled, " +
            "clientIdentifier=$clientIdentifier)"
}
