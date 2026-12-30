package app.hononeko.miru.runtime

import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.http.createHardenedMediaServerEngine
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.resolveTautulliImportStagingDir
import app.hononeko.miru.importer.TautulliApiClient
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.jellystat.JellystatImportJobManager
import app.hononeko.miru.importer.jellystat.JellystatImporterService
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.core.createPostImportInvalidator
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImportJobManager
import app.hononeko.miru.importer.playbackreporting.PlaybackReportingImporterService
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationJobManager
import app.hononeko.miru.importer.reconcile.DuplicateReconciliationService
import app.hononeko.miru.importer.server.MediaServerHistoryImportJobManager
import app.hononeko.miru.importer.server.MediaServerHistoryImporterService
import app.hononeko.miru.importer.streamystats.StreamystatsImportJobManager
import app.hononeko.miru.importer.streamystats.StreamystatsImporterService
import app.hononeko.miru.importer.tracearr.TracearrDataSourceFactory
import app.hononeko.miru.importer.tracearr.TracearrImportJobManager
import app.hononeko.miru.importer.tracearr.TracearrImporterService
import app.hononeko.miru.importer.tracearr.TracearrPublicApiClient
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.webhook.WebhookEmitter
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory

private val importRuntimeLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.ImportRuntime")

/**
 * Unified runtime bundle of configured admin importers passed through application startup,
 * leader election, shutdown coordination, and HTTP route mounting.
 */
data class AdminImportRuntime(
    val tautulliImporterService: TautulliImporterService? = null,
    val tautulliImportJobManager: TautulliImportJobManager? = null,
    val jellystatImporterService: JellystatImporterService? = null,
    val jellystatImportJobManager: JellystatImportJobManager? = null,
    val tracearrImportJobManager: TracearrImportJobManager? = null,
    val streamystatsImporterService: StreamystatsImporterService? = null,
    val streamystatsImportJobManager: StreamystatsImportJobManager? = null,
    val serverHistoryImportJobManager: MediaServerHistoryImportJobManager? = null,
    val duplicateReconciliationJobManager: DuplicateReconciliationJobManager? = null,
    val playbackReportingImporterService: PlaybackReportingImporterService? = null,
    val playbackReportingImportJobManager: PlaybackReportingImportJobManager? = null,
    val importOperationCoordinator: ImportOperationCoordinator = ImportOperationCoordinator(),
) {
    val jobLifecycles: List<ImportJobLifecycle>
        get() =
            listOfNotNull(
                tautulliImportJobManager,
                jellystatImportJobManager,
                tracearrImportJobManager,
                streamystatsImportJobManager,
                serverHistoryImportJobManager,
                duplicateReconciliationJobManager,
                playbackReportingImportJobManager,
            )

    val hasAnyRoutes: Boolean
        get() =
            tautulliImporterService != null ||
                tautulliImportJobManager != null ||
                jellystatImporterService != null ||
                jellystatImportJobManager != null ||
                tracearrImportJobManager != null ||
                streamystatsImporterService != null ||
                streamystatsImportJobManager != null ||
                serverHistoryImportJobManager != null ||
                duplicateReconciliationJobManager != null ||
                playbackReportingImporterService != null ||
                playbackReportingImportJobManager != null
}

/**
 * Import runtime bundle owning the canonical ACL import port, Tautulli & Tracearr importers/job
 * managers, [AdminImportRuntime] route bundle, and leader-managed job lifecycles.
 */
