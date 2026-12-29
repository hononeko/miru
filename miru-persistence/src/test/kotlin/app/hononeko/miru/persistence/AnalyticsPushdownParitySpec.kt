package app.hononeko.miru.persistence

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopStatsEntity
import app.hononeko.miru.persistence.model.TopStatsQuery
import app.hononeko.miru.persistence.model.TopStatsSortBy
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_VERSION
import app.hononeko.miru.persistence.rollup.isStatsRollupStateInSync
import app.hononeko.miru.persistence.rollup.reconcileStatsRollupsInTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.InMemoryAnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.averageCompletionPercentFromBp
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.TopStatsQueryParams
import app.hononeko.miru.analytics.service.WrappedPatternsService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.analytics.service.accountViewerScopeKey
import app.hononeko.miru.analytics.service.utcEpochDay
import app.hononeko.miru.analytics.service.utcHourOfDay
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.MediaUserIdentityCache
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random
import app.hononeko.miru.persistence.port.DatabaseDialect
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner

private const val DAY_MS = 86_400_000L
private const val HOUR_MS = 3_600_000L
private val PARITY_NOW_MS = Instant.parse("2026-04-10T12:00:00Z").toEpochMilli()
private val TODAY = Math.floorDiv(PARITY_NOW_MS, DAY_MS)
private val PARITY_USERS = listOf("u-a1" to "srv-a", "u-a2" to "srv-a", "u-b1" to "srv-b")
private val PARITY_SECTIONS = listOf("sec-movies", "sec-tv", " ", null)

@Suppress("LongParameterList")
internal fun createTestAnalyticsServices(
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
                featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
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
                featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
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
internal fun createTestAnalyticsServices(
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
): AnalyticsServices =
    createTestAnalyticsServices(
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
    )

/**
 * The repository as it aggregated before SQL/rollups did: every SQL/rollup aggregation delegates to
 * [InMemoryAnalyticsQueryRepository], which folds raw rows one by one in Kotlin.
 */
private class RawRowReference(
    delegate: PlaybackHistoryRepository,
    private val inMemoryAnalytics: AnalyticsQueryRepository = InMemoryAnalyticsQueryRepository(delegate),
) : PlaybackHistoryRepository,
    PlaybackWriteRepository by delegate,
    HistoryReadRepository by delegate,
    ImportHistoryQueryRepository by delegate,
    AnalyticsQueryRepository by inMemoryAnalytics

/** Proves on SQLite and PostgreSQL that SQL/rollup aggregations answer identically to folding raw rows in Kotlin. */
fun analyticsPushdownParitySpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        beforeEach {
            handleProvider().dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DELETE FROM auth_accounts")
                    stmt.executeUpdate("DELETE FROM media_servers")
                    stmt.executeUpdate("DELETE FROM stats_rollup_state")
                    stmt.executeUpdate(
                        "INSERT INTO stats_rollup_state " +
                            "(id, rollup_version, history_row_count, history_max_stopped_at_ms, " +
                            "history_sum_watched_sec, history_sum_completion_bp, reconciled_at_ms) " +
                            "VALUES (1, $STATS_ROLLUP_VERSION, 0, NULL, 0, 0, 0)",
                    )
                }
            }
        }

        context("Analytics aggregated in SQL and rollups") {
            test("answer heatmap, clients, overview, user, and wrapped stats identically to raw rows across all scopes and edge cases") {
                assertFullAnalyticsParity(handleProvider())
            }

            test("keeps rollups and state in sync across server delete cascade and recovers from rollback drift") {
                assertServerDeleteAndDriftRecovery(handleProvider())
            }

            test("ranks Wrapped Top Movies, Hybrid 3b Top Shows, unified movie identity, and true Most Rewatched with exact parity") {
                assertMru140RankingParity(handleProvider())
            }

            test("computes identical Wrapped patterns via SQL prior-history summary vs raw PriorMediaPlayRow across timezones and genres") {
                assertWrappedPriorHistorySqlParity(handleProvider())
            }

            test(
                "rolls up live_tv channels, excludes live_tv from completion/rewatches/patterns/media_entities, and omits synthetic users",
            ) {
                assertLiveTvRollupAndCompletionParity(handleProvider())
            }

            test("excludes non-zero live_tv completionPercent from rollups, partial months, rebuilds, and state sync") {
                assertLiveTvNonZeroCompletionPercentParity(handleProvider())
            }

            test("resolves scoped Wrapped topTracks metadata when graph lookup matches only an out-of-scope server dim") {
                assertScopedTrackMetadataCrossServerFallbackParity(handleProvider())
            }

            test("maintains SQLite/PostgreSQL and fallback parity for section-less and blank-title live_tv plays") {
                assertLiveTvBlankTitleAndSectionlessLibraryParity(handleProvider())
            }

            test("partitions tied stopped_at_ms plays without drops or duplicates via composite beforePlayId cursor") {
                assertPriorHistoryTieBoundaryCursorParity(handleProvider())
            }

            test("matches raw rows on day-2 rolling 30d window across daily rollups, partial-day GROUP BY, rounding, and rebuilds") {
                assertDailyRollupDay2AndPartialDayParity(handleProvider())
            }
        }
    }

private suspend fun assertFullAnalyticsParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val accounts = ExposedAuthAccountRepository(handle)
    val library = ExposedLibraryRepository(handle)
    val sessions = ExposedActiveSessionRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    seedServersAndUsers(servers, users, accounts, library)
    seedAnalyticsHistory(history, sessions)

    // Write-through maintenance kept rollups in sync — reconcile must be a fast no-op
    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe false

    val pushedDown =
        createTestAnalyticsServices(
            playbackHistoryRepository = history,
            userRepository = users,
            clock = { PARITY_NOW_MS },
            mediaServerRepository = servers,
            accountRepository = accounts,
            libraryRepository = library,
        )
    val rawRows =
        createTestAnalyticsServices(
            playbackHistoryRepository = RawRowReference(history),
            userRepository = users,
            clock = { PARITY_NOW_MS },
            mediaServerRepository = servers,
            accountRepository = accounts,
            libraryRepository = library,
        )
    val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
    val viewer =
        MiruPrincipal(
            accountId = "acc-alice",
            username = "alice",
            role = MiruRole.USER,
            linkedMediaUserIds = setOf("u-a1", "u-b1"),
        )
    val scopes = listOf(admin to null, admin to "u-a2", viewer to null, viewer to "u-b1")

    for ((principal, userId) in scopes) {
        assertScopedAnalyticsParity(pushedDown, rawRows, principal, userId)
    }
    for (principal in listOf(admin, viewer)) {
        assertOverviewRangeParity(pushedDown, rawRows, principal)
    }
    for ((principal, targetUser) in listOf(admin to "acc-alice", admin to "u-a2", viewer to "u-a1", viewer to "u-b1")) {
        assertUserStatsRangeParity(pushedDown, rawRows, principal, targetUser)
    }

    val overview90d = pushedDown.statsOverview.getOverviewStats(admin, "90d").shouldBeRight()
    overview90d.playsPerDay.all { it.media.isEmpty() } shouldBe true
    val overview90dWithMedia =
        pushedDown.statsOverview.getOverviewStats(admin, "90d", includeDailyMediaRaw = "true").shouldBeRight()
    overview90dWithMedia.playsPerDay.any { it.media.isNotEmpty() } shouldBe true
    overview90dWithMedia shouldBe
        rawRows.statsOverview.getOverviewStats(admin, "90d", includeDailyMediaRaw = "true").shouldBeRight()
    val sampleMediaDay = overview90dWithMedia.playsPerDay.first { it.media.isNotEmpty() }.date
    for (tz in listOf("UTC", "Europe/Berlin", "Asia/Kolkata")) {
        for (metric in listOf("plays", "duration")) {
            pushedDown.statsOverview.getOverviewDailyMedia(admin, sampleMediaDay, metric, tzRaw = tz).shouldBeRight() shouldBe
                rawRows.statsOverview.getOverviewDailyMedia(admin, sampleMediaDay, metric, tzRaw = tz).shouldBeRight()
            pushedDown.statsOverview.getOverviewDailyMedia(viewer, sampleMediaDay, metric, tzRaw = tz).shouldBeRight() shouldBe
                rawRows.statsOverview.getOverviewDailyMedia(viewer, sampleMediaDay, metric, tzRaw = tz).shouldBeRight()
            pushedDown.statsOverview.getUserDailyMedia(admin, "acc-alice", sampleMediaDay, metric, tzRaw = tz).shouldBeRight() shouldBe
                rawRows.statsOverview.getUserDailyMedia(admin, "acc-alice", sampleMediaDay, metric, tzRaw = tz).shouldBeRight()
        }
    }
    val overviewAll = pushedDown.statsOverview.getOverviewStats(admin, "all").shouldBeRight()
    overviewAll.granularity shouldBe "month"
    overviewAll.topMovies shouldHaveSize 10
    overviewAll.topShows shouldHaveSize 10
    overviewAll.playsPerDay.all { it.media.isEmpty() && it.users.isEmpty() && it.endDate != null } shouldBe true
    val overviewAllDaily = pushedDown.statsOverview.getOverviewStats(admin, "all", granularityRaw = "day").shouldBeRight()
    overviewAllDaily.granularity shouldBe "day"
    overviewAllDaily.playsPerDay.all { it.media.isEmpty() && it.users.isNotEmpty() && it.endDate == null } shouldBe true

    assertHeatmapMatchesRawCells(history, pushedDown, admin)
    val clients = pushedDown.statsOverview.getClientStats(admin, "all").shouldBeRight()
    clients.totalPlays shouldBe history.query(HistoryFilter(limit = Int.MAX_VALUE)).shouldBeRight().totalCount
    clients.transcodeReasons.shouldNotBeEmpty()

    assertDirectRollupBoundaryParity(history, RawRowReference(history))
    // Direct edge-case coverage for listDailyMediaBucketsForWindow (empty userIds, inverted bounds, pre-1970 fallback)
    history.listDailyMediaBucketsForWindow(userIds = emptySet(), fromMs = 0L, toMs = 1_000L).shouldBeRight().shouldBeEmpty()
    history.listDailyMediaBucketsForWindow(fromMs = 2_000L, toMs = 1_000L).shouldBeRight().shouldBeEmpty()
    history.listDailyMediaBucketsForWindow(fromMs = -86_400_000L, toMs = -1L).shouldBeRight().shouldBeEmpty()
}

private suspend fun assertDirectRollupBoundaryParity(
    history: PlaybackHistoryRepository,
    raw: PlaybackHistoryRepository,
) {
    // Exercise mid-month start + mid-month end, single-month partial, full-month aligned, and full-year boundaries directly
    val windows =
        listOf(
            Instant.parse("2026-01-15T06:30:00Z").toEpochMilli() to Instant.parse("2026-03-20T18:45:00Z").toEpochMilli(),
            Instant.parse("2026-02-05T00:00:00Z").toEpochMilli() to Instant.parse("2026-02-20T23:59:59Z").toEpochMilli(),
            Instant.parse("2026-02-01T00:00:00Z").toEpochMilli() to (Instant.parse("2026-03-01T00:00:00Z").toEpochMilli() - 1L),
            Instant.parse("2026-01-01T00:00:00Z").toEpochMilli() to (Instant.parse("2027-01-01T00:00:00Z").toEpochMilli() - 1L),
            null to Instant.parse("2026-03-15T12:00:00Z").toEpochMilli(),
        )
    for ((fromMs, toMs) in windows) {
        for (serverId in listOf(null, "srv-a")) {
            for (userIds in listOf(null, setOf("u-a1"), setOf("u-a1", "u-b1"))) {
                for (includePerDayUsers in listOf(true, false)) {
                    val actual = history.aggregateDailyPlaybackStats(serverId, userIds, fromMs, toMs, includePerDayUsers).shouldBeRight()
                    val expected = raw.aggregateDailyPlaybackStats(serverId, userIds, fromMs, toMs, includePerDayUsers).shouldBeRight()
                    actual.decisions.toSet() shouldBe expected.decisions.toSet()
                    actual.dailyBuckets.toSet() shouldBe expected.dailyBuckets.toSet()
                }
                history.listActiveUserIds(serverId, userIds, fromMs, toMs).shouldBeRight() shouldBe
                    raw.listActiveUserIds(serverId, userIds, fromMs, toMs).shouldBeRight()
                history.aggregatePlaysByUtcHour(serverId, userIds, fromMs, toMs).shouldBeRight().toSet() shouldBe
                    raw.aggregatePlaysByUtcHour(serverId, userIds, fromMs, toMs).shouldBeRight().toSet()
                history.aggregatePlaysByUtcHourAndUser(serverId, userIds, fromMs, toMs).shouldBeRight().toSet() shouldBe
                    raw.aggregatePlaysByUtcHourAndUser(serverId, userIds, fromMs, toMs).shouldBeRight().toSet()
                assertStreamTechGroupParity(history, raw, serverId, userIds, fromMs, toMs)
                assertMusicRollupParity(history, raw, serverId, userIds, fromMs, toMs)
                for ((incLib, incCli, incPP) in listOf(
                    Triple(false, false, false),
                    Triple(true, false, true),
                    Triple(false, true, false),
                    Triple(true, true, true),
                )) {
                    history.aggregateDailyDimensionStats(serverId, userIds, fromMs, toMs, incLib, incCli, incPP).shouldBeRight() shouldBe
                        raw.aggregateDailyDimensionStats(serverId, userIds, fromMs, toMs, incLib, incCli, incPP).shouldBeRight()
                }
                val metricPairs =
                    listOf(
                        TopMediaSortMetric.PLAYS to TopMediaSortMetric.PLAYS,
                        TopMediaSortMetric.PLAYS to TopMediaSortMetric.DURATION,
                        TopMediaSortMetric.DURATION to TopMediaSortMetric.PLAYS,
                        TopMediaSortMetric.DURATION to TopMediaSortMetric.DURATION,
                    )
                for ((movieMetric, showMetric) in metricPairs) {
                    history
                        .aggregateTopMediaStats(
                            serverId = serverId,
                            userIds = userIds,
                            fromMs = fromMs,
                            toMs = toMs,
                            metric = showMetric,
                            limit = 10,
                            movieMetric = movieMetric,
                            showMetric = showMetric,
                        ).shouldBeRight() shouldBe
                        raw
                            .aggregateTopMediaStats(
                                serverId = serverId,
                                userIds = userIds,
                                fromMs = fromMs,
                                toMs = toMs,
                                metric = showMetric,
                                limit = 10,
                                movieMetric = movieMetric,
                                showMetric = showMetric,
                            ).shouldBeRight()
                }
            }
        }
    }
}

