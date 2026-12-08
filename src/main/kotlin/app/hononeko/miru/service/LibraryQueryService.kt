package app.hononeko.miru.service

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.LibraryStorageRoiResponse
import app.hononeko.miru.http.SectionStorageRoiResponse
import app.hononeko.miru.http.SectionStorageRoiSummaryResponse
import app.hononeko.miru.http.StorageRoiQualityTierResponse
import app.hononeko.miru.http.normalizedDisplayName
import app.hononeko.miru.library.LibraryAggregates
import app.hononeko.miru.library.LibraryNormalizer
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import kotlin.math.round

fun interface LibrarySyncTrigger {
    suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
    ): Either<MiruError, LibrarySyncSummary>

    suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
        serverId: String?,
    ): Either<MiruError, LibrarySyncSummary> = triggerSync(deep = deep, sectionKey = sectionKey)
}

data class LibraryStatsResult(
    val section: LibrarySectionRecord,
    val aggregates: LibraryAggregates,
    val snapshots: List<LibrarySnapshotRecord>,
    val growth: List<LibraryGrowthDayRecord>,
)

data class LibraryRecentResult(
    val section: LibrarySectionRecord,
    val items: List<MediaItemCacheRecord>,
)

data class CrossLibraryRecentResult(
    val items: List<MediaItemCacheRecord>,
    val sectionsByKey: Map<Pair<String, String>, LibrarySectionRecord>,
)

data class SectionHygieneSummaryResult(
    val section: LibrarySectionRecord,
    val staleCount: Int,
    val reclaimableBytes: Long,
    val neverPlayedCount: Int,
)

data class LibraryHygieneSummaryResult(
    val unwatchedDays: Int,
    val totalStaleCount: Int,
    val totalReclaimableBytes: Long,
    val neverPlayedCount: Int,
    val sections: List<SectionHygieneSummaryResult>,
)

data class LibraryStaleResult(
    val section: LibrarySectionRecord,
    val unwatchedDays: Int,
    val sort: String,
    val report: StaleMediaReportRecord,
)

