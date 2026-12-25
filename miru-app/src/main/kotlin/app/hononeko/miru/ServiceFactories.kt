package app.hononeko.miru

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.ImportOperationCoordinator
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.core.createPostImportInvalidator
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.GuardrailRuleRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.StreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.JellyfinQuickConnectService
import app.hononeko.miru.service.MediaDetailsService
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaSeerrContextResolver
import app.hononeko.miru.service.MediaServerOnboardingService
import app.hononeko.miru.service.MediaUserIdentityCache
import app.hononeko.miru.service.PlexOAuthService
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.webhook.WebhookEmitter
import org.slf4j.LoggerFactory

private val serviceFactoryLogger = LoggerFactory.getLogger("app.hononeko.miru.ServiceFactories")

/**
 * Unified runtime bundle of configured admin importers passed through application startup,
 * leader election, shutdown coordination, and HTTP route mounting.
 */
data class AdminImportRuntime(
    val tautulliImporterService: TautulliImporterService? = null,
    val tautulliImportJobManager: TautulliImportJobManager? = null,
    val tracearrImportJobManager: TracearrImportJobManager? = null,
    val serverHistoryImportJobManager: MediaServerHistoryImportJobManager? = null,
    val duplicateReconciliationJobManager: DuplicateReconciliationJobManager? = null,
    val importOperationCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) {
    val jobLifecycles: List<ImportJobLifecycle>
        get() =
            listOfNotNull(
                tautulliImportJobManager,
                tracearrImportJobManager,
                serverHistoryImportJobManager,
                duplicateReconciliationJobManager,
            )

    val hasAnyRoutes: Boolean
        get() =
            tautulliImporterService != null ||
                tautulliImportJobManager != null ||
                tracearrImportJobManager != null ||
                serverHistoryImportJobManager != null ||
                duplicateReconciliationJobManager != null
}

/*
 * Factories of the services that name people across Miru's API, history and imports, kept apart from
 * Application.kt's startup wiring.
 */

internal fun createTautulliCompatService(
    playbackHistoryRepository: HistoryReadRepository,
    userRepository: UserRepository,
    libraryRepository: LibraryRepository,
    mediaServerRepository: MediaServerRepository,
    mediaServerRegistry: MediaServerRegistry,
    authAccountRepository: AuthAccountRepository?,
    activeSessionRepository: ActiveSessionRepository? = null,
): TautulliCompatService =
    TautulliCompatService(
        playbackHistoryRepository = playbackHistoryRepository,
        userRepository = userRepository,
        libraryRepository = libraryRepository,
        mediaServerRepository = mediaServerRepository,
        adapterResolver = mediaServerRegistry,
        authAccountRepository = authAccountRepository,
        activeSessionRepository = activeSessionRepository,
        liveTechnicalProvider = { mediaServerRegistry.currentLiveTechnical() },
        featurePolicy = mediaServerRegistry.featurePolicy,
    )

