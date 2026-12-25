package app.hononeko.miru.analytics.service

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.patterns.CURRENT_HIGHLIGHTS_DETECTOR_VERSION
import app.hononeko.miru.analytics.patterns.CalendarHighlightWindow
import app.hononeko.miru.analytics.patterns.TimelyHighlightsContext
import app.hononeko.miru.analytics.patterns.TimelyHighlightsEngine
import app.hononeko.miru.analytics.patterns.WrappedPatternEngine
import app.hononeko.miru.analytics.patterns.aggregateCompletedTitles
import app.hononeko.miru.analytics.patterns.highlightsRotationSeed
import app.hononeko.miru.analytics.patterns.inferHemisphere
import app.hononeko.miru.analytics.patterns.isYearInReviewSeason
import app.hononeko.miru.analytics.patterns.resolveCalendarHighlightWindow
import app.hononeko.miru.analytics.patterns.selectStratifiedHighlights
import app.hononeko.miru.analytics.patterns.snapshotWindowKey
import app.hononeko.miru.analytics.patterns.yearInReviewSpotlightYear
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRecord
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

private const val HIGHLIGHTS_SNAPSHOT_TTL_MS = 24L * 60L * 60L * 1_000L
private const val EVERGREEN_LOOKBACK_MONTHS = 12L
private const val SEASONAL_LOOKBACK_YEARS = 5L
private const val LOOKBACK_MARGIN_DAYS = 1L
private const val RECENT_CANDIDATE_WINDOW_DAYS = 90L
internal const val DEFAULT_MAX_HIGHLIGHTS_PLAYS_LOADED = 25_000

@Serializable
data class PersonalHighlightsSnapshotPayload(
    val window: String,
    val title: String,
    val theme: String? = null,
    val patterns: List<StoredWrappedPattern> = emptyList(),
    val seasonalCandidates: List<StoredWrappedPattern> = emptyList(),
    val evergreenCandidates: List<StoredWrappedPattern> = emptyList(),
)

/**
 * Computes, caches (24h TTL snapshot in `personal_highlights_snapshots`), and refreshes
 * calendar-gated Timely Personal Highlights for the authenticated viewer.
 */
