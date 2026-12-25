package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.SparseUpgradeCandidateRecord
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import arrow.core.Either
import arrow.core.raise.either
import kotlin.math.abs
import app.hononeko.miru.domain.PlayProvenanceTier
import app.hononeko.miru.domain.PlayRichness

private const val DRY_RUN_USER_PREFIX = "dry-run-user-"
private const val UNAMBIGUOUS_CLOSEST_DELTA_MS = 10_000L
private const val UNAMBIGUOUS_SECOND_DELTA_MS = 60_000L

/**
 * Session-scoped [BatchSparsePlayUpgrader] that upgrades existing same-server sparse native plays
 * (`plex-native:` / `jellyfin-native:`) in place when a richer Tautulli or Tracearr import arrives
 * (ADR-005 §2.2).
 *
 * - Zero-cost fast path: loads sparse candidates once via the V75 partial index; when none exist on
 *   the target server, returns empty immediately with zero entity lookups or memory allocations.
 * - Strict 1-to-1 matching with session-scoped [claimedTargetIds] so two incoming plays never target
 *   the same sparse row.
 * - Nearest-timestamp disambiguation when `>= 2` sparse candidates match (`closest <= 10s` and
 *   `second >= 60s`); true ambiguity skips the incoming row without inserting a duplicate and emits
 *   a bounded warning.
 */
