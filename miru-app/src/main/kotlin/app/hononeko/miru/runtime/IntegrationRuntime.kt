package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.seerr.KtorSeerrClient
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ExternalIntegrationService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.SeerrIntegrationService
import app.hononeko.miru.service.SeerrRequestSyncService
import app.hononeko.miru.service.ZombieRequestService

/**
 * External integrations runtime bundle owning [ExternalIntegrationService], outbound probe rate
 * limiting, and feature-gated integration services/clients (ADR-003).
 *
 * When all external integration feature flags are disabled (the default), zero outbound clients,
 * leader-gated workers, or closeables are instantiated.
 */
@Suppress("LongParameterList")
internal class IntegrationRuntime(
    val enabledFeatures: Set<MiruFeature>,
    val externalIntegrationService: ExternalIntegrationService,
    val httpEngine: SharedMediaServerHttpEngine,
    val probeRateLimiter: AdminProbeRateLimiter,
    val seerrClient: MediaRequestClientPort? = null,
    val seerrIntegrationService: SeerrIntegrationService? = null,
    val seerrRequestSyncService: SeerrRequestSyncService? = null,
    val zombieRequestService: ZombieRequestService? = null,
    val requestFunnelService: RequestFunnelService? = null,
    val mediaSeerrContextResolver: MediaSeerrContextResolver? = null,
    override val leaderLifecycles: List<LeaderManagedLifecycle> = emptyList(),
    override val cacheInvalidatables: List<CacheInvalidatable> = emptyList(),
    override val closeables: List<AutoCloseable> = emptyList(),
) : RuntimeBundle {
    override val name: String = "integration"

    val seerrEnabled: Boolean
        get() = MiruFeature.SEERR_INTEGRATION in enabledFeatures
}

internal fun createIntegrationRuntime(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    statsCache: StatsResultCache? = null,
    sectionAccessCheckerProvider: () -> MediaSectionAccessChecker? = { null },
    onCacheInvalidated: () -> Unit = {},
): IntegrationRuntime =
    createIntegrationRuntime(
        appConfig = appConfig,
        externalIntegrationRepository = persistenceRuntime.externalIntegrationRepository,
        seerrRequestRepository = persistenceRuntime.seerrRequestRepository,
        libraryRepository = persistenceRuntime.libraryRepository,
        mediaServerRepository = persistenceRuntime.mediaServerRepository,
        userRepository = persistenceRuntime.userRepository,
        authAccountRepository = persistenceRuntime.accountRepository,
        transactionRunner = persistenceRuntime.transactionRunner,
        mediaServerHttpEngine = mediaServerHttpEngine,
        statsCache = statsCache,
        sectionAccessCheckerProvider = sectionAccessCheckerProvider,
        onCacheInvalidated = onCacheInvalidated,
    )