class LibraryQueryService(
    private val libraryRepository: LibraryRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val statsCache: StatsResultCache? = null,
    private val readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    private val analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
) {
    private val logger = LoggerFactory.getLogger(LibraryQueryService::class.java)

    suspend fun loadServersById(): Map<String, MediaServerRecord> =
        mediaServerRepository
            ?.findAll()
            ?.getOrNull()
            .orEmpty()
            .associateBy { it.id }

    suspend fun listLibraries(
        principal: MiruPrincipal,
        serverId: String? = null,
    ): Either<MiruError, List<LibrarySectionRecord>> =
        either {
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                return@either emptyList()
            }
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val sections =
                if (normalizedServerId != null) {
                    libraryRepository.findSectionsByServer(normalizedServerId).bind()
                } else {
                    libraryRepository.findAllSections().bind()
                }
            if (principal.isAdmin()) {
                sections
            } else {
                val access =
                    libraryRepository
                        .findAccessibleLibrariesForMediaUsers(principal.linkedMediaUserIds)
                        .bind()
                sections.filter { access.canAccess(it.serverId, it.sectionKey) }
            }
        }

    suspend fun getLibrarySection(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
    ): Either<MiruError, LibrarySectionRecord> =
        resolveAccessibleSection(
            principal = principal,
            sectionId = sectionId,
            serverId = serverId,
        )

    suspend fun getLibraryStats(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        limit: Int = DEFAULT_STATS_LIMIT,
    ): Either<MiruError, LibraryStatsResult> =
        either {
            validateStatsParams(fromMs = fromMs, toMs = toMs, limit = limit).bind()
            val section = resolveAccessibleSection(principal = principal, sectionId = sectionId, serverId = serverId).bind()

            val snapshots =
                libraryRepository
                    .findSnapshots(
                        serverId = section.serverId,
                        sectionKey = section.sectionKey,
                        limit = limit,
                        fromMs = fromMs,
                        toMs = toMs,
                    ).bind()

            val latestSnapshot =
                if (fromMs == null && toMs == null) {
                    snapshots.firstOrNull()
                } else {
                    libraryRepository
                        .findSnapshots(
                            serverId = section.serverId,
                            sectionKey = section.sectionKey,
                            limit = 1,
                        ).bind()
                        .firstOrNull()
                }

            val aggregates = decodeAggregates(latestSnapshot?.aggregatesJson, section.sectionKey)
            val newestGrowthFirst =
                libraryRepository
                    .findDailyGrowth(
                        serverId = section.serverId,
                        sectionKey = section.sectionKey,
                        limit = limit,
                        fromMs = fromMs,
                        toMs = toMs,
                    ).bind()

            LibraryStatsResult(
                section = section,
                aggregates = aggregates,
                snapshots = snapshots,
                growth = newestGrowthFirst.asReversed(),
            )
        }

    suspend fun getRecentlyAdded(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
        limit: Int = DEFAULT_RECENT_LIMIT,
    ): Either<MiruError, LibraryRecentResult> =
        either {
            ensure(limit in 1..MAX_RECENT_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid limit parameter",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_RECENT_LIMIT"),
                )
            }
            val section = resolveAccessibleSection(principal = principal, sectionId = sectionId, serverId = serverId).bind()
            val items =
                libraryRepository
                    .findRecentlyAdded(
                        serverId = section.serverId,
                        sectionKey = section.sectionKey,
                        limit = limit,
                    ).bind()

            LibraryRecentResult(
                section = section,
                items = items,
            )
        }

    suspend fun getRecentlyAddedAcrossLibraries(
        principal: MiruPrincipal,
        serverId: String? = null,
        limit: Int = DEFAULT_CROSS_LIBRARY_RECENT_LIMIT,
    ): Either<MiruError, CrossLibraryRecentResult> =
        either {
            ensure(limit in 1..MAX_RECENT_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid limit parameter",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_RECENT_LIMIT"),
                )
            }
            val sections = listLibraries(principal = principal, serverId = serverId).bind()
            if (sections.isEmpty()) {
                return@either CrossLibraryRecentResult(items = emptyList(), sectionsByKey = emptyMap())
            }
            val sectionsByKey = sections.associateBy { it.serverId to it.sectionKey }
            val items =
                libraryRepository
                    .findRecentlyAddedAcrossSections(
                        sections = sectionsByKey.keys,
                        limit = limit,
                    ).bind()
            CrossLibraryRecentResult(items = items, sectionsByKey = sectionsByKey)
        }

    /** Admin only: summarizes reclaimable/stale media across every matching library section. */
    suspend fun getHygieneSummary(
        principal: MiruPrincipal,
        serverId: String? = null,
        unwatchedDays: Int = DEFAULT_STALE_UNWATCHED_DAYS,
    ): Either<MiruError, LibraryHygieneSummaryResult> =
        either {
            principal.requireAdmin().bind()
            ensure(unwatchedDays in 0..MAX_STALE_UNWATCHED_DAYS) {
                MiruError.ValidationError(
                    message = "Invalid hygiene summary query parameters",
                    fieldErrors = mapOf("unwatchedDays" to "must be between 0 and $MAX_STALE_UNWATCHED_DAYS"),
                )
            }
            val sections = listLibraries(principal = principal, serverId = serverId).bind()
            if (sections.isEmpty()) {
                return@either LibraryHygieneSummaryResult(
                    unwatchedDays = unwatchedDays,
                    totalStaleCount = 0,
                    totalReclaimableBytes = 0L,
                    neverPlayedCount = 0,
                    sections = emptyList(),
                )
            }
            val sectionsByKey = sections.associateBy { it.serverId to it.sectionKey }
            val neverPlayedOnly = unwatchedDays == 0
            val cutoffMs = if (neverPlayedOnly) null else clock() - unwatchedDays.toLong() * MILLIS_PER_DAY
            val rawSummaries =
                libraryRepository
                    .summarizeStaleMediaBySection(
                        serverId = serverId,
                        unwatchedCutoffMs = cutoffMs,
                        neverPlayedOnly = neverPlayedOnly,
                    ).bind()
            val matched =
                rawSummaries.mapNotNull { summary ->
                    val section = sectionsByKey[summary.serverId to summary.sectionKey] ?: return@mapNotNull null
                    SectionHygieneSummaryResult(
                        section = section,
                        staleCount = summary.staleCount,
                        reclaimableBytes = summary.reclaimableBytes,
                        neverPlayedCount = summary.neverPlayedCount,
                    )
                }
            LibraryHygieneSummaryResult(
                unwatchedDays = unwatchedDays,
                totalStaleCount = matched.sumOf { it.staleCount },
                totalReclaimableBytes = matched.sumOf { it.reclaimableBytes },
                neverPlayedCount = matched.sumOf { it.neverPlayedCount },
                sections = matched,
            )
        }

    /** Admin only: the report covers every user's playback, not just the caller's. */
    suspend fun getStaleMedia(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
        unwatchedDays: Int = DEFAULT_STALE_UNWATCHED_DAYS,
        sortRaw: String? = null,
        limit: Int = DEFAULT_STALE_LIMIT,
        offset: Int = 0,
    ): Either<MiruError, LibraryStaleResult> =
        either {
            principal.requireAdmin().bind()
            val errors = linkedMapOf<String, String>()
            if (unwatchedDays !in 0..MAX_STALE_UNWATCHED_DAYS) {
                errors["unwatchedDays"] = "must be between 0 and $MAX_STALE_UNWATCHED_DAYS"
            }
            if (limit !in 1..MAX_STALE_LIMIT) {
                errors["limit"] = "must be between 1 and $MAX_STALE_LIMIT"
            }
            if (offset < 0) {
                errors["offset"] = "must be greater than or equal to 0"
            }
            val parsedSort = parseStaleSort(sortRaw)
            if (parsedSort == null) {
                errors["sort"] = "must be one of: size_desc, size_asc, age_desc, age_asc"
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid stale media query parameters",
                    fieldErrors = errors,
                )
            }
            val (sortLabel, sortMode) = parsedSort ?: ("size_desc" to StaleMediaSort.SIZE_DESC)
            val section = resolveAccessibleSection(principal = principal, sectionId = sectionId, serverId = serverId).bind()
            val neverPlayedOnly = unwatchedDays == 0
            val cutoffMs =
                if (neverPlayedOnly) {
                    null
                } else {
                    clock() - unwatchedDays.toLong() * MILLIS_PER_DAY
                }

            val report =
                libraryRepository
                    .findStaleMedia(
                        serverId = section.serverId,
                        sectionKey = section.sectionKey,
                        unwatchedCutoffMs = cutoffMs,
                        neverPlayedOnly = neverPlayedOnly,
                        sort = sortMode,
                        limit = limit,
                        offset = offset,
                    ).bind()

            LibraryStaleResult(
                section = section,
                unwatchedDays = unwatchedDays,
                sort = sortLabel,
                report = report,
            )
        }

    /** Admin only: computes Storage ROI across all matching library sections and video quality tiers. */
    suspend fun getStorageRoi(
        principal: MiruPrincipal,
        serverId: String? = null,
        rangeRaw: String? = null,
    ): Either<MiruError, LibraryStorageRoiResponse> =
        either {
            principal.requireAdmin().bind()
            val nowMs = clock()
            val parsedRange = parseStorageRoiRange(rangeRaw, nowMs).bind()
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            measureStorageRoi(parsedRange.label) {
                val cache = statsCache?.takeIf { it.enabled }
                if (cache == null) {
                    runGuardedStorageRoi { computeStorageRoi(principal, normalizedServerId, parsedRange) }
                } else {
                    val key = storageRoiCacheKey(cache.currentGeneration(), normalizedServerId, parsedRange, nowMs)
                    cache.getOrCompute(key, nowMs = nowMs) {
                        computeStorageRoi(principal, normalizedServerId, parsedRange)
                    }
                }
            }.bind()
        }

    /** Pre-encoded HTTP fast-path variant of [getStorageRoi]. */
    suspend fun getStorageRoiEncoded(
        principal: MiruPrincipal,
        serverId: String? = null,
        rangeRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<LibraryStorageRoiResponse>> =
        either {
            principal.requireAdmin().bind()
            val nowMs = clock()
            val parsedRange = parseStorageRoiRange(rangeRaw, nowMs).bind()
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            measureStorageRoi(parsedRange.label) {
                val cache = statsCache?.takeIf { it.enabled }
                if (cache == null) {
                    runGuardedStorageRoi { computeStorageRoi(principal, normalizedServerId, parsedRange) }
                        .map { StatsHttpResponse.Direct(it) }
                } else {
                    val key = storageRoiCacheKey(cache.currentGeneration(), normalizedServerId, parsedRange, nowMs)
                    cache.getOrComputeEncoded(key, nowMs = nowMs) {
                        computeStorageRoi(principal, normalizedServerId, parsedRange)
                    }
                }
            }.bind()
        }

    private fun storageRoiCacheKey(
        generation: Long,
        normalizedServerId: String?,
        parsedRange: StorageRoiRange,
        nowMs: Long,
    ): StatsCacheKey<LibraryStorageRoiResponse> =
        StatsCacheKey(
            generation = generation,
            endpoint = StatsCacheEndpoint.LibraryStorageRoi,
            serverId = normalizedServerId,
            scopedUserIds = null,
            viewerId = null,
            period = parsedRange.label,
            metric = AnalyticsMetric.DURATION,
            utcDay = if (parsedRange.fromMs == null) null else nowMs / MILLIS_PER_DAY,
        )

    /** Admin only: computes Storage ROI for a single library section (and video-only quality tiers). */
    suspend fun getSectionStorageRoi(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
        rangeRaw: String? = null,
    ): Either<MiruError, SectionStorageRoiResponse> =
        either {
            principal.requireAdmin().bind()
            val nowMs = clock()
            val parsedRange = parseStorageRoiRange(rangeRaw, nowMs).bind()
            val cache = statsCache?.takeIf { it.enabled }
            val generation = cache?.currentGeneration()
            val section = resolveAccessibleSection(principal = principal, sectionId = sectionId, serverId = serverId).bind()
            measureStorageRoi(parsedRange.label) {
                if (cache == null || generation == null) {
                    runGuardedStorageRoi { computeSectionStorageRoi(section, parsedRange) }
                } else {
                    val key = sectionStorageRoiCacheKey(generation, section, parsedRange, nowMs)
                    cache.getOrCompute(key, nowMs = nowMs) {
                        computeSectionStorageRoi(section, parsedRange)
                    }
                }
            }.bind()
        }

    /** Pre-encoded HTTP fast-path variant of [getSectionStorageRoi]. */
    suspend fun getSectionStorageRoiEncoded(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
        rangeRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<SectionStorageRoiResponse>> =
        either {
            principal.requireAdmin().bind()
            val nowMs = clock()
            val parsedRange = parseStorageRoiRange(rangeRaw, nowMs).bind()
            val cache = statsCache?.takeIf { it.enabled }
            val generation = cache?.currentGeneration()
            val section = resolveAccessibleSection(principal = principal, sectionId = sectionId, serverId = serverId).bind()
            measureStorageRoi(parsedRange.label) {
                if (cache == null || generation == null) {
                    runGuardedStorageRoi { computeSectionStorageRoi(section, parsedRange) }
                        .map { StatsHttpResponse.Direct(it) }
                } else {
                    val key = sectionStorageRoiCacheKey(generation, section, parsedRange, nowMs)
                    cache.getOrComputeEncoded(key, nowMs = nowMs) {
                        computeSectionStorageRoi(section, parsedRange)
                    }
                }
            }.bind()
        }

    private fun sectionStorageRoiCacheKey(
        generation: Long,
        section: LibrarySectionRecord,
        parsedRange: StorageRoiRange,
        nowMs: Long,
    ): StatsCacheKey<SectionStorageRoiResponse> =
        StatsCacheKey(
            generation = generation,
            endpoint = StatsCacheEndpoint.SectionStorageRoi,
            serverId = section.serverId,
            scopedUserIds = null,
            viewerId = null,
            period = parsedRange.label,
            metric = AnalyticsMetric.DURATION,
            utcDay = if (parsedRange.fromMs == null) null else nowMs / MILLIS_PER_DAY,
            variant = section.sectionKey,
        )

    private suspend fun <T> runGuardedStorageRoi(
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> = readBulkhead?.withPermit("storage_roi", compute) ?: compute()

    private suspend fun <T> measureStorageRoi(
        rangeLabel: String,
        block: suspend () -> T,
    ): T = analyticsTelemetry?.measure("storage_roi", rangeLabel, block) ?: block()

    private suspend fun computeStorageRoi(
        principal: MiruPrincipal,
        normalizedServerId: String?,
        range: StorageRoiRange,
    ): Either<MiruError, LibraryStorageRoiResponse> =
        either {
            val sections = listLibraries(principal = principal, serverId = normalizedServerId).bind()
            if (sections.isEmpty()) {
                return@either LibraryStorageRoiResponse(
                    range = range.label,
                    totalSizeBytes = 0L,
                    itemCount = 0,
                    watchDurationSec = 0L,
                    playCount = 0L,
                    watchHoursPerTiB = null,
                    activeSizeBytes = 0L,
                    archiveSizeBytes = 0L,
                    neverPlayedSizeBytes = 0L,
                    dormantSizeBytes = 0L,
                    activePercent = null,
                    archivePercent = null,
                    neverPlayedPercent = null,
                    sections = emptyList(),
                    qualityTiers = emptyList(),
                )
            }
            val buckets =
                libraryRepository
                    .summarizeStorageRoi(
                        serverId = normalizedServerId,
                        sectionKey = null,
                        fromMs = range.fromMs,
                    ).bind()
            val serversById = loadServersById()
            buildLibraryStorageRoiResponse(
                rangeLabel = range.label,
                sections = sections,
                buckets = buckets,
                serversById = serversById,
            )
        }

    private suspend fun computeSectionStorageRoi(
        section: LibrarySectionRecord,
        range: StorageRoiRange,
    ): Either<MiruError, SectionStorageRoiResponse> =
        either {
            val buckets =
                libraryRepository
                    .summarizeStorageRoi(
                        serverId = section.serverId,
                        sectionKey = section.sectionKey,
                        fromMs = range.fromMs,
                    ).bind()
            val server = loadServersById()[section.serverId]
            buildSectionStorageRoiResponse(
                rangeLabel = range.label,
                section = section,
                buckets = buckets,
                server = server,
            )
        }

    private fun parseStaleSort(sortRaw: String?): Pair<String, StaleMediaSort>? {
        val normalized = sortRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: "size_desc"
        return when (normalized) {
            "size_desc" -> "size_desc" to StaleMediaSort.SIZE_DESC
            "size_asc" -> "size_asc" to StaleMediaSort.SIZE_ASC
            "age_desc", "oldest", "added_asc" -> "age_desc" to StaleMediaSort.AGE_DESC
            "age_asc", "newest", "added_desc" -> "age_asc" to StaleMediaSort.AGE_ASC
            else -> null
        }
    }

    private suspend fun resolveAccessibleSection(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String?,
    ): Either<MiruError, LibrarySectionRecord> =
        either {
            val trimmedId = sectionId.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid library section id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                raise(MiruError.Forbidden("Access to library section '$trimmedId' is forbidden"))
            }

            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val access =
                if (principal.isAdmin()) {
                    null
                } else {
                    val resolved =
                        libraryRepository
                            .findAccessibleLibrariesForMediaUsers(principal.linkedMediaUserIds)
                            .bind()
                    val allowedOnTarget =
                        if (normalizedServerId != null) {
                            resolved.canAccess(normalizedServerId, trimmedId)
                        } else {
                            resolved.allLibrariesServerIds.isNotEmpty() ||
                                resolved.allowedSections.any { it.second == trimmedId }
                        }
                    ensure(allowedOnTarget) {
                        MiruError.Forbidden("Access to library section '$trimmedId' is forbidden")
                    }
                    resolved
                }

            val candidates =
                if (normalizedServerId != null) {
                    listOfNotNull(libraryRepository.findSection(normalizedServerId, trimmedId).bind())
                } else {
                    libraryRepository.findSectionsByKey(trimmedId).bind()
                }

            if (candidates.isEmpty()) {
                raise(MiruError.NotFound(resource = "Library section", id = trimmedId))
            }

            val visible =
                if (access == null) {
                    candidates
                } else {
                    val accessible = candidates.filter { access.canAccess(it.serverId, it.sectionKey) }
                    ensure(accessible.isNotEmpty()) {
                        MiruError.Forbidden("Access to library section '$trimmedId' is forbidden")
                    }
                    accessible
                }

            when (visible.size) {
                1 -> visible.first()
                else ->
                    raise(
                        MiruError.Conflict(
                            message = "Multiple media servers contain library section '$trimmedId'; specify serverId",
                        ),
                    )
            }
        }

    private fun validateStatsParams(
        fromMs: Long?,
        toMs: Long?,
        limit: Int,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            val errors = linkedMapOf<String, String>()
            if (fromMs != null && fromMs < 0L) {
                errors["from"] = "must be greater than or equal to 0"
            }
            if (toMs != null && toMs < 0L) {
                errors["to"] = "must be greater than or equal to 0"
            }
            if (fromMs != null && toMs != null && fromMs > toMs) {
                errors["from"] = "must be less than or equal to 'to'"
            }
            if (limit !in 1..MAX_STATS_LIMIT) {
                errors["limit"] = "must be between 1 and $MAX_STATS_LIMIT"
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid library stats query parameters",
                    fieldErrors = errors,
                )
            }
        }

    private fun decodeAggregates(
        rawJson: String?,
        sectionKey: String,
    ): LibraryAggregates {
        val text = rawJson?.takeIf { it.isNotBlank() } ?: return LibraryAggregates()
        return try {
            MiruJson.decodeFromString<LibraryAggregates>(text)
        } catch (e: SerializationException) {
            logger.warn("Failed to decode aggregates JSON for section '{}': {}", sectionKey, e.message)
            LibraryAggregates()
        } catch (e: IllegalArgumentException) {
            logger.warn("Malformed aggregates JSON for section '{}': {}", sectionKey, e.message)
            LibraryAggregates()
        }
    }

    companion object {
        const val DEFAULT_STATS_LIMIT = 90
        const val MAX_STATS_LIMIT = 365
        const val DEFAULT_RECENT_LIMIT = 25
        const val DEFAULT_CROSS_LIBRARY_RECENT_LIMIT = 12
        const val MAX_RECENT_LIMIT = 100
        const val DEFAULT_STALE_UNWATCHED_DAYS = 180
        const val MAX_STALE_UNWATCHED_DAYS = 36_500
        const val DEFAULT_STALE_LIMIT = 100
        const val MAX_STALE_LIMIT = 500
        const val DEFAULT_STORAGE_ROI_RANGE = "90d"
        private const val MILLIS_PER_DAY = 86_400_000L
    }
}