@Suppress("LongParameterList")
internal fun createAnalyticsServices(
    historyReadRepository: HistoryReadRepository,
    analyticsQueryRepository: AnalyticsQueryRepository,
    userRepository: UserRepository,
    mediaServerRepository: MediaServerRepository? = null,
    accountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    userPreferencesRepository: UserPreferencesRepository? = null,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    wrappedPatternsService: WrappedPatternsService? = null,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    personalHighlightsService: PersonalHighlightsService? = null,
    identityCache: MediaUserIdentityCache? = null,
    clock: () -> Long = System::currentTimeMillis,
    readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    adapterResolverProvider: () -> ServerAdapterResolver? = { null },
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): AnalyticsServices =
    AnalyticsServices(
        history =
            HistoryQueryService(
                historyReadRepository = historyReadRepository,
                analyticsQueryRepository = analyticsQueryRepository,
                userRepository = userRepository,
                mediaServerRepository = mediaServerRepository,
                authAccountRepository = accountRepository,
                libraryRepository = libraryRepository,
                transactionRunner = transactionRunner,
                identityCache = identityCache,
                analyticsTelemetry = analyticsTelemetry,
                adapterResolverProvider = adapterResolverProvider,
            ),
        statsOverview =
            StatsOverviewService(
                analyticsQueryRepository = analyticsQueryRepository,
                userRepository = userRepository,
                clock = clock,
                authAccountRepository = accountRepository,
                statsCache = statsCache,
                libraryRepository = libraryRepository,
                watchedThresholdPercent = watchedThresholdPercent,
                userPreferencesRepository = userPreferencesRepository,
                transactionRunner = transactionRunner,
                readBulkhead = readBulkhead,
                analyticsTelemetry = analyticsTelemetry,
                mediaServerRepository = mediaServerRepository,
                featurePolicy = featurePolicy,
                capabilitiesForServer = { sid ->
                    adapterResolverProvider()?.capabilitiesForServer(sid) ?: MediaServerCapabilities.FULL
                },
            ),
        wrapped =
            WrappedStatsService(
                analyticsQueryRepository = analyticsQueryRepository,
                userRepository = userRepository,
                clock = clock,
                authAccountRepository = accountRepository,
                statsCache = statsCache,
                libraryRepository = libraryRepository,
                watchedThresholdPercent = watchedThresholdPercent,
                userPreferencesRepository = userPreferencesRepository,
                wrappedSnapshotRepository = wrappedSnapshotRepository,
                readBulkhead = readBulkhead,
                analyticsTelemetry = analyticsTelemetry,
                mediaServerRepository = mediaServerRepository,
                featurePolicy = featurePolicy,
                wrappedPatternsService =
                    wrappedPatternsService ?: WrappedPatternsService(
                        analyticsQueryRepository = analyticsQueryRepository,
                        wrappedSnapshotRepository = wrappedSnapshotRepository,
                        authAccountRepository = accountRepository,
                        userPreferencesRepository = userPreferencesRepository,
                        libraryRepository = libraryRepository,
                        clock = clock,
                        watchedThresholdPercent = watchedThresholdPercent,
                        readBulkhead = readBulkhead,
                    ),
            ),
        personalHighlights =
            personalHighlightsService ?: PersonalHighlightsService(
                analyticsQueryRepository = analyticsQueryRepository,
                snapshotRepository = personalHighlightsSnapshotRepository,
                authAccountRepository = accountRepository,
                userPreferencesRepository = userPreferencesRepository,
                libraryRepository = libraryRepository,
                clock = clock,
                watchedThresholdPercent = watchedThresholdPercent,
                readBulkhead = readBulkhead,
                analyticsTelemetry = analyticsTelemetry,
            ),
    )

@Suppress("LongParameterList")
internal fun createAnalyticsServices(
    playbackHistoryRepository: PlaybackHistoryRepository,
    userRepository: UserRepository,
    mediaServerRepository: MediaServerRepository? = null,
    accountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    userPreferencesRepository: UserPreferencesRepository? = null,
    analyticsQueryRepository: AnalyticsQueryRepository = playbackHistoryRepository,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    wrappedPatternsService: WrappedPatternsService? = null,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    personalHighlightsService: PersonalHighlightsService? = null,
    identityCache: MediaUserIdentityCache? = null,
    clock: () -> Long = System::currentTimeMillis,
    adapterResolverProvider: () -> ServerAdapterResolver? = { null },
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): AnalyticsServices =
    createAnalyticsServices(
        historyReadRepository = playbackHistoryRepository,
        analyticsQueryRepository = analyticsQueryRepository,
        userRepository = userRepository,
        mediaServerRepository = mediaServerRepository,
        accountRepository = accountRepository,
        statsCache = statsCache,
        libraryRepository = libraryRepository,
        transactionRunner = transactionRunner,
        watchedThresholdPercent = watchedThresholdPercent,
        userPreferencesRepository = userPreferencesRepository,
        wrappedSnapshotRepository = wrappedSnapshotRepository,
        wrappedPatternsService = wrappedPatternsService,
        personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
        personalHighlightsService = personalHighlightsService,
        identityCache = identityCache,
        clock = clock,
        adapterResolverProvider = adapterResolverProvider,
        featurePolicy = featurePolicy,
    )

