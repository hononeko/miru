package app.hononeko.miru.runtime

import app.hononeko.miru.LazyCloseableHttpClient
import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.providers.createBuiltInMediaServerProviders
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.adapter.silo.SiloDeviceLoginClient
import app.hononeko.miru.adapter.silo.createSiloHttpClient
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.session.LiveActiveSessionRepository

/**
 * Early media-server infrastructure built directly on [PersistenceRuntime] with zero dependence on
 * auth, analytics, or integrations so downstream runtimes receive concrete [mediaServerRegistry] and
 * [sectionAccessChecker] instances without circular `AtomicReference` back-pointers.
 */
internal data class MediaServerInfrastructure(
    val mediaServerHttpEngine: SharedMediaServerHttpEngine,
    val jellyfinQuickConnectHttpClient: LazyCloseableHttpClient,
    val jellyfinQuickConnectClient: JellyfinQuickConnectClient,
    val siloDeviceLoginHttpClient: LazyCloseableHttpClient,
    val siloDeviceLoginClient: SiloDeviceLoginClient,
    val excludedSectionsProvider: suspend (String) -> Set<String>,
    val mediaServerRegistry: MediaServerRegistry,
    val liveActiveSessionRepository: LiveActiveSessionRepository,
    val sectionAccessChecker: MediaSectionAccessChecker,
) : RuntimeBundle {
    override val name: String = "media-server-infrastructure"

    override val cacheInvalidatables: List<CacheInvalidatable> =
        listOf(
            CacheInvalidatable { mediaServerRegistry.invalidateSummaries() },
            CacheInvalidatable { liveActiveSessionRepository.invalidateCache() },
            CacheInvalidatable { sectionAccessChecker.invalidateCache() },
        )

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        listOf(
            leaderManagedLifecycle(
                name = "realtime-pipeline",
                start = mediaServerRegistry::start,
                stop = mediaServerRegistry::stop,
            ),
        )

    override val closeables: List<AutoCloseable> =
        listOf(
            siloDeviceLoginHttpClient,
            jellyfinQuickConnectHttpClient,
            mediaServerHttpEngine,
        )
}

internal fun createMediaServerInfrastructure(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    isCacheActive: () -> Boolean,
): MediaServerInfrastructure {
    val cleanup = StartupCleanupStack()
    cleanup.registerCloseable("media-server-http-engine", mediaServerHttpEngine)
    return try {
        val jellyfinQuickConnectHttpClient =
            LazyCloseableHttpClient { createJellyfinHttpClient(engine = mediaServerHttpEngine.engine) }
        cleanup.registerCloseable("jellyfin-quick-connect-http-client", jellyfinQuickConnectHttpClient)
        val jellyfinQuickConnectClient = JellyfinQuickConnectClient({ jellyfinQuickConnectHttpClient.client }, appVersion)
        val siloDeviceLoginHttpClient =
            LazyCloseableHttpClient { createSiloHttpClient(engine = mediaServerHttpEngine.engine) }
        cleanup.registerCloseable("silo-device-login-http-client", siloDeviceLoginHttpClient)
        val siloDeviceLoginClient = SiloDeviceLoginClient({ siloDeviceLoginHttpClient.client })
        val excludedSectionsProvider: suspend (String) -> Set<String> = { sid ->
            persistenceRuntime.libraryExclusionRepository.findByServer(sid).getOrNull().orEmpty()
        }
        val secretDecryptor = mediaServerSecretDecryptor(appConfig.security.encryptionKey)
        val enabledFeatures = appConfig.enabledFeatures()
        val featurePolicy = MediaFeaturePolicy(enabledFeatures)
        val providers =
            createBuiltInMediaServerProviders(
                sharedHttpEngine = mediaServerHttpEngine,
                plexTvBaseUrl = appConfig.mediaServers.plexTvBaseUrl,
                jellyfinRevokeApiKey = { baseUrl, apiKey, deviceId ->
                    jellyfinQuickConnectClient.deleteApiKey(baseUrl, apiKey, apiKey, deviceId)
                },
                jellyfinDefaultDeviceId = "miru",
                enabledFeatures = enabledFeatures,
            )
        val runtimeFactory =
            ServerRuntimeFactory { provider, runtimeKey, options, targetServerId, onServerIdResolved ->
                ServerInstanceRuntime(
                    provider = provider,
                    options = options,
                    databaseHandle = persistenceRuntime.databaseHandle,
                    sessionConfig = appConfig.session,
                    mediaServerRepository = persistenceRuntime.mediaServerRepository,
                    secretDecryptor = secretDecryptor,
                    userRepository = persistenceRuntime.userRepository,
                    playbackHistoryRepository = persistenceRuntime.playbackWriteRepository,
                    transactionRunner = persistenceRuntime.transactionRunner,
                    targetServerId = targetServerId,
                    runtimeKey = runtimeKey,
                    onServerIdResolved = onServerIdResolved,
                    excludedSectionsProvider = excludedSectionsProvider,
                    libraryRepository = persistenceRuntime.libraryRepository,
                    featurePolicy = featurePolicy,
                    ignoredUsersProvider = { sid ->
                        persistenceRuntime.trackingIgnoredUsersSnapshot
                            .ignoredUsersForServer(sid)
                            .getOrNull()
                            .orEmpty()
                    },
                )
            }
        val mediaServerRegistry =
            MediaServerRegistry(
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                providers = providers,
                mediaServersConfig = appConfig.mediaServers,
                runtimeFactory = runtimeFactory,
                enabledFeatures = enabledFeatures,
                onSkippedDisabledServer = { sid ->
                    persistenceRuntime.activeSessionRepository.deleteStaleMissing(sid, emptySet())
                },
            )
        val liveActiveSessionRepository =
            LiveActiveSessionRepository(
                delegate = persistenceRuntime.activeSessionRepository,
                enginesProvider = { mediaServerRegistry.runtimes.map { it.sessionEngine } },
                mediaServerRepository = persistenceRuntime.mediaServerRepository,
                useLiveEngines = isCacheActive,
                topologyVersionProvider = { mediaServerRegistry.topologyVersion() },
                featurePolicy = mediaServerRegistry.featurePolicy,
            )
        val sectionAccessChecker =
            MediaSectionAccessChecker(
                libraryRepository = persistenceRuntime.libraryRepository,
                adapterResolver = mediaServerRegistry,
                isCacheActive = isCacheActive,
                userRepository = persistenceRuntime.userRepository,
                ownsLiveTvRatingKey =
                    MediaSectionAccessChecker.createLiveTvOwnershipChecker(
                        liveActiveSessionRepository,
                        persistenceRuntime.historyReadRepository,
                    ),
            )
        MediaServerInfrastructure(
            mediaServerHttpEngine = mediaServerHttpEngine,
            jellyfinQuickConnectHttpClient = jellyfinQuickConnectHttpClient,
            jellyfinQuickConnectClient = jellyfinQuickConnectClient,
            siloDeviceLoginHttpClient = siloDeviceLoginHttpClient,
            siloDeviceLoginClient = siloDeviceLoginClient,
            excludedSectionsProvider = excludedSectionsProvider,
            mediaServerRegistry = mediaServerRegistry,
            liveActiveSessionRepository = liveActiveSessionRepository,
            sectionAccessChecker = sectionAccessChecker,
        )
    } catch (t: Throwable) {
        cleanup.cleanupAll(phase = "media server infrastructure initialization failure")
        throw t
    }
}