private data class StorageRoiRange(
    val label: String,
    val fromMs: Long?,
)

private class StorageRoiAccumulator {
    var itemCount: Int = 0
    var totalSizeBytes: Long = 0L
    var activeSizeBytes: Long = 0L
    var archiveSizeBytes: Long = 0L
    var neverPlayedSizeBytes: Long = 0L
    var dormantSizeBytes: Long = 0L
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    var videoTranscodePlayCount: Long = 0L
    var downscaledPlayCount: Long = 0L

    fun add(bucket: StorageRoiBucketRecord) {
        itemCount += bucket.itemCount
        totalSizeBytes += bucket.totalSizeBytes
        activeSizeBytes += bucket.activeSizeBytes
        archiveSizeBytes += bucket.archiveSizeBytes
        neverPlayedSizeBytes += bucket.neverPlayedSizeBytes
        dormantSizeBytes += bucket.dormantSizeBytes
        playCount += bucket.playCount
        watchDurationSec += bucket.watchDurationSec
        videoTranscodePlayCount += bucket.videoTranscodePlayCount
        downscaledPlayCount += bucket.downscaledPlayCount
    }
}

private const val ROI_MILLIS_PER_DAY = 86_400_000L
private const val ROI_DAYS_30 = 30L
private const val ROI_DAYS_90 = 90L
private const val ROI_DAYS_365 = 365L
private const val SECONDS_PER_HOUR = 3_600.0
private const val BYTES_PER_TIB = 1_099_511_627_776.0
private const val PERCENT_SCALE = 100.0
private const val ONE_DECIMAL_SCALE = 10.0
private const val TWO_DECIMAL_SCALE = 100.0
private val QUALITY_TIER_ORDER = listOf("4K", "1080p", "720p", "SD", "Unknown")
private val NON_VIDEO_SECTION_TYPES = setOf("artist", "photo")

