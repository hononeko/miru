package app.hononeko.miru.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ClientStatsResponse
import app.hononeko.miru.http.HeatmapCellDto
import app.hononeko.miru.http.HeatmapStatsResponse
import app.hononeko.miru.http.HistoryDetailResponse
import app.hononeko.miru.http.HistoryListResponse
import app.hononeko.miru.http.OverviewStatsResponse
import app.hononeko.miru.http.UserStatsResponse
import app.hononeko.miru.http.WrappedStatsResponse
import app.hononeko.miru.http.toHistoryDetailResponse
import app.hononeko.miru.http.toHistoryItemDto
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

private const val DEFAULT_PAGE_SIZE = 50
private const val MAX_PAGE_SIZE = 100
private const val MILLIS_PER_DAY = 86_400_000L
private const val HOURS_IN_DAY = 24
private const val DEFAULT_HEATMAP_RANGE = "7d"
private const val MIN_WRAPPED_YEAR = 1970
private const val MAX_WRAPPED_YEAR = 2100

private val HEATMAP_RANGE_DAYS = mapOf("7d" to 7, "30d" to 30)
private val SHORT_DAILY_MEDIA_RANGES = setOf("7d", "30d", "90d")
private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
private val VALID_MEDIA_TYPES = setOf("movie", "episode", "track", "clip", "live_tv")
private val VALID_DECISIONS = setOf("direct_play", "direct_stream", "transcode")

enum class AnalyticsMetric(
    val code: String,
) {
    PLAYS("plays"),
    DURATION("duration"),
}

private fun AnalyticsMetric.toTopMediaSortMetric(): TopMediaSortMetric =
    when (this) {
        AnalyticsMetric.PLAYS -> TopMediaSortMetric.PLAYS
        AnalyticsMetric.DURATION -> TopMediaSortMetric.DURATION
    }

data class HistoryQueryParams(
    val serverId: String? = null,
    val userId: String? = null,
    val mediaType: String? = null,
    val libraryId: String? = null,
    val decision: String? = null,
    val from: String? = null,
    val to: String? = null,
    val q: String? = null,
    val sortBy: String? = null,
    val sortDir: String? = null,
    val page: Int = 1,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val pageRaw: String? = null,
    val pageSizeRaw: String? = null,
)

private data class ValidatedHistoryQuery(
    val serverId: String?,
    val userId: String?,
    val mediaType: String?,
    val librarySectionKey: String?,
    val streamDecision: String?,
    val fromMs: Long?,
    val toMs: Long?,
    val q: String?,
    val sortBy: HistorySortField,
    val sortDir: HistorySortDirection,
    val page: Int,
    val pageSize: Int,
    val offset: Int,
)

private data class StatsRange(
    val label: String,
    val fromMs: Long?,
)

private data class UserStatsQueryResults(
    val daily: Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup>,
    val dimensions: Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.DailyDimensionStatsRollup>,
    val topMedia: Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.TopMediaStatsRollup>,
    val rewatched: Either<MiruError.PersistenceError, List<app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate>>,
    val dailyMedia: Either<MiruError.PersistenceError, DailyMediaAccumulator>?,
    val sectionTitleResolver: (String, String) -> String?,
)

private data class WrappedStatsQueryResults(
    val daily: Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup>,
    val dimensions: Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.DailyDimensionStatsRollup>,
    val topMedia: Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.TopMediaStatsRollup>,
    val rewatched: Either<MiruError.PersistenceError, List<app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate>>,
    val personalMoviePlays: Either<MiruError.PersistenceError, List<app.hononeko.miru.persistence.model.PersonalMoviePlayRow>>?,
)

