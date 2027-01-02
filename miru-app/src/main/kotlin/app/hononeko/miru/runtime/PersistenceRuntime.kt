package app.hononeko.miru.runtime

import app.hononeko.miru.NamedShutdownTask
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.auth.AuthCacheInvalidationBus
import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.persistence.exposed.ExposedAnalyticsQueryRepository
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.analytics.service.accountViewerScopeKey
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.repository.AccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository
import app.hononeko.miru.persistence.repository.BackupSettingsRepository
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.CachingAccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.CachingAuthAccountLinksRepository
import app.hononeko.miru.persistence.repository.CachingExternalIntegrationRepository
import app.hononeko.miru.persistence.repository.CachingGuardrailRuleRepository
import app.hononeko.miru.persistence.repository.CachingLibraryBundleRepository
import app.hononeko.miru.persistence.repository.CachingLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.repository.CachingNotificationPolicyRepository
import app.hononeko.miru.persistence.repository.CachingUserPreferencesRepository
import app.hononeko.miru.persistence.repository.CachingWebhookTargetRepository
import app.hononeko.miru.persistence.exposed.ExposedAccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupS3ConfigRepository
import app.hononeko.miru.persistence.exposed.ExposedBackupSettingsRepository
import app.hononeko.miru.persistence.exposed.ExposedExternalIntegrationRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryBundleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedReportedIssueRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedNotificationPolicyRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedReleaseCheckStateRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedTelemetryStateRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebPushRepository
import app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.exposed.HistoryDimensionStore
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.persistence.repository.TrackingIgnoredUsersSnapshot
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebPushRepository
import app.hononeko.miru.identity.MediaUserIdentityCache
import arrow.core.Either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

private val persistenceRuntimeLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.PersistenceRuntime")

/**
 * Persistence runtime bundle owning the database handle, transaction runner, CQRS write/read
 * repositories, snapshot/caching wrappers, and unified cache invalidation & close lifecycle.
 */
