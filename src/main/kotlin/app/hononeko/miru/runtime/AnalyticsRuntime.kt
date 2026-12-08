package app.hononeko.miru.runtime

import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.metrics.MiruMetricsService
import kotlin.time.Duration.Companion.seconds

private const val MILLIS_PER_SECOND = 1_000L
private val SWR_REFRESH_DRAIN_BUDGET = 2.seconds

/**
 * Analytics runtime bundle owning [StatsResultCache], read-only history/overview/wrapped/highlights
 * services, and unified analytics cache invalidation.
 */
internal class AnalyticsRuntime(
    val statsCache: StatsResultCache,
    val readBulkhead: AnalyticsReadBulkhead,
    val wrappedPatternsService: WrappedPatternsService,
    val personalHighlightsService: PersonalHighlightsService,
    val services: AnalyticsServices,
) : RuntimeBundle {
    override val name: String = "analytics"

    val historyQueryService: HistoryQueryService
        get() = services.history

    val statsOverviewService: StatsOverviewService
        get() = services.statsOverview

    val wrappedStatsService: WrappedStatsService
        get() = services.wrapped

    override val cacheInvalidatables: List<CacheInvalidatable> =
        listOf(CacheInvalidatable(::invalidateCaches))

    override val scopeShutdownHooks: List<() -> Unit> =
        listOf {
            statsCache.close()
            drainCoroutineScope(statsCache.managedRefreshScope, SWR_REFRESH_DRAIN_BUDGET, "stats-cache-swr")
        }

    override val closeables: List<AutoCloseable> = listOf(statsCache)

    fun invalidateCaches() {
        statsCache.invalidateAll()
    }

    fun attachMetricsListener(metricsService: MiruMetricsService) {
        statsCache.listener = StatsCacheListener { endpoint, hit -> metricsService.recordStatsCacheLookup(endpoint.label, hit) }
    }
}

internal fun createAnalyticsReadBulkhead(appConfig: AppConfig): AnalyticsReadBulkhead =
    AnalyticsReadBulkhead(
        maxConcurrent = appConfig.analytics.maxConcurrentReads,
        acquireTimeoutMs = appConfig.analytics.readAcquireTimeoutMs,
    )

internal fun createAnalyticsStatsCache(
    appConfig: AppConfig,
    isCacheActive: () -> Boolean = { true },
    readBulkhead: AnalyticsReadBulkhead = createAnalyticsReadBulkhead(appConfig),
): StatsResultCache =
    StatsResultCache(
        maxBytes = StatsResultCache.megabytes(appConfig.statsCache.maxMegabytes),
        ttlMs = appConfig.statsCache.ttlSeconds * MILLIS_PER_SECOND,
        isCacheActive = isCacheActive,
        readBulkhead = readBulkhead,
        staleWhileRevalidateMs = appConfig.statsCache.staleWhileRevalidateSeconds * MILLIS_PER_SECOND,
    )

internal fun createAnalyticsRuntime(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    statsCache: StatsResultCache,
): AnalyticsRuntime {
    val readBulkhead = statsCache.readBulkhead ?: createAnalyticsReadBulkhead(appConfig)
    val wrappedPatternsService =
        WrappedPatternsService(
            analyticsQueryRepository = persistenceRuntime.analyticsQueryRepository,
            wrappedSnapshotRepository = persistenceRuntime.wrappedSnapshotRepository,
            authAccountRepository = persistenceRuntime.accountRepository,
            userPreferencesRepository = persistenceRuntime.userPreferencesRepository,
            libraryRepository = persistenceRuntime.libraryRepository,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            readBulkhead = readBulkhead,
        )
    val personalHighlightsService =
        PersonalHighlightsService(
            analyticsQueryRepository = persistenceRuntime.analyticsQueryRepository,
            snapshotRepository = persistenceRuntime.personalHighlightsSnapshotRepository,
            authAccountRepository = persistenceRuntime.accountRepository,
            userPreferencesRepository = persistenceRuntime.userPreferencesRepository,
            libraryRepository = persistenceRuntime.libraryRepository,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            readBulkhead = readBulkhead,
        )
    val services =
        createAnalyticsServices(
            historyReadRepository = persistenceRuntime.historyReadRepository,
            analyticsQueryRepository = persistenceRuntime.analyticsQueryRepository,
            userRepository = persistenceRuntime.userRepository,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            accountRepository = persistenceRuntime.accountRepository,
            statsCache = statsCache,
            libraryRepository = persistenceRuntime.libraryRepository,
            transactionRunner = persistenceRuntime.transactionRunner,
            watchedThresholdPercent = appConfig.session.watchedThresholdPercent,
            userPreferencesRepository = persistenceRuntime.userPreferencesRepository,
            wrappedSnapshotRepository = persistenceRuntime.wrappedSnapshotRepository,
            wrappedPatternsService = wrappedPatternsService,
            personalHighlightsSnapshotRepository = persistenceRuntime.personalHighlightsSnapshotRepository,
            personalHighlightsService = personalHighlightsService,
            identityCache = persistenceRuntime.identityCache,
            readBulkhead = readBulkhead,
        )
    return AnalyticsRuntime(
        statsCache = statsCache,
        readBulkhead = readBulkhead,
        wrappedPatternsService = wrappedPatternsService,
        personalHighlightsService = personalHighlightsService,
        services = services,
    )
}