@Suppress("LongParameterList")
internal class SessionSparsePlayUpgrader(
    private val serverId: String,
    private val historyReadRepository: ImportHistoryQueryRepository,
    private val pendingExternalGuids: Map<String, List<String>>,
    toleranceMs: Long,
    sinceMs: Long?,
    private val pendingGrandparentExternalGuids: Map<String, List<String>> = emptyMap(),
) : BatchSparsePlayUpgrader {
    private data class IndexedSparseCandidate(
        val record: SparseUpgradeCandidateRecord,
        val mediaKeys: SemanticPlayMediaKeys,
        val window: SemanticPlayWindow,
    )

    private val effectiveToleranceMs = toleranceMs.coerceAtLeast(0L)
    private val minStoppedAtMs: Long? = sinceMs?.let { (it - effectiveToleranceMs).coerceAtLeast(0L) }
    private var loaded: Boolean = false
    private var candidatesByBucket: Map<Pair<String, Long>, List<IndexedSparseCandidate>> = emptyMap()
    private val claimedTargetIds = HashSet<String>()

    override suspend fun findSparseUpgrades(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError, SparseUpgradeMatchResult> =
        either {
            if (records.isEmpty()) return@either SparseUpgradeMatchResult()
            ensureCandidatesLoaded().bind()
            if (candidatesByBucket.isEmpty()) return@either SparseUpgradeMatchResult()

            val eligibleIndices = ArrayList<Int>(records.size)
            val lookupInputs = ArrayList<CanonicalMediaEntityLookupInput>(records.size)
            for ((idx, record) in records.withIndex()) {
                if (record.serverId != serverId || record.userId.startsWith(DRY_RUN_USER_PREFIX)) continue
                if (PlayRichness.classifyProvenanceTier(record.externalImportKey).rank <= PlayProvenanceTier.SPARSE_NATIVE.rank) {
                    continue
                }
                eligibleIndices += idx
                lookupInputs +=
                    CanonicalMediaEntityLookupInput(
                        serverId = record.serverId,
                        ratingKey = record.media.ratingKey,
                        mediaType = record.media.mediaType,
                        title = record.media.title,
                        grandparentTitle = record.media.grandparentTitle,
                        year = record.media.year,
                        providerGuid = record.media.providerGuid,
                        externalGuids = pendingExternalGuids[record.id].orEmpty(),
                        grandparentProviderGuid = record.media.grandparentProviderGuid,
                        grandparentExternalGuids = pendingGrandparentExternalGuids[record.id].orEmpty(),
                    )
            }
            if (lookupInputs.isEmpty()) return@either SparseUpgradeMatchResult()

            val resolvedEntityIds = historyReadRepository.resolveExistingMediaEntityIds(lookupInputs).bind()
            val upgrades = LinkedHashMap<String, PlaybackHistoryUpgrade>()
            val ambiguousSkipIds = HashSet<String>()
            val warnings = mutableListOf<String>()

            for ((lookupIdx, recordIdx) in eligibleIndices.withIndex()) {
                val entityId = resolvedEntityIds[lookupIdx] ?: continue
                val record = records[recordIdx]
                val bucket = candidatesByBucket[record.userId to entityId] ?: continue
                matchRecordAgainstBucket(record, entityId, bucket, upgrades, ambiguousSkipIds, warnings)
            }

            SparseUpgradeMatchResult(
                upgradesByIncomingRecordId = upgrades,
                ambiguousSkipRecordIds = ambiguousSkipIds,
                warnings = warnings,
            )
        }

    private suspend fun ensureCandidatesLoaded(): Either<MiruError, Unit> =
        either {
            if (loaded) return@either
            val rows =
                historyReadRepository
                    .listSparseNativeUpgradeCandidates(
                        serverId = serverId,
                        minStoppedAtMs = minStoppedAtMs,
                    ).bind()
            loaded = true
            if (rows.isEmpty()) {
                candidatesByBucket = emptyMap()
                return@either
            }

            val grouped = HashMap<Pair<String, Long>, MutableList<IndexedSparseCandidate>>()
            for (row in rows) {
                val window = SemanticPlayWindow(startedAtMs = row.startedAtMs, stoppedAtMs = row.stoppedAtMs)
                val indexed =
                    IndexedSparseCandidate(
                        record = row,
                        mediaKeys =
                            SemanticDeduplicator.buildMediaKeys(
                                mediaEntityId = row.mediaEntityId,
                                mediaType = row.mediaType,
                                parentIndex = row.parentIndex,
                                mediaIndex = row.mediaIndex,
                                title = row.title,
                            ),
                        window = window,
                    )
                grouped.getOrPut(row.userId to row.mediaEntityId) { ArrayList() } += indexed
            }
            candidatesByBucket = grouped
        }

    @Suppress("LongParameterList")
    private fun matchRecordAgainstBucket(
        record: PlaybackHistoryRecord,
        entityId: Long,
        bucket: List<IndexedSparseCandidate>,
        upgrades: MutableMap<String, PlaybackHistoryUpgrade>,
        ambiguousSkipIds: MutableSet<String>,
        warnings: MutableList<String>,
    ) {
        val incomingKeys =
            SemanticDeduplicator.buildMediaKeys(
                mediaEntityId = entityId,
                mediaType = record.media.mediaType,
                parentIndex = record.media.parentIndex,
                mediaIndex = record.media.mediaIndex,
                title = record.media.title,
            )
        val incomingWindow = SemanticPlayWindow(startedAtMs = record.startedAtMs, stoppedAtMs = record.stoppedAtMs)
        val matches = ArrayList<IndexedSparseCandidate>()
        for (candidate in bucket) {
            if (candidate.record.id in claimedTargetIds) continue
            if (!PlayRichness.canUpgrade(
                    existingServerId = candidate.record.serverId,
                    existingUserId = candidate.record.userId,
                    existingExternalImportKey = candidate.record.externalImportKey,
                    incomingServerId = record.serverId,
                    incomingUserId = record.userId,
                    incomingExternalImportKey = record.externalImportKey,
                )
            ) {
                continue
            }
            if (!mediaKeysCompatible(candidate.mediaKeys, incomingKeys)) continue
            val isTrack = candidate.mediaKeys.primary.isTrack || incomingKeys.primary.isTrack
            if (SemanticDeduplicator.isMatch(
                    incoming = incomingWindow,
                    existing = candidate.window,
                    toleranceMs = effectiveToleranceMs,
                    isTrack = isTrack,
                )
            ) {
                matches += candidate
            }
        }

        when (matches.size) {
            0 -> return
            1 -> {
                val target = matches.first().record
                claimedTargetIds += target.id
                upgrades[record.id] = PlaybackHistoryUpgrade(targetId = target.id, upgradedRecord = record)
            }
            else -> {
                val sortedByDelta =
                    matches.sortedWith(
                        compareBy<IndexedSparseCandidate> { abs(it.record.stoppedAtMs - record.stoppedAtMs) }
                            .thenBy { it.record.id },
                    )
                val closest = sortedByDelta[0]
                val second = sortedByDelta[1]
                val closestDelta = abs(closest.record.stoppedAtMs - record.stoppedAtMs)
                val secondDelta = abs(second.record.stoppedAtMs - record.stoppedAtMs)
                if (closestDelta <= UNAMBIGUOUS_CLOSEST_DELTA_MS && secondDelta >= UNAMBIGUOUS_SECOND_DELTA_MS) {
                    claimedTargetIds += closest.record.id
                    upgrades[record.id] = PlaybackHistoryUpgrade(targetId = closest.record.id, upgradedRecord = record)
                } else {
                    ambiguousSkipIds += record.id
                    warnings +=
                        "Skipped ambiguous sparse native upgrade for '${record.media.title}' " +
                        "(${matches.size} sparse native plays matched within window; run Duplicate Reconciliation to resolve)"
                }
            }
        }
    }

    private fun mediaKeysCompatible(
        a: SemanticPlayMediaKeys,
        b: SemanticPlayMediaKeys,
    ): Boolean {
        if (a.primary.mediaEntityId != b.primary.mediaEntityId) return false
        return when {
            a.hasEpisodeIndices && b.hasEpisodeIndices -> a.primary == b.primary
            a.hasEpisodeIndices && !b.hasEpisodeIndices ->
                b.primary.episodeDiscriminator.startsWith("epTitle:") && a.titleKey == b.primary
            !a.hasEpisodeIndices && b.hasEpisodeIndices ->
                a.primary.episodeDiscriminator.startsWith("epTitle:") && b.titleKey == a.primary
            else -> a.primary == b.primary
        }
    }
}