@Suppress("LongParameterList")
internal class PersistenceRuntime(
    val databaseHandle: DatabaseHandle,
    val transactionRunner: DatabaseTransactionRunner,
    val dimensionStore: HistoryDimensionStore,
    val mediaServerRepository: MediaServerRepository,
    val userRepository: UserRepository,
    val playbackWriteRepository: PlaybackWriteRepository,
    val historyReadRepository: HistoryReadRepository,
    val importHistoryQueryRepository: ImportHistoryQueryRepository,
    val analyticsQueryRepository: AnalyticsQueryRepository,
    val libraryRepository: LibraryRepository,
    val libraryExclusionRepository: LibraryExclusionRepository,
    val libraryBundleRepository: LibraryBundleRepository,
    val accountRepository: AuthAccountRepository,
    val sessionRepository: ExposedAuthSessionRepository,
    val apiKeyRepository: ApiKeyRepository,
    val userPreferencesRepository: UserPreferencesRepository,
    val webPushRepository: WebPushRepository = ExposedWebPushRepository(databaseHandle),
    val notificationPolicyRepository: NotificationPolicyRepository = ExposedNotificationPolicyRepository(databaseHandle),
    val accountNotificationPreferencesRepository: AccountNotificationPreferencesRepository =
        ExposedAccountNotificationPreferencesRepository(databaseHandle),
    val wrappedSnapshotRepository: WrappedSnapshotRepository,
    val personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository,
    val activeSessionRepository: ExposedActiveSessionRepository,
    val scheduledJobRepository: ScheduledJobRepository,
    val releaseCheckStateRepository: ExposedReleaseCheckStateRepository,
    val telemetryStateRepository: ExposedTelemetryStateRepository,
    val backupSettingsRepository: BackupSettingsRepository,
    val backupS3ConfigRepository: BackupS3ConfigRepository,
    val externalIntegrationRepository: ExternalIntegrationRepository,
    val mediaRequestRepository: MediaRequestRepository = ExposedMediaRequestRepository(databaseHandle),
    val reportedIssueRepository: ReportedIssueRepository = ExposedReportedIssueRepository(databaseHandle),
    val guardrailRuleRepository: CachingGuardrailRuleRepository,
    val streamTerminationAuditRepository: ExposedStreamTerminationAuditRepository,
    val webhookTargetRepository: CachingWebhookTargetRepository,
    val webhookDeliveryRepository: ExposedWebhookDeliveryRepository,
    val inboundWebhookRepository: InboundWebhookRepository = ExposedInboundWebhookRepository(databaseHandle),
    val identityCache: MediaUserIdentityCache,
    val trackingIgnoredUsersSnapshot: TrackingIgnoredUsersSnapshot,
    private val exposedLibraryRepository: ExposedLibraryRepository,
    private val cachingMediaServerRepository: CachingMediaServerRepository,
    private val cachingLibraryExclusionRepository: CachingLibraryExclusionRepository,
    private val cachingLibraryBundleRepository: CachingLibraryBundleRepository,
    private val cachingAccountLinksRepository: CachingAuthAccountLinksRepository,
    private val cachingUserPreferencesRepository: CachingUserPreferencesRepository,
    private val cachingNotificationPolicyRepository: CachingNotificationPolicyRepository? = null,
    private val cachingAccountNotificationPreferencesRepository: CachingAccountNotificationPreferencesRepository? = null,
    private val cachingExternalIntegrationRepository: CachingExternalIntegrationRepository? = null,
    private val authCacheInvalidationBus: AuthCacheInvalidationBus? = null,
    private val reconcileOnLeaderTakeover: Boolean = false,
    private val onRollupsRebuilt: () -> Unit = {},
) : RuntimeBundle,
    AutoCloseable {
    override val name: String = "persistence"

    private val rollupReconcileScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("rollup-reconcile"))
    private val activeRollupReconcileJob = AtomicReference<Job?>(null)

    override val cacheInvalidatables: List<CacheInvalidatable> =
        listOf(CacheInvalidatable(::invalidateCaches))

    override val alwaysOnStartHooks: List<() -> Unit> =
        listOfNotNull(authCacheInvalidationBus?.let { bus -> bus::start })

    override val alwaysOnShutdownTasks: List<NamedShutdownTask> =
        listOfNotNull(
            authCacheInvalidationBus?.let { bus ->
                NamedShutdownTask("auth-cache-invalidation-bus", bus::stop)
            },
        )

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        if (reconcileOnLeaderTakeover) {
            listOf(
                leaderManagedLifecycle(
                    name = "rollup-reconciliation",
                    start = { launchRollupReconciliation("leader takeover") },
                    stop = { stopRollupReconciliation() },
                ),
            )
        } else {
            emptyList()
        }

    override val scopeShutdownHooks: List<() -> Unit> =
        listOf { rollupReconcileScope.cancel() }

    override val closeables: List<AutoCloseable> = listOf(this)

    /**
     * Launches asynchronous playback rollup reconciliation on a supervised background scope so
     * HA leader promotion completes immediately without stalling SSE or leader-only HTTP routes.
     */
    fun launchRollupReconciliation(phase: String) {
        val job =
            rollupReconcileScope.launch(CoroutineName("rollup-reconcile-$phase")) {
                Either.catch { reconcileRollups(phase) }.onLeft { error ->
                    persistenceRuntimeLogger.warn(
                        "Unexpected error during asynchronous playback stats rollup reconciliation ({}): {}",
                        phase,
                        error.message,
                    )
                }
            }
        val previous = activeRollupReconcileJob.getAndSet(job)
        if (previous != null && previous !== job) {
            previous.cancel()
        }
        job.invokeOnCompletion {
            activeRollupReconcileJob.compareAndSet(job, null)
        }
    }

    suspend fun stopRollupReconciliation() {
        val current = activeRollupReconcileJob.getAndSet(null)
        current?.cancelAndJoin()
    }

    suspend fun reconcileRollups(phase: String) {
        playbackWriteRepository.reconcileStatsRollupsChunked().fold(
            ifLeft = { error ->
                persistenceRuntimeLogger.warn("Failed to reconcile playback stats rollups during {}: {}", phase, error.message)
            },
            ifRight = { summary ->
                if (summary.rebuilt) {
                    onRollupsRebuilt()
                    persistenceRuntimeLogger.info(
                        "Rebuilt playback stats rollups from playback_history during {} (rows={}, chunks={}, resumed={})",
                        phase,
                        summary.rowsProcessed,
                        summary.chunksProcessed,
                        summary.resumed,
                    )
                }
            },
        )
        databaseHandle.optimizeQueryPlanner().fold(
            ifLeft = { error ->
                persistenceRuntimeLogger.warn("Failed to optimize SQLite query planner during {}: {}", phase, error.message)
            },
            ifRight = {},
        )
    }

    fun invalidateAuthLinksCache() {
        cachingAccountLinksRepository.invalidateCache()
    }

    fun invalidateCaches() {
        cachingMediaServerRepository.invalidateCache()
        identityCache.invalidate()
        trackingIgnoredUsersSnapshot.invalidate()
        exposedLibraryRepository.invalidateDeepSyncCache()
        cachingLibraryExclusionRepository.invalidateCache()
        cachingLibraryBundleRepository.invalidateCache()
        cachingAccountLinksRepository.invalidateCache()
        cachingUserPreferencesRepository.invalidateCache()
        cachingNotificationPolicyRepository?.invalidateCache()
        cachingAccountNotificationPreferencesRepository?.invalidateCache()
        cachingExternalIntegrationRepository?.invalidateCache()
        guardrailRuleRepository.invalidateCache()
        webhookTargetRepository.invalidateCache()
    }

    override fun close() {
        authCacheInvalidationBus?.let { bus ->
            Either.catch { bus.close() }.onLeft { err ->
                persistenceRuntimeLogger.warn("Failed to close auth cache invalidation bus: {}", err.message)
            }
        }
        databaseHandle.close()
    }
}