private suspend fun assertScopedAnalyticsParity(
    pushedDown: AnalyticsServices,
    rawRows: AnalyticsServices,
    principal: MiruPrincipal,
    userId: String?,
) {
    for (serverId in listOf(null, "srv-a", "srv-b")) {
        for (metric in listOf("plays", "duration")) {
            for (range in listOf("7d", "30d")) {
                pushedDown.statsOverview.getHeatmapStats(principal, range, userId, metric, serverId).shouldBeRight() shouldBe
                    rawRows.statsOverview.getHeatmapStats(principal, range, userId, metric, serverId).shouldBeRight()
            }
            for (range in listOf("7d", "30d", "90d", "365d", "all")) {
                pushedDown.statsOverview.getClientStats(principal, range, userId, metric, serverId).shouldBeRight() shouldBe
                    rawRows.statsOverview.getClientStats(principal, range, userId, metric, serverId).shouldBeRight()
                for (scope in listOf("video_transcode", "all_conversions")) {
                    val pushedCauses =
                        pushedDown.statsOverview
                            .getTranscodeCausesStats(principal, range, userId, metric, scope, serverId)
                            .shouldBeRight()
                    val rawCauses =
                        rawRows.statsOverview
                            .getTranscodeCausesStats(principal, range, userId, metric, scope, serverId)
                            .shouldBeRight()
                    pushedCauses shouldBe rawCauses
                }
            }
            for (year in listOf("2025", "2026", "2020")) {
                pushedDown.wrapped.getWrappedStats(principal, year, userId, metric, serverId).shouldBeRight() shouldBe
                    rawRows.wrapped.getWrappedStats(principal, year, userId, metric, serverId).shouldBeRight()
            }
        }
    }
}

private suspend fun assertOverviewRangeParity(
    pushedDown: AnalyticsServices,
    rawRows: AnalyticsServices,
    principal: MiruPrincipal,
) {
    for (serverId in listOf(null, "srv-a", "srv-b")) {
        for (metric in listOf("plays", "duration")) {
            for (range in listOf("7d", "30d", "90d", "365d", "all")) {
                assertSingleOverviewRangeParity(pushedDown, rawRows, principal, serverId, metric, range)
            }
        }
    }
}

private suspend fun assertSingleOverviewRangeParity(
    pushedDown: AnalyticsServices,
    rawRows: AnalyticsServices,
    principal: MiruPrincipal,
    serverId: String?,
    metric: String,
    range: String,
) {
    val overview = pushedDown.statsOverview.getOverviewStats(principal, range, metric, serverId).shouldBeRight()
    overview shouldBe rawRows.statsOverview.getOverviewStats(principal, range, metric, serverId).shouldBeRight()
    if (range !in setOf("365d", "all")) return
    overview.granularity shouldBe if (range == "365d") "week" else "month"
    overview.playsPerDay.all { it.media.isEmpty() && it.users.isEmpty() && it.endDate != null } shouldBe true
    val daily =
        pushedDown.statsOverview
            .getOverviewStats(principal, range, metric, serverId, granularityRaw = "day")
            .shouldBeRight()
    daily shouldBe
        rawRows.statsOverview
            .getOverviewStats(principal, range, metric, serverId, granularityRaw = "day")
            .shouldBeRight()
    daily.granularity shouldBe "day"
    daily.playsPerDay.all { it.media.isEmpty() && it.users.isNotEmpty() && it.endDate == null } shouldBe true
}

private suspend fun assertUserStatsRangeParity(
    pushedDown: AnalyticsServices,
    rawRows: AnalyticsServices,
    principal: MiruPrincipal,
    targetUser: String,
) {
    for (serverId in listOf(null, "srv-a", "srv-b")) {
        for (metric in listOf("plays", "duration")) {
            for (range in listOf("7d", "30d", "90d", "365d", "all")) {
                assertSingleUserStatsRangeParity(pushedDown, rawRows, principal, targetUser, serverId, metric, range)
            }
        }
    }
}

private suspend fun assertSingleUserStatsRangeParity(
    pushedDown: AnalyticsServices,
    rawRows: AnalyticsServices,
    principal: MiruPrincipal,
    targetUser: String,
    serverId: String?,
    metric: String,
    range: String,
) {
    val userStats = pushedDown.statsOverview.getUserStats(principal, targetUser, range, metric, serverId).shouldBeRight()
    userStats shouldBe rawRows.statsOverview.getUserStats(principal, targetUser, range, metric, serverId).shouldBeRight()
    if (range !in setOf("365d", "all")) return
    userStats.granularity shouldBe if (range == "365d") "week" else "month"
    userStats.playsPerDay.all { it.media.isEmpty() && it.users.isEmpty() && it.endDate != null } shouldBe true
    val daily =
        pushedDown.statsOverview
            .getUserStats(principal, targetUser, range, metric, serverId, granularityRaw = "day")
            .shouldBeRight()
    daily shouldBe
        rawRows.statsOverview
            .getUserStats(principal, targetUser, range, metric, serverId, granularityRaw = "day")
            .shouldBeRight()
    daily.granularity shouldBe "day"
    daily.playsPerDay.all { it.media.isEmpty() && it.users.isNotEmpty() && it.endDate == null } shouldBe true
}

@Suppress("LongMethod")
private suspend fun assertServerDeleteAndDriftRecovery(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val accounts = ExposedAuthAccountRepository(handle)
    val library = ExposedLibraryRepository(handle)
    val sessions = ExposedActiveSessionRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    seedServersAndUsers(servers, users, accounts, library)
    seedAnalyticsHistory(history, sessions)

    val pushedDown =
        createTestAnalyticsServices(
            playbackHistoryRepository = history,
            userRepository = users,
            clock = { PARITY_NOW_MS },
            mediaServerRepository = servers,
            accountRepository = accounts,
            libraryRepository = library,
        )
    val rawRows =
        createTestAnalyticsServices(
            playbackHistoryRepository = RawRowReference(history),
            userRepository = users,
            clock = { PARITY_NOW_MS },
            mediaServerRepository = servers,
            accountRepository = accounts,
            libraryRepository = library,
        )
    val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

    // 1. Delete srv-b through MediaServerRepository and verify cascade + state remain exact
    servers.delete("srv-b").shouldBeRight() shouldBe true
    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe false
    pushedDown.statsOverview.getOverviewStats(admin, "all").shouldBeRight() shouldBe
        rawRows.statsOverview.getOverviewStats(admin, "all").shouldBeRight()
    pushedDown.wrapped.getWrappedStats(admin, "2026").shouldBeRight() shouldBe
        rawRows.wrapped.getWrappedStats(admin, "2026").shouldBeRight()

    // 2. Simulate drift where a play row was written directly to playback_history without updating rollups
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            val boolTrue = if (handle.dialect == DatabaseDialect.POSTGRES) "TRUE" else "1"
            stmt.executeUpdate(
                "INSERT INTO history_device_dim (fingerprint, player_name, player_product, player_platform, normalized_platform) " +
                    "VALUES ('fp-drift-dev', 'DriftPlayer', 'Plex', 'AppleTV', 'tvOS')",
            )
            val devId =
                stmt.executeQuery("SELECT id FROM history_device_dim WHERE fingerprint = 'fp-drift-dev'").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            stmt.executeUpdate(
                "INSERT INTO history_stream_profile_dim (fingerprint, media_type, stream_decision, hw_transcode) " +
                    "VALUES ('fp-drift-prof', 'episode', 'transcode', $boolTrue)",
            )
            val profId =
                stmt.executeQuery("SELECT id FROM history_stream_profile_dim WHERE fingerprint = 'fp-drift-prof'").use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            stmt.executeUpdate(
                "INSERT INTO history_media_dim " +
                    "(server_id, fingerprint, rating_key, media_type, title, grandparent_title, " +
                    "thumb_path, library_section_key, duration_ms) " +
                    "VALUES ('srv-a', 'fp-drift-media', 'rk-drift', 'episode', 'Ep Drift', '  Über Drift  ', " +
                    "'/library/metadata/rk-drift/thumb', 'sec-tv', 3600000)",
            )
            val mediaId =
                stmt.executeQuery("SELECT id FROM history_media_dim WHERE fingerprint = 'fp-drift-media'").use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            stmt.executeUpdate(
                "INSERT INTO playback_history (" +
                    "id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec, paused_duration_sec, " +
                    "completion_percent, is_watched, device_dim_id, stream_profile_dim_id, media_dim_id, " +
                    "started_at_ms, stopped_at_ms) VALUES (" +
                    "'rollback-drift-1', 'srv-a', 'u-a1', 'rk-drift', 3500000, 3500, 0, 97.22, $boolTrue, " +
                    "$devId, $profId, $mediaId, ${PARITY_NOW_MS - 3_600_000L}, ${PARITY_NOW_MS - 1_000L})",
            )
        }
    }
    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe true
    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe false

    pushedDown.statsOverview.getOverviewStats(admin, "all").shouldBeRight() shouldBe
        rawRows.statsOverview.getOverviewStats(admin, "all").shouldBeRight()
    pushedDown.statsOverview.getOverviewStats(admin, "365d").shouldBeRight() shouldBe
        rawRows.statsOverview.getOverviewStats(admin, "365d").shouldBeRight()
    pushedDown.statsOverview.getUserStats(admin, "u-a1", "all").shouldBeRight() shouldBe
        rawRows.statsOverview.getUserStats(admin, "u-a1", "all").shouldBeRight()
    pushedDown.wrapped.getWrappedStats(admin, "2026").shouldBeRight() shouldBe
        rawRows.wrapped.getWrappedStats(admin, "2026").shouldBeRight()

    // 3. Simulate first boot after V25 migration on a pre-existing DB (empty stats_rollup_state + empty rollups)
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("DELETE FROM stats_rollup_state")
            stmt.executeUpdate("DELETE FROM daily_playback_rollups")
            stmt.executeUpdate("DELETE FROM daily_decision_rollups")
            stmt.executeUpdate("DELETE FROM daily_media_rollups")
            stmt.executeUpdate("DELETE FROM server_daily_media_rollups")
            stmt.executeUpdate("DELETE FROM hourly_playback_rollups")
            stmt.executeUpdate("DELETE FROM server_hourly_playback_rollups")
            stmt.executeUpdate("DELETE FROM monthly_stream_tech_rollups")
            stmt.executeUpdate("DELETE FROM monthly_decision_rollups")
            stmt.executeUpdate("DELETE FROM monthly_dimension_rollups")
            stmt.executeUpdate("DELETE FROM monthly_media_rollups")
            stmt.executeUpdate("DELETE FROM server_monthly_media_rollups")
            stmt.executeUpdate("DELETE FROM yearly_media_rollups")
        }
    }
    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe true
    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe false
    pushedDown.statsOverview.getOverviewStats(admin, "all").shouldBeRight() shouldBe
        rawRows.statsOverview.getOverviewStats(admin, "all").shouldBeRight()
    pushedDown.statsOverview.getUserStats(admin, "u-a1", "365d").shouldBeRight() shouldBe
        rawRows.statsOverview.getUserStats(admin, "u-a1", "365d").shouldBeRight()
    pushedDown.statsOverview.getHeatmapStats(admin, "30d", null, "plays", null, "America/New_York").shouldBeRight() shouldBe
        rawRows.statsOverview.getHeatmapStats(admin, "30d", null, "plays", null, "America/New_York").shouldBeRight()
    pushedDown.statsOverview.getClientStats(admin, "all").shouldBeRight() shouldBe
        rawRows.statsOverview.getClientStats(admin, "all").shouldBeRight()
    pushedDown.statsOverview.getTranscodeCausesStats(admin, "all").shouldBeRight() shouldBe
        rawRows.statsOverview.getTranscodeCausesStats(admin, "all").shouldBeRight()
    pushedDown.wrapped.getWrappedStats(admin, "2026").shouldBeRight() shouldBe
        rawRows.wrapped.getWrappedStats(admin, "2026").shouldBeRight()

    // 4. Multi-flush streaming rebuild while Exposed Query cursor/portal is open matches raw-row parity on both SQLite & PostgreSQL
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
    }
    transaction(handle.database) {
        reconcileStatsRollupsInTransaction(nowMs = PARITY_NOW_MS, flushThreshold = 10)
    } shouldBe true
    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe false
    pushedDown.statsOverview.getOverviewStats(admin, "all").shouldBeRight() shouldBe
        rawRows.statsOverview.getOverviewStats(admin, "all").shouldBeRight()
    pushedDown.statsOverview.getUserStats(admin, "u-a1", "365d").shouldBeRight() shouldBe
        rawRows.statsOverview.getUserStats(admin, "u-a1", "365d").shouldBeRight()
    pushedDown.wrapped.getWrappedStats(admin, "2026").shouldBeRight() shouldBe
        rawRows.wrapped.getWrappedStats(admin, "2026").shouldBeRight()
}

