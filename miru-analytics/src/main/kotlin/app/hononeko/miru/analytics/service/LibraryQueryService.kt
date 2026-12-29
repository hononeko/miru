package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.CachedEncodedStatsExecutor
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.library.BundleStorageRoi
import app.hononeko.miru.library.LibraryAggregates
import app.hononeko.miru.library.LibraryNormalizer
import app.hononeko.miru.library.LibraryStorageRoi
import app.hononeko.miru.library.SectionStorageRoi
import app.hononeko.miru.library.SectionStorageRoiSummary
import app.hononeko.miru.library.StorageRoiQualityTier
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import kotlin.math.round
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.persistence.repository.resolveOptionalServerId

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
    val bundleIdByItemKey: Map<Pair<String, String>, String> = emptyMap(),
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
    val bundles: List<BundleHygieneSummaryResult> = emptyList(),
)

data class LibraryStaleResult(
    val section: LibrarySectionRecord,
    val unwatchedDays: Int,
    val sort: String,
    val report: StaleMediaReportRecord,
)

@Suppress("TooManyFunctions")
class LibraryQueryService(
    private val libraryCatalogRepository: LibraryCatalogRepository,
    private val libraryAccessRepository: LibraryAccessRepository,
    private val libraryAnalyticsRepository: LibraryAnalyticsRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val statsCache: StatsResultCache? = null,
    private val readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    private val analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    private val libraryBundleRepository: LibraryBundleRepository? = null,
    private val historyReadRepository: HistoryReadRepository? = null,
    private val sectionAccessChecker: MediaSectionAccessChecker? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
    constructor(
        libraryRepository: LibraryRepository,
        clock: () -> Long = System::currentTimeMillis,
        mediaServerRepository: MediaServerRepository? = null,
        statsCache: StatsResultCache? = null,
        readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
        analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
        libraryBundleRepository: LibraryBundleRepository? = null,
        historyReadRepository: HistoryReadRepository? = null,
        sectionAccessChecker: MediaSectionAccessChecker? = null,
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    ) : this(
        libraryCatalogRepository = libraryRepository,
        libraryAccessRepository = libraryRepository,
        libraryAnalyticsRepository = libraryRepository,
        clock = clock,
        mediaServerRepository = mediaServerRepository,
        statsCache = statsCache,
        readBulkhead = readBulkhead,
        analyticsTelemetry = analyticsTelemetry,
        libraryBundleRepository = libraryBundleRepository,
        historyReadRepository = historyReadRepository,
        sectionAccessChecker = sectionAccessChecker,
        featurePolicy = featurePolicy,
    )

    private val logger = LoggerFactory.getLogger(LibraryQueryService::class.java)
    private val statsExecutor =
        CachedEncodedStatsExecutor(
            statsCache = statsCache,
            readBulkhead = readBulkhead,
            analyticsTelemetry = analyticsTelemetry,
            clock = clock,
        )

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
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val sections =
                (
                    if (normalizedServerId != null) {
                        libraryCatalogRepository.findSectionsByServer(normalizedServerId).bind()
                    } else {
                        libraryCatalogRepository.findAllSections().bind()
                    }
                ).filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
            if (principal.isAdmin()) {
                sections
            } else {
                val access = resolveEffectiveAccess(principal.linkedMediaUserIds).bind()
                sections.filter { access.canAccess(it.serverId, it.sectionKey) }
            }
        }

    /**
     * Lists accessible library sections alongside active cross-server library bundles.
     *
     * Bundles are returned only when `serverId == null` and at least 2 member sections are active
     * and accessible to [principal]; degraded or single-server-scoped bundles transparently omit
     * the bundle entry while keeping remaining member sections standalone in `sections`.
     */
    suspend fun listLibrariesWithBundles(
        principal: MiruPrincipal,
        serverId: String? = null,
        includeStats: Boolean = false,
    ): Either<MiruError, LibraryListWithBundlesResult> =
        either {
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val sections = listLibraries(principal = principal, serverId = normalizedServerId).bind()
            val playStatsBySection =
                if (includeStats && sections.isNotEmpty()) {
                    loadLibraryPlayStats(principal = principal, serverId = normalizedServerId, sections = sections).bind()
                } else {
                    emptyMap()
                }
            val bundleRepo = libraryBundleRepository
            if (normalizedServerId != null || bundleRepo == null || sections.size < 2) {
                return@either LibraryListWithBundlesResult(
                    sections = sections,
                    bundles = emptyList(),
                    bundleIdBySection = emptyMap(),
                    playStatsBySection = playStatsBySection,
                )
            }
            val activeBundles = resolveActiveBundlesForSections(bundleRepo.findAll().bind(), sections)
            if (activeBundles.isEmpty()) {
                return@either LibraryListWithBundlesResult(
                    sections = sections,
                    bundles = emptyList(),
                    bundleIdBySection = emptyMap(),
                    playStatsBySection = playStatsBySection,
                )
            }
            val specs =
                activeBundles.map { Triple(it.bundle.id, it.bundle.sectionType, it.memberKeys) }
            val catalogById = libraryAnalyticsRepository.summarizeBundledCatalog(specs).bind()
            val serversById = loadServersById()
            val bundleSummaries =
                activeBundles.map { resolved ->
                    val base = buildBundleSummaryResult(resolved, catalogById[resolved.bundle.id], serversById)
                    if (includeStats) {
                        val memberStats = resolved.memberKeys.mapNotNull { playStatsBySection[it] }
                        val latest =
                            memberStats.maxByOrNull { it.lastPlayedAtMs ?: Long.MIN_VALUE }
                                ?.takeIf { it.lastPlayedAtMs != null }
                        base.copy(
                            playStats =
                                LibrarySectionPlayStats(
                                    totalPlays = memberStats.sumOf { it.totalPlays },
                                    totalWatchDurationSec = memberStats.sumOf { it.totalWatchDurationSec },
                                    lastPlayedAtMs = latest?.lastPlayedAtMs,
                                    lastPlayedTitle = latest?.lastPlayedTitle,
                                ),
                        )
                    } else {
                        base
                    }
                }
            val bundleIdBySection = LinkedHashMap<Pair<String, String>, String>()
            for (resolved in activeBundles) {
                for (member in resolved.activeSections) {
                    bundleIdBySection[member.serverId to member.sectionKey] = resolved.bundle.id
                }
            }
            LibraryListWithBundlesResult(
                sections = sections,
                bundles = bundleSummaries,
                bundleIdBySection = bundleIdBySection,
                playStatsBySection = playStatsBySection,
            )
        }

    private suspend fun loadLibraryPlayStats(
        principal: MiruPrincipal,
        serverId: String?,
        sections: List<LibrarySectionRecord>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, LibrarySectionPlayStats>> {
        val repo = historyReadRepository
            ?: return Either.Right(sections.associate { (it.serverId to it.sectionKey) to LibrarySectionPlayStats(0L, 0L) })
        val tenantScope = principal.tenantScope()
        return repo.summarizeByLibrarySections(tenantScope = tenantScope, serverId = serverId).map { raw ->
            sections.associate { section ->
                val key = section.serverId to section.sectionKey
                val summary = raw[key]
                val title =
                    summary
                        ?.let {
                            listOfNotNull(
                                it.lastGrandparentTitle?.trim()?.takeIf { gp -> gp.isNotEmpty() },
                                it.lastTitle.trim().takeIf { t -> t.isNotEmpty() },
                            ).joinToString(" - ")
                                .takeIf { combined -> combined.isNotEmpty() }
                        }
                key to
                    LibrarySectionPlayStats(
                        totalPlays = summary?.plays ?: 0L,
                        totalWatchDurationSec = summary?.durationSec ?: 0L,
                        lastPlayedAtMs = summary?.lastStartedAtMs,
                        lastPlayedTitle = title,
                    )
            }
        }
    }

    suspend fun getBundleDetail(
        principal: MiruPrincipal,
        bundleId: String,
    ): Either<MiruError, LibraryBundleDetailResult> =
        either {
            val resolved = resolveAccessibleActiveBundle(principal, bundleId).bind()
            val specs = listOf(Triple(resolved.bundle.id, resolved.bundle.sectionType, resolved.memberKeys))
            val catalog = libraryAnalyticsRepository.summarizeBundledCatalog(specs).bind()[resolved.bundle.id]
            val serversById = loadServersById()
            LibraryBundleDetailResult(
                summary = buildBundleSummaryResult(resolved, catalog, serversById),
                memberSections = resolved.activeSections,
            )
        }

    suspend fun getBundleRecent(
        principal: MiruPrincipal,
        bundleId: String,
        limit: Int = DEFAULT_RECENT_LIMIT,
    ): Either<MiruError, BundleRecentResult> =
        either {
            ensure(limit in 1..MAX_RECENT_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid limit parameter",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_RECENT_LIMIT"),
                )
            }
            val resolved = resolveAccessibleActiveBundle(principal, bundleId).bind()
            val items =
                libraryAnalyticsRepository
                    .findBundledRecentlyAdded(
                        standaloneSections = emptySet(),
                        bundleMembersByBundleId = mapOf(resolved.bundle.id to resolved.memberKeys),
                        limit = limit,
                    ).bind()
            BundleRecentResult(
                bundleId = resolved.bundle.id,
                items = items,
                sectionsByKey = resolved.activeSections.associateBy { it.serverId to it.sectionKey },
            )
        }

    /** Admin only: computes Storage ROI + per-server watch contribution for a single active bundle. */
    suspend fun getBundleStorageRoiEncoded(
        principal: MiruPrincipal,
        bundleId: String,
        rangeRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<BundleStorageRoi>> =
        either {
            principal.requireAdmin().bind()
            val nowMs = clock()
            val parsedRange = parseStorageRoiRange(rangeRaw, nowMs).bind()
            val resolved = resolveAccessibleActiveBundle(principal, bundleId).bind()
            statsExecutor
                .executeDirectEncoded(
                    endpoint = "storage_roi",
                    rangeLabel = parsedRange.label,
                    nowMs = nowMs,
                    buildKey = { generation ->
                        StatsCacheKey(
                            generation = generation,
                            endpoint = StatsCacheEndpoint.BundleStorageRoi,
                            serverId = null,
                            scopedUserIds = null,
                            viewerId = null,
                            period = parsedRange.label,
                            metric = AnalyticsMetric.DURATION,
                            utcDay = if (parsedRange.fromMs == null) null else nowMs / MILLIS_PER_DAY,
                            variant = resolved.bundle.id,
                        )
                    },
                    compute = { computeBundleStorageRoi(resolved, parsedRange) },
                ).bind()
        }

    /** Admin only: deduplicated stale media report across all active member servers of a bundle. */
    suspend fun getBundleStaleMedia(
        principal: MiruPrincipal,
        bundleId: String,
        unwatchedDays: Int = DEFAULT_STALE_UNWATCHED_DAYS,
        sortRaw: String? = null,
        limit: Int = DEFAULT_STALE_LIMIT,
        offset: Int = 0,
    ): Either<MiruError, BundleStaleResult> =
        either {
            principal.requireAdmin().bind()
            val (sortLabel, sortMode) = validateStaleParams(unwatchedDays, sortRaw, limit, offset).bind()
            val resolved = resolveAccessibleActiveBundle(principal, bundleId).bind()
            val neverPlayedOnly = unwatchedDays == 0
            val cutoffMs = if (neverPlayedOnly) null else clock() - unwatchedDays.toLong() * MILLIS_PER_DAY
            val report =
                libraryAnalyticsRepository
                    .findBundledStaleMedia(
                        members = resolved.memberKeys,
                        unwatchedCutoffMs = cutoffMs,
                        neverPlayedOnly = neverPlayedOnly,
                        sort = sortMode,
                        limit = limit,
                        offset = offset,
                    ).bind()
            BundleStaleResult(
                bundleId = resolved.bundle.id,
                name = resolved.bundle.name,
                unwatchedDays = unwatchedDays,
                sort = sortLabel,
                report = report,
            )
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
                libraryCatalogRepository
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
                    libraryCatalogRepository
                        .findSnapshots(
                            serverId = section.serverId,
                            sectionKey = section.sectionKey,
                            limit = 1,
                        ).bind()
                        .firstOrNull()
                }

            val aggregates = decodeAggregates(latestSnapshot?.aggregatesJson, section.sectionKey)
            val newestGrowthFirst =
                libraryAnalyticsRepository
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
                libraryAnalyticsRepository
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
        bundled: Boolean = true,
    ): Either<MiruError, CrossLibraryRecentResult> =
        either {
            ensure(limit in 1..MAX_RECENT_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid limit parameter",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_RECENT_LIMIT"),
                )
            }
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val sections = listLibraries(principal = principal, serverId = normalizedServerId).bind()
            if (sections.isEmpty()) {
                return@either CrossLibraryRecentResult(items = emptyList(), sectionsByKey = emptyMap())
            }
            val sectionsByKey = sections.associateBy { it.serverId to it.sectionKey }
            val bundleRepo = libraryBundleRepository
            val activeBundles =
                if (bundled && normalizedServerId == null && bundleRepo != null) {
                    resolveActiveBundlesForSections(bundleRepo.findAll().bind(), sections)
                } else {
                    emptyList()
                }
            if (activeBundles.isNotEmpty()) {
                val bundleMembersById = activeBundles.associate { it.bundle.id to it.memberKeys }
                val bundledKeys = bundleMembersById.values.flatten().toSet()
                val standaloneKeys = sectionsByKey.keys - bundledKeys
                val recent =
                    libraryAnalyticsRepository
                        .findBundledRecentlyAdded(
                            standaloneSections = standaloneKeys,
                            bundleMembersByBundleId = bundleMembersById,
                            limit = limit,
                            includeHoldingServers = false,
                        ).bind()
                val bundleIdByItemKey =
                    recent
                        .mapNotNull { row -> row.bundleId?.let { (row.item.serverId to row.item.ratingKey) to it } }
                        .toMap()
                return@either CrossLibraryRecentResult(
                    items = recent.map { it.item },
                    sectionsByKey = sectionsByKey,
                    bundleIdByItemKey = bundleIdByItemKey,
                )
            }
            val items =
                libraryAnalyticsRepository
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
        bundled: Boolean = true,
    ): Either<MiruError, LibraryHygieneSummaryResult> =
        either {
            principal.requireAdmin().bind()
            ensure(unwatchedDays in 0..MAX_STALE_UNWATCHED_DAYS) {
                MiruError.ValidationError(
                    message = "Invalid hygiene summary query parameters",
                    fieldErrors = mapOf("unwatchedDays" to "must be between 0 and $MAX_STALE_UNWATCHED_DAYS"),
                )
            }
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val sections = listLibraries(principal = principal, serverId = normalizedServerId).bind()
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
                libraryAnalyticsRepository
                    .summarizeStaleMediaBySection(
                        serverId = normalizedServerId,
                        unwatchedCutoffMs = cutoffMs,
                        neverPlayedOnly = neverPlayedOnly,
                    ).bind()

            val bundleRepo = libraryBundleRepository
            val activeBundles =
                if (bundled && normalizedServerId == null && bundleRepo != null) {
                    resolveActiveBundlesForSections(bundleRepo.findAll().bind(), sections)
                } else {
                    emptyList()
                }
            val bundledKeys = activeBundles.flatMap { it.memberKeys }.toSet()

            val matched =
                rawSummaries.mapNotNull { summary ->
                    val key = summary.serverId to summary.sectionKey
                    if (key in bundledKeys) return@mapNotNull null
                    val section = sectionsByKey[key] ?: return@mapNotNull null
                    SectionHygieneSummaryResult(
                        section = section,
                        staleCount = summary.staleCount,
                        reclaimableBytes = summary.reclaimableBytes,
                        neverPlayedCount = summary.neverPlayedCount,
                    )
                }
            val bundleResults =
                if (activeBundles.isNotEmpty()) {
                    val bundleMembers = activeBundles.associate { it.bundle.id to it.memberKeys }
                    val staleByBundle =
                        libraryAnalyticsRepository
                            .summarizeBundledStaleMedia(bundleMembers, cutoffMs, neverPlayedOnly)
                            .bind()
                    val catalogByBundle =
                        libraryAnalyticsRepository
                            .summarizeBundledCatalog(
                                activeBundles.map { Triple(it.bundle.id, it.bundle.sectionType, it.memberKeys) },
                            ).bind()
                    val serversById = loadServersById()
                    activeBundles.map { resolved ->
                        val stats = staleByBundle[resolved.bundle.id]
                        BundleHygieneSummaryResult(
                            bundleId = resolved.bundle.id,
                            name = resolved.bundle.name,
                            sectionType = resolved.bundle.sectionType,
                            members = toBundleMemberRefs(resolved.activeSections, serversById),
                            staleCount = stats?.staleCount ?: 0,
                            reclaimableBytes = stats?.reclaimableBytes ?: 0L,
                            neverPlayedCount = stats?.neverPlayedCount ?: 0,
                            totalSizeBytes = catalogByBundle[resolved.bundle.id]?.totalSizeBytes ?: 0L,
                        )
                    }
                } else {
                    emptyList()
                }
            LibraryHygieneSummaryResult(
                unwatchedDays = unwatchedDays,
                totalStaleCount = matched.sumOf { it.staleCount } + bundleResults.sumOf { it.staleCount },
                totalReclaimableBytes = matched.sumOf { it.reclaimableBytes } + bundleResults.sumOf { it.reclaimableBytes },
                neverPlayedCount = matched.sumOf { it.neverPlayedCount } + bundleResults.sumOf { it.neverPlayedCount },
                sections = matched,
                bundles = bundleResults,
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
                libraryAnalyticsRepository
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
        bundled: Boolean = true,
    ): Either<MiruError, LibraryStorageRoi> =
        either {
            val req = prepareStorageRoiRequest(principal, serverId, rangeRaw, bundled).bind()
            statsExecutor
                .executeDirect(
                    endpoint = "storage_roi",
                    rangeLabel = req.range.label,
                    nowMs = req.nowMs,
                    buildKey = { gen -> storageRoiCacheKey(gen, req.serverId, req.range, req.nowMs, req.useBundled) },
                    compute = { computeStorageRoi(principal, req.serverId, req.range, req.useBundled) },
                ).bind()
        }

    /** Pre-encoded HTTP fast-path variant of [getStorageRoi]. */
    suspend fun getStorageRoiEncoded(
        principal: MiruPrincipal,
        serverId: String? = null,
        rangeRaw: String? = null,
        bundled: Boolean = true,
    ): Either<MiruError, StatsHttpResponse<LibraryStorageRoi>> =
        either {
            val req = prepareStorageRoiRequest(principal, serverId, rangeRaw, bundled).bind()
            statsExecutor
                .executeDirectEncoded(
                    endpoint = "storage_roi",
                    rangeLabel = req.range.label,
                    nowMs = req.nowMs,
                    buildKey = { gen -> storageRoiCacheKey(gen, req.serverId, req.range, req.nowMs, req.useBundled) },
                    compute = { computeStorageRoi(principal, req.serverId, req.range, req.useBundled) },
                ).bind()
        }

    private data class PreparedStorageRoiRequest(
        val nowMs: Long,
        val range: StorageRoiRange,
        val serverId: String?,
        val useBundled: Boolean,
    )

    private suspend fun prepareStorageRoiRequest(
        principal: MiruPrincipal,
        serverId: String?,
        rangeRaw: String?,
        bundled: Boolean,
    ): Either<MiruError, PreparedStorageRoiRequest> =
        either {
            principal.requireAdmin().bind()
            val nowMs = clock()
            val parsedRange = parseStorageRoiRange(rangeRaw, nowMs).bind()
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            PreparedStorageRoiRequest(
                nowMs = nowMs,
                range = parsedRange,
                serverId = normalizedServerId,
                useBundled = bundled && normalizedServerId == null,
            )
        }

    private fun storageRoiCacheKey(
        generation: Long,
        normalizedServerId: String?,
        parsedRange: StorageRoiRange,
        nowMs: Long,
        useBundled: Boolean,
    ): StatsCacheKey<LibraryStorageRoi> =
        StatsCacheKey(
            generation = generation,
            endpoint = StatsCacheEndpoint.LibraryStorageRoi,
            serverId = normalizedServerId,
            scopedUserIds = null,
            viewerId = null,
            period = parsedRange.label,
            metric = AnalyticsMetric.DURATION,
            utcDay = if (parsedRange.fromMs == null) null else nowMs / MILLIS_PER_DAY,
            variant = if (useBundled) "bundled" else "unbundled",
        )

    /** Admin only: computes Storage ROI for a single library section (and video-only quality tiers). */
    suspend fun getSectionStorageRoi(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
        rangeRaw: String? = null,
    ): Either<MiruError, SectionStorageRoi> =
        either {
            val req = prepareSectionStorageRoiRequest(principal, sectionId, serverId, rangeRaw).bind()
            statsExecutor
                .executeDirect(
                    endpoint = "storage_roi",
                    rangeLabel = req.range.label,
                    nowMs = req.nowMs,
                    buildKey = { gen -> sectionStorageRoiCacheKey(gen, req.section, req.range, req.nowMs) },
                    compute = { computeSectionStorageRoi(req.section, req.range) },
                ).bind()
        }

    /** Pre-encoded HTTP fast-path variant of [getSectionStorageRoi]. */
    suspend fun getSectionStorageRoiEncoded(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String? = null,
        rangeRaw: String? = null,
    ): Either<MiruError, StatsHttpResponse<SectionStorageRoi>> =
        either {
            val req = prepareSectionStorageRoiRequest(principal, sectionId, serverId, rangeRaw).bind()
            statsExecutor
                .executeDirectEncoded(
                    endpoint = "storage_roi",
                    rangeLabel = req.range.label,
                    nowMs = req.nowMs,
                    buildKey = { gen -> sectionStorageRoiCacheKey(gen, req.section, req.range, req.nowMs) },
                    compute = { computeSectionStorageRoi(req.section, req.range) },
                ).bind()
        }

    private data class PreparedSectionStorageRoiRequest(
        val nowMs: Long,
        val range: StorageRoiRange,
        val section: LibrarySectionRecord,
    )

    private suspend fun prepareSectionStorageRoiRequest(
        principal: MiruPrincipal,
        sectionId: String,
        serverId: String?,
        rangeRaw: String?,
    ): Either<MiruError, PreparedSectionStorageRoiRequest> =
        either {
            principal.requireAdmin().bind()
            val nowMs = clock()
            val parsedRange = parseStorageRoiRange(rangeRaw, nowMs).bind()
            val section = resolveAccessibleSection(principal = principal, sectionId = sectionId, serverId = serverId).bind()
            PreparedSectionStorageRoiRequest(nowMs = nowMs, range = parsedRange, section = section)
        }

    private fun sectionStorageRoiCacheKey(
        generation: Long,
        section: LibrarySectionRecord,
        parsedRange: StorageRoiRange,
        nowMs: Long,
    ): StatsCacheKey<SectionStorageRoi> =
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

    private suspend fun computeStorageRoi(
        principal: MiruPrincipal,
        normalizedServerId: String?,
        range: StorageRoiRange,
        useBundled: Boolean,
    ): Either<MiruError, LibraryStorageRoi> =
        either {
            val sections = listLibraries(principal = principal, serverId = normalizedServerId).bind()
            if (sections.isEmpty()) {
                return@either LibraryStorageRoi(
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
            val bundleRepo = libraryBundleRepository
            val activeBundles =
                if (useBundled && normalizedServerId == null && bundleRepo != null) {
                    resolveActiveBundlesForSections(bundleRepo.findAll().bind(), sections)
                } else {
                    emptyList()
                }
            val serversById = loadServersById()
            if (activeBundles.isNotEmpty()) {
                val bundledKeys = activeBundles.flatMap { it.memberKeys }.toSet()
                val standaloneSections = sections.filter { (it.serverId to it.sectionKey) !in bundledKeys }
                val standaloneBuckets =
                    if (standaloneSections.isNotEmpty()) {
                        libraryAnalyticsRepository
                            .summarizeStorageRoi(serverId = null, sectionKey = null, fromMs = range.fromMs)
                            .bind()
                            .filter { (it.serverId to it.sectionKey) !in bundledKeys }
                    } else {
                        emptyList()
                    }
                val bundleResults =
                    activeBundles.map { resolved ->
                        val queryResult =
                            libraryAnalyticsRepository.summarizeBundleStorageRoi(resolved.memberKeys, range.fromMs).bind()
                        resolved to queryResult.buckets
                    }
                return@either buildBundledLibraryStorageRoi(
                    rangeLabel = range.label,
                    standaloneSections = standaloneSections,
                    standaloneBuckets = standaloneBuckets,
                    bundleResults = bundleResults,
                    serversById = serversById,
                )
            }
            val buckets =
                libraryAnalyticsRepository
                    .summarizeStorageRoi(
                        serverId = normalizedServerId,
                        sectionKey = null,
                        fromMs = range.fromMs,
                    ).bind()
            buildLibraryStorageRoiResponse(
                rangeLabel = range.label,
                sections = sections,
                buckets = buckets,
                serversById = serversById,
            )
        }

    private suspend fun computeBundleStorageRoi(
        resolved: ResolvedActiveBundle,
        range: StorageRoiRange,
    ): Either<MiruError, BundleStorageRoi> =
        either {
            val result = libraryAnalyticsRepository.summarizeBundleStorageRoi(resolved.memberKeys, range.fromMs).bind()
            buildSingleBundleStorageRoi(
                rangeLabel = range.label,
                resolved = resolved,
                buckets = result.buckets,
                serverShares = result.serverShares,
                serversById = loadServersById(),
            )
        }

    private suspend fun resolveAccessibleActiveBundle(
        principal: MiruPrincipal,
        bundleId: String,
    ): Either<MiruError, ResolvedActiveBundle> =
        either {
            val trimmedId = bundleId.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid library bundle id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            val bundleRepo =
                libraryBundleRepository
                    ?: raise(MiruError.NotFound(resource = "Library bundle", id = trimmedId))
            val bundle =
                bundleRepo.findById(trimmedId).bind()
                    ?: raise(MiruError.NotFound(resource = "Library bundle", id = trimmedId))
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                raise(MiruError.Forbidden("Access to library bundle '$trimmedId' is forbidden"))
            }
            val visibleSections = listLibraries(principal = principal, serverId = null).bind()
            val visibleByKey = visibleSections.associateBy { it.serverId to it.sectionKey }
            val activeMembers = bundle.members.mapNotNull { visibleByKey[it.serverId to it.sectionKey] }
            if (activeMembers.size < 2) {
                if (principal.isAdmin()) {
                    raise(MiruError.NotFound(resource = "Active library bundle", id = trimmedId))
                } else {
                    raise(MiruError.Forbidden("Access to library bundle '$trimmedId' is forbidden"))
                }
            }
            ResolvedActiveBundle(bundle = bundle, activeSections = activeMembers)
        }

    private fun validateStaleParams(
        unwatchedDays: Int,
        sortRaw: String?,
        limit: Int,
        offset: Int,
    ): Either<MiruError.ValidationError, Pair<String, StaleMediaSort>> =
        either {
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
            parsedSort ?: ("size_desc" to StaleMediaSort.SIZE_DESC)
        }

    private suspend fun computeSectionStorageRoi(
        section: LibrarySectionRecord,
        range: StorageRoiRange,
    ): Either<MiruError, SectionStorageRoi> =
        either {
            val buckets =
                libraryAnalyticsRepository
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

            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val access =
                if (principal.isAdmin()) {
                    null
                } else {
                    val resolved = resolveEffectiveAccess(principal.linkedMediaUserIds).bind()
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
                (
                    if (normalizedServerId != null) {
                        listOfNotNull(libraryCatalogRepository.findSection(normalizedServerId, trimmedId).bind())
                    } else {
                        libraryCatalogRepository.findSectionsByKey(trimmedId).bind()
                    }
                ).filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }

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

    private suspend fun resolveEffectiveAccess(
        mediaUserIds: Set<String>,
    ): Either<MiruError, ResolvedLibraryAccess> =
        sectionAccessChecker?.resolveEffectiveLibraryAccess(mediaUserIds)
            ?: libraryAccessRepository.findAccessibleLibrariesForMediaUsers(mediaUserIds)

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
private const val ROI_SECONDS_PER_HOUR = 3_600.0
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

fun normalizeStorageRoiTier(raw: String?): String {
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
): LibraryStorageRoi {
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
                SectionStorageRoiSummary(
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
                compareByDescending<SectionStorageRoiSummary> { it.totalSizeBytes }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { it.title.lowercase() }
                    .thenBy { it.serverId }
                    .thenBy { it.sectionKey },
            )

    return LibraryStorageRoi(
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
): SectionStorageRoi {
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

    return SectionStorageRoi(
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
): List<StorageRoiQualityTier> {
    val totalTierSizeBytes = perTier.values.sumOf { it.totalSizeBytes }
    val totalTierWatchSec = perTier.values.sumOf { it.watchDurationSec }
    return QUALITY_TIER_ORDER.mapNotNull { tier ->
        val acc = perTier[tier] ?: return@mapNotNull null
        if (acc.itemCount <= 0 && acc.totalSizeBytes <= 0L) return@mapNotNull null
        val directVideoPlays = (acc.playCount - acc.videoTranscodePlayCount).coerceAtLeast(0L)
        StorageRoiQualityTier(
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
    val watchHours = watchDurationSec.toDouble() / ROI_SECONDS_PER_HOUR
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