@Suppress("LongMethod")
internal fun createPersistenceRuntime(
    databaseHandle: DatabaseHandle,
    statsCache: StatsResultCache,
    isLeader: () -> Boolean,
    singleReplicaCacheActive: () -> Boolean,
    reconcileOnLeaderTakeover: Boolean = false,
    authCacheInvalidationBus: AuthCacheInvalidationBus? = null,
    authInvalidationChannel: String? = null,
    authLinksCacheTtlMs: Long? = null,
): PersistenceRuntime {
    val authCacheActive: () -> Boolean = authCacheInvalidationBus?.let { bus -> { bus.isHealthy } } ?: singleReplicaCacheActive
    val transactionRunner = ExposedTransactionRunner(databaseHandle)
    val identityCache = MediaUserIdentityCache(isCacheActive = singleReplicaCacheActive)
    val wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(databaseHandle)
    val personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(databaseHandle)
    val exposedLibraryRepository = ExposedLibraryRepository(databaseHandle, isCacheActive = isLeader)
    val cachingLibraryExclusionRepository =
        CachingLibraryExclusionRepository(
            delegate = ExposedLibraryExclusionRepository(databaseHandle),
            isCacheActive = isLeader,
        )
    val libraryExclusionRepository = cachingLibraryExclusionRepository.invalidatingStats(statsCache)
    val cachingLibraryBundleRepository =
        CachingLibraryBundleRepository(
            delegate = ExposedLibraryBundleRepository(databaseHandle),
            isCacheActive = isLeader,
        )
    val libraryBundleRepository = cachingLibraryBundleRepository.invalidatingStats(statsCache)
    val cachingAccountLinksRepository =
        CachingAuthAccountLinksRepository(
            delegate = ExposedAuthAccountRepository(databaseHandle, authInvalidationChannel = authInvalidationChannel),
            isCacheActive = authCacheActive,
            ttlMs = authLinksCacheTtlMs,
        )
    val rawUserRepository = ExposedUserRepository(databaseHandle, authInvalidationChannel = authInvalidationChannel)
    val trackingIgnoredUsersSnapshot = TrackingIgnoredUsersSnapshot(rawUserRepository, isLeader)
    val cachingMediaServerRepository =
        CachingMediaServerRepository(
            delegate = ExposedMediaServerRepository(databaseHandle, authInvalidationChannel = authInvalidationChannel),
            isCacheActive = isLeader,
        )
    val mediaServerRepository =
        cachingMediaServerRepository.invalidatingStats(
            cache = statsCache,
            onServerDeleted = {
                wrappedSnapshotRepository.deleteAll()
                personalHighlightsSnapshotRepository.deleteAll()
            },
            onServerDeletedPostCommit = {
                exposedLibraryRepository.invalidateDeepSyncCache()
                cachingLibraryExclusionRepository.invalidateCache()
                cachingLibraryBundleRepository.invalidateCache()
                cachingAccountLinksRepository.invalidateCache()
                trackingIgnoredUsersSnapshot.invalidate()
            },
            onMutated = { identityCache.invalidate() },
        )
    val userRepository =
        rawUserRepository.invalidatingStats(
            cache = statsCache,
            onMutated = { identityCache.invalidate() },
            onTrackingIgnoredMutated = {
                identityCache.invalidate()
                trackingIgnoredUsersSnapshot.invalidate()
            },
        )
    val dimensionStore = HistoryDimensionStore()
    val playbackWriteRepository = ExposedPlaybackWriteRepository(databaseHandle, dimensionStore).invalidatingStats(statsCache)
    val historyReadRepository = ExposedHistoryReadRepository(databaseHandle, dimensionStore)
    val analyticsQueryRepository = ExposedAnalyticsQueryRepository(databaseHandle, dimensionStore)
    val accountRepository =
        cachingAccountLinksRepository.invalidatingStats(
            cache = statsCache,
            onAccountLinksChanged = { accountId ->
                val scopeKey = accountViewerScopeKey(accountId)
                wrappedSnapshotRepository.deleteByViewerScopeKey(scopeKey)
                personalHighlightsSnapshotRepository.deleteByViewerScopeKey(scopeKey)
            },
            onMutated = { identityCache.invalidate() },
        )
    val cachingUserPreferencesRepository =
        CachingUserPreferencesRepository(
            delegate = ExposedUserPreferencesRepository(databaseHandle),
            // PUT /api/v1/auth/me/preferences is leaderOnly, so leader caching stays coherent in HA.
            isCacheActive = isLeader,
        )
    val cachingNotificationPolicyRepository =
        CachingNotificationPolicyRepository(
            delegate = ExposedNotificationPolicyRepository(databaseHandle),
            isCacheActive = singleReplicaCacheActive,
        )
    val cachingAccountNotificationPreferencesRepository =
        CachingAccountNotificationPreferencesRepository(
            delegate = ExposedAccountNotificationPreferencesRepository(databaseHandle),
            isCacheActive = singleReplicaCacheActive,
        )
    val guardrailRuleRepository =
        CachingGuardrailRuleRepository(
            delegate = ExposedGuardrailRuleRepository(databaseHandle),
            isCacheActive = isLeader,
        )
    val webhookTargetRepository =
        CachingWebhookTargetRepository(
            delegate = ExposedWebhookTargetRepository(databaseHandle),
            isCacheActive = isLeader,
        )
    val cachingExternalIntegrationRepository =
        CachingExternalIntegrationRepository(
            delegate = ExposedExternalIntegrationRepository(databaseHandle),
            isCacheActive = isLeader,
        )

    return PersistenceRuntime(
        databaseHandle = databaseHandle,
        transactionRunner = transactionRunner,
        dimensionStore = dimensionStore,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        playbackWriteRepository = playbackWriteRepository,
        historyReadRepository = historyReadRepository,
        importHistoryQueryRepository = historyReadRepository,
        analyticsQueryRepository = analyticsQueryRepository,
        libraryRepository = exposedLibraryRepository.invalidatingStats(statsCache),
        libraryExclusionRepository = libraryExclusionRepository,
        libraryBundleRepository = libraryBundleRepository,
        accountRepository = accountRepository,
        sessionRepository = ExposedAuthSessionRepository(databaseHandle, authInvalidationChannel = authInvalidationChannel),
        apiKeyRepository = ExposedApiKeyRepository(databaseHandle, authInvalidationChannel = authInvalidationChannel),
        userPreferencesRepository = cachingUserPreferencesRepository,
        webPushRepository = ExposedWebPushRepository(databaseHandle),
        notificationPolicyRepository = cachingNotificationPolicyRepository,
        accountNotificationPreferencesRepository = cachingAccountNotificationPreferencesRepository,
        wrappedSnapshotRepository = wrappedSnapshotRepository,
        personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
        activeSessionRepository = ExposedActiveSessionRepository(databaseHandle),
        scheduledJobRepository = ExposedScheduledJobRepository(databaseHandle),
        releaseCheckStateRepository = ExposedReleaseCheckStateRepository(databaseHandle),
        telemetryStateRepository = ExposedTelemetryStateRepository(databaseHandle),
        backupSettingsRepository = ExposedBackupSettingsRepository(databaseHandle),
        backupS3ConfigRepository = ExposedBackupS3ConfigRepository(databaseHandle),
        externalIntegrationRepository = cachingExternalIntegrationRepository,
        mediaRequestRepository = ExposedMediaRequestRepository(databaseHandle),
        reportedIssueRepository = ExposedReportedIssueRepository(databaseHandle),
        guardrailRuleRepository = guardrailRuleRepository,
        streamTerminationAuditRepository = ExposedStreamTerminationAuditRepository(databaseHandle),
        webhookTargetRepository = webhookTargetRepository,
        webhookDeliveryRepository = ExposedWebhookDeliveryRepository(databaseHandle),
        inboundWebhookRepository = ExposedInboundWebhookRepository(databaseHandle),
        identityCache = identityCache,
        trackingIgnoredUsersSnapshot = trackingIgnoredUsersSnapshot,
        exposedLibraryRepository = exposedLibraryRepository,
        cachingMediaServerRepository = cachingMediaServerRepository,
        cachingLibraryExclusionRepository = cachingLibraryExclusionRepository,
        cachingLibraryBundleRepository = cachingLibraryBundleRepository,
        cachingAccountLinksRepository = cachingAccountLinksRepository,
        cachingUserPreferencesRepository = cachingUserPreferencesRepository,
        cachingNotificationPolicyRepository = cachingNotificationPolicyRepository,
        cachingAccountNotificationPreferencesRepository = cachingAccountNotificationPreferencesRepository,
        cachingExternalIntegrationRepository = cachingExternalIntegrationRepository,
        authCacheInvalidationBus = authCacheInvalidationBus,
        reconcileOnLeaderTakeover = reconcileOnLeaderTakeover,
        onRollupsRebuilt = { statsCache.invalidateAll() },
    )
}

