package app.hononeko.miru.analytics.service

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.http.PersonalHighlightsResponse
import app.hononeko.miru.analytics.patterns.CURRENT_HIGHLIGHTS_DETECTOR_VERSION
import app.hononeko.miru.analytics.patterns.CalendarHighlightWindow
import app.hononeko.miru.analytics.patterns.TimelyHighlightsContext
import app.hononeko.miru.analytics.patterns.TimelyHighlightsEngine
import app.hononeko.miru.analytics.patterns.WrappedPatternEngine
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
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

private const val HIGHLIGHTS_SNAPSHOT_TTL_MS = 24L * 60L * 60L * 1_000L

@Serializable
internal data class PersonalHighlightsSnapshotPayload(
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
@Suppress("LongParameterList")
class PersonalHighlightsService(
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val snapshotRepository: PersonalHighlightsSnapshotRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val userPreferencesRepository: UserPreferencesRepository? = null,
    private val libraryRepository: LibraryRepository? = null,
    private val engine: TimelyHighlightsEngine = TimelyHighlightsEngine(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    private val readBulkhead: AnalyticsReadBulkhead? = null,
    private val analyticsTelemetry: AnalyticsQueryTelemetry? = null,
) {
    suspend fun getCurrentHighlights(
        principal: MiruPrincipal,
        tzRaw: String? = null,
    ): Either<MiruError, PersonalHighlightsResponse> {
        val runQuery: suspend () -> Either<MiruError, PersonalHighlightsResponse> = {
            getCurrentHighlightsInternal(principal, tzRaw)
        }
        return analyticsTelemetry?.measure("highlights", "current", runQuery) ?: runQuery()
    }

    private suspend fun getCurrentHighlightsInternal(
        principal: MiruPrincipal,
        tzRaw: String? = null,
    ): Either<MiruError, PersonalHighlightsResponse> =
        either {
            val timeZone = resolveTimeZone(principal, tzRaw).bind()
            val nowMs = clock()
            val effectiveZone = timeZone ?: ZoneOffset.UTC
            val today = Instant.ofEpochMilli(nowMs).atZone(effectiveZone).toLocalDate()
            val isYirSeason = isYearInReviewSeason(today)
            val yirYear = yearInReviewSpotlightYear(today)

            // Strictly personal: unlinked callers receive empty patterns until linked to a media user
            if (principal.linkedMediaUserIds.isEmpty()) {
                return@either PersonalHighlightsResponse(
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

            PersonalHighlightsResponse(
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
            val activeUserIds = analyticsQueryRepository.findActiveUserIdsInWindow(0L, nowMs).bind()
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
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                val timeZone = storedTz?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                val effectiveZone = timeZone ?: ZoneOffset.UTC
                val today = Instant.ofEpochMilli(nowMs).atZone(effectiveZone).toLocalDate()
                val scopeKey = accountViewerScopeKey(accountId)
                // Clear any browser-supplied ?tz= snapshots for this account so Auto-timezone viewers
                // don't keep serving stale cached snapshots after a nightly or manual refresh.
                snapshotRepository?.deleteByViewerScopeKey(scopeKey)?.bind()
                getOrComputePayload(
                    viewerScopeKey = scopeKey,
                    userIds = linkedIds,
                    timeZone = timeZone,
                    today = today,
                    nowMs = nowMs,
                    forceRefresh = true,
                ).bind()
                refreshed++
            }
            val noun = if (refreshed == 1) "snapshot" else "snapshots"
            "Refreshed $refreshed personal highlights $noun"
        }

    @Suppress("LongParameterList")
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

            if (!forceRefresh && snapshotRepository != null) {
                val cached = snapshotRepository.find(viewerScopeKey, windowKey, tzKey).bind()
                if (cached != null && isSnapshotUsable(cached, nowMs)) {
                    val decoded =
                        runCatching {
                            MiruJson.decodeFromString<PersonalHighlightsSnapshotPayload>(cached.payloadJson)
                        }.getOrNull()
                    if (decoded != null) {
                        return@either decoded to cached.computedAtMs
                    }
                }
            }

            val computeUncached: suspend () -> Either<MiruError, Pair<PersonalHighlightsSnapshotPayload, Long>> = {
                either {
                    val allPlays = analyticsQueryRepository.listPersonalPlaysForPatterns(userIds, 0L, nowMs).bind()
                    val candidateBuckets = WrappedPatternEngine.candidateBulkImportDayBuckets(allPlays)
                    val bulkDays =
                        if (candidateBuckets.isNotEmpty()) {
                            analyticsQueryRepository.findBulkImportedMovieDays(candidateBuckets).bind()
                        } else {
                            emptySet()
                        }

                    val enrichedMetadata = loadEnrichedMetadataForPlays(libraryRepository, allPlays).bind()

                    val evaluated =
                        engine.evaluatePools(
                            TimelyHighlightsContext(
                                today = today,
                                timeZone = timeZone,
                                hemisphere = hemisphere,
                                allPlays = allPlays,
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
                        snapshotRepository
                            .upsert(
                                PersonalHighlightsSnapshotRecord(
                                    viewerScopeKey = viewerScopeKey,
                                    windowKey = windowKey,
                                    timeZoneId = tzKey,
                                    detectorVersion = CURRENT_HIGHLIGHTS_DETECTOR_VERSION,
                                    payloadJson = payloadJson,
                                    computedAtMs = nowMs,
                                    sourcePlayCount = allPlays.size.toLong(),
                                    sourceMaxStoppedAtMs = allPlays.maxOfOrNull { it.stoppedAtMs },
                                ),
                            ).bind()
                    }

                    payload to nowMs
                }
            }
            (readBulkhead?.withPermit("highlights", computeUncached) ?: computeUncached()).bind()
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
