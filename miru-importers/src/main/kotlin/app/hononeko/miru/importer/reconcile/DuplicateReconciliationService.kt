package app.hononeko.miru.importer.reconcile

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.ClusterablePlay
import app.hononeko.miru.importer.core.DuplicateClusterer
import app.hononeko.miru.domain.PlayRichness
import app.hononeko.miru.domain.PlayTelemetrySignals
import app.hononeko.miru.domain.ServerTieBreakMeta
import app.hononeko.miru.importer.port.MAX_RECONCILE_AMBIGUOUS_SAMPLES
import app.hononeko.miru.importer.port.MAX_RECONCILE_PAIRS_LIMIT
import app.hononeko.miru.importer.port.MAX_RECONCILE_TOLERANCE_SECONDS
import app.hononeko.miru.importer.port.MIN_RECONCILE_TOLERANCE_SECONDS
import app.hononeko.miru.importer.port.ReconcileAmbiguousClusterDto
import app.hononeko.miru.importer.port.ReconcileApplyProgressDto
import app.hononeko.miru.importer.port.ReconcileApplyReportDto
import app.hononeko.miru.importer.port.ReconcilePairDto
import app.hononeko.miru.importer.port.ReconcilePairsPageResponse
import app.hononeko.miru.importer.port.ReconcilePlayDetailDto
import app.hononeko.miru.importer.port.ReconcilePreviewProgressDto
import app.hononeko.miru.importer.port.ReconcilePreviewSummaryDto
import app.hononeko.miru.importer.port.ReconcileServerBreakdownDto
import app.hononeko.miru.importer.port.StartReconcilePreviewRequest
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ReconcileCandidateRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.slf4j.LoggerFactory

private const val MILLIS_PER_SECOND = 1_000L
private const val RECONCILE_APPLY_CHUNK_SIZE = 500

/**
 * Compact ID-only representation of one verified duplicate clique retained in a
 * [ReconcilePreviewSnapshot] so large multi-year histories stay safely inside 512 MiB pods
 * (ADR-005 §4.1). Full display DTOs are hydrated per page on demand via [HistoryReadRepository.findByIds].
 */
data class StoredDuplicateCluster(
    val clusterId: String,
    val keeperId: String,
    val keeperServerId: String,
    val loserIds: List<String>,
    val loserServerIds: List<String>,
    val watchDurationSecToRemove: Long,
)

/** ID-only preview snapshot produced by Pass 1 and cached by [DuplicateReconciliationJobManager]. */
data class ReconcilePreviewSnapshot(
    val previewId: String,
    val includeSameServer: Boolean,
    val preferredServerId: String?,
    val toleranceSeconds: Int,
    val clusters: List<StoredDuplicateCluster>,
    val summary: ReconcilePreviewSummaryDto,
    val createdAtMs: Long,
)

/**
 * Bounded-memory two-pass post-hoc duplicate reconciliation service (ADR-005 §4).
 *
 * - Pass 1 streams compact primitive [ReconcileCandidateRecord] rows one canonical viewer at a time
 *   on `readDatabase`, runs pairwise clique clustering via [DuplicateClusterer], and retains only
 *   play IDs & totals.
 * - Page hydration loads full [PlaybackHistoryRecord] details only for the requested page via
 *   [HistoryReadRepository.findByIds].
 * - Apply commits non-excluded loser removals in 500-row chunks via
 *   [PlaybackWriteRepository.deleteDuplicatesBatch] (with in-tx keeper verification), triggers
 *   post-apply invalidation, and emits a structured JSON audit log (no webhook).
 */
