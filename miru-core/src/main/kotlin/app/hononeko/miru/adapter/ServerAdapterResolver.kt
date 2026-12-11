package app.hononeko.miru.adapter

/**
 * Resolves active [MediaServerAdapter] instances by server ID or across all configured servers,
 * decoupling application services from concrete runtime managers and single-provider fallbacks.
 */
interface ServerAdapterResolver {
    suspend fun adapterForServer(serverId: String?): MediaServerAdapter?

    suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>>

    fun configuredBaseUrls(): List<String> = emptyList()

    /**
     * Resolves capabilities for [serverId], defaulting to the resolved adapter's capabilities or
     * [MediaServerCapabilities.FULL] when no server-specific override is registered.
     */
    suspend fun capabilitiesForServer(serverId: String?): MediaServerCapabilities =
        adapterForServer(serverId)?.capabilities ?: MediaServerCapabilities.FULL

    /** Resolves a registered [MediaServerProvider] by its lowercase [serverType], if available. */
    fun providerForType(serverType: String): MediaServerProvider? = null

    companion object {
        /** Convenience resolver wrapping a single [MediaServerAdapter] for standalone or unit-test wiring. */
        fun single(
            adapter: MediaServerAdapter,
            serverId: String? = null,
            baseUrlProvider: () -> String? = { null },
            provider: MediaServerProvider? = null,
        ): ServerAdapterResolver =
            of(
                adapterForServer = { adapter },
                activeServerAdapters = { listOf(serverId to adapter) },
                configuredBaseUrls = { listOfNotNull(baseUrlProvider()?.trim()?.takeIf(String::isNotEmpty)) },
                capabilitiesForServer = { provider?.capabilities ?: adapter.capabilities },
                providerForType = { type ->
                    provider?.takeIf { it.serverType.equals(type, ignoreCase = true) }
                },
            )

        /** Convenience resolver backed by lambdas for custom or test wiring. */
        fun of(
            adapterForServer: suspend (String?) -> MediaServerAdapter?,
            activeServerAdapters: suspend () -> List<Pair<String?, MediaServerAdapter>> = { emptyList() },
            configuredBaseUrls: () -> List<String> = { emptyList() },
            capabilitiesForServer: (suspend (String?) -> MediaServerCapabilities)? = null,
            providerForType: (String) -> MediaServerProvider? = { null },
        ): ServerAdapterResolver =
            object : ServerAdapterResolver {
                override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? = adapterForServer(serverId)

                override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                    activeServerAdapters()

                override fun configuredBaseUrls(): List<String> = configuredBaseUrls()

                override suspend fun capabilitiesForServer(serverId: String?): MediaServerCapabilities =
                    capabilitiesForServer?.invoke(serverId) ?: super.capabilitiesForServer(serverId)

                override fun providerForType(serverType: String): MediaServerProvider? = providerForType(serverType)
            }
    }
}
