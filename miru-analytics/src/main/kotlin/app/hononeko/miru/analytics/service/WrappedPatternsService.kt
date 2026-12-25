package app.hononeko.miru.analytics.service

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.patterns.CURRENT_DETECTOR_VERSION
import app.hononeko.miru.analytics.patterns.WrappedPatternCandidate
import app.hononeko.miru.analytics.patterns.WrappedPatternContext
import app.hononeko.miru.analytics.patterns.WrappedPatternEngine
import app.hononeko.miru.analytics.patterns.aggregateCompletedTitles
import app.hononeko.miru.analytics.patterns.resolvedMediaDedupeKey
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRecord
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.buildDirectMediaArtworkUrl
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.Month
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

private const val CURRENT_YEAR_SNAPSHOT_TTL_MS = 24L * 60L * 60L * 1_000L
private const val MAX_TIME_ZONE_OFFSET_MARGIN_MS = 14L * 60L * 60L * 1_000L

fun accountViewerScopeKey(accountId: String): String = "account:$accountId"

fun resolveViewerScopeKey(
    accountId: String?,
    scopedUserIds: Set<String>,
): String =
    if (!accountId.isNullOrBlank()) {
        accountViewerScopeKey(accountId)
    } else {
        "users:${scopedUserIds.sorted().joinToString(",")}"
    }

@Serializable
data class StoredWrappedPatternMediaRef(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val thumbPath: String? = null,
)

@Serializable
data class StoredWrappedPattern(
    val id: String,
    val kind: String,
    val family: String,
    val theme: String? = null,
    val eyebrow: String? = null,
    val surpriseScore: Double,
    val headline: String,
    val subtitle: String,
    val metricLabel: String,
    val mediaRef: StoredWrappedPatternMediaRef? = null,
    val dedupeKey: String? = null,
)

fun StoredWrappedPattern.resolvedDedupeKey(): String? =
    dedupeKey
        ?: mediaRef?.let { resolvedMediaDedupeKey(it.mediaType, it.title, it.year) }

fun StoredWrappedPattern.toDto(
    mediaAvailability: Map<Pair<String?, String>, Boolean>,
    resolvedTarget: ResolvedMediaTarget? = null,
): WrappedPattern =
    WrappedPattern(
        id = id,
        kind = kind,
        family = family,
        theme = theme,
        eyebrow = eyebrow,
        surpriseScore = surpriseScore,
        headline = headline,
        subtitle = subtitle,
        metricLabel = metricLabel,
        mediaRef =
            mediaRef?.let { ref ->
                val normalizedThumbPath = ref.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
                val effectiveServerId = ref.serverId.ifBlank { null }
                val lookupKey = effectiveServerId to ref.ratingKey
                val directThumbUrl = buildDirectMediaArtworkUrl(ref.ratingKey, "thumb", effectiveServerId)
                val builtThumbUrl = buildThumbUrl(ref.ratingKey, normalizedThumbPath, effectiveServerId)
                val thumbPointsElsewhere = builtThumbUrl != null && builtThumbUrl != directThumbUrl
                val (effectiveThumbUrl, effectiveThumbPath) =
                    when {
                        resolvedTarget != null -> {
                            val hasThumb = resolvedTarget.hasThumb || normalizedThumbPath != null
                            val url = if (hasThumb) directThumbUrl else null
                            val path = if (thumbPointsElsewhere) null else normalizedThumbPath
                            url to path
                        }
                        ref.mediaType.equals("show", ignoreCase = true) && thumbPointsElsewhere ->
                            directThumbUrl to null
                        else -> builtThumbUrl to normalizedThumbPath
                    }
                WrappedPatternMediaRef(
                    serverId = ref.serverId,
                    ratingKey = ref.ratingKey,
                    mediaType = ref.mediaType,
                    title = ref.title,
                    year = ref.year,
                    thumbUrl = effectiveThumbUrl,
                    thumbPath = effectiveThumbPath,
                    mediaAvailable = mediaAvailability[lookupKey],
                )
            },
    )

@Serializable
data class WrappedPatternsSnapshotPayload(
    val patterns: List<StoredWrappedPattern>,
)

