package app.hononeko.miru.runtime

import app.hononeko.miru.LazyCloseableHttpClient
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.providers.createBuiltInMediaServerProviders
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerRuntimeFactory
import app.hononeko.miru.auth.mediaServerSecretDecryptor
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.service.MediaSectionAccessChecker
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
    val excludedSectionsProvider: suspend (String) -> Set<String>,
    val mediaServerRegistry: MediaServerRegistry,
    val liveActiveSessionRepository: LiveActiveSessionRepository,
    val sectionAccessChecker: MediaSectionAccessChecker,
)

internal fun createMediaServerInfrastructure(
    appConfig: AppConfig,
    appVersion: String,
    persistenceRuntime: PersistenceRuntime,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    isCacheActive: () -> Boolean,
): MediaServerInfrastructure {
    val jellyfinQuickConnectHttpClient =
        LazyCloseableHttpClient { createJellyfinHttpClient(engine = mediaServerHttpEngine.engine) }
    val jellyfinQuickConnectClient = JellyfinQuickConnectClient({ jellyfinQuickConnectHttpClient.client }, appVersion)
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
    return MediaServerInfrastructure(
        mediaServerHttpEngine = mediaServerHttpEngine,
        jellyfinQuickConnectHttpClient = jellyfinQuickConnectHttpClient,
        jellyfinQuickConnectClient = jellyfinQuickConnectClient,
        excludedSectionsProvider = excludedSectionsProvider,
        mediaServerRegistry = mediaServerRegistry,
        liveActiveSessionRepository = liveActiveSessionRepository,
        sectionAccessChecker = sectionAccessChecker,
    )
}