@Suppress("LongParameterList")
internal class ImportRuntime(
    val importPort: CanonicalHistoryImportPort,
    val importOperationCoordinator: ImportOperationCoordinator,
    val tautulliImporterService: TautulliImporterService,
    val tautulliImportJobManager: TautulliImportJobManager,
    val jellystatImporterService: JellystatImporterService? = null,
    val jellystatImportJobManager: JellystatImportJobManager? = null,
    val tracearrImporterService: TracearrImporterService,
    val tracearrImportJobManager: TracearrImportJobManager,
    val streamystatsImporterService: StreamystatsImporterService? = null,
    val streamystatsImportJobManager: StreamystatsImportJobManager? = null,
    val serverHistoryImporterService: MediaServerHistoryImporterService? = null,
    val serverHistoryImportJobManager: MediaServerHistoryImportJobManager? = null,
    val duplicateReconciliationService: DuplicateReconciliationService? = null,
    val duplicateReconciliationJobManager: DuplicateReconciliationJobManager? = null,
    val playbackReportingImporterService: PlaybackReportingImporterService? = null,
    val playbackReportingImportJobManager: PlaybackReportingImportJobManager? = null,
    private val tautulliHttpEngine: SharedMediaServerHttpEngine? = null,
) : RuntimeBundle {
    override val name: String = "import"

    override val closeables: List<AutoCloseable>
        get() = listOfNotNull(tautulliHttpEngine)

    val adminImportRuntime: AdminImportRuntime =
        AdminImportRuntime(
            tautulliImporterService = tautulliImporterService,
            tautulliImportJobManager = tautulliImportJobManager,
            jellystatImporterService = jellystatImporterService,
            jellystatImportJobManager = jellystatImportJobManager,
            tracearrImportJobManager = tracearrImportJobManager,
            streamystatsImporterService = streamystatsImporterService,
            streamystatsImportJobManager = streamystatsImportJobManager,
            serverHistoryImportJobManager = serverHistoryImportJobManager,
            duplicateReconciliationJobManager = duplicateReconciliationJobManager,
            playbackReportingImporterService = playbackReportingImporterService,
            playbackReportingImportJobManager = playbackReportingImportJobManager,
            importOperationCoordinator = importOperationCoordinator,
        )

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        adminImportRuntime.jobLifecycles.map { manager ->
            leaderManagedLifecycle(
                name = manager.shutdownTaskName,
                start = manager::start,
                stop = manager::stop,
            )
        }
}

internal fun createImportRuntime(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    webhookEmitter: WebhookEmitter,
    onAccountProfileChanged: (String) -> Unit,
    adapterResolver: ServerAdapterResolver? = null,
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
): ImportRuntime =
    createImportRuntime(
        appConfig = appConfig,
        databaseHandle = persistenceRuntime.databaseHandle,
        mediaServerHttpEngine = mediaServerHttpEngine,
        mediaServerRepository = persistenceRuntime.mediaServerRepository,
        userRepository = persistenceRuntime.userRepository,
        playbackHistoryRepository = persistenceRuntime.playbackWriteRepository,
        authAccountRepository = persistenceRuntime.accountRepository,
        wrappedSnapshotRepository = persistenceRuntime.wrappedSnapshotRepository,
        personalHighlightsSnapshotRepository = persistenceRuntime.personalHighlightsSnapshotRepository,
        webhookEmitter = webhookEmitter,
        userNotificationEmitter = userNotificationEmitter,
        onAccountProfileChanged = onAccountProfileChanged,
        historyReadRepository = persistenceRuntime.importHistoryQueryRepository,
        adapterResolver = adapterResolver,
        libraryRepository = persistenceRuntime.libraryRepository,
        libraryExclusionRepository = persistenceRuntime.libraryExclusionRepository,
        activeSessionRepository = persistenceRuntime.activeSessionRepository,
    )

