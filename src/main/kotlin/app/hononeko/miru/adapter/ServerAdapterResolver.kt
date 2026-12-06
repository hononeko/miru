package app.hononeko.miru.adapter

/**
 * Resolves active [MediaServerAdapter] instances by server ID or across all configured servers,
 * decoupling application services from concrete runtime managers and single-provider fallbacks.
 */
interface ServerAdapterResolver {
    suspend fun adapterForServer(serverId: String?): MediaServerAdapter?

    suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>>

    fun configuredBaseUrls(): List<String> = emptyList()

    companion object {
        /** Convenience resolver wrapping a single [MediaServerAdapter] for standalone or unit-test wiring. */
        fun single(
            adapter: MediaServerAdapter,
            serverId: String? = null,
            baseUrlProvider: () -> String? = { null },
        ): ServerAdapterResolver =
            of(
                adapterForServer = { adapter },
                activeServerAdapters = { listOf(serverId to adapter) },
                configuredBaseUrls = { listOfNotNull(baseUrlProvider()?.trim()?.takeIf(String::isNotEmpty)) },
            )

        /** Convenience resolver backed by lambdas for custom or test wiring. */
        fun of(
            adapterForServer: suspend (String?) -> MediaServerAdapter?,
            activeServerAdapters: suspend () -> List<Pair<String?, MediaServerAdapter>> = { emptyList() },
            configuredBaseUrls: () -> List<String> = { emptyList() },
        ): ServerAdapterResolver =
            object : ServerAdapterResolver {
                override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? = adapterForServer(serverId)

                override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> =
                    activeServerAdapters()

                override fun configuredBaseUrls(): List<String> = configuredBaseUrls()
            }
    }
}