@Suppress("LongParameterList")
internal fun createIntegrationRuntime(
    appConfig: AppConfig,
    externalIntegrationRepository: ExternalIntegrationRepository,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    seerrRequestRepository: SeerrRequestRepository? = null,
    libraryRepository: LibraryRepository? = null,
    mediaServerRepository: MediaServerRepository? = null,
    userRepository: UserRepository? = null,
    authAccountRepository: AuthAccountRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    statsCache: StatsResultCache? = null,
    sectionAccessCheckerProvider: () -> MediaSectionAccessChecker? = { null },
    onCacheInvalidated: () -> Unit = {},
): IntegrationRuntime {
    val enabledFeatures = appConfig.enabledFeatures()
    val externalIntegrationService =
        ExternalIntegrationService(
            repository = externalIntegrationRepository,
            encryptionKey = appConfig.security.encryptionKey,
        )

    val seerrEnabled = MiruFeature.SEERR_INTEGRATION in enabledFeatures
    val seerrClient =
        if (seerrEnabled) {
            KtorSeerrClient(engineProvider = { mediaServerHttpEngine.engine })
        } else {
            null
        }
    val seerrIntegrationService =
        if (seerrEnabled && seerrClient != null && seerrRequestRepository != null) {
            SeerrIntegrationService(
                externalIntegrationService = externalIntegrationService,
                seerrRequestRepository = seerrRequestRepository,
                mediaRequestClient = seerrClient,
                encryptionKey = appConfig.security.encryptionKey,
                transactionRunner = transactionRunner,
                onConfigChanged = onCacheInvalidated,
            )
        } else {
            null
        }
    val seerrRequestSyncService =
        if (seerrIntegrationService != null && seerrClient != null && seerrRequestRepository != null) {
            createSeerrRequestSyncServiceOrNull(
                externalIntegrationService = externalIntegrationService,
                seerrClient = seerrClient,
                seerrRequestRepository = seerrRequestRepository,
                libraryRepository = libraryRepository,
                userRepository = userRepository,
                authAccountRepository = authAccountRepository,
                transactionRunner = transactionRunner,
                onCacheInvalidated = onCacheInvalidated,
            )
        } else {
            null
        }

    val zombieRequestService =
        if (seerrEnabled && seerrRequestRepository != null) {
            createZombieRequestServiceOrNull(
                externalIntegrationRepository = externalIntegrationRepository,
                seerrRequestRepository = seerrRequestRepository,
                mediaServerRepository = mediaServerRepository,
                userRepository = userRepository,
                authAccountRepository = authAccountRepository,
            )
        } else {
            null
        }
    val requestFunnelService =
        if (seerrEnabled && seerrRequestRepository != null) {
            createRequestFunnelServiceOrNull(
                externalIntegrationRepository = externalIntegrationRepository,
                seerrRequestRepository = seerrRequestRepository,
                mediaServerRepository = mediaServerRepository,
                userRepository = userRepository,
                authAccountRepository = authAccountRepository,
                statsCache = statsCache,
                sectionAccessCheckerProvider = sectionAccessCheckerProvider,
            )
        } else {
            null
        }
    val mediaSeerrContextResolver =
        if (seerrEnabled && seerrRequestRepository != null) {
            MediaSeerrContextResolver(
                externalIntegrationRepository = externalIntegrationRepository,
                seerrRequestRepository = seerrRequestRepository,
                userRepository = userRepository,
                authAccountRepository = authAccountRepository,
                seerrIntegrationEnabled = true,
            )
        } else {
            null
        }

    return IntegrationRuntime(
        enabledFeatures = enabledFeatures,
        externalIntegrationService = externalIntegrationService,
        httpEngine = mediaServerHttpEngine,
        probeRateLimiter = AdminProbeRateLimiter(),
        seerrClient = seerrClient,
        seerrIntegrationService = seerrIntegrationService,
        seerrRequestSyncService = seerrRequestSyncService,
        zombieRequestService = zombieRequestService,
        requestFunnelService = requestFunnelService,
        mediaSeerrContextResolver = mediaSeerrContextResolver,
    )
}

@Suppress("LongParameterList")
private fun createRequestFunnelServiceOrNull(
    externalIntegrationRepository: ExternalIntegrationRepository,
    seerrRequestRepository: SeerrRequestRepository,
    mediaServerRepository: MediaServerRepository?,
    userRepository: UserRepository?,
    authAccountRepository: AuthAccountRepository?,
    statsCache: StatsResultCache?,
    sectionAccessCheckerProvider: () -> MediaSectionAccessChecker?,
): RequestFunnelService? =
    if (mediaServerRepository != null && userRepository != null && authAccountRepository != null) {
        RequestFunnelService(
            externalIntegrationRepository = externalIntegrationRepository,
            seerrRequestRepository = seerrRequestRepository,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            statsCache = statsCache,
            sectionAccessCheckerProvider = sectionAccessCheckerProvider,
        )
    } else {
        null
    }

private fun createZombieRequestServiceOrNull(
    externalIntegrationRepository: ExternalIntegrationRepository,
    seerrRequestRepository: SeerrRequestRepository,
    mediaServerRepository: MediaServerRepository?,
    userRepository: UserRepository?,
    authAccountRepository: AuthAccountRepository?,
): ZombieRequestService? =
    if (mediaServerRepository != null && userRepository != null && authAccountRepository != null) {
        ZombieRequestService(
            externalIntegrationRepository = externalIntegrationRepository,
            seerrRequestRepository = seerrRequestRepository,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
        )
    } else {
        null
    }

@Suppress("LongParameterList")
private fun createSeerrRequestSyncServiceOrNull(
    externalIntegrationService: ExternalIntegrationService,
    seerrClient: MediaRequestClientPort,
    seerrRequestRepository: SeerrRequestRepository,
    libraryRepository: LibraryRepository?,
    userRepository: UserRepository?,
    authAccountRepository: AuthAccountRepository?,
    transactionRunner: DatabaseTransactionRunner,
    onCacheInvalidated: () -> Unit,
): SeerrRequestSyncService? {
    val hasRequiredRepos = libraryRepository != null && userRepository != null && authAccountRepository != null
    return if (hasRequiredRepos) {
        SeerrRequestSyncService(
            externalIntegrationService = externalIntegrationService,
            mediaRequestClient = seerrClient,
            seerrRequestRepository = seerrRequestRepository,
            libraryRepository = libraryRepository,
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            transactionRunner = transactionRunner,
            onSyncCompleted = onCacheInvalidated,
        )
    } else {
        null
    }
}