@Suppress("LongParameterList", "LongMethod")
internal fun createImportRuntime(
    appConfig: AppConfig,
    databaseHandle: DatabaseHandle,
    mediaServerHttpEngine: SharedMediaServerHttpEngine,
    mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    playbackHistoryRepository: PlaybackWriteRepository,
    authAccountRepository: AuthAccountRepository,
    wrappedSnapshotRepository: WrappedSnapshotRepository,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository,
    webhookEmitter: WebhookEmitter,
    onAccountProfileChanged: (String) -> Unit,
    historyReadRepository: ImportHistoryQueryRepository? = null,
    adapterResolver: ServerAdapterResolver? = null,
    libraryRepository: LibraryRepository? = null,
    libraryExclusionRepository: LibraryExclusionRepository? = null,
    activeSessionRepository: ActiveSessionRepository? = null,
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
): ImportRuntime {
    val onHistoryOptimized: suspend () -> Unit = {
        databaseHandle.optimizeQueryPlanner().fold(
            ifLeft = { error ->
                importRuntimeLogger.warn("Failed to optimize SQLite query planner after import: {}", error.message)
            },
            ifRight = {},
        )
        databaseHandle.checkpointWalTruncate().fold(
            ifLeft = { error ->
                importRuntimeLogger.warn("Failed to truncate SQLite WAL after import: {}", error.message)
            },
            ifRight = {},
        )
    }
    val onHistoryImported =
        createPostImportInvalidator(
            wrappedSnapshotRepository = wrappedSnapshotRepository,
            personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
            onHistoryOptimized = onHistoryOptimized,
            logger = importRuntimeLogger,
        )
    val featurePolicy = MediaFeaturePolicy(appConfig.enabledFeatures())
    val importPort =
        MiruCanonicalHistoryImportPort(
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            playbackHistoryRepository = playbackHistoryRepository,
            authAccountRepository = authAccountRepository,
            onAccountProfileChanged = onAccountProfileChanged,
            onHistoryImported = onHistoryImported,
            historyReadRepository = historyReadRepository,
            featurePolicy = featurePolicy,
            mediaGraphReadRepository = libraryRepository,
        )
    val importOperationCoordinator = ImportOperationCoordinator()
    // Tautulli enforces ALLOW_PRIVATE_BLOCK_LOOPBACK, so it MUST NOT share the ALLOW_PRIVATE_AND_LOOPBACK
    // mediaServerHttpEngine connection pool.
    val cleanup = StartupCleanupStack()
    return try {
        val tautulliHttpEngine =
            SharedMediaServerHttpEngine {
                createHardenedMediaServerEngine(policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK)
            }.also { cleanup.registerCloseable("tautulli-http-engine", it) }
        val tautulliImporterService =
            TautulliImporterService(
                importPort = importPort,
                defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                apiDataSourceFactory = TautulliApiClient.factory(engine = tautulliHttpEngine.engine),
            )
        val tautulliImportJobManager =
            TautulliImportJobManager(
                tautulliImporterService = tautulliImporterService,
                stagingDir = resolveTautulliImportStagingDir(appConfig),
                maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
                watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                webhookEmitter = webhookEmitter,
                userNotificationEmitter = userNotificationEmitter,
                importCoordinator = importOperationCoordinator,
            )
        val jellystatImporterService =
            JellystatImporterService(
                importPort = importPort,
                defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                defaultMinPlayDurationSeconds = appConfig.session.minPlayDurationSeconds,
                maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
            )
        val jellystatImportJobManager =
            JellystatImportJobManager(
                jellystatImporterService = jellystatImporterService,
                stagingDir = resolveTautulliImportStagingDir(appConfig),
                maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
                watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                minPlayDurationSeconds = appConfig.session.minPlayDurationSeconds,
                webhookEmitter = webhookEmitter,
                userNotificationEmitter = userNotificationEmitter,
                importCoordinator = importOperationCoordinator,
            )
        val tracearrImporterService =
            TracearrImporterService(
                dataSourceFactory =
                    TracearrDataSourceFactory { rawBaseUrl, rawApiToken ->
                        TracearrPublicApiClient.create(
                            rawBaseUrl = rawBaseUrl,
                            rawApiToken = rawApiToken,
                            engine = mediaServerHttpEngine.engine,
                        )
                    },
                importPort = importPort,
                defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            )
        val tracearrImportJobManager =
            TracearrImportJobManager(
                tracearrImporterService = tracearrImporterService,
                watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                webhookEmitter = webhookEmitter,
                userNotificationEmitter = userNotificationEmitter,
                importCoordinator = importOperationCoordinator,
            )
        val streamystatsImporterService =
            StreamystatsImporterService(
                importPort = importPort,
                defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                defaultMinPlayDurationSeconds = appConfig.session.minPlayDurationSeconds,
                maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
            )
        val streamystatsImportJobManager =
            StreamystatsImportJobManager(
                streamystatsImporterService = streamystatsImporterService,
                stagingDir = resolveTautulliImportStagingDir(appConfig),
                maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
                watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                webhookEmitter = webhookEmitter,
                userNotificationEmitter = userNotificationEmitter,
                importCoordinator = importOperationCoordinator,
            )
        val serverHistoryImporterService =
            if (adapterResolver != null && libraryRepository != null) {
                if (libraryExclusionRepository != null && activeSessionRepository != null) {
                    MediaServerHistoryImporterService(
                        mediaServerRepository = mediaServerRepository,
                        adapterResolver = adapterResolver,
                        importPort = importPort,
                        userRepository = userRepository,
                        libraryRepository = libraryRepository,
                        libraryExclusionRepository = libraryExclusionRepository,
                        activeSessionRepository = activeSessionRepository,
                        authAccountRepository = authAccountRepository,
                        defaultWatchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                        defaultMinPlayDurationSeconds = appConfig.session.minPlayDurationSeconds,
                        featurePolicy = MediaFeaturePolicy(appConfig.enabledFeatures()),
                    )
                } else {
                    null
                }
            } else {
                null
            }
        val serverHistoryImportJobManager =
            serverHistoryImporterService?.let { service ->
                MediaServerHistoryImportJobManager(
                    importerService = service,
                    watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                    webhookEmitter = webhookEmitter,
                    userNotificationEmitter = userNotificationEmitter,
                    importCoordinator = importOperationCoordinator,
                )
            }
        val duplicateReconciliationService =
            historyReadRepository?.let { readRepo ->
                DuplicateReconciliationService(
                    historyReadRepository = readRepo,
                    playbackWriteRepository = playbackHistoryRepository,
                    mediaServerRepository = mediaServerRepository,
                    userRepository = userRepository,
                    authAccountRepository = authAccountRepository,
                    onHistoryReconciled = onHistoryImported,
                )
            }
        val duplicateReconciliationJobManager =
            duplicateReconciliationService?.let { service ->
                DuplicateReconciliationJobManager(
                    service = service,
                    userNotificationEmitter = userNotificationEmitter,
                    importCoordinator = importOperationCoordinator,
                )
            }
        val playbackReportingImporterService =
            PlaybackReportingImporterService(
                importPort = importPort,
                defaultMinPlayDurationSeconds = appConfig.session.minPlayDurationSeconds,
                maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
            )
        val playbackReportingImportJobManager =
            PlaybackReportingImportJobManager(
                importerService = playbackReportingImporterService,
                stagingDir = resolveTautulliImportStagingDir(appConfig),
                maxUncompressedBytes = appConfig.tautulliImport.maxUploadBytes,
                watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
                webhookEmitter = webhookEmitter,
                userNotificationEmitter = userNotificationEmitter,
                importCoordinator = importOperationCoordinator,
            )
        ImportRuntime(
            importPort = importPort,
            importOperationCoordinator = importOperationCoordinator,
            tautulliImporterService = tautulliImporterService,
            tautulliImportJobManager = tautulliImportJobManager,
            jellystatImporterService = jellystatImporterService,
            jellystatImportJobManager = jellystatImportJobManager,
            tracearrImporterService = tracearrImporterService,
            tracearrImportJobManager = tracearrImportJobManager,
            streamystatsImporterService = streamystatsImporterService,
            streamystatsImportJobManager = streamystatsImportJobManager,
            serverHistoryImporterService = serverHistoryImporterService,
            serverHistoryImportJobManager = serverHistoryImportJobManager,
            duplicateReconciliationService = duplicateReconciliationService,
            duplicateReconciliationJobManager = duplicateReconciliationJobManager,
            playbackReportingImporterService = playbackReportingImporterService,
            playbackReportingImportJobManager = playbackReportingImportJobManager,
            tautulliHttpEngine = tautulliHttpEngine,
        )
    } catch (t: Throwable) {
        cleanup.cleanupAll(phase = "import runtime initialization failure")
        throw t
    }
}