internal fun createTautulliImporterService(
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackWriteRepository,
    appConfig: AppConfig,
    authAccountRepository: AuthAccountRepository,
    wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    onHistoryOptimized: suspend () -> Unit = {},
    historyReadRepository: ImportHistoryQueryRepository? = null,
    onAccountProfileChanged: (String) -> Unit,
): TautulliImporterService =
    TautulliImporterService(
        importPort =
            MiruCanonicalHistoryImportPort(
                mediaServerRepository = mediaServerRepository,
                userRepository = userRepository,
                playbackHistoryRepository = playbackHistoryRepository,
                authAccountRepository = authAccountRepository,
                onAccountProfileChanged = onAccountProfileChanged,
                onHistoryImported =
                    createPostImportInvalidator(
                        wrappedSnapshotRepository = wrappedSnapshotRepository,
                        personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
                        onHistoryOptimized = onHistoryOptimized,
                        logger = serviceFactoryLogger,
                    ),
                historyReadRepository = historyReadRepository,
                featurePolicy = MediaFeaturePolicy(appConfig.enabledFeatures()),
            ),
        defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
    )

internal data class LegacyMusicDataPresence(
    val artistLibrarySectionCount: Int,
    val hasTrackHistory: Boolean,
) {
    val hasLegacyMusicData: Boolean
        get() = artistLibrarySectionCount > 0 || hasTrackHistory
}

internal suspend fun warnIfLegacyMusicDataPresent(
    libraryRepository: LibraryRepository,
    historyReadRepository: HistoryReadRepository,
    log: org.slf4j.Logger = serviceFactoryLogger,
): LegacyMusicDataPresence {
    val artistSectionCount =
        libraryRepository
            .findAllSections()
            .fold(
                ifLeft = { err ->
                    log.debug("Skipped startup music library detection check: {}", err.message)
                    0
                },
                ifRight = { sections ->
                    sections.count { it.sectionType.equals("artist", ignoreCase = true) }
                },
            )
    val hasTrackHistory =
        historyReadRepository
            .query(
                HistoryFilter(
                    mediaTypes = setOf("track"),
                    limit = 1,
                    includeTotal = false,
                ),
            ).fold(
                ifLeft = { err ->
                    log.debug("Skipped startup music history detection check: {}", err.message)
                    false
                },
                ifRight = { page -> page.items.isNotEmpty() },
            )
    val presence =
        LegacyMusicDataPresence(
            artistLibrarySectionCount = artistSectionCount,
            hasTrackHistory = hasTrackHistory,
        )
    if (presence.hasLegacyMusicData) {
        log.warn(
            "Music tracking is disabled (ENABLE_MUSIC=false), but existing music data was detected in the database " +
                "(artistLibrarySections={}, hasTrackHistory={}). Existing music libraries and playback history are " +
                "preserved; set ENABLE_MUSIC=true to resume music tracking across Plex, Jellyfin, Silo, and dedicated music servers.",
            presence.artistLibrarySectionCount,
            presence.hasTrackHistory,
        )
    }
    return presence
}

internal fun createMediaDetailsService(
    adapterResolver: ServerAdapterResolver,
    playbackHistoryRepository: HistoryReadRepository,
    libraryRepository: LibraryRepository,
    sectionAccessChecker: MediaSectionAccessChecker,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    authAccountRepository: AuthAccountRepository?,
    seerrContextResolver: MediaSeerrContextResolver? = null,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): MediaDetailsService =
    MediaDetailsService(
        adapterResolver = adapterResolver,
        playbackHistoryRepository = playbackHistoryRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        authAccountRepository = authAccountRepository,
        seerrContextResolver = seerrContextResolver,
        featurePolicy = featurePolicy,
    )

internal fun createPlexOAuthService(
    appConfig: AppConfig,
    plexOAuthHttpClient: LazyCloseableHttpClient,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    appVersion: String,
    onboardingService: MediaServerOnboardingService,
    probeRateLimiter: AdminProbeRateLimiter,
): PlexOAuthService =
    PlexOAuthService(
        oauthClient =
            PlexOAuthClient(
                httpClientProvider = { plexOAuthHttpClient.client },
                plexTvBaseUrl = appConfig.mediaServers.plexTvBaseUrl,
                appVersion = appVersion,
                identityHttpClientFactory = { targetBaseUrl ->
                    createPlexHttpClient(
                        engine = mediaServerHttpEngine.engine,
                        allowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(targetBaseUrl)),
                    )
                },
            ),
        onboarding = onboardingService,
        probeRateLimiter = probeRateLimiter,
    )