/**
 * Computes, persists, caches, and refreshes Personal Wrapped Highlights & Patterns snapshots.
 *
 * Caching rules:
 * - Past years (`year < currentYear`) are frozen once computed when `detectorVersion == CURRENT_DETECTOR_VERSION`.
 * - Current year (`year == currentYear`) serves from snapshot while `nowMs - computedAtMs < 24h`,
 *   otherwise recomputes and upserts (lazy-materialize on first visit, plus nightly cron refresh).
 */
@Suppress("LongParameterList")
class WrappedPatternsService(
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val wrappedSnapshotRepository: WrappedSnapshotRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val userPreferencesRepository: UserPreferencesRepository? = null,
    private val libraryRepository: LibraryRepository? = null,
    private val patternEngine: WrappedPatternEngine = WrappedPatternEngine(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    private val readBulkhead: AnalyticsReadBulkhead? = null,
) {
    private data class FlightKey(
        val viewerScopeKey: String,
        val year: Int,
        val timeZoneId: String,
    )

    private val inFlight =
        ConcurrentHashMap<FlightKey, CompletableDeferred<Either<MiruError, List<StoredWrappedPattern>>>>()

    @Suppress("LongParameterList")
    suspend fun getOrComputePatterns(
        viewerScopeKey: String,
        userIds: Set<String>,
        year: Int,
        timeZone: ZoneId?,
        dailyBuckets: List<DailyUserRollupBucket> = emptyList(),
        forceRefresh: Boolean = false,
    ): Either<MiruError, List<StoredWrappedPattern>> =
        either {
            if (userIds.isEmpty()) return@either emptyList()
            val nowMs = clock()
            val effectiveZone = timeZone ?: ZoneOffset.UTC
            val currentYear = Instant.ofEpochMilli(nowMs).atZone(effectiveZone).year
            val (fromMs, toMs) = localYearBoundsMs(year, effectiveZone)
            val tzKey = timeZone?.id.orEmpty()

            if (!forceRefresh) {
                loadUsableSnapshot(viewerScopeKey, year, tzKey, currentYear, yearEndMs = toMs, nowMs = nowMs)
                    .bind()
                    ?.let { return@either it }
            }

            val flightKey = FlightKey(viewerScopeKey = viewerScopeKey, year = year, timeZoneId = tzKey)
            coalesceInFlight(flightKey) {
                if (!forceRefresh) {
                    val cached = loadUsableSnapshot(viewerScopeKey, year, tzKey, currentYear, yearEndMs = toMs, nowMs = nowMs)
                    when (cached) {
                        is Either.Left -> return@coalesceInFlight cached
                        is Either.Right -> cached.value?.let { return@coalesceInFlight Either.Right(it) }
                    }
                }
                val computeUncached: suspend () -> Either<MiruError, List<StoredWrappedPattern>> = {
                    computeAndPersistPatterns(
                        viewerScopeKey = viewerScopeKey,
                        userIds = userIds,
                        year = year,
                        timeZone = timeZone,
                        effectiveZone = effectiveZone,
                        fromMs = fromMs,
                        toMs = toMs,
                        tzKey = tzKey,
                        nowMs = nowMs,
                        dailyBuckets = dailyBuckets,
                    )
                }
                readBulkhead?.withPermit("wrapped_patterns", computeUncached) ?: computeUncached()
            }.bind()
        }

    @Suppress("LongParameterList")
    private suspend fun loadUsableSnapshot(
        viewerScopeKey: String,
        year: Int,
        tzKey: String,
        currentYear: Int,
        yearEndMs: Long,
        nowMs: Long,
    ): Either<MiruError, List<StoredWrappedPattern>?> =
        either {
            val repo = wrappedSnapshotRepository ?: return@either null
            val cached = repo.find(viewerScopeKey, year, tzKey).bind() ?: return@either null
            if (!isSnapshotUsable(cached, year, currentYear, yearEndMs = yearEndMs, nowMs = nowMs)) return@either null
            val decoded =
                Either
                    .catch {
                        MiruJson.decodeFromString<WrappedPatternsSnapshotPayload>(cached.payloadJson)
                    }.getOrNull()
                    ?: return@either null
            decoded.patterns
        }

    private suspend fun coalesceInFlight(
        flightKey: FlightKey,
        compute: suspend () -> Either<MiruError, List<StoredWrappedPattern>>,
    ): Either<MiruError, List<StoredWrappedPattern>> {
        while (true) {
            val pending = CompletableDeferred<Either<MiruError, List<StoredWrappedPattern>>>()
            val running = inFlight.putIfAbsent(flightKey, pending)
            if (running == null) {
                var outcome: Either<MiruError, List<StoredWrappedPattern>>? = null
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

    @Suppress("LongParameterList")
    private suspend fun computeAndPersistPatterns(
        viewerScopeKey: String,
        userIds: Set<String>,
        year: Int,
        timeZone: ZoneId?,
        effectiveZone: ZoneId,
        fromMs: Long,
        toMs: Long,
        tzKey: String,
        nowMs: Long,
        dailyBuckets: List<DailyUserRollupBucket>,
    ): Either<MiruError, List<StoredWrappedPattern>> =
        either {
            val plays = analyticsQueryRepository.listPersonalPlaysForPatterns(userIds, fromMs, toMs).bind()
            val priorSummary =
                if (plays.isNotEmpty()) {
                    val orderedPlays =
                        plays.sortedWith(compareBy<PersonalPatternPlayRow> { it.stoppedAtMs }.thenBy { it.startedAtMs })
                    val candidateMovieKeys =
                        aggregateCompletedTitles(
                            orderedPlays = orderedPlays.filter { it.mediaType.equals("movie", ignoreCase = true) },
                            isMovie = true,
                            watchedThresholdPercent = watchedThresholdPercent,
                        ).mapTo(HashSet()) { it.mediaKey }
                    val candidateShowKeys =
                        aggregateCompletedTitles(
                            orderedPlays = orderedPlays.filter { it.mediaType.equals("episode", ignoreCase = true) },
                            isMovie = false,
                            watchedThresholdPercent = watchedThresholdPercent,
                        ).mapTo(HashSet()) { it.mediaKey }
                    analyticsQueryRepository
                        .summarizePersonalPriorHistoryForPatterns(
                            userIds = userIds,
                            beforeMs = fromMs,
                            timeZone = effectiveZone,
                            candidateMovieKeys = candidateMovieKeys,
                            candidateShowKeys = candidateShowKeys,
                            includePriorGenresFromCache = libraryRepository != null,
                        ).bind()
                } else {
                    null
                }
            val priorPlays =
                if (plays.isNotEmpty() && priorSummary == null) {
                    analyticsQueryRepository.listPersonalPriorHistoryForPatterns(userIds, fromMs).bind()
                } else {
                    emptyList()
                }
            val candidateBuckets = WrappedPatternEngine.candidateBulkImportDayBuckets(plays)
            val bulkDays =
                if (candidateBuckets.isNotEmpty()) {
                    analyticsQueryRepository.findBulkImportedMovieDays(candidateBuckets).bind()
                } else {
                    emptySet()
                }

            val enrichedMetadata = loadEnrichedMetadataForPlays(libraryRepository, plays, priorPlays).bind()

            val referenceDate = Instant.ofEpochMilli(nowMs).atZone(effectiveZone).toLocalDate()
            val evaluated =
                patternEngine.evaluate(
                    WrappedPatternContext(
                        year = year,
                        timeZone = timeZone,
                        plays = plays,
                        priorPlays = priorPlays,
                        priorSummary = priorSummary,
                        dailyBuckets = dailyBuckets,
                        bulkImportedDays = bulkDays,
                        watchedThresholdPercent = watchedThresholdPercent,
                        enrichedMetadata = enrichedMetadata,
                        referenceDate = referenceDate,
                    ),
                )
            val stored = evaluated.map { it.toStored() }

            if (wrappedSnapshotRepository != null) {
                val payloadJson = MiruJson.encodeToString(WrappedPatternsSnapshotPayload(patterns = stored))
                val record =
                    WrappedSnapshotRecord(
                        viewerScopeKey = viewerScopeKey,
                        utcYear = year,
                        timeZoneId = tzKey,
                        detectorVersion = CURRENT_DETECTOR_VERSION,
                        payloadJson = payloadJson,
                        computedAtMs = nowMs,
                        sourcePlayCount = plays.size.toLong(),
                        sourceMaxStoppedAtMs = plays.maxOfOrNull { it.stoppedAtMs },
                    )
                withBackgroundWritePriority {
                    wrappedSnapshotRepository.upsert(record)
                }.bind()
            }
            stored
        }

    /**
     * Nightly job action: refreshes current-year Personal Wrapped snapshots for every account that has
     * linked media users with current-year plays, using each account's stored `user_preferences.time_zone`.
     */
    suspend fun refreshCurrentYearSnapshots(): Either<MiruError, String> =
        either {
            val accountRepo = authAccountRepository ?: return@either "No active accounts to refresh"
            val nowMs = clock()
            val utcZdt = Instant.ofEpochMilli(nowMs).atZone(ZoneOffset.UTC)
            val utcYear = utcZdt.year
            val utcToMs = localYearBoundsMs(utcYear, ZoneOffset.UTC).second
            // On Jan 1 UTC, western timezones (UTC-1..UTC-12) are still in utcYear - 1; include the full prior year
            // so accounts whose last play was earlier in utcYear - 1 are still discovered and refreshed.
            val discoveryStartYear =
                if (utcZdt.month == Month.JANUARY && utcZdt.dayOfMonth == 1) utcYear - 1 else utcYear
            val discoveryFromMs = localYearBoundsMs(discoveryStartYear, ZoneOffset.UTC).first - MAX_TIME_ZONE_OFFSET_MARGIN_MS
            val discoveryToMs = utcToMs + MAX_TIME_ZONE_OFFSET_MARGIN_MS

            val activeUserIds = analyticsQueryRepository.findActiveUserIdsInWindow(discoveryFromMs, discoveryToMs).bind()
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
                val accountYear = Instant.ofEpochMilli(nowMs).atZone(timeZone ?: ZoneOffset.UTC).year
                val scopeKey = accountViewerScopeKey(accountId)
                // Clear any browser-supplied ?tz= snapshots for this account's current year (preserving
                // frozen past-year snapshots) so Auto-timezone viewers don't keep serving stale variants.
                wrappedSnapshotRepository?.deleteByViewerScopeKeyAndYear(scopeKey, accountYear)?.bind()
                getOrComputePatterns(
                    viewerScopeKey = scopeKey,
                    userIds = linkedIds,
                    year = accountYear,
                    timeZone = timeZone,
                    forceRefresh = true,
                ).bind()
                refreshed++
            }
            val noun = if (refreshed == 1) "snapshot" else "snapshots"
            "Refreshed $refreshed personal wrapped $noun"
        }

    private fun isSnapshotUsable(
        snapshot: WrappedSnapshotRecord,
        year: Int,
        currentYear: Int,
        yearEndMs: Long,
        nowMs: Long,
    ): Boolean {
        if (snapshot.detectorVersion != CURRENT_DETECTOR_VERSION) return false
        if (year < currentYear) return snapshot.computedAtMs > yearEndMs
        return (nowMs - snapshot.computedAtMs) in 0L until CURRENT_YEAR_SNAPSHOT_TTL_MS
    }
}

internal fun WrappedPatternCandidate.toStored(): StoredWrappedPattern =
    StoredWrappedPattern(
        id = id,
        kind = kind,
        family = family.code,
        theme = theme?.code,
        eyebrow = eyebrow,
        surpriseScore = surpriseScore,
        headline = headline,
        subtitle = subtitle,
        metricLabel = metricLabel,
        mediaRef =
            mediaRef?.let { ref ->
                StoredWrappedPatternMediaRef(
                    serverId = ref.serverId,
                    ratingKey = ref.ratingKey,
                    mediaType = ref.mediaType,
                    title = ref.title,
                    year = ref.year,
                    thumbPath = ref.thumbPath?.trim()?.takeIf { it.isNotEmpty() },
                )
            },
        dedupeKey = dedupeKey,
    )