@Suppress("LongParameterList")
internal fun Application.resolveEffectiveImportRuntime(
    config: AppConfig,
    importRuntime: AdminImportRuntime?,
    tautulliImporterService: TautulliImporterService?,
    tautulliImportJobManager: TautulliImportJobManager?,
    jellystatImporterService: JellystatImporterService? = null,
    jellystatImportJobManager: JellystatImportJobManager? = null,
    tracearrImportJobManager: TracearrImportJobManager?,
    streamystatsImporterService: StreamystatsImporterService? = null,
    streamystatsImportJobManager: StreamystatsImportJobManager? = null,
    serverHistoryImportJobManager: MediaServerHistoryImportJobManager? = null,
    duplicateReconciliationJobManager: DuplicateReconciliationJobManager? = null,
    playbackReportingImporterService: PlaybackReportingImporterService? = null,
    playbackReportingImportJobManager: PlaybackReportingImportJobManager? = null,
): AdminImportRuntime {
    val resolvedTautulliImporterService = importRuntime?.tautulliImporterService ?: tautulliImporterService
    val providedTautulliJobManager = importRuntime?.tautulliImportJobManager ?: tautulliImportJobManager
    val resolvedJellystatImporterService = importRuntime?.jellystatImporterService ?: jellystatImporterService
    val providedJellystatJobManager = importRuntime?.jellystatImportJobManager ?: jellystatImportJobManager
    val resolvedTracearrJobManager = importRuntime?.tracearrImportJobManager ?: tracearrImportJobManager
    val resolvedStreamystatsImporterService =
        importRuntime?.streamystatsImporterService ?: streamystatsImporterService
    val resolvedStreamystatsJobManager =
        importRuntime?.streamystatsImportJobManager ?: streamystatsImportJobManager
    val resolvedServerHistoryJobManager = importRuntime?.serverHistoryImportJobManager ?: serverHistoryImportJobManager
    val resolvedReconcileJobManager =
        importRuntime?.duplicateReconciliationJobManager ?: duplicateReconciliationJobManager
    val resolvedPlaybackReportingImporterService =
        importRuntime?.playbackReportingImporterService ?: playbackReportingImporterService
    val resolvedPlaybackReportingJobManager =
        importRuntime?.playbackReportingImportJobManager ?: playbackReportingImportJobManager
    val resolvedImportCoordinator = importRuntime?.importOperationCoordinator ?: ImportOperationCoordinator()
    val effectiveTautulliJobManager =
        providedTautulliJobManager
            ?: resolvedTautulliImporterService?.let { service ->
                TautulliImportJobManager(
                    tautulliImporterService = service,
                    stagingDir = resolveTautulliImportStagingDir(config),
                    maxUncompressedBytes = config.tautulliImport.maxUploadBytes,
                    watchedThresholdPercent = config.session.watchedThresholdPercent,
                    importCoordinator = resolvedImportCoordinator,
                )
            }
    val effectiveJellystatJobManager =
        providedJellystatJobManager
            ?: resolvedJellystatImporterService?.let { service ->
                JellystatImportJobManager(
                    jellystatImporterService = service,
                    stagingDir = resolveTautulliImportStagingDir(config),
                    maxUncompressedBytes = config.tautulliImport.maxUploadBytes,
                    watchedThresholdPercent = config.session.watchedThresholdPercent,
                    minPlayDurationSeconds = config.session.minPlayDurationSeconds,
                    importCoordinator = resolvedImportCoordinator,
                )
            }
    if (providedTautulliJobManager == null && effectiveTautulliJobManager != null) {
        monitor.subscribe(ApplicationStopping) {
            runBlocking {
                effectiveTautulliJobManager.stop()
            }
        }
    }
    if (providedJellystatJobManager == null && effectiveJellystatJobManager != null) {
        monitor.subscribe(ApplicationStopping) {
            runBlocking {
                effectiveJellystatJobManager.stop()
            }
        }
    }
    return AdminImportRuntime(
        tautulliImporterService = resolvedTautulliImporterService,
        tautulliImportJobManager = effectiveTautulliJobManager,
        jellystatImporterService = resolvedJellystatImporterService,
        jellystatImportJobManager = effectiveJellystatJobManager,
        tracearrImportJobManager = resolvedTracearrJobManager,
        streamystatsImporterService = resolvedStreamystatsImporterService,
        streamystatsImportJobManager = resolvedStreamystatsJobManager,
        serverHistoryImportJobManager = resolvedServerHistoryJobManager,
        duplicateReconciliationJobManager = resolvedReconcileJobManager,
        playbackReportingImporterService = resolvedPlaybackReportingImporterService,
        playbackReportingImportJobManager = resolvedPlaybackReportingJobManager,
        importOperationCoordinator = resolvedImportCoordinator,
    )
}