internal fun createJellyfinQuickConnectService(
    appConfig: AppConfig,
    jellyfinQuickConnectClient: JellyfinQuickConnectClient,
    mediaServerRepository: MediaServerRepository,
    onboardingService: MediaServerOnboardingService,
    probeRateLimiter: AdminProbeRateLimiter,
): JellyfinQuickConnectService =
    JellyfinQuickConnectService(
        encryptionKey = appConfig.security.encryptionKey,
        quickConnectClient = jellyfinQuickConnectClient,
        mediaServerRepository = mediaServerRepository,
        onboarding = onboardingService,
        probeRateLimiter = probeRateLimiter,
    )

internal fun createStreamsAndUsersService(
    activeSessionRepository: ActiveSessionRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: HistoryReadRepository,
    mediaServerRepository: MediaServerRepository,
    mediaServerRegistry: MediaServerRegistry,
    authAccountRepository: AuthAccountRepository? = null,
    onAccountProfileChanged: (String) -> Unit = {},
    libraryRepository: LibraryRepository? = null,
    transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    identityCache: MediaUserIdentityCache? = null,
): StreamsAndUsersService =
    StreamsAndUsersService(
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        playbackHistoryRepository = playbackHistoryRepository,
        liveTechnicalProvider = { mediaServerRegistry.currentLiveTechnical() },
        serverNameProvider = { mediaServerRegistry.currentDefaultServerName() },
        mediaServerRepository = mediaServerRepository,
        authAccountRepository = authAccountRepository,
        onAccountProfileChanged = onAccountProfileChanged,
        libraryRepository = libraryRepository,
        transactionRunner = transactionRunner,
        identityCache = identityCache,
        capabilitiesForServer = { srvId -> mediaServerRegistry.capabilitiesForServer(srvId) },
    )

internal fun createStreamControlService(
    adapterResolver: ServerAdapterResolver,
    activeSessionRepository: ExposedActiveSessionRepository,
    userRepository: UserRepository,
    guardrailRuleRepository: GuardrailRuleRepository,
    auditRepository: StreamTerminationAuditRepository,
    appConfig: AppConfig,
    authAccountRepository: AuthAccountRepository?,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
): StreamControlService =
    StreamControlService(
        adapterResolver = adapterResolver,
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        guardrailRuleRepository = guardrailRuleRepository,
        auditRepository = auditRepository,
        guardrailsConfig = appConfig.guardrails,
        authAccountRepository = authAccountRepository,
        webhookEmitter = webhookEmitter,
    )

internal class LazyCloseableHttpClient(
    private val factory: () -> io.ktor.client.HttpClient,
) : AutoCloseable {
    private val lock = Any()

    @Volatile
    private var instance: io.ktor.client.HttpClient? = null

    val isInitialized: Boolean
        get() = instance != null

    val client: io.ktor.client.HttpClient
        get() =
            instance ?: synchronized(lock) {
                instance ?: factory().also { instance = it }
            }

    override fun close() {
        val current = synchronized(lock) { instance.also { instance = null } }
        current?.close()
    }
}

internal fun resolveAppVersion(): String =
    resolveAppVersion(
        systemPropertyVersion = System.getProperty("miru.version"),
        buildVersion = System.getenv("MIRU_BUILD_VERSION"),
        envVersion = System.getenv("MIRU_VERSION"),
        manifestVersion = object {}::class.java.`package`?.implementationVersion,
    )

internal fun resolveAppVersion(
    envVersion: String?,
    manifestVersion: String?,
    buildVersion: String? = null,
    systemPropertyVersion: String? = null,
): String =
    systemPropertyVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: buildVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: envVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: manifestVersion?.trim()?.takeIf { it.isNotEmpty() }
        ?: "dev"