private fun parseStorageRoiRange(
    rangeRaw: String?,
    nowMs: Long,
): Either<MiruError.ValidationError, StorageRoiRange> =
    either {
        val normalized =
            rangeRaw?.trim()?.takeIf { it.isNotEmpty() }?.lowercase() ?: LibraryQueryService.DEFAULT_STORAGE_ROI_RANGE
        val fromMs =
            when (normalized) {
                "30d" -> nowMs - ROI_DAYS_30 * ROI_MILLIS_PER_DAY
                "90d" -> nowMs - ROI_DAYS_90 * ROI_MILLIS_PER_DAY
                "365d" -> nowMs - ROI_DAYS_365 * ROI_MILLIS_PER_DAY
                "all" -> null
                else ->
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid storage ROI range",
                            fieldErrors = mapOf("range" to "must be one of: 30d, 90d, 365d, all"),
                        ),
                    )
            }
        StorageRoiRange(label = normalized, fromMs = fromMs)
    }

private fun isVideoSectionType(sectionType: String): Boolean = sectionType.trim().lowercase() !in NON_VIDEO_SECTION_TYPES

internal fun normalizeStorageRoiTier(raw: String?): String {
    val normalized = LibraryNormalizer.normalizeResolution(raw)
    if (normalized in QUALITY_TIER_ORDER) return normalized
    val lower = normalized.lowercase()
    return when {
        lower == "uhd" || lower.startsWith("4k") || lower.startsWith("2160") ||
            lower.startsWith("8k") || lower.startsWith("4320") -> "4K"
        lower.startsWith("1080") -> "1080p"
        lower.startsWith("720") -> "720p"
        lower == "sd" || lower.startsWith("576") || lower.startsWith("540") ||
            lower.startsWith("480") || lower.startsWith("360") || lower.startsWith("240") -> "SD"
        else -> "Unknown"
    }
}

