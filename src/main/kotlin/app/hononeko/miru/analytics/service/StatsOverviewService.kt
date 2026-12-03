package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.http.ClientStatsResponse
import app.hononeko.miru.analytics.http.HeatmapCellDto
import app.hononeko.miru.analytics.http.HeatmapStatsResponse
import app.hononeko.miru.analytics.http.OverviewStatsResponse
import app.hononeko.miru.analytics.http.TranscodeCausesStatsResponse
import app.hononeko.miru.analytics.http.UserStatsResponse
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

private const val HOURS_IN_DAY = 24
private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

private data class OverviewQueryResults(
    val daily: Either<MiruError.PersistenceError, DailyPlaybackStatsRollup>,
    val topMedia: Either<MiruError.PersistenceError, TopMediaStatsRollup>,
    val dailyMedia: Either<MiruError.PersistenceError, DailyMediaAccumulator>?,
    val localLongRangeBuckets: Either<MiruError.PersistenceError, List<DailyUserRollupBucket>>?,
)

private data class UserStatsQueryResults(
    val daily: Either<MiruError.PersistenceError, DailyPlaybackStatsRollup>,
    val dimensions: Either<MiruError.PersistenceError, DailyDimensionStatsRollup>,
    val topMedia: Either<MiruError.PersistenceError, TopMediaStatsRollup>,
    val rewatched: Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>>,
    val dailyMedia: Either<MiruError.PersistenceError, DailyMediaAccumulator>?,
    val localDailyBuckets: Either<MiruError.PersistenceError, List<DailyUserRollupBucket>>?,
    val sectionTitleResolver: (String, String) -> String?,
)