@Suppress("LongParameterList")
class DuplicateReconciliationService(
    private val historyReadRepository: ImportHistoryQueryRepository,
    private val playbackWriteRepository: PlaybackWriteRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val onHistoryReconciled: suspend () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(DuplicateReconciliationService::class.java)

    private data class CanonicalViewerBucket(
        val key: String,
        val accountId: String?,
        val mediaUserIds: Set<String>,
    )

    private data class ResolvedPreviewRequest(
        val includeSameServer: Boolean,
        val preferredServerId: String?,
        val serverIds: Set<String>?,
        val userFilterIds: Set<String>?,
        val sinceMs: Long?,
        val untilMs: Long?,
        val toleranceSeconds: Int,
    )

    private class ServerBreakdownCounters(
        var keepCount: Int = 0,
        var removeCount: Int = 0,
    )

    @Suppress("LongMethod")
    suspend fun scanDuplicates(
        previewId: String,
        request: StartReconcilePreviewRequest,
        onProgress: (ReconcilePreviewProgressDto) -> Unit = {},
    ): Either<MiruError, ReconcilePreviewSnapshot> =
        either {
            currentCoroutineContext().ensureActive()
            val servers = mediaServerRepository.findAll().bind()
            val serversById = servers.associateBy { it.id }
            val resolved = validateAndResolveRequest(request, servers).bind()

            val users = userRepository.findAll().bind()
            val usersById = users.associateBy { it.id }
            val mediaUserToAccount = authAccountRepository?.findAllMediaUserLinks()?.bind().orEmpty()
            val (allBuckets, linkedMultiServerAccountCount, unlinkedMultiServerUserCount) =
                buildViewerBuckets(users, mediaUserToAccount, servers.size)

            val targetBuckets =
                if (resolved.userFilterIds == null) {
                    allBuckets
                } else {
                    allBuckets.filter { bucket ->
                        (bucket.accountId != null && bucket.accountId in resolved.userFilterIds) ||
                            bucket.mediaUserIds.any { it in resolved.userFilterIds }
                    }
                }

            val serverMetaById =
                servers.associate { server ->
                    server.id to
                        ServerTieBreakMeta(
                            serverId = server.id,
                            connected = !server.encryptedToken.isNullOrBlank(),
                            createdAtMs = server.createdAtMs,
                        )
                }

            val toleranceMs = resolved.toleranceSeconds.toLong() * MILLIS_PER_SECOND
            val storedClusters = ArrayList<StoredDuplicateCluster>()
            val ambiguousPlayIdLists = ArrayList<List<String>>()
            val breakdownByServer = LinkedHashMap<String, ServerBreakdownCounters>()
            var scannedPlays = 0L
            var totalAmbiguousCount = 0
            var viewersScanned = 0

            onProgress(
                ReconcilePreviewProgressDto(
                    viewersScanned = 0,
                    viewersTotal = targetBuckets.size,
                    playsScanned = 0L,
                    clustersFound = 0,
                ),
            )

            for (bucket in targetBuckets) {
                currentCoroutineContext().ensureActive()
                val byEntity = HashMap<Long, MutableList<ClusterablePlay>>()
                var bucketScanned = 0L
                historyReadRepository
                    .streamReconcileCandidates(
                        userIds = bucket.mediaUserIds,
                        serverIds = resolved.serverIds,
                        sinceMs = resolved.sinceMs,
                        untilMs = resolved.untilMs,
                    ) { candidate ->
                        bucketScanned++
                        byEntity.getOrPut(candidate.mediaEntityId) { ArrayList() } += candidate.toClusterablePlay()
                    }.bind()
                scannedPlays += bucketScanned

                for (entityPlays in byEntity.values) {
                    if (entityPlays.size < 2) continue
                    val result =
                        DuplicateClusterer.clusterEntityPlays(
                            plays = entityPlays,
                            includeSameServer = resolved.includeSameServer,
                            preferredServerId = resolved.preferredServerId,
                            serverMetaById = serverMetaById,
                            toleranceMs = toleranceMs,
                        )
                    for (cluster in result.clusters) {
                        val loserIds = cluster.losers.map { it.id }
                        val loserServerIds = cluster.losers.map { it.serverId }
                        storedClusters +=
                            StoredDuplicateCluster(
                                clusterId = cluster.clusterId,
                                keeperId = cluster.keeper.id,
                                keeperServerId = cluster.keeper.serverId,
                                loserIds = loserIds,
                                loserServerIds = loserServerIds,
                                watchDurationSecToRemove = cluster.watchDurationSecToRemove,
                            )
                        breakdownByServer.getOrPut(cluster.keeper.serverId) { ServerBreakdownCounters() }.keepCount++
                        for (loserServerId in loserServerIds) {
                            breakdownByServer.getOrPut(loserServerId) { ServerBreakdownCounters() }.removeCount++
                        }
                    }
                    totalAmbiguousCount += result.ambiguousClusters.size
                    for (ambiguous in result.ambiguousClusters) {
                        if (ambiguousPlayIdLists.size < MAX_RECONCILE_AMBIGUOUS_SAMPLES) {
                            ambiguousPlayIdLists += ambiguous.plays.map { it.id }
                        }
                    }
                }
                byEntity.clear()
                viewersScanned++
                onProgress(
                    ReconcilePreviewProgressDto(
                        viewersScanned = viewersScanned,
                        viewersTotal = targetBuckets.size,
                        playsScanned = scannedPlays,
                        clustersFound = storedClusters.size,
                    ),
                )
                yield()
            }

            val ambiguousSamples =
                hydrateAmbiguousSamples(ambiguousPlayIdLists, serversById, usersById).bind()

            val serverBreakdown =
                breakdownByServer
                    .entries
                    .map { (serverId, counters) ->
                        val server = serversById[serverId]
                        ReconcileServerBreakdownDto(
                            serverId = serverId,
                            serverName = server?.name ?: serverId,
                            serverType = server?.serverType ?: "unknown",
                            keepCount = counters.keepCount,
                            removeCount = counters.removeCount,
                        )
                    }.sortedWith(
                        compareByDescending<ReconcileServerBreakdownDto> { it.removeCount }
                            .thenByDescending { it.keepCount }
                            .thenBy { it.serverName },
                    )

            val summary =
                ReconcilePreviewSummaryDto(
                    scannedPlays = scannedPlays,
                    duplicateClusterCount = storedClusters.size,
                    playsToRemoveCount = storedClusters.sumOf { it.loserIds.size },
                    watchDurationSecToRemove = storedClusters.sumOf { it.watchDurationSecToRemove },
                    ambiguousClusterCount = totalAmbiguousCount,
                    linkedMultiServerAccountCount = linkedMultiServerAccountCount,
                    unlinkedMultiServerUserCount = unlinkedMultiServerUserCount,
                    serverBreakdown = serverBreakdown,
                    ambiguousSamples = ambiguousSamples,
                )

            ReconcilePreviewSnapshot(
                previewId = previewId,
                includeSameServer = resolved.includeSameServer,
                preferredServerId = resolved.preferredServerId,
                toleranceSeconds = resolved.toleranceSeconds,
                clusters = storedClusters,
                summary = summary,
                createdAtMs = clock(),
            )
        }

    suspend fun hydratePairsPage(
        snapshot: ReconcilePreviewSnapshot,
        offset: Int,
        limit: Int,
    ): Either<MiruError, ReconcilePairsPageResponse> =
        either {
            val safeOffset = offset.coerceAtLeast(0)
            val safeLimit = limit.coerceIn(1, MAX_RECONCILE_PAIRS_LIMIT)
            val slice = snapshot.clusters.drop(safeOffset).take(safeLimit)
            if (slice.isEmpty()) {
                return@either ReconcilePairsPageResponse(
                    previewId = snapshot.previewId,
                    offset = safeOffset,
                    limit = safeLimit,
                    total = snapshot.clusters.size,
                    items = emptyList(),
                )
            }

            val playIds = LinkedHashSet<String>(slice.size * 2)
            for (cluster in slice) {
                playIds += cluster.keeperId
                playIds.addAll(cluster.loserIds)
            }
            val recordsById = historyReadRepository.findByIds(playIds).bind()
            val serversById = mediaServerRepository.findAll().bind().associateBy { it.id }
            val usersById = userRepository.findAll().bind().associateBy { it.id }

            val items =
                slice.mapNotNull { cluster ->
                    val keeperRecord = recordsById[cluster.keeperId] ?: return@mapNotNull null
                    val loserRecords = cluster.loserIds.mapNotNull { recordsById[it] }
                    if (loserRecords.isEmpty()) return@mapNotNull null
                    ReconcilePairDto(
                        clusterId = cluster.clusterId,
                        keeper = keeperRecord.toPlayDetailDto(serversById, usersById),
                        losers = loserRecords.map { it.toPlayDetailDto(serversById, usersById) },
                        watchDurationSecToRemove = cluster.watchDurationSecToRemove,
                    )
                }

            ReconcilePairsPageResponse(
                previewId = snapshot.previewId,
                offset = safeOffset,
                limit = safeLimit,
                total = snapshot.clusters.size,
                items = items,
            )
        }

    @Suppress("LongMethod", "LongParameterList")
    suspend fun applyClusters(
        snapshot: ReconcilePreviewSnapshot,
        excludedClusterIds: Set<String>,
        actorAccountId: String? = null,
        actorUsername: String? = null,
        onProgress: (ReconcileApplyProgressDto) -> Unit = {},
    ): Either<MiruError, ReconcileApplyReportDto> =
        either {
            val normalizedExcluded = excludedClusterIds.mapNotNull { it.trim().takeIf { id -> id.isNotEmpty() } }.toSet()
            val clustersToApply = snapshot.clusters.filterNot { it.clusterId in normalizedExcluded }
            val clustersExcluded = snapshot.clusters.size - clustersToApply.size

            onProgress(
                ReconcileApplyProgressDto(
                    clustersProcessed = 0,
                    clustersTotal = clustersToApply.size,
                    playsRemoved = 0,
                    playsSkipped = 0,
                ),
            )

            var clustersProcessed = 0
            var totalRemoved = 0
            var totalSkipped = 0
            var totalDurationRemovedSec = 0L

            val chunkSpecs = ArrayList<DuplicateRemovalSpec>(RECONCILE_APPLY_CHUNK_SIZE)
            var chunkClusters = 0
            var chunkEstimatedDurationSec = 0L

            suspend fun flushChunk(): Either<MiruError, Unit> =
                either {
                    if (chunkSpecs.isEmpty()) return@either
                    currentCoroutineContext().ensureActive()
                    val deleted =
                        withBackgroundWritePriority {
                            playbackWriteRepository.deleteDuplicatesBatch(chunkSpecs)
                        }.bind()
                    val skipped = (chunkSpecs.size - deleted).coerceAtLeast(0)
                    totalRemoved += deleted
                    totalSkipped += skipped
                    if (deleted > 0) {
                        totalDurationRemovedSec +=
                            if (deleted == chunkSpecs.size) {
                                chunkEstimatedDurationSec
                            } else {
                                (chunkEstimatedDurationSec * deleted) / chunkSpecs.size
                            }
                    }
                    clustersProcessed += chunkClusters
                    chunkSpecs.clear()
                    chunkClusters = 0
                    chunkEstimatedDurationSec = 0L
                    onProgress(
                        ReconcileApplyProgressDto(
                            clustersProcessed = clustersProcessed,
                            clustersTotal = clustersToApply.size,
                            playsRemoved = totalRemoved,
                            playsSkipped = totalSkipped,
                        ),
                    )
                    yield()
                }

            var completedNormally = false
            try {
                for (cluster in clustersToApply) {
                    currentCoroutineContext().ensureActive()
                    for (loserId in cluster.loserIds) {
                        chunkSpecs += DuplicateRemovalSpec(loserId = loserId, keeperId = cluster.keeperId)
                    }
                    chunkClusters++
                    chunkEstimatedDurationSec += cluster.watchDurationSecToRemove
                    if (chunkSpecs.size >= RECONCILE_APPLY_CHUNK_SIZE) {
                        flushChunk().bind()
                    }
                }
                flushChunk().bind()
                completedNormally = true
            } finally {
                if (totalRemoved > 0) {
                    withContext(NonCancellable) {
                        onHistoryReconciled()
                        if (!completedNormally) {
                            logger.info(
                                "Duplicate reconciliation partially applied before interruption " +
                                    "(auditEvent=duplicate_reconciliation_applied, previewId={}, " +
                                    "actorAccountId={}, actorUsername={}, includeSameServer={}, preferredServerId={}, " +
                                    "clustersApplied={}, clustersExcluded={}, playsRemoved={}, playsSkipped={}, " +
                                    "watchDurationSecRemoved={})",
                                snapshot.previewId,
                                actorAccountId ?: "cli",
                                actorUsername ?: "cli",
                                snapshot.includeSameServer,
                                snapshot.preferredServerId ?: "none",
                                clustersProcessed,
                                clustersExcluded,
                                totalRemoved,
                                totalSkipped,
                                totalDurationRemovedSec,
                            )
                        }
                    }
                }
            }

            // Structured JSON audit log only (per ADR-005 §5: no outbound webhook)
            logger.info(
                "Duplicate reconciliation applied (auditEvent=duplicate_reconciliation_applied, previewId={}, " +
                    "actorAccountId={}, actorUsername={}, includeSameServer={}, preferredServerId={}, " +
                    "clustersApplied={}, clustersExcluded={}, playsRemoved={}, playsSkipped={}, " +
                    "watchDurationSecRemoved={})",
                snapshot.previewId,
                actorAccountId ?: "cli",
                actorUsername ?: "cli",
                snapshot.includeSameServer,
                snapshot.preferredServerId ?: "none",
                clustersToApply.size,
                clustersExcluded,
                totalRemoved,
                totalSkipped,
                totalDurationRemovedSec,
            )

            ReconcileApplyReportDto(
                previewId = snapshot.previewId,
                clustersApplied = clustersToApply.size,
                clustersExcluded = clustersExcluded,
                playsRemoved = totalRemoved,
                playsSkipped = totalSkipped,
                watchDurationSecRemoved = totalDurationRemovedSec,
            )
        }

    private fun validateAndResolveRequest(
        request: StartReconcilePreviewRequest,
        servers: List<MediaServerRecord>,
    ): Either<MiruError, ResolvedPreviewRequest> =
        either {
            ensure(request.toleranceSeconds in MIN_RECONCILE_TOLERANCE_SECONDS..MAX_RECONCILE_TOLERANCE_SECONDS) {
                MiruError.ValidationError(
                    message =
                        "toleranceSeconds must be between $MIN_RECONCILE_TOLERANCE_SECONDS " +
                            "and $MAX_RECONCILE_TOLERANCE_SECONDS",
                    fieldErrors =
                        mapOf(
                            "toleranceSeconds" to
                                "must be between $MIN_RECONCILE_TOLERANCE_SECONDS and $MAX_RECONCILE_TOLERANCE_SECONDS",
                        ),
                )
            }
            val sinceMs = request.sinceMs
            val untilMs = request.untilMs
            if (sinceMs != null && untilMs != null) {
                ensure(sinceMs <= untilMs) {
                    MiruError.ValidationError(
                        message = "sinceMs must be <= untilMs",
                        fieldErrors = mapOf("sinceMs" to "must be <= untilMs"),
                    )
                }
            }

            fun resolveServerRef(ref: String): Either<MiruError, String> =
                either {
                    val trimmed = ref.trim()
                    val match =
                        servers.firstOrNull {
                            it.id == trimmed || it.slug.equals(trimmed, ignoreCase = true)
                        } ?: raise(MiruError.NotFound("MediaServer", trimmed))
                    match.id
                }

            val preferredServerId =
                request.preferredServerId?.trim()?.takeIf { it.isNotEmpty() }?.let { resolveServerRef(it).bind() }
            val resolvedServerIds =
                request.serverIds
                    ?.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
                    ?.takeIf { it.isNotEmpty() }
                    ?.map { resolveServerRef(it).bind() }
                    ?.toSet()
            val resolvedUserIds =
                request.userIds
                    ?.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
                    ?.takeIf { it.isNotEmpty() }
                    ?.toSet()

            ResolvedPreviewRequest(
                includeSameServer = request.includeSameServer,
                preferredServerId = preferredServerId,
                serverIds = resolvedServerIds,
                userFilterIds = resolvedUserIds,
                sinceMs = sinceMs,
                untilMs = untilMs,
                toleranceSeconds = request.toleranceSeconds,
            )
        }

    private fun buildViewerBuckets(
        users: List<UserRecord>,
        mediaUserToAccount: Map<String, String>,
        configuredServerCount: Int,
    ): Triple<List<CanonicalViewerBucket>, Int, Int> {
        val usersById = users.associateBy { it.id }
        val accountBuckets = LinkedHashMap<String, MutableSet<String>>()
        val unlinkedUsers = ArrayList<UserRecord>()

        for (user in users) {
            val accountId = mediaUserToAccount[user.id]
            if (accountId != null) {
                accountBuckets.getOrPut(accountId) { LinkedHashSet() } += user.id
            } else {
                unlinkedUsers += user
            }
        }

        var linkedMultiServerAccountCount = 0
        val buckets = ArrayList<CanonicalViewerBucket>(accountBuckets.size + unlinkedUsers.size)
        for ((accountId, userIds) in accountBuckets) {
            val distinctServers = userIds.mapNotNull { usersById[it]?.serverId }.toSet()
            if (distinctServers.size >= 2) {
                linkedMultiServerAccountCount++
            }
            buckets += CanonicalViewerBucket(key = "account:$accountId", accountId = accountId, mediaUserIds = userIds)
        }
        for (user in unlinkedUsers) {
            buckets += CanonicalViewerBucket(key = "user:${user.id}", accountId = null, mediaUserIds = setOf(user.id))
        }
        val unlinkedMultiServerUserCount =
            if (configuredServerCount > 1) {
                unlinkedUsers.count { it.deactivatedAtMs == null }
            } else {
                0
            }
        return Triple(buckets, linkedMultiServerAccountCount, unlinkedMultiServerUserCount)
    }

    private suspend fun hydrateAmbiguousSamples(
        ambiguousPlayIdLists: List<List<String>>,
        serversById: Map<String, MediaServerRecord>,
        usersById: Map<String, UserRecord>,
    ): Either<MiruError, List<ReconcileAmbiguousClusterDto>> =
        either {
            if (ambiguousPlayIdLists.isEmpty()) return@either emptyList()
            val allIds = ambiguousPlayIdLists.flatten().toSet()
            val recordsById = historyReadRepository.findByIds(allIds).bind()
            ambiguousPlayIdLists.mapNotNull { playIds ->
                val details = playIds.mapNotNull { recordsById[it]?.toPlayDetailDto(serversById, usersById) }
                if (details.size >= 2) ReconcileAmbiguousClusterDto(plays = details) else null
            }
        }

    private fun ReconcileCandidateRecord.toClusterablePlay(): ClusterablePlay =
        ClusterablePlay(
            id = id,
            serverId = serverId,
            userId = userId,
            mediaEntityId = mediaEntityId,
            mediaType = mediaType,
            title = title,
            parentIndex = parentIndex,
            mediaIndex = mediaIndex,
            startedAtMs = startedAtMs,
            stoppedAtMs = stoppedAtMs,
            watchedDurationSec = watchedDurationSec,
            externalImportKey = externalImportKey,
            playerPlatform = playerPlatform,
            assessment =
                PlayRichness.assess(
                    PlayTelemetrySignals(
                        externalImportKey = externalImportKey,
                        hasCodec = hasCodec,
                        hasExplicitDecision = hasExplicitDecision,
                        hasEnrichedTech = hasEnrichedTech,
                        hasResolutionOrChannels = hasResolutionOrChannels,
                        hasPlayerIdentity = hasPlayerIdentity,
                        hasPlatformOrOrigin = hasPlatformOrOrigin,
                    ),
                ),
        )

    private fun PlaybackHistoryRecord.toPlayDetailDto(
        serversById: Map<String, MediaServerRecord>,
        usersById: Map<String, UserRecord>,
    ): ReconcilePlayDetailDto {
        val server = serversById[serverId]
        val user = usersById[userId]
        val assessment =
            PlayRichness.assess(
                PlayTelemetrySignals.fromFields(
                    externalImportKey = externalImportKey,
                    streamDecision = streamTech.streamDecision,
                    videoDecision = streamTech.videoDecision,
                    audioDecision = streamTech.audioDecision,
                    videoCodec = streamTech.videoCodec,
                    audioCodec = streamTech.audioCodec,
                    videoResolution = streamTech.videoResolution,
                    audioChannels = streamTech.audioChannels,
                    container = streamTech.container,
                    bandwidthKbps = streamTech.bandwidthKbps,
                    primaryTranscodeCause = primaryTranscodeCause,
                    playerProduct = player.playerProduct,
                    playerName = player.playerName,
                    playerPlatform = player.playerPlatform,
                    ipAddress = player.ipAddress,
                    location = player.location,
                ),
            )
        return ReconcilePlayDetailDto(
            historyId = id,
            serverId = serverId,
            serverName = server?.name ?: serverId,
            serverType = server?.serverType ?: "unknown",
            userId = userId,
            username = user?.alias?.takeIf { it.isNotBlank() } ?: user?.displayName?.takeIf { it.isNotBlank() } ?: user?.username ?: userId,
            mediaType = media.mediaType,
            title = media.title,
            grandparentTitle = media.grandparentTitle,
            parentIndex = media.parentIndex,
            mediaIndex = media.mediaIndex,
            year = media.year,
            startedAtMs = startedAtMs,
            stoppedAtMs = stoppedAtMs,
            watchedDurationSec = watchedDurationSec,
            completionPercent = completionPercent,
            provenanceTier = assessment.provenanceTier.name,
            hasStreamTelemetry = assessment.hasStreamTelemetry,
            richnessScore = assessment.richnessScore,
            streamDecision = streamTech.streamDecision,
            videoCodec = streamTech.videoCodec,
            videoResolution = streamTech.videoResolution,
            playerName = player.playerProduct?.takeIf { it.isNotBlank() } ?: player.playerName,
            playerPlatform = player.playerPlatform,
            externalImportKey = externalImportKey,
        )
    }
}