private fun buildLibraryStorageRoiResponse(
    rangeLabel: String,
    sections: List<LibrarySectionRecord>,
    buckets: List<StorageRoiBucketRecord>,
    serversById: Map<String, MediaServerRecord>,
): LibraryStorageRoiResponse {
    val sectionsByKey = sections.associateBy { it.serverId to it.sectionKey }
    val perSection = linkedMapOf<Pair<String, String>, StorageRoiAccumulator>()
    val perTier = linkedMapOf<String, StorageRoiAccumulator>()
    val overall = StorageRoiAccumulator()

    for (bucket in buckets) {
        val key = bucket.serverId to bucket.sectionKey
        val section = sectionsByKey[key] ?: continue
        overall.add(bucket)
        perSection.getOrPut(key) { StorageRoiAccumulator() }.add(bucket)
        if (isVideoSectionType(section.sectionType)) {
            val tier = normalizeStorageRoiTier(bucket.videoResolution)
            perTier.getOrPut(tier) { StorageRoiAccumulator() }.add(bucket)
        }
    }

    val sectionResponses =
        sections
            .map { section ->
                val acc = perSection[section.serverId to section.sectionKey] ?: StorageRoiAccumulator()
                val server = serversById[section.serverId]
                SectionStorageRoiSummaryResponse(
                    serverId = section.serverId,
                    serverName = server?.name?.normalizedDisplayName(),
                    serverType = server?.serverType?.lowercase(),
                    sectionKey = section.sectionKey,
                    title = section.title,
                    sectionType = section.sectionType,
                    itemCount = acc.itemCount,
                    totalSizeBytes = acc.totalSizeBytes,
                    watchDurationSec = acc.watchDurationSec,
                    playCount = acc.playCount,
                    watchHoursPerTiB = computeWatchHoursPerTiB(acc.watchDurationSec, acc.totalSizeBytes),
                    activeSizeBytes = acc.activeSizeBytes,
                    archiveSizeBytes = acc.archiveSizeBytes,
                    neverPlayedSizeBytes = acc.neverPlayedSizeBytes,
                    dormantSizeBytes = acc.dormantSizeBytes,
                    activePercent = computeNullablePercent(acc.activeSizeBytes, acc.totalSizeBytes),
                    archivePercent = computeNullablePercent(acc.archiveSizeBytes, acc.totalSizeBytes),
                    neverPlayedPercent = computeNullablePercent(acc.neverPlayedSizeBytes, acc.totalSizeBytes),
                )
            }.sortedWith(
                compareByDescending<SectionStorageRoiSummaryResponse> { it.totalSizeBytes }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { it.title.lowercase() }
                    .thenBy { it.serverId }
                    .thenBy { it.sectionKey },
            )

    return LibraryStorageRoiResponse(
        range = rangeLabel,
        totalSizeBytes = overall.totalSizeBytes,
        itemCount = overall.itemCount,
        watchDurationSec = overall.watchDurationSec,
        playCount = overall.playCount,
        watchHoursPerTiB = computeWatchHoursPerTiB(overall.watchDurationSec, overall.totalSizeBytes),
        activeSizeBytes = overall.activeSizeBytes,
        archiveSizeBytes = overall.archiveSizeBytes,
        neverPlayedSizeBytes = overall.neverPlayedSizeBytes,
        dormantSizeBytes = overall.dormantSizeBytes,
        activePercent = computeNullablePercent(overall.activeSizeBytes, overall.totalSizeBytes),
        archivePercent = computeNullablePercent(overall.archiveSizeBytes, overall.totalSizeBytes),
        neverPlayedPercent = computeNullablePercent(overall.neverPlayedSizeBytes, overall.totalSizeBytes),
        sections = sectionResponses,
        qualityTiers = buildQualityTierResponses(perTier),
    )
}