private suspend fun seedServersAndUsers(
    servers: ExposedMediaServerRepository,
    users: ExposedUserRepository,
    accounts: ExposedAuthAccountRepository,
    library: ExposedLibraryRepository,
) {
    for ((id, type) in listOf("srv-a" to "PLEX", "srv-b" to "JELLYFIN")) {
        servers
            .upsert(
                MediaServerRecord(
                    id = id,
                    name = id,
                    serverType = type,
                    machineId = "machine-$id",
                    baseUrl = "http://$id.local",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        library
            .upsertSection(
                LibrarySectionRecord(
                    serverId = id,
                    sectionKey = "sec-movies",
                    title = "Movies ($id)",
                    sectionType = "movie",
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        library
            .upsertSection(
                LibrarySectionRecord(
                    serverId = id,
                    sectionKey = "sec-tv",
                    title = "TV Shows",
                    sectionType = "show",
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
    for ((id, serverId) in PARITY_USERS) {
        users
            .upsert(
                UserRecord(
                    id = id,
                    serverId = serverId,
                    externalUserId = "ext-$id",
                    username = id,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
    accounts
        .insert(
            AuthAccountRecord(
                id = "acc-alice",
                username = "alice",
                usernameNormalized = "alice",
                passwordHash = "hash",
                role = "USER",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    accounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-a1", "u-b1"), createdAtMs = 1_000L).shouldBeRight()
}

/** Plays over 2 years including boundaries, Unicode shows, blank thumbs, rank-10 ties, and midnight/month-crossing merges. */
private suspend fun seedAnalyticsHistory(
    history: ExposedPlaybackHistoryRepository,
    sessions: ExposedActiveSessionRepository,
) {
    history.insertBatchIfAbsentByImportKey(randomPlays(count = 400, seed = 42L)).shouldBeRight()
    val firstHeatmapDay = TODAY - 29
    val edges =
        listOf(
            firstHeatmapDay * DAY_MS - 1,
            firstHeatmapDay * DAY_MS,
            (TODAY - 6) * DAY_MS - 1,
            (TODAY - 6) * DAY_MS,
            (TODAY - 1) * DAY_MS + 13 * HOUR_MS - 1,
            (TODAY - 1) * DAY_MS + 13 * HOUR_MS,
            PARITY_NOW_MS - 30 * DAY_MS,
            PARITY_NOW_MS - 30 * DAY_MS - 1,
            PARITY_NOW_MS - 365 * DAY_MS,
            PARITY_NOW_MS - 365 * DAY_MS - 1,
            PARITY_NOW_MS,
            (TODAY + 1) * DAY_MS - 1,
            (TODAY + 1) * DAY_MS,
        )
    edges.forEachIndexed { idx, stoppedAtMs ->
        val (userId, serverId) = PARITY_USERS[idx % PARITY_USERS.size]
        history.insert(parityPlay("hm-edge-$idx", serverId, userId, stoppedAtMs, watchedSec = 100 + idx)).shouldBeRight()
    }
    seedUnicodeAndTiePlays(history)
    seedResumeAndCrossMidnightMerges(history, sessions)
}

private suspend fun seedUnicodeAndTiePlays(history: ExposedPlaybackHistoryRepository) {
    // Unicode show title case/trim normalization + latest non-blank thumb vs latest play without thumb
    val unicodeShowPlays =
        listOf(
            parityPlay("uni-1", "srv-a", "u-a1", PARITY_NOW_MS - 40 * DAY_MS, watchedSec = 1_200).copy(
                media =
                    MediaMetadataRecord(
                        ratingKey = "ep-uni-1",
                        mediaType = "episode",
                        title = "Pilot",
                        grandparentTitle = "  Über Show  ",
                        thumbPath = "/library/metadata/ep-uni-1/thumb",
                        librarySectionKey = "sec-tv",
                        durationMs = 2_400_000L,
                    ),
            ),
            parityPlay("uni-2", "srv-a", "u-a1", PARITY_NOW_MS - 10 * DAY_MS, watchedSec = 1_300).copy(
                media =
                    MediaMetadataRecord(
                        ratingKey = "ep-uni-2",
                        mediaType = "episode",
                        title = "Second",
                        grandparentTitle = "ÜBER SHOW",
                        thumbPath = "   ",
                        librarySectionKey = "sec-tv",
                        durationMs = 2_400_000L,
                    ),
            ),
            parityPlay("uni-3", "srv-b", "u-b1", PARITY_NOW_MS - 2 * DAY_MS, watchedSec = 1_400).copy(
                media =
                    MediaMetadataRecord(
                        ratingKey = "ep-uni-3",
                        mediaType = "episode",
                        title = "  \tTab Show\t ",
                        grandparentTitle = null,
                        thumbPath = "\t",
                        librarySectionKey = "sec-tv",
                        durationMs = 2_400_000L,
                    ),
            ),
            parityPlay("uni-4", "srv-b", "u-b1", PARITY_NOW_MS - 5 * DAY_MS, watchedSec = 1_500).copy(
                media =
                    MediaMetadataRecord(
                        ratingKey = "ep-uni-4",
                        mediaType = "episode",
                        title = "Tab Show",
                        grandparentTitle = "  ",
                        thumbPath = "/library/metadata/ep-uni-4/thumb",
                        librarySectionKey = "sec-tv",
                        durationMs = 2_400_000L,
                    ),
            ),
        )
    unicodeShowPlays.forEach { history.insert(it).shouldBeRight() }

    // 14 tied movies & 14 tied shows with identical (playCount, watchDurationSec) to exercise rank-10 tie boundary
    val tieStoppedAt = Instant.parse("2026-02-15T10:00:00Z").toEpochMilli()
    for (i in 1..14) {
        val letter = ('A' + (14 - i))
        repeat(4) { rep ->
            history
                .insert(
                    parityPlay(
                        id = "tie-mov-$i-$rep",
                        serverId = "srv-a",
                        userId = "u-a1",
                        stoppedAtMs = tieStoppedAt + rep * 60_000L,
                        watchedSec = 1_000,
                    ).copy(
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-tie-mov-$i",
                                mediaType = "movie",
                                title = "Tie Movie $letter",
                                thumbPath = if (rep == 2) "/library/metadata/rk-tie-mov-$i/thumb" else null,
                                librarySectionKey = "sec-movies",
                                durationMs = 7_200_000L,
                            ),
                        completionPercent = 88.88,
                        isWatched = true,
                    ),
                ).shouldBeRight()
            history
                .insert(
                    parityPlay(
                        id = "tie-show-$i-$rep",
                        serverId = "srv-a",
                        userId = "u-a1",
                        stoppedAtMs = tieStoppedAt + rep * 60_000L,
                        watchedSec = 900,
                    ).copy(
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-tie-ep-$i-$rep",
                                mediaType = "episode",
                                title = "Ep $rep",
                                grandparentTitle = "Tie Show $letter",
                                thumbPath = if (rep == 1) "/library/metadata/rk-tie-ep-$i-1/thumb" else " ",
                                librarySectionKey = "sec-tv",
                                durationMs = 3_600_000L,
                            ),
                        completionPercent = 91.25,
                        isWatched = true,
                    ),
                ).shouldBeRight()
        }
    }
}

private suspend fun seedResumeAndCrossMidnightMerges(
    history: ExposedPlaybackHistoryRepository,
    sessions: ExposedActiveSessionRepository,
) {

    // Resumed plays via updateMergedSession, some crossing midnight and month boundaries
    val merges = history.query(HistoryFilter(limit = 9, userIds = setOf("u-a1"))).shouldBeRight().items
    merges.forEachIndexed { idx, play ->
        val stoppedAtMs =
            when (idx % 3) {
                0 -> (Math.floorDiv(play.stoppedAtMs, DAY_MS) + 1) * DAY_MS + 60_000L
                1 -> Instant.parse("2026-03-01T00:05:00Z").toEpochMilli() + idx * 1_000L
                else -> play.stoppedAtMs + 300_000L
            }
        val merged =
            play.copy(
                watchedDurationSec = play.watchedDurationSec + 300,
                completionPercent = 95.5,
                isWatched = true,
                stoppedAtMs = stoppedAtMs,
                streamTech = play.streamTech.copy(streamDecision = "transcode", hwTranscode = idx % 2 == 0, videoDecision = "transcode"),
                player = play.player.copy(playerPlatform = "tvOS", playerProduct = "Infuse"),
            )
        history.updateMergedSession(merged).shouldBeRight() shouldBe true
    }

    // Active session finalizeActiveSession (Inserted + Merged crossing UTC midnight)
    val startBeforeMidnight = Instant.parse("2026-03-31T23:55:00Z").toEpochMilli()
    val firstActive =
        ActiveSessionRecord(
            serverId = "srv-a",
            sessionKey = "live-sess-1",
            userId = "u-a2",
            media =
                MediaMetadataRecord(
                    ratingKey = "rk-live-cross",
                    mediaType = "movie",
                    title = "Midnight Crossing",
                    thumbPath = "/library/metadata/rk-live-cross/thumb",
                    librarySectionKey = "sec-movies",
                    durationMs = 3_600_000L,
                ),
            viewOffsetMs = 600_000L,
            state = "playing",
            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
            player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Plex", playerMachineId = "atv-live"),
            startedAtMs = startBeforeMidnight,
            lastSeenAtMs = startBeforeMidnight + 120_000L,
        )
    sessions.upsert(firstActive).shouldBeRight()
    history
        .finalizeActiveSession(
            SessionFinalizationRequest(
                session = firstActive,
                watchedDurationSec = 120,
                pausedDurationSec = 0,
                completionPercent = 20.0,
                isWatched = false,
                peakStreamTech = firstActive.streamTech,
                stoppedAtMs = startBeforeMidnight + 120_000L,
                minPlayDurationSeconds = 30,
                resumeMergeWindowSeconds = 600,
                watchedThresholdPercent = 85,
            ),
        ).shouldBeRight()
        .shouldBeInstanceOf<SessionFinalizationOutcome.Inserted>()

    val resumedAfterMidnight =
        firstActive.copy(
            sessionKey = "live-sess-2",
            viewOffsetMs = 3_400_000L,
            startedAtMs = Instant.parse("2026-04-01T00:01:00Z").toEpochMilli(),
            lastSeenAtMs = Instant.parse("2026-04-01T00:45:00Z").toEpochMilli(),
        )
    sessions.upsert(resumedAfterMidnight).shouldBeRight()
    history
        .finalizeActiveSession(
            SessionFinalizationRequest(
                session = resumedAfterMidnight,
                watchedDurationSec = 2_400,
                pausedDurationSec = 0,
                completionPercent = 94.44,
                isWatched = true,
                peakStreamTech = StreamTechRecord(streamDecision = "transcode", hwTranscode = true),
                stoppedAtMs = Instant.parse("2026-04-01T00:45:00Z").toEpochMilli(),
                minPlayDurationSeconds = 30,
                resumeMergeWindowSeconds = 600,
                watchedThresholdPercent = 85,
            ),
        ).shouldBeRight()
        .shouldBeInstanceOf<SessionFinalizationOutcome.Merged>()
}

private suspend fun assertHeatmapMatchesRawCells(
    history: ExposedPlaybackHistoryRepository,
    service: AnalyticsServices,
    admin: MiruPrincipal,
) {
    val heatmap = service.statsOverview.getHeatmapStats(admin, "30d").shouldBeRight()
    val fromMs = (TODAY - 29) * DAY_MS
    val toMs = (TODAY + 1) * DAY_MS - 1
    val expected =
        history
            .query(HistoryFilter(fromMs = fromMs, toMs = toMs, limit = Int.MAX_VALUE))
            .shouldBeRight()
            .items
            .groupBy { LocalDate.ofEpochDay(utcEpochDay(it.stoppedAtMs)).toString() to utcHourOfDay(it.stoppedAtMs) }
            .mapValues { (_, plays) -> plays.size.toLong() to plays.sumOf { it.watchedDurationSec.toLong() } }
    heatmap.cells.filter { it.playCount > 0 }.associate { (it.date to it.hour) to (it.playCount to it.watchDurationSec) } shouldBe
        expected
    heatmap.totalPlays shouldBe expected.values.sumOf { it.first }
    heatmap.totalPlays shouldBeGreaterThan 100L
}

private val DECISIONS = listOf("direct_play", "direct_stream", "transcode", "DIRECT_PLAY", "Transcode", "copy")
private val SUB_DECISIONS = listOf("transcode", "copy", "direct_play", "directstream", null)
private val SUBTITLES = listOf("burn", "transcode", "copy", null)
private val VIDEO_CODECS = listOf("hevc", "h264", "HEVC", "*", "av1", null)
private val AUDIO_CODECS = listOf("truehd", "aac", "eac3", "AAC", null)
private val CONTAINERS = listOf("mkv", "mp4", " ", null)
private val PRODUCTS = listOf("Plex Web", "Plex for Android (TV)", "Infuse", "Jellyfin Web", "Plezy", "", "  ", null)
private val PLAYER_NAMES = listOf("Chrome", "Living Room", "John's iPhone", "Roku", "", null)
private val PLATFORMS = listOf("Chrome", "Android", "tvOS", "Roku", "Flutter", "Generic", "", " ", null)
private val MEDIA_TYPES = listOf("movie", "episode", "episode", "track", "Movie")
private val SHOW_NAMES = listOf("Frieren", "  Severance  ", "SEVERANCE", "Arcane", "Andor", "  ", null)

/** Plays spread over the last 40 days and older years, mixing every column the analytics read. */
private fun randomPlays(
    count: Int,
    seed: Long,
): List<PlaybackHistoryRecord> {
    val random = Random(seed)
    fun <T> List<T>.pick(): T = this[random.nextInt(size)]
    return (1..count).map { idx ->
        val (userId, serverId) = PARITY_USERS.pick()
        val daysAgo = if (idx % 10 == 0) 100L + random.nextInt(400) else random.nextInt(40).toLong()
        val stoppedAtMs = (TODAY - daysAgo) * DAY_MS + random.nextLong(DAY_MS)
        val mediaType = MEDIA_TYPES.pick()
        val rk = "rk-${random.nextInt(30)}"
        val thumb = if (random.nextInt(3) == 0) null else "/library/metadata/$rk/thumb"
        val gp = if (mediaType.equals("episode", ignoreCase = true)) SHOW_NAMES.pick() else null
        val play = parityPlay("rnd-$idx", serverId, userId, stoppedAtMs, random.nextInt(7_200), DECISIONS.pick())
        play.copy(
            media =
                play.media.copy(
                    mediaType = mediaType,
                    ratingKey = rk,
                    grandparentTitle = gp,
                    thumbPath = thumb,
                    librarySectionKey = PARITY_SECTIONS.pick(),
                ),
            completionPercent = (random.nextInt(10_001)) / 100.0,
            isWatched = random.nextBoolean(),
            streamTech =
                play.streamTech.copy(
                    videoDecision = SUB_DECISIONS.pick(),
                    audioDecision = SUB_DECISIONS.pick(),
                    subtitleDecision = SUBTITLES.pick(),
                    hwTranscode = random.nextBoolean(),
                    videoCodec = VIDEO_CODECS.pick(),
                    audioCodec = AUDIO_CODECS.pick(),
                    transcodeVideoCodec = VIDEO_CODECS.pick(),
                    transcodeAudioCodec = AUDIO_CODECS.pick(),
                    container = CONTAINERS.pick(),
                    transcodeContainer = CONTAINERS.pick(),
                ),
            player = PlayerRecord(playerProduct = PRODUCTS.pick(), playerName = PLAYER_NAMES.pick(), playerPlatform = PLATFORMS.pick()),
        )
    }
}

private fun parityPlay(
    id: String,
    serverId: String,
    userId: String,
    stoppedAtMs: Long,
    watchedSec: Int = 120,
    decision: String = "direct_play",
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        media = MediaMetadataRecord(ratingKey = "rk-$id", mediaType = "movie", title = "Title $id", durationMs = 7_200_000L),
        viewOffsetMs = watchedSec * 1_000L,
        watchedDurationSec = watchedSec,
        completionPercent = 42.5,
        isWatched = false,
        streamTech = StreamTechRecord(streamDecision = decision),
        player = PlayerRecord(playerName = "Web"),
        startedAtMs = stoppedAtMs - watchedSec * 1_000L,
        stoppedAtMs = stoppedAtMs,
    )

@Suppress("LongMethod")
private suspend fun assertMru140RankingParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val accounts = ExposedAuthAccountRepository(handle)
    val library = ExposedLibraryRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)

    for ((id, type) in listOf("srv-plex" to "PLEX", "srv-jf" to "JELLYFIN")) {
        servers
            .upsert(
                MediaServerRecord(
                    id = id,
                    name = id,
                    serverType = type,
                    machineId = "mach-$id",
                    baseUrl = "http://$id.local",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
    // 5 canonical viewers: Alice (linked u-alice-plex + u-alice-jf), Bob, Carol, Dave, Eve
    val userDefs =
        listOf(
            "u-alice-plex" to "srv-plex",
            "u-alice-jf" to "srv-jf",
            "u-bob" to "srv-plex",
            "u-carol" to "srv-plex",
            "u-dave" to "srv-plex",
            "u-eve" to "srv-plex",
        )
    for ((uid, sid) in userDefs) {
        users
            .upsert(
                UserRecord(
                    id = uid,
                    serverId = sid,
                    externalUserId = "ext-$uid",
                    username = uid,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
    accounts
        .insert(
            AuthAccountRecord(
                id = "acc-alice",
                username = "alice",
                usernameNormalized = "alice",
                passwordHash = "hash",
                role = "USER",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    accounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-alice-plex", "u-alice-jf"), createdAtMs = 1_000L).shouldBeRight()

    val baseMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()
    var seq = 0L
    suspend fun recordPlay(
        serverId: String = "srv-plex",
        userId: String,
        mediaType: String,
        ratingKey: String,
        title: String,
        parentTitle: String? = null,
        grandparentTitle: String? = null,
        year: Int? = null,
        durationMs: Long,
        watchedSec: Int,
        isWatched: Boolean,
        thumbPath: String? = "/library/metadata/$ratingKey/thumb",
    ) {
        val stopped = baseMs + (++seq) * 10_000L
        history
            .insert(
                PlaybackHistoryRecord(
                    id = "mru140-$seq",
                    serverId = serverId,
                    userId = userId,
                    media =
                        MediaMetadataRecord(
                            ratingKey = ratingKey,
                            mediaType = mediaType,
                            title = title,
                            parentTitle = parentTitle,
                            grandparentTitle = grandparentTitle,
                            year = year,
                            thumbPath = thumbPath,
                            durationMs = durationMs,
                        ),
                    viewOffsetMs = watchedSec * 1_000L,
                    watchedDurationSec = watchedSec,
                    completionPercent = if (isWatched) 95.0 else 40.0,
                    isWatched = isWatched,
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    player = PlayerRecord(playerPlatform = "tvOS", playerProduct = "Plex"),
                    startedAtMs = stopped - watchedSec * 1_000L,
                    stoppedAtMs = stopped,
                ),
            ).shouldBeRight()
    }

    // 1. Unified movie identity across servers + Unicode title (Amélie) + year disambiguation (Dune 1984 vs 2021)
    // Alice watches "Amélie" (2001) on Plex AND on Jellyfin (different ratingKeys) -> E = 2 for Alice (true rewatch!)
    recordPlay(
        "srv-plex", "u-alice-plex", "movie", "rk-amelie-plex", "  Amélie  ",
        year = 2001, durationMs = 7_200_000L, watchedSec = 7_000, isWatched = true,
    )
    recordPlay(
        "srv-jf", "u-alice-jf", "movie", "rk-amelie-jf", "amélie",
        year = 2001, durationMs = 7_200_000L, watchedSec = 7_100, isWatched = true,
    )
    // Bob & Carol each watch "Amélie" once -> 3 unique canonical completed viewers!
    recordPlay(
        "srv-plex", "u-bob", "movie", "rk-amelie-plex", "Amélie",
        year = 2001, durationMs = 7_200_000L, watchedSec = 6_900, isWatched = true,
    )
    recordPlay(
        "srv-plex", "u-carol", "movie", "rk-amelie-plex", "Amélie",
        year = 2001, durationMs = 7_200_000L, watchedSec = 6_800, isWatched = true,
    )

    // 2. Two-sitting split (50% + 50% -> E = 1, NOT rewatched) and 3m scrub-to-end (100% + 3% -> E = 1, NOT rewatched)
    recordPlay(
        "srv-plex", "u-bob", "movie", "rk-split", "Split Sitting",
        year = 2020, durationMs = 6_000_000L, watchedSec = 3_000, isWatched = false,
    )
    recordPlay(
        "srv-plex", "u-bob", "movie", "rk-split", "Split Sitting",
        year = 2020, durationMs = 6_000_000L, watchedSec = 3_000, isWatched = true,
    )
    recordPlay(
        "srv-plex", "u-bob", "movie", "rk-scrub", "Post Credits",
        year = 2021, durationMs = 6_000_000L, watchedSec = 6_000, isWatched = true,
    )
    recordPlay(
        "srv-plex", "u-bob", "movie", "rk-scrub", "Post Credits",
        year = 2021, durationMs = 6_000_000L, watchedSec = 180, isWatched = true,
    )
    // Aborted play (10%, isWatched = false -> E = 0)
    recordPlay(
        "srv-plex", "u-bob", "movie", "rk-abort", "Aborted Flick",
        year = 2022, durationMs = 7_200_000L, watchedSec = 720, isWatched = false,
    )
    // Legacy Tautulli row (durationMs = 0, watchedSec = 0, isWatched = true -> E = 1)
    recordPlay(
        "srv-plex", "u-bob", "movie", "rk-legacy", "Legacy Import",
        year = 1999, durationMs = 0L, watchedSec = 0, isWatched = true,
    )

    // 3. Same-title different-year disambiguation: Dune (1984) vs Dune (2021)
    recordPlay(
        "srv-plex", "u-dave", "movie", "rk-dune-84", "Dune",
        year = 1984, durationMs = 8_000_000L, watchedSec = 7_800, isWatched = true,
    )
    recordPlay(
        "srv-plex", "u-dave", "movie", "rk-dune-21", "Dune",
        year = 2021, durationMs = 9_300_000L, watchedSec = 9_000, isWatched = true,
    )

    // 4. Two different users watching an episode once each -> NOT a rewatch; one user watching an episode twice -> IS a rewatch!
    recordPlay(
        "srv-plex", "u-bob", "episode", "ep-shared", "Shared Ep",
        grandparentTitle = "Shared Show", durationMs = 3_000_000L, watchedSec = 2_900, isWatched = true,
    )
    recordPlay(
        "srv-plex", "u-carol", "episode", "ep-shared", "Shared Ep",
        grandparentTitle = "Shared Show", durationMs = 3_000_000L, watchedSec = 2_900, isWatched = true,
    )
    recordPlay(
        "srv-plex", "u-carol", "episode", "ep-fav", "Favorite Ep",
        grandparentTitle = "Shared Show", durationMs = 3_000_000L, watchedSec = 2_900, isWatched = true,
    )
    recordPlay(
        "srv-plex", "u-carol", "episode", "ep-fav", "Favorite Ep",
        grandparentTitle = "Shared Show", durationMs = 3_000_000L, watchedSec = 2_950, isWatched = true,
    )

    // 5. Hybrid 3b Server-wide Top Shows:
    //    Breaking Bad: 5 users * 4 eps = 5 * sqrt(4) = 10.0
    //    Severance: 4 users * 4 eps = 4 * sqrt(4) = 8.0
    //    The Office: 1 user * 49 eps = 1 * sqrt(49) = 7.0
    //    Pilot Show: 5 users * 1 ep = 5 * 1.0 = 5.0
    val allFiveUsers = listOf("u-alice-plex", "u-bob", "u-carol", "u-dave", "u-eve")
    for (u in allFiveUsers) {
        for (ep in 1..4) {
            recordPlay(
                "srv-plex", u, "episode", "bb-$ep", "BB Ep $ep",
                grandparentTitle = "Breaking Bad", durationMs = 3_000_000L, watchedSec = 2_800, isWatched = true,
            )
        }
    }
    for (u in allFiveUsers.take(4)) {
        for (ep in 1..4) {
            recordPlay(
                "srv-plex", u, "episode", "sev-$ep", "Sev Ep $ep",
                grandparentTitle = "Severance", durationMs = 3_000_000L, watchedSec = 2_800, isWatched = true,
            )
        }
    }
    for (ep in 1..49) {
        recordPlay(
            "srv-plex", "u-eve", "episode", "off-$ep", "Office Ep $ep",
            grandparentTitle = "The Office", durationMs = 1_320_000L, watchedSec = 1_260, isWatched = true,
        )
    }
    for (u in allFiveUsers) {
        recordPlay(
            "srv-plex", u, "episode", "pilot-1", "Pilot Ep 1",
            grandparentTitle = "Pilot Show", durationMs = 3_000_000L, watchedSec = 2_800, isWatched = true,
        )
    }

    // 6. Music tracks: must NEVER appear in Most Rewatched (movies/episodes only), and instead surface in topTracks!
    //    Alice plays "Feather" by Nujabes 3x on Plex + 2x on Jellyfin (same canonical listener, cross-server Unicode/case match).
    //    Bob plays "Feather" 2x on Plex -> server-wide 7 plays, 2 unique canonical listeners, 1,260s listen duration.
    //    Carol plays "Echoes" by Pink Floyd 1x (1,400s) -> leads by duration while Feather leads by plays.
    repeat(3) {
        recordPlay(
            "srv-plex", "u-alice-plex", "track", "trk-feather-plex", "  Feather  ",
            parentTitle = "Modal Soul", grandparentTitle = "Nujabes", year = 2005,
            durationMs = 180_000L, watchedSec = 180, isWatched = true,
        )
    }
    repeat(2) { idx ->
        recordPlay(
            "srv-jf", "u-alice-jf", "track", "trk-feather-jf", "feather",
            parentTitle = "Modal Soul", grandparentTitle = "NUJABES", year = 2005,
            durationMs = 180_000L, watchedSec = 180, isWatched = true,
            thumbPath = if (idx == 0) "/Items/trk-feather-jf/Images/Primary" else null,
        )
    }
    repeat(2) {
        recordPlay(
            "srv-plex", "u-bob", "track", "trk-feather-plex", "Feather",
            parentTitle = "Modal Soul", grandparentTitle = "Nujabes", year = 2005,
            durationMs = 180_000L, watchedSec = 180, isWatched = true,
        )
    }
    recordPlay(
        "srv-plex", "u-carol", "track", "trk-echoes", "Echoes",
        parentTitle = "Meddle", grandparentTitle = "Pink Floyd", year = 1971,
        durationMs = 1_410_000L, watchedSec = 1_400, isWatched = true,
    )

    history.reconcileStatsRollupsIfNeeded(PARITY_NOW_MS).shouldBeRight() shouldBe false

    val pushedDown =
        createTestAnalyticsServices(
            playbackHistoryRepository = history,
            userRepository = users,
            clock = { PARITY_NOW_MS },
            mediaServerRepository = servers,
            accountRepository = accounts,
            libraryRepository = library,
        )
    val rawRows =
        createTestAnalyticsServices(
            playbackHistoryRepository = RawRowReference(history),
            userRepository = users,
            clock = { PARITY_NOW_MS },
            mediaServerRepository = servers,
            accountRepository = accounts,
            libraryRepository = library,
        )

    val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
    val alicePrincipal =
        MiruPrincipal(
            accountId = "acc-alice",
            username = "alice",
            role = MiruRole.USER,
            linkedMediaUserIds = setOf("u-alice-plex", "u-alice-jf"),
        )
    val bobPrincipal =
        MiruPrincipal(
            accountId = "acc-bob",
            username = "bob",
            role = MiruRole.USER,
            linkedMediaUserIds = setOf("u-bob"),
        )

    // Server-wide Wrapped (multi-user): VIEWERS mode, Hybrid 3b shows, true rewatches, exact parity!
    for (metric in listOf("plays", "duration")) {
        val serverWrapped = pushedDown.wrapped.getWrappedStats(admin, "2026", metricRaw = metric).shouldBeRight()
        serverWrapped shouldBe rawRows.wrapped.getWrappedStats(admin, "2026", metricRaw = metric).shouldBeRight()
        serverWrapped.topMoviesRankingMode shouldBe "viewers"
        serverWrapped.topMovies.first().let { amelie ->
            amelie.title shouldBe "Amélie"
            amelie.ratingKey shouldBe "rk-amelie-plex"
            amelie.year shouldBe 2001
            amelie.uniqueViewers shouldBe 3
            amelie.completedPlayCount shouldBe 4L
        }
        // Dune (1984) and Dune (2021) remain distinct entries
        serverWrapped.topMovies.filter { it.title == "Dune" }.map { it.year }.toSet() shouldBe setOf(1984, 2021)
        // True Most Rewatched: only Amélie (Alice E=2) and Favorite Ep (Carol E=2);
        // NOT Split Sitting, Post Credits, Shared Ep, or music tracks!
        serverWrapped.mostRewatched.map { it.title }.toSet() shouldBe setOf("Amélie", "Favorite Ep")
        serverWrapped.mostRewatched.all {
            it.uniqueRewatchers == 1 && it.rewatchCount == 1L && it.completedPlayCount == 2L
        } shouldBe true
        // Dedicated Most Played Music rollup: 2 unique tracks, 8 plays, 2,660s listen time
        serverWrapped.uniqueTracksCount shouldBe 2
        serverWrapped.totalMusicPlays shouldBe 8L
        serverWrapped.totalListenDurationSec shouldBe 2_660L
        serverWrapped.topTracks shouldHaveSize 2
        if (metric == "plays") {
            serverWrapped.topShows.take(4).map { it.title } shouldBe listOf("Breaking Bad", "Severance", "The Office", "Pilot Show")
            serverWrapped.topShows.first().uniqueViewers shouldBe 5
            serverWrapped.topTracks.first().let { feather ->
                feather.title shouldBe "Feather"
                feather.album shouldBe "Modal Soul"
                feather.artist shouldBe "Nujabes"
                feather.playCount shouldBe 7L
                feather.listenDurationSec shouldBe 1_260L
                feather.uniqueListeners shouldBe 2
            }
        } else {
            serverWrapped.topTracks.first().let { echoes ->
                echoes.title shouldBe "Echoes"
                echoes.artist shouldBe "Pink Floyd"
                echoes.playCount shouldBe 1L
                echoes.listenDurationSec shouldBe 1_400L
                echoes.uniqueListeners shouldBe 1
            }
        }
    }

    // Personal Wrapped for Alice (rewatched Amélie -> WATCHES mode, uniqueViewers/uniqueRewatchers/uniqueListeners omitted!)
    val aliceWrapped = pushedDown.wrapped.getWrappedStats(alicePrincipal, "2026").shouldBeRight()
    aliceWrapped shouldBe rawRows.wrapped.getWrappedStats(alicePrincipal, "2026").shouldBeRight()
    aliceWrapped.topMoviesRankingMode shouldBe "watches"
    aliceWrapped.topMovies.single().let { amelie ->
        amelie.completedPlayCount shouldBe 2L
        amelie.uniqueViewers shouldBe null
        amelie.year shouldBe 2001
    }
    aliceWrapped.mostRewatched.single().let { rewatched ->
        rewatched.title.lowercase() shouldBe "amélie"
        rewatched.completedPlayCount shouldBe 2L
        rewatched.rewatchCount shouldBe 1L
        rewatched.uniqueRewatchers shouldBe null
    }
    aliceWrapped.uniqueTracksCount shouldBe 1
    aliceWrapped.totalMusicPlays shouldBe 5L
    aliceWrapped.totalListenDurationSec shouldBe 900L
    aliceWrapped.topTracks.single().let { feather ->
        feather.title.lowercase() shouldBe "feather"
        feather.playCount shouldBe 5L
        feather.listenDurationSec shouldBe 900L
        feather.uniqueListeners shouldBe null
    }

    // Personal Wrapped for Bob (all movies E <= 1 -> LONGEST mode, no rewatches even though Feather was played 2x!)
    val bobWrapped = pushedDown.wrapped.getWrappedStats(bobPrincipal, "2026").shouldBeRight()
    bobWrapped shouldBe rawRows.wrapped.getWrappedStats(bobPrincipal, "2026").shouldBeRight()
    bobWrapped.topMoviesRankingMode shouldBe "longest"
    bobWrapped.mostRewatched shouldHaveSize 0
    bobWrapped.topTracks.single().let { feather ->
        feather.title shouldBe "Feather"
        feather.playCount shouldBe 2L
        feather.uniqueListeners shouldBe null
    }
    bobWrapped.topMovies.all { it.uniqueViewers == null } shouldBe true
    // Completed movies (E=1) sorted by watchDurationSec DESC, ahead of Aborted Flick (E=0)
    bobWrapped.topMovies.last().title shouldBe "Aborted Flick"

    // User stats detail also excludes music tracks from mostRewatched
    val bobUserStats = pushedDown.statsOverview.getUserStats(admin, "u-bob", "all").shouldBeRight()
    bobUserStats.mostRewatched shouldHaveSize 0

    // Server-wide Wrapped scoped to srv-jf (single user u-alice-jf -> auto-degrades to LONGEST since E=1 on srv-jf!)
    val jfOnlyWrapped = pushedDown.wrapped.getWrappedStats(admin, "2026", serverId = "srv-jf").shouldBeRight()
    jfOnlyWrapped shouldBe rawRows.wrapped.getWrappedStats(admin, "2026", serverId = "srv-jf").shouldBeRight()
    jfOnlyWrapped.topMoviesRankingMode shouldBe "longest"
    jfOnlyWrapped.topMovies.single().uniqueViewers shouldBe 1

    // Direct rollup boundary parity for WRAPPED strategy across partial & full month splits
    val partialFrom = Instant.parse("2026-06-15T00:00:00Z").toEpochMilli()
    val partialTo = Instant.parse("2026-06-16T00:00:00Z").toEpochMilli()
    for (uids in listOf(null, setOf("u-alice-plex", "u-alice-jf"))) {
        history
            .aggregateTopMediaStats(
                userIds = uids,
                fromMs = partialFrom,
                toMs = partialTo,
                rankingStrategy = TopMediaRankingStrategy.WRAPPED,
            ).shouldBeRight() shouldBe
            RawRowReference(history)
                .aggregateTopMediaStats(
                    userIds = uids,
                    fromMs = partialFrom,
                    toMs = partialTo,
                    rankingStrategy = TopMediaRankingStrategy.WRAPPED,
                ).shouldBeRight()
        history
            .aggregateMostRewatched(userIds = uids, fromMs = partialFrom, toMs = partialTo)
            .shouldBeRight() shouldBe
            RawRowReference(history)
                .aggregateMostRewatched(userIds = uids, fromMs = partialFrom, toMs = partialTo)
                .shouldBeRight()
        history
            .aggregateTopMusicStats(userIds = uids, fromMs = partialFrom, toMs = partialTo)
            .shouldBeRight() shouldBe
            RawRowReference(history)
                .aggregateTopMusicStats(userIds = uids, fromMs = partialFrom, toMs = partialTo)
                .shouldBeRight()
    }
    // Edge guards for aggregateTopMusicStats (empty userIds, reversed window, limit = 0)
    history.aggregateTopMusicStats(userIds = emptySet()).shouldBeRight() shouldBe TopMusicStatsRollup.EMPTY
    RawRowReference(history).aggregateTopMusicStats(userIds = emptySet()).shouldBeRight() shouldBe TopMusicStatsRollup.EMPTY
    history.aggregateTopMusicStats(fromMs = partialTo, toMs = partialFrom).shouldBeRight() shouldBe TopMusicStatsRollup.EMPTY
    RawRowReference(history)
        .aggregateTopMusicStats(fromMs = partialTo, toMs = partialFrom)
        .shouldBeRight() shouldBe TopMusicStatsRollup.EMPTY
    history.aggregateTopMusicStats(fromMs = partialFrom, toMs = partialTo, limit = 0).shouldBeRight().let { limited ->
        limited.topTracks shouldHaveSize 0
        limited.totalPlays shouldBe 8L
        limited.uniqueTracksCount shouldBe 2
    }

    // Dual-DB parity for MRU-143 Personal Wrapped highlights queries (listPersonalMoviePlaysForHighlights & findBulkImportedMovieDays)
    val libraries = ExposedLibraryRepository(handle)
    val yearFrom = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
    val yearTo = Instant.parse("2026-12-31T23:59:59.999Z").toEpochMilli()
    val normalAddedMs = Instant.parse("2026-06-14T10:00:00Z").toEpochMilli()
    val bulkAddedMs = Instant.parse("2026-02-01T08:00:00Z").toEpochMilli()

    libraries
        .upsertSection(
            LibrarySectionRecord(
                serverId = "srv-plex",
                sectionKey = "sec-movies",
                title = "Movies",
                sectionType = "movie",
                itemCount = 25,
                lastSyncedAtMs = yearTo,
                updatedAtMs = yearTo,
            ),
        ).shouldBeRight()
    val cacheItems =
        buildList {
            add(
                MediaItemCacheRecord(
                    serverId = "srv-plex",
                    ratingKey = "rk-amelie-plex",
                    sectionKey = "sec-movies",
                    mediaType = "movie",
                    title = "Amélie",
                    addedAtMs = normalAddedMs,
                    updatedAtMs = yearTo,
                ),
            )
            // 21 movies added on bulkAddedMs UTC day -> exceeds threshold (20)
            for (i in 1..21) {
                add(
                    MediaItemCacheRecord(
                        serverId = "srv-plex",
                        ratingKey = "rk-bulk-$i",
                        sectionKey = "sec-movies",
                        mediaType = "movie",
                        title = "Bulk Movie $i",
                        addedAtMs = bulkAddedMs + i * 1_000L,
                        updatedAtMs = yearTo,
                    ),
                )
            }
        }
    libraries.upsertMediaItems(cacheItems).shouldBeRight()

    // Alice has movie plays on srv-plex (cached with addedAtMs) and srv-jf (not in cache -> addedAtMs == null)
    val aliceMoviePlays =
        history
            .listPersonalMoviePlaysForHighlights(
                userIds = setOf("u-alice-plex", "u-alice-jf"),
                fromMs = yearFrom,
                toMs = yearTo,
            ).shouldBeRight()
    aliceMoviePlays shouldHaveSize 2
    aliceMoviePlays.first { it.serverId == "srv-plex" }.let { plexRow ->
        plexRow.ratingKey shouldBe "rk-amelie-plex"
        plexRow.addedAtMs shouldBe normalAddedMs
        plexRow.cachedSectionKey shouldBe "sec-movies"
    }
    aliceMoviePlays.first { it.serverId == "srv-jf" }.let { jfRow ->
        jfRow.addedAtMs shouldBe null
        jfRow.cachedSectionKey shouldBe null
    }
    // Server filter restricts to srv-plex only
    history
        .listPersonalMoviePlaysForHighlights(
            serverId = "srv-plex",
            userIds = setOf("u-alice-plex", "u-alice-jf"),
            fromMs = yearFrom,
            toMs = yearTo,
        ).shouldBeRight() shouldHaveSize 1

    // Bulk-import day check: bulkBucket (>20 movies) flagged, normalBucket (1 movie) not flagged
    val normalBucket = MovieImportDayBucket("srv-plex", "sec-movies", rollupUtcDay(normalAddedMs))
    val bulkBucket = MovieImportDayBucket("srv-plex", "sec-movies", rollupUtcDay(bulkAddedMs))
    history.findBulkImportedMovieDays(setOf(normalBucket, bulkBucket)).shouldBeRight() shouldBe setOf(bulkBucket)
    history.findBulkImportedMovieDays(emptySet()).shouldBeRight() shouldBe emptySet()
}

private suspend fun assertMusicRollupParity(
    history: PlaybackHistoryRepository,
    raw: PlaybackHistoryRepository,
    serverId: String?,
    userIds: Set<String>?,
    fromMs: Long?,
    toMs: Long?,
) {
    for (musicMetric in TopMediaSortMetric.entries) {
        for (musicLimit in listOf(0, 5, 10)) {
            history.aggregateTopMusicStats(serverId, userIds, fromMs, toMs, musicMetric, musicLimit).shouldBeRight() shouldBe
                raw.aggregateTopMusicStats(serverId, userIds, fromMs, toMs, musicMetric, musicLimit).shouldBeRight()
        }
    }
}

private suspend fun assertStreamTechGroupParity(
    history: PlaybackHistoryRepository,
    raw: PlaybackHistoryRepository,
    serverId: String?,
    userIds: Set<String>?,
    fromMs: Long?,
    toMs: Long?,
) {
    fun collectClientTotals(groups: List<ClientStatsGroup>) =
        groups
            .groupingBy { it.client.copy(watchedDurationSec = 0) }
            .fold(0L to 0L) { (p, d), g -> (p + g.playCount) to (d + g.watchDurationSec) }

    val actualClients = ArrayList<ClientStatsGroup>()
    val expectedClients = ArrayList<ClientStatsGroup>()
    history.forEachClientStatsGroup(serverId, userIds, fromMs, toMs) { actualClients += it }.shouldBeRight()
    raw.forEachClientStatsGroup(serverId, userIds, fromMs, toMs) { expectedClients += it }.shouldBeRight()
    collectClientTotals(actualClients) shouldBe collectClientTotals(expectedClients)

    for (excludeDirect in listOf(false, true)) {
        val actualCauses = ArrayList<TranscodeCauseStatsGroup>()
        val expectedCauses = ArrayList<TranscodeCauseStatsGroup>()
        history.forEachTranscodeCauseStatsGroup(serverId, userIds, fromMs, toMs, excludeDirect) { actualCauses += it }.shouldBeRight()
        raw.forEachTranscodeCauseStatsGroup(serverId, userIds, fromMs, toMs, excludeDirect) { expectedCauses += it }.shouldBeRight()
        val actualMap =
            actualCauses.groupingBy { it.row }.fold(0L to 0L) { (p, d), g -> (p + g.playCount) to (d + g.watchDurationSec) }
        val expectedMap =
            expectedCauses.groupingBy { it.row }.fold(0L to 0L) { (p, d), g -> (p + g.playCount) to (d + g.watchDurationSec) }
        actualMap shouldBe expectedMap
    }
}

private suspend fun assertWrappedPriorHistorySqlParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val accounts = ExposedAuthAccountRepository(handle)
    val library = ExposedLibraryRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    seedServersAndUsers(servers, users, accounts, library)
    seedPriorPatternParityData(history, library)

    val userIds = setOf("u-a1", "u-b1")
    val sqlService =
        WrappedPatternsService(
            analyticsQueryRepository = history,
            libraryRepository = library,
            clock = { Instant.parse("2026-12-31T23:00:00Z").toEpochMilli() },
        )
    val rawService =
        WrappedPatternsService(
            analyticsQueryRepository = RawRowReference(history),
            libraryRepository = library,
            clock = { Instant.parse("2026-12-31T23:00:00Z").toEpochMilli() },
        )

    for (zone in listOf(null, ZoneOffset.UTC, ZoneId.of("America/New_York"), ZoneId.of("Asia/Kolkata"))) {
        val sqlPatterns =
            sqlService
                .getOrComputePatterns(
                    viewerScopeKey = accountViewerScopeKey("acc-alice"),
                    userIds = userIds,
                    year = 2026,
                    timeZone = zone,
                    forceRefresh = true,
                ).shouldBeRight()
        val rawPatterns =
            rawService
                .getOrComputePatterns(
                    viewerScopeKey = accountViewerScopeKey("acc-alice"),
                    userIds = userIds,
                    year = 2026,
                    timeZone = zone,
                    forceRefresh = true,
                ).shouldBeRight()
        sqlPatterns.shouldNotBeEmpty()
        sqlPatterns shouldBe rawPatterns
    }

    // Also verify music-track rollup parity with non-ASCII titles, missing album/thumb fallback, and tied tracks
    for (metric in TopMediaSortMetric.entries) {
        for (scopedUsers in listOf(null, userIds, setOf("u-a1"))) {
            history.aggregateTopMusicStats(userIds = scopedUsers, metric = metric, limit = 10).shouldBeRight() shouldBe
                RawRowReference(history).aggregateTopMusicStats(userIds = scopedUsers, metric = metric, limit = 10).shouldBeRight()
        }
    }
}

@Suppress("LongMethod")
private suspend fun seedPriorPatternParityData(
    history: ExposedPlaybackHistoryRepository,
    library: ExposedLibraryRepository,
) {
    val priorPlays = ArrayList<PlaybackHistoryRecord>()
    val cacheItems = ArrayList<MediaItemCacheRecord>()

    fun addMovie(
        id: String,
        serverId: String,
        userId: String,
        ratingKey: String,
        title: String,
        year: Int,
        isoTime: String,
        watchedSec: Int = 7_200,
        genres: List<String> = emptyList(),
    ) {
        val stop = Instant.parse(isoTime).toEpochMilli()
        priorPlays +=
            PlaybackHistoryRecord(
                id = id,
                serverId = serverId,
                userId = userId,
                media =
                    MediaMetadataRecord(
                        ratingKey = ratingKey,
                        mediaType = "movie",
                        title = title,
                        year = year,
                        thumbPath = "/thumb/$ratingKey",
                        librarySectionKey = "sec-movies",
                        durationMs = 7_200_000L,
                    ),
                viewOffsetMs = 7_200_000L,
                watchedDurationSec = watchedSec,
                pausedDurationSec = 0,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                player = PlayerRecord(playerPlatform = "tvOS", playerProduct = "Infuse"),
                startedAtMs = stop - watchedSec * 1_000L,
                stoppedAtMs = stop,
            )
        if (genres.isNotEmpty()) {
            cacheItems +=
                MediaItemCacheRecord(
                    serverId = serverId,
                    ratingKey = ratingKey,
                    sectionKey = "sec-movies",
                    mediaType = "movie",
                    title = title,
                    year = year,
                    addedAtMs = stop - 10_000L,
                    updatedAtMs = stop,
                    genres = genres,
                    metadataSyncedAtMs = stop,
                )
        }
    }

    // Prior years (2023..2025): Comedy-dominant movies + New Year's boundary play (Jan 1 02:00Z = Dec 31 21:00 EST)
    for (i in 1..6) {
        addMovie(
            id = "p-2023-m$i",
            serverId = "srv-a",
            userId = "u-a1",
            ratingKey = "rk-p23-$i",
            title = "Comedy Classic $i",
            year = 2010 + i,
            isoTime = "2023-06-0${i}T20:00:00Z",
            genres = listOf("Comedy"),
        )
    }
    addMovie("p-2023-ritual", "srv-a", "u-a1", "rk-elf", "Über Elf", 2003, "2023-12-22T20:00:00Z", genres = listOf("Comedy"))
    addMovie("p-2024-ritual", "srv-b", "u-b1", "rk-elf-b", "Über Elf", 2003, "2024-12-23T20:00:00Z", genres = listOf("Comedy"))
    addMovie("p-2025-ritual", "srv-a", "u-a1", "rk-elf", "Über Elf", 2003, "2025-12-24T20:00:00Z", genres = listOf("Comedy"))
    addMovie("p-2023-ltns", "srv-a", "u-a1", "rk-ltns", "Amélie", 2001, "2023-02-10T20:00:00Z", genres = listOf("Romance"))
    // New Year UTC/local boundary play
    addMovie(
        id = "p-2025-ny",
        serverId = "srv-a",
        userId = "u-a1",
        ratingKey = "rk-ny",
        title = "Boundary Film",
        year = 2020,
        isoTime = "2025-01-01T02:00:00Z",
        watchedSec = 10_000,
        genres = listOf("Comedy"),
    )

    // Multi-year slow burn show + show grandparent genre cache
    cacheItems +=
        MediaItemCacheRecord(
            serverId = "srv-a",
            ratingKey = "rk-show-gp",
            sectionKey = "sec-tv",
            mediaType = "show",
            title = "Étoile",
            addedAtMs = 1_000L,
            updatedAtMs = 2_000L,
            genres = listOf("Comedy"),
            metadataSyncedAtMs = 2_000L,
        )
    for ((idx, triple) in listOf(
        Triple("2024-03-10T20:00:00Z", 1, 1),
        Triple("2025-04-12T20:00:00Z", 1, 5),
        Triple("2026-05-14T20:00:00Z", 2, 3),
    ).withIndex()) {
        val stop = Instant.parse(triple.first).toEpochMilli()
        val rk = "rk-show-ep-$idx"
        cacheItems +=
            MediaItemCacheRecord(
                serverId = "srv-a",
                ratingKey = rk,
                sectionKey = "sec-tv",
                mediaType = "episode",
                title = "Ep ${triple.third}",
                grandparentTitle = "Étoile",
                grandparentRatingKey = "rk-show-gp",
                addedAtMs = 1_000L,
                updatedAtMs = 2_000L,
            )
        priorPlays +=
            PlaybackHistoryRecord(
                id = "ep-slow-$idx",
                serverId = "srv-a",
                userId = "u-a1",
                media =
                    MediaMetadataRecord(
                        ratingKey = rk,
                        mediaType = "episode",
                        title = "Ep ${triple.third}",
                        grandparentTitle = "Étoile",
                        parentIndex = triple.second,
                        mediaIndex = triple.third,
                        thumbPath = "/thumb/$rk",
                        librarySectionKey = "sec-tv",
                        durationMs = 3_000_000L,
                    ),
                viewOffsetMs = 3_000_000L,
                watchedDurationSec = 3_000,
                pausedDurationSec = 0,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                player = PlayerRecord(playerPlatform = "tvOS", playerProduct = "Infuse"),
                startedAtMs = stop - 3_000_000L,
                stoppedAtMs = stop,
            )
    }

    // 2026 plays: Sci-Fi shift + 16 movies (Discovery Rate) + Ritual + Long Time No See + music tracks (ASCII & non-ASCII)
    addMovie("c-2026-ritual", "srv-a", "u-a1", "rk-elf", "Über Elf", 2003, "2026-12-23T20:00:00Z", genres = listOf("Comedy"))
    addMovie("c-2026-ltns", "srv-a", "u-a1", "rk-ltns", "Amélie", 2001, "2026-08-15T20:00:00Z", genres = listOf("Romance"))
    for (i in 1..15) {
        addMovie(
            id = "c-2026-sf-$i",
            serverId = if (i % 2 == 0) "srv-b" else "srv-a",
            userId = if (i % 2 == 0) "u-b1" else "u-a1",
            ratingKey = "rk-sf-$i",
            title = "Sci-Fi Odyssey $i",
            year = 2026,
            isoTime = "2026-07-${(10 + i).toString().padStart(2, '0')}T20:00:00Z",
            watchedSec = 7_500,
            genres = listOf("Sci-Fi"),
        )
    }

    // Music tracks: non-ASCII artist/title + later play missing album/thumb to verify fallback resolution
    val trackSpecs =
        listOf(
            Triple("trk-1", "2025-11-15T10:00:00Z", Triple("Björk", "Jóga", "Homogenic" to "/thumb/joga")),
            Triple("trk-2", "2026-02-15T10:00:00Z", Triple("Björk", "Jóga", null to null)),
            Triple("trk-3", "2026-02-16T10:00:00Z", Triple("Daft Punk", "Veridis Quo", "Discovery" to "/thumb/dq")),
            Triple("trk-4", "2026-03-10T10:00:00Z", Triple("Daft Punk", "Veridis Quo", "Discovery" to "/thumb/dq")),
        )
    for ((idx, spec) in trackSpecs.withIndex()) {
        val stop = Instant.parse(spec.second).toEpochMilli()
        val (artist, title, albumThumb) = spec.third
        priorPlays +=
            PlaybackHistoryRecord(
                id = spec.first,
                serverId = if (idx % 2 == 0) "srv-a" else "srv-b",
                userId = if (idx % 2 == 0) "u-a1" else "u-b1",
                media =
                    MediaMetadataRecord(
                        ratingKey = "rk-${spec.first}",
                        mediaType = "track",
                        title = title,
                        parentTitle = albumThumb.first,
                        grandparentTitle = artist,
                        thumbPath = albumThumb.second,
                        librarySectionKey = "sec-movies",
                        durationMs = 240_000L,
                    ),
                viewOffsetMs = 240_000L,
                watchedDurationSec = 240,
                pausedDurationSec = 0,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                player = PlayerRecord(playerPlatform = "iOS", playerProduct = "Plexamp"),
                startedAtMs = stop - 240_000L,
                stoppedAtMs = stop,
            )
    }

    library.upsertMediaItems(cacheItems).shouldBeRight()
    history.insertBatchIfAbsentByImportKey(priorPlays).shouldBeRight()
}

private suspend fun seedLiveTvParityData(
    servers: ExposedMediaServerRepository,
    users: ExposedUserRepository,
    history: ExposedPlaybackHistoryRepository,
) {
    servers.upsert(
        MediaServerRecord(
            id = "srv-plex",
            name = "Plex",
            serverType = "plex",
            machineId = "m-plex-tv",
            baseUrl = "http://plex.local:32400",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        ),
    ).shouldBeRight()
    servers.upsert(
        MediaServerRecord(
            id = "srv-disp",
            name = "Dispatcharr",
            serverType = "dispatcharr",
            machineId = "m-disp-tv",
            baseUrl = "http://dispatcharr.local:9191",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        ),
    ).shouldBeRight()

    users.upsert(
        UserRecord(
            id = "u-alice",
            serverId = "srv-plex",
            externalUserId = "100",
            username = "alice",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        ),
    ).shouldBeRight()
    users.upsert(
        UserRecord(
            id = "u-synth-tivimate",
            serverId = "srv-disp",
            externalUserId = "client:tivimate",
            username = "TiviMate",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        ),
    ).shouldBeRight()

    buildLiveTvParityPlays().forEach { history.insert(it).shouldBeRight() }
}

private fun buildLiveTvParityPlays(): List<PlaybackHistoryRecord> =
    listOf(
        PlaybackHistoryRecord(
            id = "ltv-mov-may",
            serverId = "srv-plex",
            userId = "u-alice",
            media = MediaMetadataRecord("rk-mov-1", "movie", "Dune", year = 2021, librarySectionKey = "1", durationMs = 7_200_000L),
            viewOffsetMs = 6_480_000L,
            watchedDurationSec = 6_480,
            completionPercent = 90.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = Instant.parse("2026-05-10T18:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-05-10T20:00:00Z").toEpochMilli(),
        ),
        PlaybackHistoryRecord(
            id = "ltv-espn-may-1",
            serverId = "srv-disp",
            userId = "u-synth-tivimate",
            media =
                MediaMetadataRecord(
                    ratingKey = "channel:espn",
                    mediaType = "live_tv",
                    title = "SportsCenter",
                    grandparentTitle = "ESPN HD",
                    thumbPath = "/api/channels/logos/1/cache",
                    durationMs = 0L,
                ),
            viewOffsetMs = 0L,
            watchedDurationSec = 1_800,
            completionPercent = 0.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_stream"),
            player = PlayerRecord(playerName = "TiviMate", playerProduct = "TiviMate", playerPlatform = "Android TV"),
            startedAtMs = Instant.parse("2026-05-12T18:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-05-12T18:30:00Z").toEpochMilli(),
        ),
        PlaybackHistoryRecord(
            id = "ltv-espn-may-2",
            serverId = "srv-plex",
            userId = "u-alice",
            media =
                MediaMetadataRecord(
                    ratingKey = "plex-live-1",
                    mediaType = "live_tv",
                    title = "NFL Live",
                    grandparentTitle = "ESPN HD",
                    thumbPath = "/thumb/espn",
                    durationMs = 0L,
                ),
            viewOffsetMs = 0L,
            watchedDurationSec = 2_400,
            completionPercent = 0.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = Instant.parse("2026-05-20T19:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-05-20T19:40:00Z").toEpochMilli(),
        ),
        PlaybackHistoryRecord(
            id = "ltv-mov-jun",
            serverId = "srv-plex",
            userId = "u-alice",
            media = MediaMetadataRecord("rk-mov-2", "movie", "Arrival", year = 2016, librarySectionKey = "1", durationMs = 6_960_000L),
            viewOffsetMs = 5_568_000L,
            watchedDurationSec = 5_568,
            completionPercent = 80.0,
            isWatched = false,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = Instant.parse("2026-06-05T18:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-06-05T19:32:48Z").toEpochMilli(),
        ),
        PlaybackHistoryRecord(
            id = "ltv-espn-jun",
            serverId = "srv-disp",
            userId = "u-synth-tivimate",
            media =
                MediaMetadataRecord(
                    ratingKey = "channel:espn",
                    mediaType = "live_tv",
                    title = "NBA Today",
                    grandparentTitle = "ESPN HD",
                    thumbPath = "/api/channels/logos/1/cache",
                    durationMs = 0L,
                ),
            viewOffsetMs = 0L,
            watchedDurationSec = 3_600,
            completionPercent = 0.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_stream"),
            player = PlayerRecord(playerName = "TiviMate", playerProduct = "TiviMate", playerPlatform = "Android TV"),
            startedAtMs = Instant.parse("2026-06-10T18:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-06-10T19:00:00Z").toEpochMilli(),
        ),
        PlaybackHistoryRecord(
            id = "ltv-bbc-jun",
            serverId = "srv-disp",
            userId = "u-synth-tivimate",
            media =
                MediaMetadataRecord(
                    ratingKey = "channel:bbc",
                    mediaType = "live_tv",
                    title = "World News",
                    grandparentTitle = "BBC News",
                    thumbPath = "/api/channels/logos/2/cache",
                    durationMs = 0L,
                ),
            viewOffsetMs = 0L,
            watchedDurationSec = 1_200,
            completionPercent = 0.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_stream"),
            player = PlayerRecord(playerName = "TiviMate", playerProduct = "TiviMate", playerPlatform = "Android TV"),
            startedAtMs = Instant.parse("2026-06-12T18:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-06-12T18:20:00Z").toEpochMilli(),
        ),
    )

private suspend fun assertLiveTvRollupAndCompletionParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val library = ExposedLibraryRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    val nowMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli()

    seedLiveTvParityData(servers, users, history)

    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true

    // MediaGraphStore must never create media_entities for ephemeral live_tv broadcasts
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM media_entities WHERE LOWER(media_type) = 'live_tv'").use { rs ->
                rs.next() shouldBe true
                rs.getInt(1) shouldBe 0
            }
        }
    }

    // Daily rollup reports completionExcludedPlays across all-time and boundary range
    val allDaily = history.aggregateDailyPlaybackStats(serverId = null, userIds = null, fromMs = null, toMs = null).shouldBeRight()
    allDaily.completionExcludedPlays shouldBe 4L
    val boundaryFromMs = Instant.parse("2026-05-15T00:00:00Z").toEpochMilli()
    val partialDaily =
        history.aggregateDailyPlaybackStats(serverId = null, userIds = null, fromMs = boundaryFromMs, toMs = nowMs).shouldBeRight()
    partialDaily.completionExcludedPlays shouldBe 3L

    // TopStatsEntity.CHANNELS ranks ESPN HD (3 plays, 7800s) above BBC News (1 play, 1200s)
    val channelsPage =
        history
            .queryTopStats(TopStatsQuery(entity = TopStatsEntity.CHANNELS, sortBy = TopStatsSortBy.DURATION, limit = 10, offset = 0))
            .shouldBeRight()
    channelsPage.totalCount shouldBe 2L
    channelsPage.items.map { it.title to it.playCount } shouldBe listOf("ESPN HD" to 3L, "BBC News" to 1L)
    channelsPage.items.first().watchDurationSec shouldBe 7_800L

    // Most rewatched and Wrapped prior-history summary exclude live_tv
    val rewatched =
        history.aggregateMostRewatched(serverId = null, userIds = null, fromMs = null, toMs = null, limit = 10).shouldBeRight()
    rewatched.none { it.mediaType.equals("live_tv", ignoreCase = true) } shouldBe true

    val priorSummary =
        history
            .summarizePersonalPriorHistoryForPatterns(
                userIds = setOf("u-alice"),
                beforeMs = nowMs,
                timeZone = ZoneOffset.UTC,
                candidateMovieKeys = emptySet(),
                candidateShowKeys = emptySet(),
                includePriorGenresFromCache = false,
            ).shouldBeRight()
            .shouldNotBeNull()
    // Alice's 2400s live_tv play must be excluded from prior-history VOD watch seconds (6480 + 5568 = 12048)
    priorSummary.totalWatchedDurationSec shouldBe 12_048L

    val anonCaps = MediaServerCapabilities(supportsUserIdentity = false)
    val capsLookup: (String) -> MediaServerCapabilities = { sid -> if (sid == "srv-disp") anonCaps else MediaServerCapabilities.FULL }
    val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

    val enabledOverviewSvc =
        StatsOverviewService(
            analyticsQueryRepository = history,
            userRepository = users,
            clock = { nowMs },
            libraryRepository = library,
            featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV)),
            capabilitiesForServer = capsLookup,
        )
    val enabledOverview = enabledOverviewSvc.getOverviewStats(admin, rangeRaw = "90d").shouldBeRight()
    enabledOverview.totalPlays shouldBe 6L
    enabledOverview.activeUsers shouldBe 1
    enabledOverview.topChannels.map { it.title to it.playCount } shouldBe listOf("ESPN HD" to 3L, "BBC News" to 1L)
    enabledOverview.playsPerDay.flatMap { it.users }.none { it.userId == "u-synth-tivimate" } shouldBe true
    enabledOverview.playsPerDay.all { it.media.isEmpty() } shouldBe true

    val enabledOverviewWithMedia =
        enabledOverviewSvc.getOverviewStats(admin, rangeRaw = "90d", includeDailyMediaRaw = "true").shouldBeRight()
    enabledOverviewWithMedia.playsPerDay.flatMap { it.media }.flatMap { it.users }.none { it == "TiviMate" } shouldBe true
    enabledOverviewWithMedia.playsPerDay
        .flatMap { it.media }
        .filter { it.mediaType == "live_tv" }
        .forEach { it.mediaAvailable.shouldBeNull() }

    val dispOnlyOverview = enabledOverviewSvc.getOverviewStats(admin, rangeRaw = "90d", serverId = "srv-disp").shouldBeRight()
    dispOnlyOverview.totalPlays shouldBe 3L
    dispOnlyOverview.activeUsers shouldBe 0
    dispOnlyOverview.topChannels.map { it.title } shouldBe listOf("ESPN HD", "BBC News")
    dispOnlyOverview.playsPerDay shouldHaveSize 3
    dispOnlyOverview.playsPerDay.forEach { day ->
        day.users.shouldBeEmpty()
        day.media.shouldBeEmpty()
        val dailyMedia =
            enabledOverviewSvc.getOverviewDailyMedia(admin, dateRaw = day.date, serverId = "srv-disp").shouldBeRight()
        dailyMedia.media.shouldNotBeEmpty()
        dailyMedia.media.forEach { m ->
            m.users.shouldBeEmpty()
            m.mediaAvailable.shouldBeNull()
        }
    }

    // Top stats exclude synthetic Dispatcharr users from entity=users and from uniqueViewers on channels
    val topUsers =
        enabledOverviewSvc.getTopStats(admin, TopStatsQueryParams(entityRaw = "users", daysRaw = "90")).shouldBeRight()
    topUsers.totalCount shouldBe 1L
    topUsers.items.map { it.userId } shouldBe listOf("u-alice")

    val dispTopUsers =
        enabledOverviewSvc
            .getTopStats(admin, TopStatsQueryParams(entityRaw = "users", serverId = "srv-disp", daysRaw = "90"))
            .shouldBeRight()
    dispTopUsers.totalCount shouldBe 0L
    dispTopUsers.items.shouldBeEmpty()

    val topChannelsStats =
        enabledOverviewSvc
            .getTopStats(admin, TopStatsQueryParams(entityRaw = "channels", sortByRaw = "duration", daysRaw = "90"))
            .shouldBeRight()
    topChannelsStats.items.map { Triple(it.title, it.playCount, it.uniqueViewers) } shouldBe
        listOf(Triple("ESPN HD", 3L, 1), Triple("BBC News", 1L, 0))

    val disabledOverviewSvc =
        StatsOverviewService(
            analyticsQueryRepository = history,
            userRepository = users,
            clock = { nowMs },
            libraryRepository = library,
            featurePolicy = MediaFeaturePolicy(emptySet()),
            capabilitiesForServer = capsLookup,
        )
    disabledOverviewSvc.getOverviewStats(admin, rangeRaw = "90d").shouldBeRight().topChannels shouldBe emptyList()

    // User stats exclude live_tv from averageCompletionPercent (85.0%) and section-less live_tv from libraryBreakdown
    val aliceStats = enabledOverviewSvc.getUserStats(admin, userId = "u-alice", rangeRaw = "all").shouldBeRight()
    aliceStats.totalPlays shouldBe 3L
    aliceStats.averageCompletionPercent shouldBe 85.0
    aliceStats.libraryBreakdown.map { it.librarySectionKey to it.playCount } shouldBe listOf("1" to 2L)
}

private suspend fun assertLiveTvNonZeroCompletionPercentParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    val reference = RawRowReference(history)

    servers.upsert(
        MediaServerRecord("srv-1", "Plex", "plex", "mach-1", "http://plex.local", createdAtMs = 1_000L, updatedAtMs = 1_000L),
    ).shouldBeRight()
    users.upsert(UserRecord("u-1", "srv-1", "10", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()

    val mayMovie =
        PlaybackHistoryRecord(
            id = "c-mov-1",
            serverId = "srv-1",
            userId = "u-1",
            media = MediaMetadataRecord("rk-m1", "movie", "Blade Runner", year = 1982, librarySectionKey = "1", durationMs = 7_000_000L),
            viewOffsetMs = 2_100_000L,
            watchedDurationSec = 2_100,
            completionPercent = 30.0,
            isWatched = false,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = Instant.parse("2026-05-10T18:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-05-10T18:35:00Z").toEpochMilli(),
        )
    // Simulates a 2.10->2.11 upgraded or imported live_tv row with non-zero completionPercent (50.0)
    val mayLiveTv =
        PlaybackHistoryRecord(
            id = "c-ltv-1",
            serverId = "srv-1",
            userId = "u-1",
            media = MediaMetadataRecord("rk-tv1", "live_tv", "Evening News", grandparentTitle = "NBC HD", durationMs = 3_600_000L),
            viewOffsetMs = 1_800_000L,
            watchedDurationSec = 1_800,
            completionPercent = 50.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = Instant.parse("2026-05-12T18:00:00Z").toEpochMilli(),
            stoppedAtMs = Instant.parse("2026-05-12T18:30:00Z").toEpochMilli(),
        )
    history.insert(mayMovie).shouldBeRight()
    history.insert(mayLiveTv).shouldBeRight()
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true

    fun assertAvg30(rollup: DailyPlaybackStatsRollup) {
        val totalPlays = rollup.decisions.sumOf { it.playCount }
        val sumBp = rollup.decisions.sumOf { it.completionPercentBp }
        rollup.completionExcludedPlays shouldBe 1L
        averageCompletionPercentFromBp(sumBp, totalPlays - rollup.completionExcludedPlays) shouldBe 30.0
    }

    // 1. Full-rollup path & RawRowReference fallback both yield 30.0% (NOT 80.0%)
    val fullSql = history.aggregateDailyPlaybackStats().shouldBeRight()
    val fullRaw = reference.aggregateDailyPlaybackStats().shouldBeRight()
    assertAvg30(fullSql)
    assertAvg30(fullRaw)

    // 2. Partial-month path (mid-May start) exercises foldPartialDecisionsSql and also yields 30.0%
    val partialFrom = Instant.parse("2026-05-05T00:00:00Z").toEpochMilli()
    val partialTo = Instant.parse("2026-05-20T00:00:00Z").toEpochMilli()
    val partialSql = history.aggregateDailyPlaybackStats(fromMs = partialFrom, toMs = partialTo).shouldBeRight()
    val partialRaw = reference.aggregateDailyPlaybackStats(fromMs = partialFrom, toMs = partialTo).shouldBeRight()
    assertAvg30(partialSql)
    assertAvg30(partialRaw)

    // 3. Updating a live_tv play's completionPercent via merge keeps rollups & state in sync
    history
        .updateMergedSession(mayLiveTv.copy(watchedDurationSec = 2_400, completionPercent = 75.0))
        .shouldBeRight() shouldBe true
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true
    assertAvg30(history.aggregateDailyPlaybackStats().shouldBeRight())

    // 4. Full rebuild and chunked rebuild both preserve 30.0% and state sync
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
    }
    transaction(handle.database) { reconcileStatsRollupsInTransaction(nowMs = partialTo) } shouldBe true
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true
    assertAvg30(history.aggregateDailyPlaybackStats().shouldBeRight())

    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
    }
    history.reconcileStatsRollupsChunked(nowMs = partialTo + 1_000L, chunkSize = 1).shouldBeRight().rebuilt shouldBe true
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true
    assertAvg30(history.aggregateDailyPlaybackStats().shouldBeRight())
}

private suspend fun assertScopedTrackMetadataCrossServerFallbackParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    val reference = RawRowReference(history)

    servers.upsert(
        MediaServerRecord("srv-a", "Plex A", "plex", "mach-a", "http://plex-a.local", createdAtMs = 1_000L, updatedAtMs = 1_000L),
    ).shouldBeRight()
    servers.upsert(
        MediaServerRecord("srv-b", "Navidrome B", "navidrome", "mach-b", "http://navi-b.local", createdAtMs = 1_000L, updatedAtMs = 1_000L),
    ).shouldBeRight()
    users.upsert(UserRecord("u-a", "srv-a", "1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()
    users.upsert(UserRecord("u-b", "srv-b", "2", "bob", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()

    val stopA = Instant.parse("2026-03-10T12:00:00Z").toEpochMilli()
    val stopB = Instant.parse("2026-03-15T12:00:00Z").toEpochMilli()
    history.insert(
        PlaybackHistoryRecord(
            id = "trk-a",
            serverId = "srv-a",
            userId = "u-a",
            media =
                MediaMetadataRecord(
                    ratingKey = "rk-trk-a",
                    mediaType = "track",
                    title = "Aruarian Dance",
                    parentTitle = "Departure",
                    grandparentTitle = "Nujabes",
                    thumbPath = "/thumb/a",
                    durationMs = 250_000L,
                ),
            viewOffsetMs = 250_000L,
            watchedDurationSec = 250,
            completionPercent = 100.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "iPhone", playerProduct = "Plexamp", playerPlatform = "iOS"),
            startedAtMs = stopA - 250_000L,
            stoppedAtMs = stopA,
        ),
    ).shouldBeRight()
    history.insert(
        PlaybackHistoryRecord(
            id = "trk-b",
            serverId = "srv-b",
            userId = "u-b",
            media =
                MediaMetadataRecord(
                    ratingKey = "rk-trk-b",
                    mediaType = "track",
                    title = "Aruarian Dance",
                    parentTitle = "Samurai Champloo",
                    grandparentTitle = "Nujabes",
                    thumbPath = "/thumb/b",
                    durationMs = 250_000L,
                ),
            viewOffsetMs = 250_000L,
            watchedDurationSec = 250,
            completionPercent = 100.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Web", playerProduct = "Feishin", playerPlatform = "Web"),
            startedAtMs = stopB - 250_000L,
            stoppedAtMs = stopB,
        ),
    ).shouldBeRight()

    // Unlink srv-b's history_media_dim so graph lookup by norm_title matches ONLY srv-a's linked dim
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("UPDATE history_media_dim SET media_entity_id = NULL WHERE server_id = 'srv-b'")
            stmt.executeUpdate("UPDATE monthly_media_rollups SET media_entity_id = NULL WHERE server_id = 'srv-b'")
            stmt.executeUpdate("UPDATE server_monthly_media_rollups SET media_entity_id = NULL WHERE server_id = 'srv-b'")
            stmt.executeUpdate("UPDATE yearly_media_rollups SET media_entity_id = NULL WHERE server_id = 'srv-b'")
        }
    }

    val fullFrom = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
    val fullTo = Instant.parse("2026-12-31T23:59:59Z").toEpochMilli()
    val scopedByServer = history.aggregateTopMusicStats(serverId = "srv-b", fromMs = fullFrom, toMs = fullTo).shouldBeRight()
    scopedByServer.uniqueTracksCount shouldBe 1
    scopedByServer.topTracks shouldHaveSize 1
    scopedByServer.topTracks.single().let { track ->
        track.title shouldBe "Aruarian Dance"
        track.artist shouldBe "Nujabes"
        track.album shouldBe "Samurai Champloo"
        track.ratingKey shouldBe "rk-trk-b"
        track.serverId shouldBe "srv-b"
        track.playCount shouldBe 1L
    }
    scopedByServer shouldBe reference.aggregateTopMusicStats(serverId = "srv-b", fromMs = fullFrom, toMs = fullTo).shouldBeRight()

    // Also verify unscoped-server query scoped only to user u-b (exercises post-resolve fallback without server_id)
    val scopedByUser = history.aggregateTopMusicStats(userIds = setOf("u-b"), fromMs = fullFrom, toMs = fullTo).shouldBeRight()
    scopedByUser.topTracks shouldHaveSize 1
    scopedByUser.topTracks.single().ratingKey shouldBe "rk-trk-b"
    scopedByUser shouldBe reference.aggregateTopMusicStats(userIds = setOf("u-b"), fromMs = fullFrom, toMs = fullTo).shouldBeRight()

    // Also exercise the all-track-dims fallback when srv-b's dim points to an entity whose norm_title does not match
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                "INSERT INTO media_entities " +
                    "(media_type, canonical_key, title, norm_title, last_synced_at_ms) VALUES " +
                    "('track', 'track:mismatched-norm-title', 'Mismatched', 'mismatched title', 1000)",
            )
            stmt.executeUpdate(
                "UPDATE history_media_dim " +
                    "SET media_entity_id = (SELECT id FROM media_entities WHERE canonical_key = 'track:mismatched-norm-title') " +
                    "WHERE server_id = 'srv-b'",
            )
        }
    }
    history.aggregateTopMusicStats(serverId = "srv-b", fromMs = fullFrom, toMs = fullTo).shouldBeRight()
        .topTracks.single().ratingKey shouldBe "rk-trk-b"
    history.aggregateTopMusicStats(userIds = setOf("u-b"), fromMs = fullFrom, toMs = fullTo).shouldBeRight()
        .topTracks.single().ratingKey shouldBe "rk-trk-b"
}

private suspend fun assertLiveTvBlankTitleAndSectionlessLibraryParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    val reference = RawRowReference(history)

    servers.upsert(
        MediaServerRecord("srv-1", "Plex", "plex", "mach-50", "http://plex.local", createdAtMs = 1_000L, updatedAtMs = 1_000L),
    ).shouldBeRight()
    users.upsert(UserRecord("u-1", "srv-1", "1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()

    val movieStop = Instant.parse("2026-05-10T18:00:00Z").toEpochMilli()
    val namedLiveStop = Instant.parse("2026-05-12T18:00:00Z").toEpochMilli()
    val blankLiveStop = Instant.parse("2026-05-14T18:00:00Z").toEpochMilli()
    listOf(
        PlaybackHistoryRecord(
            id = "p50-mov",
            serverId = "srv-1",
            userId = "u-1",
            media = MediaMetadataRecord("rk-m", "movie", "Dune", year = 2021, librarySectionKey = "1", durationMs = 7_200_000L),
            viewOffsetMs = 7_200_000L,
            watchedDurationSec = 7_200,
            completionPercent = 100.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = movieStop - 7_200_000L,
            stoppedAtMs = movieStop,
        ),
        PlaybackHistoryRecord(
            id = "p50-named",
            serverId = "srv-1",
            userId = "u-1",
            media = MediaMetadataRecord("rk-espn", "live_tv", "SportsCenter", grandparentTitle = "ESPN HD", durationMs = 0L),
            viewOffsetMs = 0L,
            watchedDurationSec = 1_800,
            completionPercent = 0.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = namedLiveStop - 1_800_000L,
            stoppedAtMs = namedLiveStop,
        ),
        PlaybackHistoryRecord(
            id = "p50-blank",
            serverId = "srv-1",
            userId = "u-1",
            media = MediaMetadataRecord("rk-blank", "live_tv", "   ", grandparentTitle = null, durationMs = 0L),
            viewOffsetMs = 0L,
            watchedDurationSec = 900,
            completionPercent = 0.0,
            isWatched = true,
            streamTech = StreamTechRecord("direct_play"),
            player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
            startedAtMs = blankLiveStop - 900_000L,
            stoppedAtMs = blankLiveStop,
        ),
    ).forEach { history.insert(it).shouldBeRight() }

    // Section-less live_tv rows must be excluded from library breakdown on BOTH SQL rollup and raw-row fallback
    val dimsSql = history.aggregateDailyDimensionStats(includeLibraries = true).shouldBeRight()
    val dimsRaw = reference.aggregateDailyDimensionStats(includeLibraries = true).shouldBeRight()
    dimsSql.libraries.keys shouldBe setOf("srv-1" to "1")
    dimsRaw.libraries shouldBe dimsSql.libraries

    // Blank-title live_tv rows must be excluded from topChannels across full-month, partial-month, and raw-row fallback
    val fullMediaSql = history.aggregateTopMediaStats().shouldBeRight()
    val fullMediaRaw = reference.aggregateTopMediaStats().shouldBeRight()
    fullMediaSql.uniqueChannelsCount shouldBe 1
    fullMediaSql.topChannels.map { it.title } shouldBe listOf("ESPN HD")
    fullMediaRaw.uniqueChannelsCount shouldBe fullMediaSql.uniqueChannelsCount
    fullMediaRaw.topChannels.map { it.title } shouldBe fullMediaSql.topChannels.map { it.title }

    val partialFrom = Instant.parse("2026-05-05T00:00:00Z").toEpochMilli()
    val partialTo = Instant.parse("2026-05-20T00:00:00Z").toEpochMilli()
    val partialMediaSql = history.aggregateTopMediaStats(fromMs = partialFrom, toMs = partialTo).shouldBeRight()
    val partialMediaRaw = reference.aggregateTopMediaStats(fromMs = partialFrom, toMs = partialTo).shouldBeRight()
    partialMediaSql.uniqueChannelsCount shouldBe 1
    partialMediaSql.topChannels.map { it.title } shouldBe listOf("ESPN HD")
    partialMediaRaw.uniqueChannelsCount shouldBe partialMediaSql.uniqueChannelsCount
    partialMediaRaw.topChannels.map { it.title } shouldBe partialMediaSql.topChannels.map { it.title }
}

private suspend fun assertPriorHistoryTieBoundaryCursorParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)

    servers
        .upsert(
            MediaServerRecord(
                id = "srv-1",
                name = "Plex",
                serverType = "PLEX",
                machineId = "m-1",
                baseUrl = "http://plex:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    users
        .upsert(
            UserRecord(
                id = "u-1",
                serverId = "srv-1",
                externalUserId = "ext-1",
                username = "alice",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()

    val earlierMs = Instant.parse("2026-01-10T12:00:00Z").toEpochMilli()
    val tiedMs = Instant.parse("2026-04-01T12:00:00Z").toEpochMilli()
    val newerMs = Instant.parse("2026-05-15T12:00:00Z").toEpochMilli()
    fun moviePlay(
        id: String,
        rk: String,
        title: String,
        stoppedMs: Long,
        watchedSec: Int = 3_600,
    ) = PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = "u-1",
        media = MediaMetadataRecord(rk, "movie", title, year = 2020, durationMs = 7_200_000L),
        viewOffsetMs = watchedSec * 1_000L,
        watchedDurationSec = watchedSec,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = StreamTechRecord("direct_play"),
        player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
        startedAtMs = stoppedMs - watchedSec * 1_000L,
        stoppedAtMs = stoppedMs,
    )

    listOf(
        moviePlay("p-01", "rk-1", "Movie 1", earlierMs, 1_000),
        moviePlay("p-02", "rk-2", "Movie 2", tiedMs, 2_000),
        moviePlay("p-03", "rk-3", "Movie 3", tiedMs, 3_000),
        moviePlay("p-04", "rk-4", "Movie 4", tiedMs, 4_000),
        moviePlay("p-05", "rk-5", "Movie 5", tiedMs, 5_000),
        moviePlay("p-06", "rk-6", "Movie 6", newerMs, 6_000),
    ).forEach { history.insert(it).shouldBeRight() }

    val bounded =
        history
            .listPersonalPlaysForPatterns(
                userIds = setOf("u-1"),
                fromMs = 0L,
                toMs = newerMs,
                maxRows = 3,
            ).shouldBeRight()
    bounded.map { it.playId } shouldBe listOf("p-04", "p-05", "p-06")

    val movie2Key = normalizeMovieKey("Movie 2", 2020)
    val movie4Key = normalizeMovieKey("Movie 4", 2020)
    val prior =
        history
            .summarizePersonalPriorHistoryForPatterns(
                userIds = setOf("u-1"),
                beforeMs = bounded.first().stoppedAtMs,
                timeZone = ZoneOffset.UTC,
                candidateMovieKeys = setOf(movie2Key, movie4Key),
                includePriorGenresFromCache = false,
                beforePlayId = bounded.first().playId,
            ).shouldBeRight()
            .shouldNotBeNull()

    // Prior must contain exactly p-01 (1000s), p-02 (2000s), p-03 (3000s) -> 3 movies, 6000s total; p-04 is in bounded!
    prior.completedMovieCount shouldBe 3
    prior.totalWatchedDurationSec shouldBe 6_000L
    prior.titlesByKey.containsKey("movie:$movie2Key") shouldBe true
    prior.titlesByKey.containsKey("movie:$movie4Key") shouldBe false
    (prior.completedMovieCount + bounded.size) shouldBe 6
}

@Suppress("LongMethod")
private suspend fun assertDailyRollupDay2AndPartialDayParity(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    val history = ExposedPlaybackHistoryRepository(handle)
    val reference = RawRowReference(history)

    servers
        .upsert(
            MediaServerRecord("srv-d2", "Day2 Plex", "plex", "mach-d2", "http://d2.local", createdAtMs = 1_000L, updatedAtMs = 1_000L),
        ).shouldBeRight()
    users.upsert(UserRecord("u-d2-1", "srv-d2", "1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()
    users.upsert(UserRecord("u-d2-2", "srv-d2", "2", "bob", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()

    // Anchor on day 2 of a month so 30d window puts 29 days into split.partialStart (1 partial day + 28 full daily-rollup days).
    val nowMs = Instant.parse("2026-06-02T14:30:00Z").toEpochMilli()
    val partialStartFrom = Instant.parse("2026-05-03T14:30:00Z").toEpochMilli()
    val partialMidEnd = Instant.parse("2026-05-18T18:45:00Z").toEpochMilli()

    val plays =
        listOf(
            // Partial start day (< 1 UTC day) — exercises grouped foldPartialDecisionsSql / foldPartialMonthlyMediaSql / rewatch
            PlaybackHistoryRecord(
                id = "d2-p1",
                serverId = "srv-d2",
                userId = "u-d2-1",
                media = MediaMetadataRecord("m-1", "movie", "Blade Runner", year = 1982, durationMs = 7_000_000L),
                viewOffsetMs = 1_000_000L,
                watchedDurationSec = 1_235,
                completionPercent = 12.345,
                isWatched = false,
                streamTech = StreamTechRecord("transcode", videoDecision = "transcode", hwTranscode = true),
                player = PlayerRecord(playerName = "Web", playerProduct = "Plex", playerPlatform = "Chrome"),
                startedAtMs = Instant.parse("2026-05-03T15:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-05-03T15:20:35Z").toEpochMilli(),
            ),
            PlaybackHistoryRecord(
                id = "d2-p2",
                serverId = "srv-d2",
                userId = "u-d2-1",
                media = MediaMetadataRecord("m-1", "movie", "Blade Runner", year = 1982, durationMs = 7_000_000L),
                viewOffsetMs = 7_000_000L,
                watchedDurationSec = 7_200,
                completionPercent = 50.005,
                isWatched = true,
                streamTech = StreamTechRecord("transcode", videoDecision = "transcode", hwTranscode = true),
                player = PlayerRecord(playerName = "Web", playerProduct = "Plex", playerPlatform = "Chrome"),
                startedAtMs = Instant.parse("2026-05-03T18:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-05-03T20:00:00Z").toEpochMilli(),
            ),
            PlaybackHistoryRecord(
                id = "d2-p3",
                serverId = "srv-d2",
                userId = "u-d2-2",
                media = MediaMetadataRecord("ltv-1", "live_tv", "Evening News", grandparentTitle = "News HD", durationMs = 0L),
                viewOffsetMs = 600_000L,
                watchedDurationSec = 600,
                completionPercent = 42.5,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
                startedAtMs = Instant.parse("2026-05-03T21:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-05-03T21:10:00Z").toEpochMilli(),
            ),
            // Full UTC days inside partialStart (May 4..31) — served from daily_decision/daily_media/server_daily_media rollups
            PlaybackHistoryRecord(
                id = "d2-p4",
                serverId = "srv-d2",
                userId = "u-d2-1",
                media = MediaMetadataRecord("m-1", "movie", "Blade Runner", year = 1982, durationMs = 7_000_000L),
                viewOffsetMs = 6_900_000L,
                watchedDurationSec = 6_900,
                completionPercent = 98.575,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
                startedAtMs = Instant.parse("2026-05-10T10:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-05-10T11:55:00Z").toEpochMilli(),
            ),
            PlaybackHistoryRecord(
                id = "d2-p5",
                serverId = "srv-d2",
                userId = "u-d2-2",
                media = MediaMetadataRecord("ep-1", "episode", "Pilot", grandparentTitle = "Andor", durationMs = 2_400_000L),
                viewOffsetMs = 2_400_000L,
                watchedDurationSec = 2_400,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
                startedAtMs = Instant.parse("2026-05-18T12:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-05-18T12:40:00Z").toEpochMilli(),
            ),
            PlaybackHistoryRecord(
                id = "d2-p6",
                serverId = "srv-d2",
                userId = "u-d2-2",
                media = MediaMetadataRecord("trk-1", "track", "Intro", grandparentTitle = "Nujabes", durationMs = 180_000L),
                viewOffsetMs = 180_000L,
                watchedDurationSec = 180,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Plexamp", playerProduct = "Plexamp", playerPlatform = "iOS"),
                startedAtMs = Instant.parse("2026-05-18T14:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-05-18T14:03:00Z").toEpochMilli(),
            ),
            PlaybackHistoryRecord(
                id = "d2-p7",
                serverId = "srv-d2",
                userId = "u-d2-1",
                media = MediaMetadataRecord("m-2", "movie", "Dune", year = 2021, durationMs = 9_000_000L),
                viewOffsetMs = 0L,
                watchedDurationSec = 0,
                completionPercent = 0.0,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Shield", playerProduct = "Plex", playerPlatform = "Android"),
                startedAtMs = Instant.parse("2026-05-18T16:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-05-18T16:30:00Z").toEpochMilli(),
            ),
            // Current month (June 1..2)
            PlaybackHistoryRecord(
                id = "d2-p8",
                serverId = "srv-d2",
                userId = "u-d2-2",
                media = MediaMetadataRecord("ltv-1", "live_tv", "Evening News", grandparentTitle = "News HD", durationMs = 0L),
                viewOffsetMs = 900_000L,
                watchedDurationSec = 900,
                completionPercent = 88.0,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
                startedAtMs = Instant.parse("2026-06-01T20:00:00Z").toEpochMilli(),
                stoppedAtMs = Instant.parse("2026-06-01T20:15:00Z").toEpochMilli(),
            ),
        )
    plays.forEach { history.insert(it).shouldBeRight() }
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true

    // Tracks must NOT be written into daily_media_rollups or server_daily_media_rollups
    handle.dataSource.connection.use { conn ->
        for (table in listOf("daily_media_rollups", "server_daily_media_rollups")) {
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM $table WHERE media_type = 'track'").use { rs ->
                    rs.next() shouldBe true
                    rs.getLong(1) shouldBe 0L
                }
            }
        }
    }

    val pushed = createTestAnalyticsServices(history, users, mediaServerRepository = servers, clock = { nowMs })
    val raw = createTestAnalyticsServices(reference, users, mediaServerRepository = servers, clock = { nowMs })
    val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
    val user1 = MiruPrincipal(accountId = "acc-u1", username = "alice", role = MiruRole.USER, linkedMediaUserIds = setOf("u-d2-1"))

    suspend fun assertAllMatch() {
        for (tz in listOf("UTC", "America/New_York")) {
            for (principal in listOf(admin, user1)) {
                pushed.statsOverview.getOverviewStats(principal, "30d", "plays", null, tz).shouldBeRight() shouldBe
                    raw.statsOverview.getOverviewStats(principal, "30d", "plays", null, tz).shouldBeRight()
            }
            pushed.statsOverview.getUserStats(admin, "u-d2-1", "30d", "duration", null, tz).shouldBeRight() shouldBe
                raw.statsOverview.getUserStats(admin, "u-d2-1", "30d", "duration", null, tz).shouldBeRight()
        }
        // Closed mid-month range exercises both partialStart AND partialEnd + daily rollups + rewatch partial GROUP BY
        for (userIds in listOf(null, setOf("u-d2-1"))) {
            history.aggregateDailyPlaybackStats(null, userIds, partialStartFrom, partialMidEnd, true, true).shouldBeRight() shouldBe
                reference.aggregateDailyPlaybackStats(null, userIds, partialStartFrom, partialMidEnd, true, true).shouldBeRight()
            history.aggregateTopMediaStats(null, userIds, partialStartFrom, partialMidEnd).shouldBeRight() shouldBe
                reference.aggregateTopMediaStats(null, userIds, partialStartFrom, partialMidEnd).shouldBeRight()
            history.aggregateMostRewatched(null, userIds, partialStartFrom, partialMidEnd).shouldBeRight() shouldBe
                reference.aggregateMostRewatched(null, userIds, partialStartFrom, partialMidEnd).shouldBeRight()
        }
    }

    assertAllMatch()

    // Merge on partialStart day preserves parity across daily rollups and state sync
    history.updateMergedSession(plays[0].copy(watchedDurationSec = 1_500, completionPercent = 21.425, isWatched = true)).shouldBeRight()
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true
    assertAllMatch()

    // Delete & rebuild preserve exact parity
    history.deleteDuplicatesBatch(listOf(DuplicateRemovalSpec(loserId = "d2-p5", keeperId = "d2-p4"))).shouldBeRight() shouldBe 1
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true
    assertAllMatch()

    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
    }
    history.reconcileStatsRollupsChunked(nowMs = nowMs + 1_000L, chunkSize = 2).shouldBeRight().rebuilt shouldBe true
    transaction(handle.database) { isStatsRollupStateInSync() } shouldBe true
    assertAllMatch()
}