internal fun wireAuthCacheInvalidationListeners(
    bus: AuthCacheInvalidationBus,
    authService: AuthService,
    persistenceRuntime: PersistenceRuntime,
    statsCache: StatsResultCache,
): () -> Unit {
    val unregisterHealth =
        bus.addHealthListener {
            // Clear local auth and link caches fail-closed on both disconnect and reconnect without closing SSE streams.
            authService.invalidateAllCacheOnly()
            persistenceRuntime.invalidateAuthLinksCache()
        }
    val unregisterMessages =
        bus.addMessageListener { message ->
            authService.applyRemoteInvalidation(message)
            when (message) {
                is AuthCacheInvalidationMessage.AccountChanged -> {
                    persistenceRuntime.identityCache.invalidate()
                }
                is AuthCacheInvalidationMessage.AccountLinksChanged,
                AuthCacheInvalidationMessage.AllInvalidated,
                -> {
                    persistenceRuntime.invalidateAuthLinksCache()
                    persistenceRuntime.identityCache.invalidate()
                    statsCache.invalidateAll()
                }
                is AuthCacheInvalidationMessage.CredentialRevoked,
                is AuthCacheInvalidationMessage.AccountSessionsRevoked,
                -> Unit
            }
        }
    return {
        unregisterMessages()
        unregisterHealth()
    }
}