private fun buildSectionStorageRoiResponse(
    rangeLabel: String,
    section: LibrarySectionRecord,
    buckets: List<StorageRoiBucketRecord>,
    server: MediaServerRecord?,
): SectionStorageRoiResponse {
    val total = StorageRoiAccumulator()
    val perTier = linkedMapOf<String, StorageRoiAccumulator>()
    val includeQualityTiers = isVideoSectionType(section.sectionType)

    for (bucket in buckets) {
        total.add(bucket)
        if (includeQualityTiers) {
            val tier = normalizeStorageRoiTier(bucket.videoResolution)
            perTier.getOrPut(tier) { StorageRoiAccumulator() }.add(bucket)
        }
    }

    return SectionStorageRoiResponse(
        range = rangeLabel,
        serverId = section.serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        sectionKey = section.sectionKey,
        title = section.title,
        sectionType = section.sectionType,
        itemCount = total.itemCount,
        totalSizeBytes = total.totalSizeBytes,
        watchDurationSec = total.watchDurationSec,
        playCount = total.playCount,
        watchHoursPerTiB = computeWatchHoursPerTiB(total.watchDurationSec, total.totalSizeBytes),
        activeSizeBytes = total.activeSizeBytes,
        archiveSizeBytes = total.archiveSizeBytes,
        neverPlayedSizeBytes = total.neverPlayedSizeBytes,
        dormantSizeBytes = total.dormantSizeBytes,
        activePercent = computeNullablePercent(total.activeSizeBytes, total.totalSizeBytes),
        archivePercent = computeNullablePercent(total.archiveSizeBytes, total.totalSizeBytes),
        neverPlayedPercent = computeNullablePercent(total.neverPlayedSizeBytes, total.totalSizeBytes),
        qualityTiers = if (includeQualityTiers) buildQualityTierResponses(perTier) else emptyList(),
    )
}