@Suppress("LongParameterList")
class StatsOverviewService(
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val userRepository: UserRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val authAccountRepository: AuthAccountRepository? = null,
    statsCache: StatsResultCache? = null,
    libraryRepository: LibraryRepository? = null,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    userPreferencesRepository: UserPreferencesRepository? = null,
) {
    private val scopeSupport =
        AnalyticsScopeSupport(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            statsCache = statsCache,
            libraryRepository = libraryRepository,
            userPreferencesRepository = userPreferencesRepository,
            clock = clock,
        )

    suspend fun getOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, OverviewStatsResponse> =
        scopeSupport.cachedStats(compute = { computeOverviewStats(principal, rangeRaw, metricRaw, serverId, tzRaw) }) { generation ->
            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Overview,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = principal.scopedMediaUserIds(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range, effectiveZone),
                timeZoneId = normalizedTimeZoneId(effectiveZone),
            )
        }

    @Suppress("LongParameterList")
    suspend fun getUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, UserStatsResponse> =
        scopeSupport.cachedStats(compute = { computeUserStats(principal, userId, rangeRaw, metricRaw, serverId, tzRaw) }) { generation ->
            val viewerId = userId.trim().takeIf { it.isNotEmpty() } ?: raise(MiruError.ValidationError("Invalid user id"))
            val normalizedServerId = normalizeOptionalId(serverId)
            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.User,
                serverId = normalizedServerId,
                scopedUserIds = scopeSupport.resolveViewerScope(principal, viewerId, normalizedServerId).bind(),
                viewerId = viewerId,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range, effectiveZone),
                timeZoneId = normalizedTimeZoneId(effectiveZone),
            )
        }

    @Suppress("LongParameterList")
    suspend fun getHeatmapStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, HeatmapStatsResponse> =
        scopeSupport.cachedStats(compute = { computeHeatmapStats(principal, rangeRaw, userId, metricRaw, serverId, tzRaw) }) { generation ->
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Heatmap,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = parseHeatmapRange(rangeRaw).bind().first,
                metric = parseMetric(metricRaw).bind(),
                // The grid is whole calendar days in effectiveZone up to today
                utcDay = localEpochDay(clock(), effectiveZone),
                timeZoneId = normalizedTimeZoneId(effectiveZone),
            )
        }

    suspend fun getClientStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, ClientStatsResponse> =
        scopeSupport.cachedStats(compute = { computeClientStats(principal, rangeRaw, userId, metricRaw, serverId) }) { generation ->
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Clients,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range),
            )
        }

    @Suppress("LongParameterList")
    suspend fun getTranscodeCausesStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        scopeRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, TranscodeCausesStatsResponse> =
        scopeSupport.cachedStats(
            compute = { computeTranscodeCausesStats(principal, rangeRaw, userId, metricRaw, scopeRaw, serverId) },
        ) { generation ->
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            val scope =
                TranscodeCausesScope.parse(scopeRaw)
                    ?: raise(
                        MiruError.ValidationError(
                            "Invalid scope parameter",
                            mapOf("scope" to "Must be one of: video_transcode, all_conversions"),
                        ),
                    )
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.TranscodeCauses,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = scopeSupport.rollingWindowDay(range),
                variant = scope.code,
            )
        }

    @Suppress("LongMethod")
    private suspend fun computeOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, OverviewStatsResponse> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val metric = parseMetric(metricRaw).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val useLocalDailyBuckets = !isUtcZone(effectiveZone)
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = if (principal.isAdmin()) null else principal.linkedMediaUserIds
            val allLinks =
                if (normalizedServerId == null && authAccountRepository != null) {
                    authAccountRepository.findAllMediaUserLinks().bind()
                } else {
                    emptyMap()
                }
            val canonicalUserIdFor: (String) -> String = { uid -> allLinks[uid] ?: uid }
            val sortMetric = metric.toTopMediaSortMetric()
            val includeDailyMedia = range.label in SHORT_DAILY_MEDIA_RANGES

            val overviewBundle =
                coroutineScope {
                    val dailyDeferred =
                        async {
                            analyticsQueryRepository.aggregateDailyPlaybackStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                includePerDayUsers = true,
                            )
                        }
                    val topDeferred =
                        async {
                            analyticsQueryRepository.aggregateTopMediaStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                metric = sortMetric,
                                watchedThresholdPercent = watchedThresholdPercent,
                            )
                        }
                    val dailyMediaDeferred =
                        if (includeDailyMedia) {
                            async {
                                val acc = DailyMediaAccumulator(canonicalUserIdFor, effectiveZone)
                                analyticsQueryRepository
                                    .forEachDailyMediaPlay(
                                        serverId = normalizedServerId,
                                        userIds = scopedUserIds,
                                        fromMs = range.fromMs,
                                    ) { row -> acc.record(row) }
                                    .map { acc }
                            }
                        } else {
                            null
                        }
                    val localLongRangeDeferred =
                        if (!includeDailyMedia && useLocalDailyBuckets) {
                            async {
                                val byDayUser = HashMap<Pair<Long, String>, CountDuration>()
                                analyticsQueryRepository
                                    .forEachDailyMediaPlay(
                                        serverId = normalizedServerId,
                                        userIds = scopedUserIds,
                                        fromMs = range.fromMs,
                                    ) { row ->
                                        val epochDay = localEpochDay(row.stoppedAtMs, effectiveZone)
                                        byDayUser
                                            .getOrPut(epochDay to row.userId) { CountDuration() }
                                            .add(row.watchedDurationSec.toLong())
                                    }.map {
                                        byDayUser.entries.map { (key, totals) ->
                                            DailyUserRollupBucket(
                                                utcDay = key.first,
                                                userId = key.second,
                                                playCount = totals.playCount,
                                                watchDurationSec = totals.watchDurationSec,
                                            )
                                        }
                                    }
                            }
                        } else {
                            null
                        }
                    OverviewQueryResults(
                        daily = dailyDeferred.await(),
                        topMedia = topDeferred.await(),
                        dailyMedia = dailyMediaDeferred?.await(),
                        localLongRangeBuckets = localLongRangeDeferred?.await(),
                    )
                }
            val dailyPlayback = overviewBundle.daily.bind()
            val topMedia = overviewBundle.topMedia.bind()
            val dailyMedia = overviewBundle.dailyMedia?.bind()
            val effectiveDailyBuckets =
                when {
                    !useLocalDailyBuckets -> dailyPlayback.dailyBuckets
                    dailyMedia != null -> dailyMedia.toDailyUserRollupBuckets(includePerDayUsers = true)
                    else -> overviewBundle.localLongRangeBuckets?.bind() ?: dailyPlayback.dailyBuckets
                }

            val rawActiveUserIds = effectiveDailyBuckets.mapNotNullTo(HashSet()) { it.userId }
            val activeUserCount = rawActiveUserIds.mapTo(HashSet()) { canonicalUserIdFor(it) }.size
            val usersById =
                ViewerIdentityResolver
                    .resolveOverviewViewerMap(
                        userRepository = userRepository,
                        authAccountRepository = authAccountRepository,
                        rawUserIds = rawActiveUserIds,
                        serverId = normalizedServerId,
                        preloadedLinks = allLinks,
                    ).bind()
            val decisionSummary = summarizeDecisions(dailyPlayback.decisions, metric)
            val resolvedTopMovies = scopeSupport.resolveTopMovieCandidates(topMedia.topMovies, scopeServerId = normalizedServerId)
            val resolvedTopShows = scopeSupport.resolveTopShowCandidates(topMedia.topShows, scopeServerId = normalizedServerId)
            dailyMedia?.resolveLiveTargets(scopeSupport, metric, fallbackServerId = normalizedServerId)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            resolvedTopMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            resolvedTopShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
            val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)

            val playsPerDay =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets = effectiveDailyBuckets,
                    usersById = usersById,
                    metric = metric,
                    canonicalUserIdFor = canonicalUserIdFor,
                    dailyMedia = dailyMedia,
                    mediaAvailability = mediaAvailability,
                    fallbackServerId = normalizedServerId,
                )

            OverviewStatsResponse(
                range = range.label,
                fromMs = range.fromMs,
                timeZone = normalizedTimeZoneId(effectiveZone),
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                activeUsers = activeUserCount,
                playsPerDay = playsPerDay,
                topMovies = buildTopMediaDtos(resolvedTopMovies, mediaAvailability, normalizedServerId),
                topShows = buildTopMediaDtos(resolvedTopShows, mediaAvailability, normalizedServerId),
                decisionBreakdown = decisionSummary.decisionBreakdown,
            )
        }

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun computeUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, UserStatsResponse> =
        either {
            val trimmedUserId = userId.trim()
            ensure(trimmedUserId.isNotEmpty()) {
                MiruError.ValidationError("Invalid user id", mapOf("id" to "Must not be blank"))
            }

            ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val resolved =
                ViewerIdentityResolver
                    .resolveViewer(
                        userRepository = userRepository,
                        authAccountRepository = authAccountRepository,
                        targetId = trimmedUserId,
                        serverId = normalizedServerId,
                    ).bind()

            val range = parseStatsRange(rangeRaw, nowMs = clock()).bind()
            val metric = parseMetric(metricRaw).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val useLocalDailyBuckets = !isUtcZone(effectiveZone)
            val userBundle =
                fetchUserStatsBundle(
                    serverId = normalizedServerId,
                    targetMediaUserIds = resolved.targetMediaUserIds,
                    canonicalId = resolved.canonicalId,
                    range = range,
                    sortMetric = metric.toTopMediaSortMetric(),
                    zone = effectiveZone,
                )
            val dailyPlayback = userBundle.daily.bind()
            val dimensions = userBundle.dimensions.bind()
            val topMedia = userBundle.topMedia.bind()
            val mostRewatched = userBundle.rewatched.bind()
            val dailyMedia = userBundle.dailyMedia?.bind()
            val effectiveDailyBuckets =
                when {
                    !useLocalDailyBuckets -> dailyPlayback.dailyBuckets
                    dailyMedia != null -> dailyMedia.toDailyUserRollupBuckets(includePerDayUsers = false)
                    else -> userBundle.localDailyBuckets?.bind() ?: dailyPlayback.dailyBuckets
                }
            val sectionTitleResolver = userBundle.sectionTitleResolver

            val canonicalViewerRecord =
                resolved.primaryProfile
                    .copy(
                        id = resolved.canonicalId,
                        deactivatedAtMs = if (resolved.accountId != null) null else resolved.primaryProfile.deactivatedAtMs,
                    ).withShownName(resolved.primaryDisplayName)
            val decisionSummary = summarizeDecisions(dailyPlayback.decisions, metric)
            val resolvedTopMovies = scopeSupport.resolveTopMovieCandidates(topMedia.topMovies, scopeServerId = normalizedServerId)
            val resolvedTopShows = scopeSupport.resolveTopShowCandidates(topMedia.topShows, scopeServerId = normalizedServerId)
            val resolvedMostRewatched = scopeSupport.resolveRewatchedMovieCandidates(mostRewatched, scopeServerId = normalizedServerId)
            dailyMedia?.resolveLiveTargets(scopeSupport, metric, fallbackServerId = normalizedServerId)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            resolvedTopMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            resolvedTopShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            resolvedMostRewatched.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
            val mediaAvailability = scopeSupport.resolveMediaAvailability(availabilityKeys)

            val playsPerDay =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets = effectiveDailyBuckets,
                    usersById = mapOf(resolved.canonicalId to canonicalViewerRecord),
                    metric = metric,
                    fixedCanonicalUserId = resolved.canonicalId,
                    dailyMedia = dailyMedia,
                    mediaAvailability = mediaAvailability,
                    fallbackServerId = normalizedServerId,
                )
            val epochDays = effectiveDailyBuckets.mapTo(HashSet()) { it.utcDay }
            val longestStreak = computeLongestStreakFromEpochDays(epochDays)
            val maxDailyPlays = playsPerDay.maxOfOrNull { it.playCount.toInt() } ?: 0

            UserStatsResponse(
                userId = resolved.canonicalId,
                accountId = resolved.accountId,
                username = resolved.primaryProfile.username,
                displayName = resolved.primaryDisplayName,
                range = range.label,
                fromMs = range.fromMs,
                timeZone = normalizedTimeZoneId(effectiveZone),
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                averageCompletionPercent = decisionSummary.averageCompletionPercent,
                completedPlays = decisionSummary.completedPlays,
                longestBingeStreakDays = longestStreak,
                maxDailyPlays = maxDailyPlays,
                playsPerDay = playsPerDay,
                topMovies = buildTopMediaDtos(resolvedTopMovies, mediaAvailability, normalizedServerId),
                topShows = buildTopMediaDtos(resolvedTopShows, mediaAvailability, normalizedServerId),
                mostRewatched = buildMostRewatchedDtos(resolvedMostRewatched, mediaAvailability, normalizedServerId),
                decisionBreakdown = decisionSummary.decisionBreakdown,
                topPlatforms =
                    buildTopPlatformsFromRollup(
                        platforms = dimensions.platforms,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                topPlayerPlatforms =
                    buildTopPlayerPlatformsFromRollup(
                        playerPlatforms = dimensions.playerPlatforms,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                libraryBreakdown =
                    buildLibraryBreakdownFromRollup(
                        libraries = dimensions.libraries,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                        sectionTitleResolver = sectionTitleResolver,
                    ),
            )
        }

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun computeHeatmapStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, HeatmapStatsResponse> =
        either {
            val (rangeLabel, days) = parseHeatmapRange(rangeRaw).bind()
            val metric = parseMetric(metricRaw).bind()
            val effectiveZone = scopeSupport.resolveCallerTimeZone(principal, tzRaw).bind() ?: ZoneOffset.UTC
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()

            // Whole calendar days in effectiveZone up to and including today
            val todayLocal = Instant.ofEpochMilli(clock()).atZone(effectiveZone).toLocalDate()
            val firstLocalDate = todayLocal.minusDays((days - 1).toLong())
            val fromMs = firstLocalDate.atStartOfDay(effectiveZone).toInstant().toEpochMilli()
            val toMs = todayLocal.plusDays(1).atStartOfDay(effectiveZone).toInstant().toEpochMilli() - 1L

            val playMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            val durationMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            var totalPlays = 0L
            var totalWatchDurationSec = 0L

            if (isWholeHourZoneInWindow(effectiveZone, fromMs, toMs)) {
                val hourlyBuckets =
                    analyticsQueryRepository
                        .aggregatePlaysByUtcHour(
                            serverId = normalizedServerId,
                            userIds = scopedUserIds,
                            fromMs = fromMs,
                            toMs = toMs,
                        ).bind()
                for (bucket in hourlyBuckets) {
                    val zoned = Instant.ofEpochSecond(bucket.utcHour * SECONDS_PER_HOUR).atZone(effectiveZone)
                    val dayOffset = ChronoUnit.DAYS.between(firstLocalDate, zoned.toLocalDate())
                    if (dayOffset !in 0L until days) continue
                    val dayIdx = dayOffset.toInt()
                    val hourIdx = zoned.hour
                    playMatrix[dayIdx][hourIdx] += bucket.playCount
                    durationMatrix[dayIdx][hourIdx] += bucket.watchDurationSec
                    totalPlays += bucket.playCount
                    totalWatchDurationSec += bucket.watchDurationSec
                }
            } else {
                analyticsQueryRepository
                    .forEachHeatmapSample(
                        serverId = normalizedServerId,
                        userIds = scopedUserIds,
                        fromMs = fromMs,
                        toMs = toMs,
                    ) { stoppedAtMs, watchedSec ->
                        val zoned = Instant.ofEpochMilli(stoppedAtMs).atZone(effectiveZone)
                        val dayOffset = ChronoUnit.DAYS.between(firstLocalDate, zoned.toLocalDate())
                        if (dayOffset in 0L until days) {
                            val dayIdx = dayOffset.toInt()
                            val hourIdx = zoned.hour
                            playMatrix[dayIdx][hourIdx] += 1L
                            durationMatrix[dayIdx][hourIdx] += watchedSec.toLong()
                            totalPlays += 1L
                            totalWatchDurationSec += watchedSec.toLong()
                        }
                    }.bind()
            }

            val cells = ArrayList<HeatmapCellDto>(days * HOURS_IN_DAY)
            var maxCellPlays = 0L
            var maxCellWatchDurationSec = 0L
            var peakCell: HeatmapCellDto? = null

            for (day in 0 until days) {
                val localDate = firstLocalDate.plusDays(day.toLong())
                val date = localDate.toString()
                val dayOfWeek = localDate.dayOfWeek.value - 1
                for (hour in 0 until HOURS_IN_DAY) {
                    val cellPlays = playMatrix[day][hour]
                    val cellDuration = durationMatrix[day][hour]
                    val (cellFromMs, cellToMs) = localHourBoundsMs(localDate, hour, effectiveZone)
                    val cell =
                        HeatmapCellDto(
                            date = date,
                            dayOfWeek = dayOfWeek,
                            dayName = DAY_NAMES[dayOfWeek],
                            hour = hour,
                            playCount = cellPlays,
                            watchDurationSec = cellDuration,
                            fromMs = cellFromMs,
                            toMs = cellToMs,
                        )
                    cells += cell
                    if (cellPlays > maxCellPlays) {
                        maxCellPlays = cellPlays
                    }
                    if (cellDuration > maxCellWatchDurationSec) {
                        maxCellWatchDurationSec = cellDuration
                    }
                    if (isHigherHeatmapPeak(cell, peakCell, metric)) {
                        peakCell = cell
                    }
                }
            }

            HeatmapStatsResponse(
                range = rangeLabel,
                fromMs = fromMs,
                timeZone = normalizedTimeZoneId(effectiveZone),
                totalPlays = totalPlays,
                totalWatchDurationSec = totalWatchDurationSec,
                maxCellPlays = maxCellPlays,
                maxCellWatchDurationSec = maxCellWatchDurationSec,
                peakDate = peakCell?.date,
                peakDayName = peakCell?.dayName,
                peakHour = peakCell?.hour,
                cells = cells,
            )
        }

    private suspend fun computeClientStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, ClientStatsResponse> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()
            val acc = ClientStatsAccumulator()

            analyticsQueryRepository
                .forEachClientStatsGroup(serverId = normalizedServerId, userIds = scopedUserIds, fromMs = range.fromMs) { group ->
                    acc.record(group)
                }.bind()

            ClientStatsResponse(
                range = range.label,
                fromMs = range.fromMs,
                totalPlays = acc.totalPlays,
                totalWatchDurationSec = acc.totalWatchDurationSec,
                transcodeOrRemuxPlays = acc.nonDirectTotalPlays,
                players = acc.buildPlayers(metric),
                platforms = acc.buildPlatforms(metric),
                videoCodecs = acc.buildVideoCodecs(metric),
                audioCodecs = acc.buildAudioCodecs(metric),
                transcodeReasons = acc.buildTranscodeReasons(metric),
            )
        }

    @Suppress("LongParameterList")
    private suspend fun computeTranscodeCausesStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        scopeRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, TranscodeCausesStatsResponse> =
        either {
            val range = parseStatsRange(rangeRaw, nowMs = clock(), defaultRange = "30d").bind()
            val metric = parseMetric(metricRaw).bind()
            val scope =
                TranscodeCausesScope.parse(scopeRaw)
                    ?: raise(
                        MiruError.ValidationError(
                            "Invalid scope parameter",
                            mapOf("scope" to "Must be one of: video_transcode, all_conversions"),
                        ),
                    )
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = scopeSupport.resolveScopedStatsUserIds(principal, userId).bind()
            val acc = TranscodeCausesAccumulator(scope)

            analyticsQueryRepository
                .forEachTranscodeCauseStatsGroup(
                    serverId = normalizedServerId,
                    userIds = scopedUserIds,
                    fromMs = range.fromMs,
                ) { group ->
                    acc.record(group)
                }.bind()

            acc.buildResponse(
                rangeLabel = range.label,
                fromMs = range.fromMs,
                metric = metric,
            )
        }

    @Suppress("LongParameterList")
    private suspend fun fetchUserStatsBundle(
        serverId: String?,
        targetMediaUserIds: Set<String>,
        canonicalId: String,
        range: StatsRange,
        sortMetric: TopMediaSortMetric,
        zone: ZoneId,
    ): UserStatsQueryResults =
        coroutineScope {
            val includeDailyMedia = range.label in SHORT_DAILY_MEDIA_RANGES
            val dailyDeferred =
                async {
                    analyticsQueryRepository.aggregateDailyPlaybackStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        includePerDayUsers = false,
                    )
                }
            val dimDeferred =
                async {
                    analyticsQueryRepository.aggregateDailyDimensionStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        includeLibraries = true,
                        includeClients = false,
                        includePlayerPlatforms = true,
                    )
                }
            val topDeferred =
                async {
                    analyticsQueryRepository.aggregateTopMediaStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        metric = sortMetric,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val rewatchDeferred =
                async {
                    analyticsQueryRepository.aggregateMostRewatched(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        metric = sortMetric,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val dailyMediaDeferred =
                if (includeDailyMedia) {
                    async {
                        val acc = DailyMediaAccumulator({ canonicalId }, zone)
                        analyticsQueryRepository
                            .forEachDailyMediaPlay(
                                serverId = serverId,
                                userIds = targetMediaUserIds,
                                fromMs = range.fromMs,
                            ) { row -> acc.record(row) }
                            .map { acc }
                    }
                } else {
                    null
                }
            val localDailyBucketsDeferred =
                if (!includeDailyMedia && !isUtcZone(zone)) {
                    async {
                        aggregateLocalDailyBuckets(
                            analyticsQueryRepository = analyticsQueryRepository,
                            serverId = serverId,
                            userIds = targetMediaUserIds,
                            fromMs = range.fromMs,
                            toMs = null,
                            zone = zone,
                        )
                    }
                } else {
                    null
                }
            val sectionsDeferred = async { scopeSupport.loadLibrarySectionTitleResolver(serverId) }
            UserStatsQueryResults(
                daily = dailyDeferred.await(),
                dimensions = dimDeferred.await(),
                topMedia = topDeferred.await(),
                rewatched = rewatchDeferred.await(),
                dailyMedia = dailyMediaDeferred?.await(),
                localDailyBuckets = localDailyBucketsDeferred?.await(),
                sectionTitleResolver = sectionsDeferred.await(),
            )
        }

    private fun isHigherHeatmapPeak(
        candidate: HeatmapCellDto,
        current: HeatmapCellDto?,
        metric: AnalyticsMetric,
    ): Boolean {
        if (candidate.playCount <= 0L) return false
        if (current == null) return true
        return when (metric) {
            AnalyticsMetric.PLAYS ->
                if (candidate.playCount != current.playCount) {
                    candidate.playCount > current.playCount
                } else {
                    candidate.watchDurationSec > current.watchDurationSec
                }
            AnalyticsMetric.DURATION ->
                if (candidate.watchDurationSec != current.watchDurationSec) {
                    candidate.watchDurationSec > current.watchDurationSec
                } else {
                    candidate.playCount > current.playCount
                }
        }
    }
}