class PersonalHighlightsService(
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val snapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val userPreferencesRepository: UserPreferencesRepository? = null,
    private val libraryRepository: MediaGraphReadRepository? = null,
    private val engine: TimelyHighlightsEngine = TimelyHighlightsEngine(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    private val readBulkhead: AnalyticsReadBulkhead? = null,
    private val analyticsTelemetry: AnalyticsQueryTelemetry? = null,
    private val maxPlaysLoaded: Int = DEFAULT_MAX_HIGHLIGHTS_PLAYS_LOADED,
) {
    private data class FlightKey(
        val viewerScopeKey: String,
        val windowKey: String,
        val timeZoneId: String,
    )

    private val inFlight =
        ConcurrentHashMap<FlightKey, CompletableDeferred<Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>>>>()
    suspend fun getCurrentHighlights(
        principal: MiruPrincipal,
        tzRaw: String? = null,
    ): Either<MiruError, PersonalHighlights> {
        val runQuery: suspend () -> Either<MiruError, PersonalHighlights> = {
            getCurrentHighlightsInternal(principal, tzRaw)
        }
        return analyticsTelemetry?.measure("highlights", "current", runQuery) ?: runQuery()
    }

    private suspend fun getCurrentHighlightsInternal(
        principal: MiruPrincipal,
        tzRaw: String? = null,
    ): Either<MiruError, PersonalHighlights> =
        either {
            val timeZone = resolveTimeZone(principal, tzRaw).bind()
            val nowMs = clock()
            val effectiveZone = timeZone ?: ZoneOffset.UTC
            val today = Instant.ofEpochMilli(nowMs).atZone(effectiveZone).toLocalDate()
            val isYirSeason = isYearInReviewSeason(today)
            val yirYear = yearInReviewSpotlightYear(today)

            // Strictly personal: unlinked callers receive empty patterns until linked to a media user
            if (principal.linkedMediaUserIds.isEmpty()) {
                return@either PersonalHighlights(
                    window = CalendarHighlightWindow.EVERGREEN.key,
                    windowKey = snapshotWindowKey(today, CalendarHighlightWindow.EVERGREEN),
                    title = CalendarHighlightWindow.EVERGREEN.title,
                    theme = null,
                    isYearInReviewSeason = isYirSeason,
                    yearInReviewYear = yirYear,
                    patterns = emptyList(),
                    computedAtMs = nowMs,
                )
            }

            val hemisphere = inferHemisphere(timeZone)
            val activeWindow = resolveCalendarHighlightWindow(today, hemisphere)
            val activeWindowKey = snapshotWindowKey(today, activeWindow)
            val scopeKey = resolveViewerScopeKey(principal.accountId, principal.linkedMediaUserIds)
            val (payload, computedAtMs) =
                getOrComputePayload(
                    viewerScopeKey = scopeKey,
                    userIds = principal.linkedMediaUserIds,
                    timeZone = timeZone,
                    today = today,
                    nowMs = nowMs,
                    forceRefresh = false,
                ).bind()

            val rotationSeed =
                highlightsRotationSeed(
                    viewerScopeKey = scopeKey,
                    windowKey = activeWindowKey,
                    rotationBucket = today.toString(),
                )
            val selectedPatterns =
                selectSnapshotPatterns(
                    payload = payload,
                    maxCards = engine.maxCards,
                    rotationSeed = rotationSeed,
                )

            val resolvedPatterns =
                resolveStoredPatternTargets(selectedPatterns, libraryRepository, scopeServerId = null)
            val availabilityKeys = HashSet<Pair<String?, String>>()
            resolvedPatterns.forEach { resolved ->
                resolved.pattern.mediaRef?.let { ref ->
                    availabilityKeys += (ref.serverId.ifBlank { null }) to ref.ratingKey
                }
            }
            val mediaAvailability =
                if (availabilityKeys.isNotEmpty()) {
                    libraryRepository?.findMediaAvailability(availabilityKeys)?.getOrNull().orEmpty()
                } else {
                    emptyMap()
                }

            PersonalHighlights(
                window = payload.window,
                windowKey = activeWindowKey,
                title = payload.title,
                theme = payload.theme,
                isYearInReviewSeason = isYirSeason,
                yearInReviewYear = yirYear,
                patterns = resolvedPatterns.map { it.pattern.toDto(mediaAvailability, it.resolvedTarget) },
                computedAtMs = computedAtMs,
            )
        }

    /**
     * Nightly job action: refreshes Timely Personal Highlights snapshots for every account that has
     * linked media users with playback history, using each account's stored `user_preferences.time_zone`.
     */
    suspend fun refreshCurrentSnapshots(): Either<MiruError, String> =
        either {
            val accountRepo = authAccountRepository ?: return@either "No active accounts to refresh"
            val nowMs = clock()
            val discoveryFromMs =
                Instant
                    .ofEpochMilli(nowMs)
                    .atZone(ZoneOffset.UTC)
                    .minusYears(SEASONAL_LOOKBACK_YEARS)
                    .minusDays(LOOKBACK_MARGIN_DAYS)
                    .toInstant()
                    .toEpochMilli()
                    .coerceAtLeast(0L)
            val activeUserIds = analyticsQueryRepository.findActiveUserIdsInWindow(discoveryFromMs, nowMs).bind()
            if (activeUserIds.isEmpty()) {
                return@either "No active accounts to refresh"
            }

            val loginAccountIds =
                accountRepo
                    .findAll()
                    .bind()
                    .filterNot { it.isUnclaimed() }
                    .mapTo(HashSet()) { it.id }
            if (loginAccountIds.isEmpty()) {
                return@either "No active accounts to refresh"
            }

            val allLinks = accountRepo.findAllMediaUserLinks().bind()
            val usersByAccount = LinkedHashMap<String, MutableSet<String>>()
            for ((mediaUserId, accountId) in allLinks) {
                if (accountId in loginAccountIds) {
                    usersByAccount.getOrPut(accountId) { LinkedHashSet() } += mediaUserId
                }
            }

            val activeAccounts =
                usersByAccount.entries
                    .filter { (_, linkedIds) -> linkedIds.any { it in activeUserIds } }
                    .sortedBy { it.key }
            if (activeAccounts.isEmpty()) {
                return@either "No active accounts to refresh"
            }

            var refreshed = 0
            for ((accountId, linkedIds) in activeAccounts) {
                val storedTz =
                    userPreferencesRepository
                        ?.findByAccountId(accountId)
                        ?.bind()
                        ?.timeZone
                val timeZone = parseStoredIanaTimeZone(storedTz)
                val effectiveZone = timeZone ?: ZoneOffset.UTC
                val today = Instant.ofEpochMilli(nowMs).atZone(effectiveZone).toLocalDate()
                val scopeKey = accountViewerScopeKey(accountId)
                // Clear any browser-supplied ?tz= snapshots for this account so Auto-timezone viewers
                // don't keep serving stale cached snapshots after a nightly or manual refresh.
                snapshotRepository?.deleteByViewerScopeKey(scopeKey)?.map {}?.bind() ?: Unit
                getOrComputePayload(
                    viewerScopeKey = scopeKey,
                    userIds = linkedIds,
                    timeZone = timeZone,
                    today = today,
                    nowMs = nowMs,
                    forceRefresh = true,
                ).map {}.bind()
                refreshed++
            }
            val noun = if (refreshed == 1) "snapshot" else "snapshots"
            "Refreshed $refreshed personal highlights $noun"
        }

    internal suspend fun getOrComputePayload(
        viewerScopeKey: String,
        userIds: Set<String>,
        timeZone: ZoneId?,
        today: LocalDate,
        nowMs: Long,
        forceRefresh: Boolean,
    ): Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>> =
        either {
            val hemisphere = inferHemisphere(timeZone)
            val activeWindow = resolveCalendarHighlightWindow(today, hemisphere)
            val windowKey = snapshotWindowKey(today, activeWindow)
            val tzKey = timeZone?.id.orEmpty()

            if (!forceRefresh) {
                loadUsableSnapshot(viewerScopeKey, windowKey, tzKey, nowMs).bind()?.let { return@either it }
            }

            val flightKey = FlightKey(viewerScopeKey = viewerScopeKey, windowKey = windowKey, timeZoneId = tzKey)
            coalesceInFlight(flightKey) {
                if (!forceRefresh) {
                    val cached = loadUsableSnapshot(viewerScopeKey, windowKey, tzKey, nowMs)
                    when (cached) {
                        is Either.Left -> return@coalesceInFlight cached
                        is Either.Right -> cached.value?.let { return@coalesceInFlight Either.Right(it) }
                    }
                }
                val computeUncached: suspend () -> Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>> = {
                    computeAndPersistPayload(
                        viewerScopeKey = viewerScopeKey,
                        userIds = userIds,
                        timeZone = timeZone,
                        today = today,
                        nowMs = nowMs,
                        activeWindow = activeWindow,
                        windowKey = windowKey,
                        tzKey = tzKey,
                    )
                }
                readBulkhead?.withPermit("highlights", computeUncached) ?: computeUncached()
            }.bind()
        }

    private suspend fun loadUsableSnapshot(
        viewerScopeKey: String,
        windowKey: String,
        tzKey: String,
        nowMs: Long,
    ): Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>?> =
        either {
            val repo = snapshotRepository ?: return@either null
            val cached = repo.find(viewerScopeKey, windowKey, tzKey).bind() ?: return@either null
            if (!isSnapshotUsable(cached, nowMs)) return@either null
            val decoded =
                Either
                    .catch {
                        MiruJson.decodeFromString<PersonalHighlightsSnapshotPayload>(cached.payloadJson)
                    }.getOrNull()
                    ?: return@either null
            decoded to cached.computedAtMs
        }

    private suspend fun coalesceInFlight(
        flightKey: FlightKey,
        compute: suspend () -> Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>>,
    ): Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>> {
        while (true) {
            val pending = CompletableDeferred<Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>>>()
            val running = inFlight.putIfAbsent(flightKey, pending)
            if (running == null) {
                var outcome: Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>>? = null
                try {
                    val computed = compute()
                    outcome = computed
                    return computed
                } finally {
                    val finished = outcome
                    if (finished != null) pending.complete(finished) else pending.cancel()
                    inFlight.remove(flightKey, pending)
                }
            }
            val shared =
                try {
                    running.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            return shared
        }
    }

    private suspend fun computeAndPersistPayload(
        viewerScopeKey: String,
        userIds: Set<String>,
        timeZone: ZoneId?,
        today: LocalDate,
        nowMs: Long,
        activeWindow: CalendarHighlightWindow,
        windowKey: String,
        tzKey: String,
    ): Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>> =
        either {
            val effectiveZone = timeZone ?: ZoneOffset.UTC
            val hemisphere = inferHemisphere(timeZone)
            val lookbackFromMs = computeLookbackStartMs(today, effectiveZone, activeWindow)
            val boundedPlays =
                analyticsQueryRepository
                    .listPersonalPlaysForPatterns(
                        userIds = userIds,
                        fromMs = lookbackFromMs,
                        toMs = nowMs,
                        maxRows = maxPlaysLoaded,
                    ).bind()
            val priorSummary =
                loadPriorSummaryForHighlights(
                    userIds = userIds,
                    plays = boundedPlays,
                    lookbackFromMs = lookbackFromMs,
                    today = today,
                    effectiveZone = effectiveZone,
                ).bind()
            val candidateBuckets = WrappedPatternEngine.candidateBulkImportDayBuckets(boundedPlays)
            val bulkDays =
                if (candidateBuckets.isNotEmpty()) {
                    analyticsQueryRepository.findBulkImportedMovieDays(candidateBuckets).bind()
                } else {
                    emptySet()
                }
            val enrichedMetadata = loadEnrichedMetadataForPlays(libraryRepository, boundedPlays).bind()

            val evaluated =
                engine.evaluatePools(
                    TimelyHighlightsContext(
                        today = today,
                        timeZone = timeZone,
                        hemisphere = hemisphere,
                        allPlays = boundedPlays,
                        priorSummary = priorSummary,
                        bulkImportedDays = bulkDays,
                        watchedThresholdPercent = watchedThresholdPercent,
                        enrichedMetadata = enrichedMetadata,
                    ),
                )

            val payload =
                PersonalHighlightsSnapshotPayload(
                    window = evaluated.window.key,
                    title = evaluated.window.title,
                    theme = evaluated.window.theme?.code,
                    seasonalCandidates = evaluated.seasonalCandidates.map { it.toStored() },
                    evergreenCandidates = evaluated.evergreenCandidates.map { it.toStored() },
                )

            if (snapshotRepository != null) {
                val payloadJson = MiruJson.encodeToString(payload)
                val record =
                    PersonalHighlightsSnapshotRecord(
                        viewerScopeKey = viewerScopeKey,
                        windowKey = windowKey,
                        timeZoneId = tzKey,
                        detectorVersion = CURRENT_HIGHLIGHTS_DETECTOR_VERSION,
                        payloadJson = payloadJson,
                        computedAtMs = nowMs,
                        sourcePlayCount = boundedPlays.size.toLong(),
                        sourceMaxStoppedAtMs = boundedPlays.maxOfOrNull { it.stoppedAtMs },
                    )
                withBackgroundWritePriority {
                    snapshotRepository.upsert(record)
                }.map {}
                    .bind()
            }

            payload to nowMs
        }

    private fun computeLookbackStartMs(
        today: LocalDate,
        effectiveZone: ZoneId,
        activeWindow: CalendarHighlightWindow,
    ): Long {
        val anchorDate =
            if (activeWindow == CalendarHighlightWindow.EVERGREEN) {
                today.minusMonths(EVERGREEN_LOOKBACK_MONTHS).minusDays(LOOKBACK_MARGIN_DAYS)
            } else {
                today.minusYears(SEASONAL_LOOKBACK_YEARS).minusDays(LOOKBACK_MARGIN_DAYS)
            }
        return anchorDate.atStartOfDay(effectiveZone).toInstant().toEpochMilli().coerceAtLeast(0L)
    }

    private suspend fun loadPriorSummaryForHighlights(
        userIds: Set<String>,
        plays: List<PersonalPatternPlayRow>,
        lookbackFromMs: Long,
        today: LocalDate,
        effectiveZone: ZoneId,
    ): Either<MiruError, PriorHistoryPatternSummary?> =
        either {
            if (plays.isEmpty()) return@either null
            val truncated = plays.size >= maxPlaysLoaded
            val oldestPlay =
                if (truncated) {
                    plays.minWith(compareBy<PersonalPatternPlayRow> { it.stoppedAtMs }.thenBy { it.playId })
                } else {
                    null
                }
            val effectiveBeforeMs = oldestPlay?.stoppedAtMs ?: lookbackFromMs
            val effectiveBeforePlayId = oldestPlay?.playId?.takeIf { it.isNotEmpty() }
            if (effectiveBeforeMs < 0L || (effectiveBeforeMs == 0L && effectiveBeforePlayId == null)) {
                return@either null
            }

            val last90dStartMs =
                today
                    .minusDays(RECENT_CANDIDATE_WINDOW_DAYS - 1L)
                    .atStartOfDay(effectiveZone)
                    .toInstant()
                    .toEpochMilli()
            val recent90dOrdered =
                plays
                    .filter { it.stoppedAtMs >= last90dStartMs }
                    .sortedWith(compareBy<PersonalPatternPlayRow> { it.stoppedAtMs }.thenBy { it.startedAtMs })
            val candidateMovieKeys =
                aggregateCompletedTitles(
                    orderedPlays = recent90dOrdered.filter { it.mediaType.equals("movie", ignoreCase = true) },
                    isMovie = true,
                    watchedThresholdPercent = watchedThresholdPercent,
                ).mapTo(HashSet()) { it.mediaKey }
            val candidateShowKeys =
                aggregateCompletedTitles(
                    orderedPlays = recent90dOrdered.filter { it.mediaType.equals("episode", ignoreCase = true) },
                    isMovie = false,
                    watchedThresholdPercent = watchedThresholdPercent,
                ).mapTo(HashSet()) { it.mediaKey }

            analyticsQueryRepository
                .summarizePersonalPriorHistoryForPatterns(
                    userIds = userIds,
                    beforeMs = effectiveBeforeMs,
                    timeZone = effectiveZone,
                    candidateMovieKeys = candidateMovieKeys,
                    candidateShowKeys = candidateShowKeys,
                    includePriorGenresFromCache = false,
                    beforePlayId = effectiveBeforePlayId,
                ).bind()
        }

    private suspend fun resolveTimeZone(
        principal: MiruPrincipal,
        tzRaw: String?,
    ): Either<MiruError, ZoneId?> =
        either {
            val explicit = parseTimeZone(tzRaw).bind()
            if (explicit != null) return@either explicit
            val repo = userPreferencesRepository ?: return@either null
            val storedTz =
                repo
                    .findByAccountId(principal.accountId)
                    .bind()
                    ?.timeZone
            parseStoredIanaTimeZone(storedTz)
        }

    private fun isSnapshotUsable(
        snapshot: PersonalHighlightsSnapshotRecord,
        nowMs: Long,
    ): Boolean {
        if (snapshot.detectorVersion != CURRENT_HIGHLIGHTS_DETECTOR_VERSION) return false
        return (nowMs - snapshot.computedAtMs) in 0L until HIGHLIGHTS_SNAPSHOT_TTL_MS
    }

    private fun selectSnapshotPatterns(
        payload: PersonalHighlightsSnapshotPayload,
        maxCards: Int,
        rotationSeed: Long,
    ): List<StoredWrappedPattern> {
        val (seasonalPool, evergreenPool) =
            if (payload.seasonalCandidates.isNotEmpty() || payload.evergreenCandidates.isNotEmpty()) {
                payload.seasonalCandidates to payload.evergreenCandidates
            } else {
                payload.patterns.partition { it.theme != null }
            }
        return selectStratifiedHighlights(
            seasonalCandidates = seasonalPool,
            evergreenCandidates = evergreenPool,
            maxCards = maxCards,
            rotationSeed = rotationSeed,
            idOf = { it.id },
            familyOf = { it.family },
            scoreOf = { it.surpriseScore },
            dedupeKeyOf = { it.resolvedDedupeKey() },
        )
    }
}