class HistoryAndStatsService(
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val userRepository: UserRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val statsCache: StatsResultCache? = null,
    private val libraryRepository: LibraryRepository? = null,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    private val userPreferencesRepository: UserPreferencesRepository? = null,
) {
    suspend fun queryHistory(
        principal: MiruPrincipal,
        params: HistoryQueryParams,
    ): Either<MiruError, HistoryListResponse> =
        either {
            val validated = validateHistoryQuery(params).bind()
            if (validated.userId != null) {
                ViewerIdentityResolver.requireTargetViewerAccess(principal, validated.userId).bind()
            }

            transactionRunner
                .withReadTransaction("history_query") {
                    val scopedUserIds =
                        if (validated.userId != null) {
                            ViewerIdentityResolver.resolveScopedFilterUserIds(authAccountRepository, validated.userId).bind()
                        } else if (!principal.isAdmin()) {
                            principal.linkedMediaUserIds
                        } else {
                            null
                        }

                    val filter =
                        HistoryFilter(
                            serverId = validated.serverId,
                            userId = null,
                            userIds = scopedUserIds,
                            mediaType = validated.mediaType,
                            librarySectionKey = validated.librarySectionKey,
                            streamDecision = validated.streamDecision,
                            fromMs = validated.fromMs,
                            toMs = validated.toMs,
                            q = validated.q,
                            sortBy = validated.sortBy,
                            sortDir = validated.sortDir,
                            limit = validated.pageSize,
                            offset = validated.offset,
                        )

                    val resultPage = playbackHistoryRepository.query(filter).bind()
                    val usersById = resolveUsers(resultPage.items.map { it.userId }.distinct()).bind()
                    val serversById = loadServersById()
                    val mediaAvailability =
                        resolveMediaAvailability(
                            resultPage.items.mapTo(HashSet(resultPage.items.size)) { it.serverId to it.media.ratingKey },
                        )

                    val totalPages =
                        if (resultPage.totalCount == 0L) {
                            0
                        } else {
                            ((resultPage.totalCount + validated.pageSize - 1L) / validated.pageSize).toInt()
                        }

                    HistoryListResponse(
                        items =
                            resultPage.items.map { item ->
                                item.toHistoryItemDto(
                                    user = usersById[item.userId],
                                    server = serversById[item.serverId],
                                    mediaAvailable = mediaAvailability[item.serverId to item.media.ratingKey],
                                )
                            },
                        page = validated.page,
                        pageSize = validated.pageSize,
                        totalCount = resultPage.totalCount,
                        totalPages = totalPages,
                    )
                }.bind()
        }

    suspend fun getHistoryDetail(
        principal: MiruPrincipal,
        id: String,
    ): Either<MiruError, HistoryDetailResponse> =
        either {
            val trimmedId = id.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError("Invalid history record id", mapOf("id" to "Must not be blank"))
            }
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                raise(MiruError.Forbidden("Access to playback history is forbidden"))
            }

            transactionRunner
                .withReadTransaction("history_detail") {
                    val record =
                        playbackHistoryRepository.findById(trimmedId).bind()
                            ?: raise(MiruError.NotFound(resource = "Playback history", id = trimmedId))

                    principal.requireMediaUserAccess(record.userId).bind()
                    val user = resolveUsers(listOf(record.userId)).bind()[record.userId]
                    val server = mediaServerRepository?.findById(record.serverId)?.getOrNull()
                    val mediaAvailable =
                        resolveMediaAvailability(setOf(record.serverId to record.media.ratingKey))[
                            record.serverId to record.media.ratingKey,
                        ]
                    record.toHistoryDetailResponse(user = user, server = server, mediaAvailable = mediaAvailable)
                }.bind()
        }

    private suspend fun computeOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, OverviewStatsResponse> =
        either {
            val range = parseRange(rangeRaw).bind()
            val metric = parseMetric(metricRaw).bind()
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

            val (dailyPlaybackResult, topMediaResult, dailyMediaResult) =
                coroutineScope {
                    val dailyDeferred =
                        async {
                            playbackHistoryRepository.aggregateDailyPlaybackStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                includePerDayUsers = true,
                            )
                        }
                    val topDeferred =
                        async {
                            playbackHistoryRepository.aggregateTopMediaStats(
                                serverId = normalizedServerId,
                                userIds = scopedUserIds,
                                fromMs = range.fromMs,
                                metric = sortMetric,
                                watchedThresholdPercent = watchedThresholdPercent,
                            )
                        }
                    val dailyMediaDeferred =
                        if (range.label in SHORT_DAILY_MEDIA_RANGES) {
                            async {
                                val acc = DailyMediaAccumulator(canonicalUserIdFor)
                                playbackHistoryRepository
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
                    Triple(dailyDeferred.await(), topDeferred.await(), dailyMediaDeferred?.await())
                }
            val dailyPlayback = dailyPlaybackResult.bind()
            val topMedia = topMediaResult.bind()
            val dailyMedia = dailyMediaResult?.bind()

            val rawActiveUserIds = dailyPlayback.dailyBuckets.mapNotNullTo(HashSet()) { it.userId }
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
            val availabilityKeys = HashSet<Pair<String?, String>>()
            topMedia.topMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            topMedia.topShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
            val mediaAvailability = resolveMediaAvailability(availabilityKeys)

            val playsPerDay =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets = dailyPlayback.dailyBuckets,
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
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                activeUsers = activeUserCount,
                playsPerDay = playsPerDay,
                topMovies = buildTopMediaDtos(topMedia.topMovies, mediaAvailability, normalizedServerId),
                topShows = buildTopMediaDtos(topMedia.topShows, mediaAvailability, normalizedServerId),
                decisionBreakdown = decisionSummary.decisionBreakdown,
            )
        }

    private suspend fun computeUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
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

            val range = parseRange(rangeRaw).bind()
            val metric = parseMetric(metricRaw).bind()
            val userBundle =
                fetchUserStatsBundle(
                    serverId = normalizedServerId,
                    targetMediaUserIds = resolved.targetMediaUserIds,
                    canonicalId = resolved.canonicalId,
                    range = range,
                    sortMetric = metric.toTopMediaSortMetric(),
                )
            val dailyPlayback = userBundle.daily.bind()
            val dimensions = userBundle.dimensions.bind()
            val topMedia = userBundle.topMedia.bind()
            val mostRewatched = userBundle.rewatched.bind()
            val dailyMedia = userBundle.dailyMedia?.bind()
            val sectionTitleResolver = userBundle.sectionTitleResolver

            val canonicalViewerRecord =
                resolved.primaryProfile
                    .copy(
                        id = resolved.canonicalId,
                        deactivatedAtMs = if (resolved.accountId != null) null else resolved.primaryProfile.deactivatedAtMs,
                    ).withShownName(resolved.primaryDisplayName)
            val decisionSummary = summarizeDecisions(dailyPlayback.decisions, metric)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            topMedia.topMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            topMedia.topShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            mostRewatched.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            dailyMedia?.collectAvailabilityKeys(metric, fallbackServerId = normalizedServerId, target = availabilityKeys)
            val mediaAvailability = resolveMediaAvailability(availabilityKeys)

            val playsPerDay =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets = dailyPlayback.dailyBuckets,
                    usersById = mapOf(resolved.canonicalId to canonicalViewerRecord),
                    metric = metric,
                    fixedCanonicalUserId = resolved.canonicalId,
                    dailyMedia = dailyMedia,
                    mediaAvailability = mediaAvailability,
                    fallbackServerId = normalizedServerId,
                )
            val epochDays = dailyPlayback.dailyBuckets.mapTo(HashSet()) { it.utcDay }
            val longestStreak = computeLongestStreakFromEpochDays(epochDays)
            val maxDailyPlays = playsPerDay.maxOfOrNull { it.playCount.toInt() } ?: 0

            UserStatsResponse(
                userId = resolved.canonicalId,
                accountId = resolved.accountId,
                username = resolved.primaryProfile.username,
                displayName = resolved.primaryDisplayName,
                range = range.label,
                fromMs = range.fromMs,
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                averageCompletionPercent = decisionSummary.averageCompletionPercent,
                completedPlays = decisionSummary.completedPlays,
                longestBingeStreakDays = longestStreak,
                maxDailyPlays = maxDailyPlays,
                playsPerDay = playsPerDay,
                topMovies = buildTopMediaDtos(topMedia.topMovies, mediaAvailability, normalizedServerId),
                topShows = buildTopMediaDtos(topMedia.topShows, mediaAvailability, normalizedServerId),
                mostRewatched = buildMostRewatchedDtos(mostRewatched, mediaAvailability, normalizedServerId),
                decisionBreakdown = decisionSummary.decisionBreakdown,
                topPlatforms =
                    buildTopPlatformsFromRollup(
                        platforms = dimensions.platforms,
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

    private suspend fun computeHeatmapStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, HeatmapStatsResponse> =
        either {
            val (rangeLabel, days) = parseHeatmapRange(rangeRaw).bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = resolveScopedStatsUserIds(principal, userId).bind()

            // Whole UTC days up to and including today, so every row of the grid is a calendar date
            val today = utcEpochDay(clock())
            val firstDay = today - (days - 1)
            val fromMs = firstDay * MILLIS_PER_DAY
            val toMs = (today + 1) * MILLIS_PER_DAY - 1L

            val playMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            val durationMatrix = Array(days) { LongArray(HOURS_IN_DAY) }
            var totalPlays = 0L
            var totalWatchDurationSec = 0L

            val hourlyBuckets =
                playbackHistoryRepository
                    .aggregatePlaysByUtcHour(
                        serverId = normalizedServerId,
                        userIds = scopedUserIds,
                        fromMs = fromMs,
                        toMs = toMs,
                    ).bind()
            for (bucket in hourlyBuckets) {
                val dayOffset = Math.floorDiv(bucket.utcHour, HOURS_IN_DAY.toLong()) - firstDay
                if (dayOffset !in 0L until days) continue
                val dayIdx = dayOffset.toInt()
                val hourIdx = Math.floorMod(bucket.utcHour, HOURS_IN_DAY.toLong()).toInt()
                playMatrix[dayIdx][hourIdx] += bucket.playCount
                durationMatrix[dayIdx][hourIdx] += bucket.watchDurationSec
                totalPlays += bucket.playCount
                totalWatchDurationSec += bucket.watchDurationSec
            }

            val cells = ArrayList<HeatmapCellDto>(days * HOURS_IN_DAY)
            var maxCellPlays = 0L
            var maxCellWatchDurationSec = 0L
            var peakCell: HeatmapCellDto? = null

            for (day in 0 until days) {
                val epochDay = firstDay + day
                val date = LocalDate.ofEpochDay(epochDay).toString()
                val dayOfWeek = utcDayOfWeekIndex(epochDay)
                for (hour in 0 until HOURS_IN_DAY) {
                    val cellPlays = playMatrix[day][hour]
                    val cellDuration = durationMatrix[day][hour]
                    val cell =
                        HeatmapCellDto(
                            date = date,
                            dayOfWeek = dayOfWeek,
                            dayName = DAY_NAMES[dayOfWeek],
                            hour = hour,
                            playCount = cellPlays,
                            watchDurationSec = cellDuration,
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
            val range = parseRange(rangeRaw, defaultRange = "30d").bind()
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = resolveScopedStatsUserIds(principal, userId).bind()
            val acc = ClientStatsAccumulator()

            playbackHistoryRepository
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
    private suspend fun computeWrappedStats(
        principal: MiruPrincipal,
        yearRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, WrappedStatsResponse> =
        either {
            val year =
                yearRaw?.trim()?.toIntOrNull()?.takeIf { it in MIN_WRAPPED_YEAR..MAX_WRAPPED_YEAR }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid wrapped year",
                            fieldErrors = mapOf("year" to "Must be a valid year between $MIN_WRAPPED_YEAR and $MAX_WRAPPED_YEAR"),
                        ),
                    )
            val metric = parseMetric(metricRaw).bind()
            val normalizedServerId = normalizeOptionalId(serverId)
            val trimmedUserId = userId?.trim()?.takeIf { it.isNotEmpty() }
            val resolvedViewer =
                if (trimmedUserId != null) {
                    ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()
                    ViewerIdentityResolver
                        .resolveViewer(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            targetId = trimmedUserId,
                            serverId = normalizedServerId,
                        ).bind()
                } else {
                    null
                }
            val timeZone =
                resolveWrappedTimeZone(
                    principal = principal,
                    tzRaw = tzRaw,
                    viewerId = trimmedUserId,
                    resolvedViewerAccountId = resolvedViewer?.accountId,
                ).bind()
            val scopedUserIds =
                when {
                    resolvedViewer != null -> resolvedViewer.targetMediaUserIds
                    principal.isAdmin() -> null
                    else -> principal.linkedMediaUserIds
                }

            val fromMs = LocalDate.of(year, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            val toMs = LocalDate.of(year + 1, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() - 1L
            val wrappedBundle =
                fetchWrappedStatsBundle(
                    serverId = normalizedServerId,
                    userIds = scopedUserIds,
                    fromMs = fromMs,
                    toMs = toMs,
                    sortMetric = metric.toTopMediaSortMetric(),
                )
            val dailyPlayback = wrappedBundle.daily.bind()
            val dimensions = wrappedBundle.dimensions.bind()
            val topMedia = wrappedBundle.topMedia.bind()
            val mostRewatched = wrappedBundle.rewatched.bind()
            val personalMoviePlays = wrappedBundle.personalMoviePlays?.bind()

            val highlightsResult =
                if (scopedUserIds != null && !personalMoviePlays.isNullOrEmpty()) {
                    val candidateBuckets = WrappedHighlightsCalculator.candidateImportDayBuckets(personalMoviePlays)
                    val bulkDays =
                        if (candidateBuckets.isNotEmpty()) {
                            playbackHistoryRepository.findBulkImportedMovieDays(candidateBuckets).bind()
                        } else {
                            emptySet()
                        }
                    WrappedHighlightsCalculator.compute(
                        plays = personalMoviePlays,
                        bulkImportedDays = bulkDays,
                        topMoviesRankingMode = topMedia.topMoviesRankingMode,
                        timeZone = timeZone,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                } else {
                    null
                }

            val decisionSummary = summarizeDecisions(dailyPlayback.decisions, metric)
            val calendar = summarizeWrappedCalendar(dailyPlayback.dailyBuckets, metric)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            topMedia.topMovies.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            topMedia.topShows.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            mostRewatched.forEach { availabilityKeys += (it.serverId ?: normalizedServerId) to it.ratingKey }
            highlightsResult?.referencedMediaKeys(normalizedServerId)?.forEach { availabilityKeys += it }
            val mediaAvailability = resolveMediaAvailability(availabilityKeys)

            val includeViewerCounts = scopedUserIds == null && principal.isAdmin()
            WrappedStatsResponse(
                year = year,
                userId = resolvedViewer?.canonicalId,
                accountId = resolvedViewer?.accountId,
                username = resolvedViewer?.primaryProfile?.username,
                displayName = resolvedViewer?.primaryDisplayName,
                totalPlays = decisionSummary.totalPlays,
                totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                completedPlays = decisionSummary.completedPlays,
                averageCompletionPercent = decisionSummary.averageCompletionPercent,
                longestBingeStreakDays = calendar.longestBingeStreakDays,
                activeDaysCount = calendar.activeDaysCount,
                uniqueMoviesCount = topMedia.uniqueMoviesCount,
                uniqueShowsCount = topMedia.uniqueShowsCount,
                peakMonth = calendar.peakMonth,
                peakDayOfWeek = calendar.peakDayOfWeek,
                topMovies = buildTopMediaDtos(topMedia.topMovies, mediaAvailability, normalizedServerId, includeViewerCounts),
                topShows = buildTopMediaDtos(topMedia.topShows, mediaAvailability, normalizedServerId, includeViewerCounts),
                mostRewatched = buildMostRewatchedDtos(mostRewatched, mediaAvailability, normalizedServerId, includeViewerCounts),
                topPlatforms =
                    buildTopPlatformsFromRollup(
                        platforms = dimensions.platforms,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                topClients =
                    buildTopClientsFromRollup(
                        clients = dimensions.clients,
                        totalPlays = decisionSummary.totalPlays,
                        totalWatchDurationSec = decisionSummary.totalWatchDurationSec,
                        metric = metric,
                    ),
                decisionBreakdown = decisionSummary.decisionBreakdown,
                playsByMonth = calendar.playsByMonth,
                topMoviesRankingMode = topMedia.topMoviesRankingMode?.code,
                highlights = highlightsResult?.toDto(mediaAvailability, normalizedServerId),
            )
        }

    suspend fun getOverviewStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, OverviewStatsResponse> =
        cachedStats(compute = { computeOverviewStats(principal, rangeRaw, metricRaw, serverId) }) { generation ->
            val range = parseRange(rangeRaw).bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Overview,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = principal.scopedMediaUserIds(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = rollingWindowDay(range),
            )
        }

    suspend fun getUserStats(
        principal: MiruPrincipal,
        userId: String,
        rangeRaw: String?,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, UserStatsResponse> =
        cachedStats(compute = { computeUserStats(principal, userId, rangeRaw, metricRaw, serverId) }) { generation ->
            val viewerId = userId.trim().takeIf { it.isNotEmpty() } ?: raise(MiruError.ValidationError("Invalid user id"))
            val normalizedServerId = normalizeOptionalId(serverId)
            val range = parseRange(rangeRaw).bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.User,
                serverId = normalizedServerId,
                scopedUserIds = resolveViewerScope(principal, viewerId, normalizedServerId).bind(),
                viewerId = viewerId,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = rollingWindowDay(range),
            )
        }

    suspend fun getHeatmapStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, HeatmapStatsResponse> =
        cachedStats(compute = { computeHeatmapStats(principal, rangeRaw, userId, metricRaw, serverId) }) { generation ->
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Heatmap,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = parseHeatmapRange(rangeRaw).bind().first,
                metric = parseMetric(metricRaw).bind(),
                // The grid is whole UTC days up to today
                utcDay = utcEpochDay(clock()),
            )
        }

    suspend fun getClientStats(
        principal: MiruPrincipal,
        rangeRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, ClientStatsResponse> =
        cachedStats(compute = { computeClientStats(principal, rangeRaw, userId, metricRaw, serverId) }) { generation ->
            val range = parseRange(rangeRaw, defaultRange = "30d").bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Clients,
                serverId = normalizeOptionalId(serverId),
                scopedUserIds = resolveScopedStatsUserIds(principal, userId).bind(),
                viewerId = null,
                period = range.label,
                metric = parseMetric(metricRaw).bind(),
                utcDay = rollingWindowDay(range),
            )
        }

    @Suppress("LongParameterList")
    suspend fun getWrappedStats(
        principal: MiruPrincipal,
        yearRaw: String?,
        userId: String? = null,
        metricRaw: String? = null,
        serverId: String? = null,
        tzRaw: String? = null,
    ): Either<MiruError, WrappedStatsResponse> =
        cachedStats(compute = { computeWrappedStats(principal, yearRaw, userId, metricRaw, serverId, tzRaw) }) { generation ->
            val year =
                yearRaw?.trim()?.toIntOrNull()?.takeIf { it in MIN_WRAPPED_YEAR..MAX_WRAPPED_YEAR }
                    ?: raise(MiruError.ValidationError("Invalid wrapped year"))
            val normalizedServerId = normalizeOptionalId(serverId)
            val viewerId = userId?.trim()?.takeIf { it.isNotEmpty() }
            val timeZone =
                resolveWrappedTimeZone(
                    principal = principal,
                    tzRaw = tzRaw,
                    viewerId = viewerId,
                ).bind()
            StatsCacheKey(
                generation = generation,
                endpoint = StatsCacheEndpoint.Wrapped,
                serverId = normalizedServerId,
                scopedUserIds =
                    if (viewerId != null) {
                        resolveViewerScope(principal, viewerId, normalizedServerId).bind()
                    } else {
                        principal.scopedMediaUserIds()
                    },
                viewerId = viewerId,
                period = year.toString(),
                metric = parseMetric(metricRaw).bind(),
                utcDay = null,
                timeZoneId = timeZone?.id,
            )
        }

    /**
     * Serves a stats payload from [statsCache] when there is one. [resolveKey] runs on every call, hit or miss,
     * so the caller's access checks still apply and the key holds the scope they resolve to. Any failure there
     * falls through to [compute], which reports it, and errors are never cached.
     */
    private suspend fun <T : Any> cachedStats(
        compute: suspend () -> Either<MiruError, T>,
        resolveKey: suspend Raise<MiruError>.(generation: Long) -> StatsCacheKey<T>,
    ): Either<MiruError, T> {
        val cache = statsCache?.takeIf { it.enabled } ?: return compute()
        // Read before any lookup, so a payload built from rows a later write changes is filed under a stale key
        val generation = cache.currentGeneration()
        val key = either { resolveKey(generation) }.getOrNull() ?: return compute()
        return cache.getOrCompute(key, nowMs = clock(), compute = compute)
    }

    private suspend fun resolveViewerScope(
        principal: MiruPrincipal,
        viewerId: String,
        serverId: String?,
    ): Either<MiruError, Set<String>> =
        either {
            ViewerIdentityResolver.requireTargetViewerAccess(principal, viewerId).bind()
            ViewerIdentityResolver
                .resolveViewer(
                    userRepository = userRepository,
                    authAccountRepository = authAccountRepository,
                    targetId = viewerId,
                    serverId = serverId,
                ).bind()
                .targetMediaUserIds
        }

    private suspend fun fetchUserStatsBundle(
        serverId: String?,
        targetMediaUserIds: Set<String>,
        canonicalId: String,
        range: StatsRange,
        sortMetric: TopMediaSortMetric,
    ): UserStatsQueryResults =
        coroutineScope {
            val dailyDeferred =
                async {
                    playbackHistoryRepository.aggregateDailyPlaybackStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        includePerDayUsers = false,
                    )
                }
            val dimDeferred =
                async {
                    playbackHistoryRepository.aggregateDailyDimensionStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        includeLibraries = true,
                        includeClients = false,
                    )
                }
            val topDeferred =
                async {
                    playbackHistoryRepository.aggregateTopMediaStats(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        metric = sortMetric,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val rewatchDeferred =
                async {
                    playbackHistoryRepository.aggregateMostRewatched(
                        serverId = serverId,
                        userIds = targetMediaUserIds,
                        fromMs = range.fromMs,
                        metric = sortMetric,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val dailyMediaDeferred =
                if (range.label in SHORT_DAILY_MEDIA_RANGES) {
                    async {
                        val acc = DailyMediaAccumulator { canonicalId }
                        playbackHistoryRepository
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
            val sectionsDeferred = async { loadLibrarySectionTitleResolver(serverId) }
            UserStatsQueryResults(
                daily = dailyDeferred.await(),
                dimensions = dimDeferred.await(),
                topMedia = topDeferred.await(),
                rewatched = rewatchDeferred.await(),
                dailyMedia = dailyMediaDeferred?.await(),
                sectionTitleResolver = sectionsDeferred.await(),
            )
        }

    private suspend fun fetchWrappedStatsBundle(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long,
        toMs: Long,
        sortMetric: TopMediaSortMetric,
    ): WrappedStatsQueryResults =
        coroutineScope {
            val dailyDeferred =
                async {
                    playbackHistoryRepository.aggregateDailyPlaybackStats(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        includePerDayUsers = false,
                    )
                }
            val dimDeferred =
                async {
                    playbackHistoryRepository.aggregateDailyDimensionStats(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        includeLibraries = false,
                        includeClients = true,
                    )
                }
            val topDeferred =
                async {
                    playbackHistoryRepository.aggregateTopMediaStats(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        metric = sortMetric,
                        movieMetric = TopMediaSortMetric.PLAYS,
                        showMetric = sortMetric,
                        rankingStrategy = TopMediaRankingStrategy.WRAPPED,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val rewatchDeferred =
                async {
                    playbackHistoryRepository.aggregateMostRewatched(
                        serverId = serverId,
                        userIds = userIds,
                        fromMs = fromMs,
                        toMs = toMs,
                        metric = TopMediaSortMetric.PLAYS,
                        watchedThresholdPercent = watchedThresholdPercent,
                    )
                }
            val personalMoviePlaysDeferred =
                if (!userIds.isNullOrEmpty()) {
                    async {
                        playbackHistoryRepository.listPersonalMoviePlaysForHighlights(
                            serverId = serverId,
                            userIds = userIds,
                            fromMs = fromMs,
                            toMs = toMs,
                        )
                    }
                } else {
                    null
                }
            WrappedStatsQueryResults(
                daily = dailyDeferred.await(),
                dimensions = dimDeferred.await(),
                topMedia = topDeferred.await(),
                rewatched = rewatchDeferred.await(),
                personalMoviePlays = personalMoviePlaysDeferred?.await(),
            )
        }

    private fun rollingWindowDay(range: StatsRange): Long? = range.fromMs?.let { utcEpochDay(clock()) }

    private suspend fun loadLibrarySectionTitleResolver(serverId: String?): (String, String) -> String? {
        val sections =
            if (serverId != null) {
                libraryRepository?.findSectionsByServer(serverId)?.getOrNull()
            } else {
                libraryRepository?.findAllSections()?.getOrNull()
            }.orEmpty()
        if (sections.isEmpty()) return { _, _ -> null }
        val byServerAndKey = sections.associate { (it.serverId to it.sectionKey) to it.title }
        val uniqueTitleByKey =
            sections
                .groupBy { it.sectionKey }
                .mapNotNull { (key, list) ->
                    val distinctTitles = list.map { it.title }.distinct()
                    if (distinctTitles.size == 1) key to distinctTitles.first() else null
                }.toMap()
        return { sid, key -> byServerAndKey[sid to key] ?: uniqueTitleByKey[key] }
    }

    private suspend fun loadServersById(): Map<String, MediaServerRecord> =
        mediaServerRepository
            ?.findAll()
            ?.getOrNull()
            .orEmpty()
            .associateBy { it.id }

    private suspend fun resolveMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Map<Pair<String?, String>, Boolean> {
        if (keys.isEmpty()) return emptyMap()
        return libraryRepository?.findMediaAvailability(keys)?.getOrNull().orEmpty()
    }

    private fun normalizeOptionalId(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() }

    private suspend fun resolveUsers(userIds: List<String>): Either<MiruError, Map<String, UserRecord>> =
        either {
            if (userIds.isEmpty()) return@either emptyMap()
            val identities =
                ViewerIdentityResolver
                    .resolveMediaUserIdentities(
                        userRepository = userRepository,
                        authAccountRepository = authAccountRepository,
                        mediaUserIds = userIds,
                    ).bind()
            identities.mapNotNull { (uid, identity) ->
                identity.user?.let { user ->
                    val shown = user.withShownName(identity.displayName)
                    // Only users whose user page is hidden (unlinked & deactivated) carry userDeactivated=true.
                    uid to if (identity.accountId != null && shown.isDeactivated) shown.copy(deactivatedAtMs = null) else shown
                }
            }.toMap()
        }

    private fun validateHistoryQuery(params: HistoryQueryParams): Either<MiruError.ValidationError, ValidatedHistoryQuery> =
        either {
            val fieldErrors = linkedMapOf<String, String>()

            val page = parsePositiveInt(params.pageRaw, params.page, "page", fieldErrors)
            if ("page" !in fieldErrors && page < 1) {
                fieldErrors["page"] = "Must be >= 1"
            }

            val pageSize = parsePositiveInt(params.pageSizeRaw, params.pageSize, "pageSize", fieldErrors)
            if ("pageSize" !in fieldErrors && pageSize !in 1..MAX_PAGE_SIZE) {
                fieldErrors["pageSize"] = "Must be between 1 and $MAX_PAGE_SIZE"
            }

            val mediaType =
                params.mediaType?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.also {
                    if (it !in VALID_MEDIA_TYPES) {
                        fieldErrors["mediaType"] = "Must be one of: ${VALID_MEDIA_TYPES.joinToString(", ")}"
                    }
                }

            val decision =
                params.decision?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.also {
                    if (it !in VALID_DECISIONS) {
                        fieldErrors["decision"] = "Must be one of: ${VALID_DECISIONS.joinToString(", ")}"
                    }
                }

            val fromMs = parseInstantMs(params.from, "from", fieldErrors)
            val toMs = parseInstantMs(params.to, "to", fieldErrors)
            if (fromMs != null && toMs != null && fromMs > toMs) {
                fieldErrors["to"] = "Must be greater than or equal to 'from'"
            }

            val sortBy =
                params.sortBy?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    parseSortField(raw).also { parsed ->
                        if (parsed == null) {
                            fieldErrors["sortBy"] =
                                "Must be one of: stopped_at, started_at, watched_duration, completion_percent, title"
                        }
                    }
                } ?: HistorySortField.STOPPED_AT

            val sortDir =
                params.sortDir?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    parseSortDirection(raw).also { parsed ->
                        if (parsed == null) {
                            fieldErrors["sortDir"] = "Must be one of: asc, desc"
                        }
                    }
                } ?: HistorySortDirection.DESC

            val offsetLong =
                if ("page" !in fieldErrors && "pageSize" !in fieldErrors) {
                    (page.toLong() - 1L) * pageSize.toLong()
                } else {
                    0L
                }
            if (offsetLong > Int.MAX_VALUE) {
                fieldErrors["page"] = "Page offset exceeds supported range"
            }

            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError("Invalid history query parameters", fieldErrors)
            }

            ValidatedHistoryQuery(
                serverId = normalizeOptionalId(params.serverId),
                userId = params.userId?.trim()?.takeIf { it.isNotEmpty() },
                mediaType = mediaType,
                librarySectionKey = params.libraryId?.trim()?.takeIf { it.isNotEmpty() },
                streamDecision = decision,
                fromMs = fromMs,
                toMs = toMs,
                q = params.q?.trim()?.takeIf { it.isNotEmpty() },
                sortBy = sortBy,
                sortDir = sortDir,
                page = page,
                pageSize = pageSize,
                offset = offsetLong.toInt(),
            )
        }

    private suspend fun resolveScopedStatsUserIds(
        principal: MiruPrincipal,
        userId: String?,
    ): Either<MiruError, Set<String>?> =
        either {
            val trimmed = userId?.trim()?.takeIf { it.isNotEmpty() }
            if (trimmed != null) {
                ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmed).bind()
                ViewerIdentityResolver.resolveScopedFilterUserIds(authAccountRepository, trimmed).bind()
            } else if (principal.isAdmin()) {
                null
            } else {
                principal.linkedMediaUserIds
            }
        }

    private fun parseRange(
        rangeRaw: String?,
        defaultRange: String = "30d",
    ): Either<MiruError.ValidationError, StatsRange> =
        either {
            val normalized = rangeRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: defaultRange
            val nowMs = clock()
            val fromMs =
                when (normalized) {
                    "7d" -> nowMs - 7L * MILLIS_PER_DAY
                    "30d" -> nowMs - 30L * MILLIS_PER_DAY
                    "90d" -> nowMs - 90L * MILLIS_PER_DAY
                    "365d" -> nowMs - 365L * MILLIS_PER_DAY
                    "all" -> null
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid stats range",
                                fieldErrors = mapOf("range" to "Must be one of: 7d, 30d, 90d, 365d, all"),
                            ),
                        )
                }
            StatsRange(label = normalized, fromMs = fromMs)
        }

    private fun parseHeatmapRange(rangeRaw: String?): Either<MiruError.ValidationError, Pair<String, Int>> =
        either {
            val normalized = rangeRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: DEFAULT_HEATMAP_RANGE
            val days =
                HEATMAP_RANGE_DAYS[normalized]
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid heatmap range",
                            fieldErrors = mapOf("range" to "Must be one of: ${HEATMAP_RANGE_DAYS.keys.joinToString(", ")}"),
                        ),
                    )
            normalized to days
        }

    private fun parseMetric(metricRaw: String?): Either<MiruError.ValidationError, AnalyticsMetric> =
        either {
            val normalized = metricRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: AnalyticsMetric.PLAYS.code
            when (normalized) {
                AnalyticsMetric.PLAYS.code -> AnalyticsMetric.PLAYS
                AnalyticsMetric.DURATION.code -> AnalyticsMetric.DURATION
                else ->
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid analytics metric",
                            fieldErrors = mapOf("metric" to "Must be one of: plays, duration"),
                        ),
                    )
            }
        }

    private suspend fun resolveWrappedTimeZone(
        principal: MiruPrincipal,
        tzRaw: String?,
        viewerId: String?,
        resolvedViewerAccountId: String? = null,
    ): Either<MiruError, ZoneId?> =
        either {
            val explicit = parseTimeZone(tzRaw).bind()
            if (explicit != null) return@either explicit

            val isOwnPersonalWrapped =
                when {
                    viewerId == null -> !principal.isAdmin()
                    resolvedViewerAccountId != null -> resolvedViewerAccountId == principal.accountId
                    else -> viewerId == principal.accountId || viewerId in principal.linkedMediaUserIds
                }
            if (!isOwnPersonalWrapped || principal.authSource == AuthSource.DEV_BYPASS) {
                return@either null
            }

            val repo = userPreferencesRepository ?: return@either null
            val storedTz =
                repo
                    .findByAccountId(principal.accountId)
                    .bind()
                    ?.timeZone
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            storedTz?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        }

    private fun parseTimeZone(tzRaw: String?): Either<MiruError.ValidationError, ZoneId?> =
        either {
            val trimmed = tzRaw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
            runCatching { ZoneId.of(trimmed) }.getOrElse {
                raise(
                    MiruError.ValidationError(
                        message = "Invalid time zone",
                        fieldErrors = mapOf("tz" to "Must be a valid IANA time zone identifier (e.g. America/New_York, UTC)"),
                    ),
                )
            }
        }

    private fun parsePositiveInt(
        raw: String?,
        fallback: Int,
        field: String,
        fieldErrors: MutableMap<String, String>,
    ): Int {
        if (raw == null) return fallback
        val parsed = raw.trim().toIntOrNull()
        if (parsed == null) {
            fieldErrors[field] = "Must be an integer"
            return fallback
        }
        return parsed
    }

    private fun parseInstantMs(
        raw: String?,
        field: String,
        fieldErrors: MutableMap<String, String>,
    ): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrElse {
            fieldErrors[field] = "Must be a valid ISO-8601 timestamp"
            null
        }
    }

    private fun parseSortField(raw: String): HistorySortField? =
        when (raw.lowercase()) {
            "stopped_at", "stoppedat" -> HistorySortField.STOPPED_AT
            "started_at", "startedat" -> HistorySortField.STARTED_AT
            "watched_duration", "watchedduration" -> HistorySortField.WATCHED_DURATION
            "completion_percent", "completionpercent" -> HistorySortField.COMPLETION_PERCENT
            "title" -> HistorySortField.TITLE
            else -> null
        }

    private fun parseSortDirection(raw: String): HistorySortDirection? =
        when (raw.lowercase()) {
            "asc" -> HistorySortDirection.ASC
            "desc" -> HistorySortDirection.DESC
            else -> null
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