private fun buildQualityTierResponses(
    perTier: Map<String, StorageRoiAccumulator>,
): List<StorageRoiQualityTierResponse> {
    val totalTierSizeBytes = perTier.values.sumOf { it.totalSizeBytes }
    val totalTierWatchSec = perTier.values.sumOf { it.watchDurationSec }
    return QUALITY_TIER_ORDER.mapNotNull { tier ->
        val acc = perTier[tier] ?: return@mapNotNull null
        if (acc.itemCount <= 0 && acc.totalSizeBytes <= 0L) return@mapNotNull null
        val directVideoPlays = (acc.playCount - acc.videoTranscodePlayCount).coerceAtLeast(0L)
        StorageRoiQualityTierResponse(
            tier = tier,
            itemCount = acc.itemCount,
            sizeBytes = acc.totalSizeBytes,
            sizeSharePercent = computeSharePercent(acc.totalSizeBytes, totalTierSizeBytes),
            watchDurationSec = acc.watchDurationSec,
            watchSharePercent = computeSharePercent(acc.watchDurationSec, totalTierWatchSec),
            playCount = acc.playCount,
            watchHoursPerTiB = computeWatchHoursPerTiB(acc.watchDurationSec, acc.totalSizeBytes),
            activeSizeBytes = acc.activeSizeBytes,
            archiveSizeBytes = acc.archiveSizeBytes,
            neverPlayedSizeBytes = acc.neverPlayedSizeBytes,
            dormantSizeBytes = acc.dormantSizeBytes,
            activePercent = computeNullablePercent(acc.activeSizeBytes, acc.totalSizeBytes),
            archivePercent = computeNullablePercent(acc.archiveSizeBytes, acc.totalSizeBytes),
            neverPlayedPercent = computeNullablePercent(acc.neverPlayedSizeBytes, acc.totalSizeBytes),
            directVideoPlayCount = directVideoPlays,
            videoTranscodePlayCount = acc.videoTranscodePlayCount,
            downscaledPlayCount = acc.downscaledPlayCount,
            videoTranscodePercent = computeNullablePercent(acc.videoTranscodePlayCount, acc.playCount),
            downscaledPercent = computeNullablePercent(acc.downscaledPlayCount, acc.playCount),
        )
    }
}

private fun computeWatchHoursPerTiB(
    watchDurationSec: Long,
    sizeBytes: Long,
): Double? {
    if (sizeBytes <= 0L) return null
    val watchHours = watchDurationSec.toDouble() / SECONDS_PER_HOUR
    val tib = sizeBytes.toDouble() / BYTES_PER_TIB
    return round((watchHours / tib) * TWO_DECIMAL_SCALE) / TWO_DECIMAL_SCALE
}

private fun computeNullablePercent(
    part: Long,
    total: Long,
): Double? {
    if (total <= 0L) return null
    val raw = (part.toDouble() / total.toDouble()) * PERCENT_SCALE
    val clamped = raw.coerceIn(0.0, PERCENT_SCALE)
    return round(clamped * ONE_DECIMAL_SCALE) / ONE_DECIMAL_SCALE
}

private fun computeSharePercent(
    part: Long,
    total: Long,
): Double {
    if (total <= 0L || part <= 0L) return 0.0
    val raw = (part.toDouble() / total.toDouble()) * PERCENT_SCALE
    val clamped = raw.coerceIn(0.0, PERCENT_SCALE)
    return round(clamped * ONE_DECIMAL_SCALE) / ONE_DECIMAL_SCALE
}
