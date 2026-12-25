package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

/**
 * Optional hook mapping a scoped `external_import_key` to a legacy Miru 1.x unscoped import key
 * (e.g. `"tautulli:<serverId>:<refId>"` -> `"tautulli:<refId>"`) so upgrades remain idempotent.
 */
fun interface LegacyImportKeyResolver {
    fun resolveLegacyKey(
        serverId: String,
        scopedImportKey: String,
    ): String?
}

/**
 * Optional Tier-2 semantic deduplication hook invoked on records that survive Tier-1
 * `external_import_key` filtering (and optional sparse-play upgrade matching) inside
 * [HistoryBatchImportSink].
 *
 * Implementations return the set of [PlaybackHistoryRecord.id] values that semantically matched an
 * existing or earlier play and must be skipped without writing.
 */
fun interface BatchSemanticDeduplicator {
    suspend fun findSemanticDuplicateIds(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError, Set<String>>
}

/** Result of evaluating a batch for same-server sparse-native play upgrades (ADR-005). */
data class SparseUpgradeMatchResult(
    /** Incoming record IDs paired with their target sparse row upgrade specification. */
    val upgradesByIncomingRecordId: Map<String, PlaybackHistoryUpgrade> = emptyMap(),
    /**
     * Incoming record IDs that ambiguously matched >= 2 sparse rows and must be skipped without
     * inserting a duplicate row.
     */
    val ambiguousSkipRecordIds: Set<String> = emptySet(),
    val warnings: List<String> = emptyList(),
)

/**
 * Optional sparse-to-rich play upgrade hook invoked AFTER Tier-1 exact-key filtering and BEFORE
 * Tier-2 semantic deduplication inside [HistoryBatchImportSink] (ADR-005).
 */
fun interface BatchSparsePlayUpgrader {
    suspend fun findSparseUpgrades(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError, SparseUpgradeMatchResult>
}

/** Per-user outcome tallies accumulated by [HistoryBatchImportSink]. */
data class SinkUserTallies(
    val imported: Int = 0,
    val upgraded: Int = 0,
    val skippedExactDuplicate: Int = 0,
    val skippedSemanticDuplicate: Int = 0,
)

/** Result of flushing a single batch into [HistoryBatchImportSink]. */
data class BatchFlushDelta(
    val batchIndex: Int,
    val batchSize: Int,
    val imported: Int,
    val skippedDuplicate: Int,
    val upgraded: Int = 0,
    val skippedExactDuplicate: Int = skippedDuplicate,
    val skippedSemanticDuplicate: Int = 0,
)

/**
 * Bounded-memory outbound sink that buffers [PlaybackHistoryRecord] entries and flushes them
 * idempotently via [PlaybackWriteRepository.insertBatchIfAbsentByImportKey] (or upgrades matching
 * sparse native rows via [PlaybackWriteRepository.upgradeSparseBatch]), with optional Tier-2
 * semantic deduplication and `dryRun` parity.
 */
class HistoryBatchImportSink(
    private val playbackHistoryRepository: PlaybackWriteRepository,
    private val dryRun: Boolean,
    private val batchSize: Int,
    private val legacyKeyResolver: LegacyImportKeyResolver? = null,
    private val semanticDeduplicator: BatchSemanticDeduplicator? = null,
    private val sparsePlayUpgrader: BatchSparsePlayUpgrader? = null,
    private val skipDbKeyPrecheck: Boolean = false,
    private val onWarning: (String) -> Unit = {},
    private val onBatchFlushed: (BatchFlushDelta) -> Unit = {},
) {
    private class MutableUserTallies {
        var imported: Int = 0
        var upgraded: Int = 0
        var skippedExactDuplicate: Int = 0
        var skippedSemanticDuplicate: Int = 0

        fun toImmutable(): SinkUserTallies =
            SinkUserTallies(
                imported = imported,
                upgraded = upgraded,
                skippedExactDuplicate = skippedExactDuplicate,
                skippedSemanticDuplicate = skippedSemanticDuplicate,
            )
    }

    private val buffer = ArrayList<PlaybackHistoryRecord>(batchSize.coerceAtLeast(1))
    private val userTallies = LinkedHashMap<String, MutableUserTallies>()
    private val seenKeysAcrossDryRun = HashSet<String>()
    private var batchIndex: Int = 0

    var importedCount: Int = 0
        private set

    var upgradedCount: Int = 0
        private set

    var skippedExactDuplicateCount: Int = 0
        private set

    var skippedSemanticDuplicateCount: Int = 0
        private set

    val skippedDuplicateCount: Int
        get() = skippedExactDuplicateCount + skippedSemanticDuplicateCount

    fun userTalliesSnapshot(): Map<String, SinkUserTallies> =
        userTallies.mapValues { (_, v) -> v.toImmutable() }

    suspend fun add(record: PlaybackHistoryRecord): Either<MiruError, Boolean> =
        either {
            buffer += record
            if (buffer.size >= batchSize) {
                flush().map {}.bind()
                true
            } else {
                false
            }
        }

    suspend fun flush(): Either<MiruError, BatchFlushDelta?> =
        either {
            if (buffer.isEmpty()) return@either null
            currentCoroutineContext().ensureActive()

            val chunk = buffer.toList()
            buffer.clear()
            batchIndex++

            val serverId = chunk.firstOrNull()?.serverId
            val scopedKeys = chunk.mapNotNull { it.externalImportKey }.toSet()
            val legacyKeyByScopedKey =
                if (serverId != null && legacyKeyResolver != null) {
                    scopedKeys
                        .mapNotNull { key ->
                            legacyKeyResolver.resolveLegacyKey(serverId, key)?.let { legacy -> key to legacy }
                        }.toMap()
                } else {
                    emptyMap()
                }
            val existingLegacyOnServer =
                if (!skipDbKeyPrecheck && serverId != null && legacyKeyByScopedKey.isNotEmpty()) {
                    playbackHistoryRepository
                        .findExistingImportKeysForServer(serverId, legacyKeyByScopedKey.values.toSet())
                        .bind()
                } else {
                    emptySet()
                }

            val needScopedPrecheck = dryRun || semanticDeduplicator != null || sparsePlayUpgrader != null
            val shouldQueryScopedKeys = needScopedPrecheck && (dryRun || !skipDbKeyPrecheck)
            val existingScoped =
                if (shouldQueryScopedKeys && scopedKeys.isNotEmpty()) {
                    playbackHistoryRepository.findExistingImportKeys(scopedKeys).bind()
                } else {
                    emptySet()
                }

            val delta =
                if (needScopedPrecheck) {
                    flushWithPrecheck(
                        chunk = chunk,
                        existingScoped = existingScoped,
                        legacyKeyByScopedKey = legacyKeyByScopedKey,
                        existingLegacyOnServer = existingLegacyOnServer,
                    ).bind()
                } else {
                    flushFastPath(
                        chunk = chunk,
                        legacyKeyByScopedKey = legacyKeyByScopedKey,
                        existingLegacyOnServer = existingLegacyOnServer,
                    ).bind()
                }

            skippedExactDuplicateCount += delta.skippedExactDuplicate
            skippedSemanticDuplicateCount += delta.skippedSemanticDuplicate
            onBatchFlushed(delta)
            if (!dryRun) {
                yield()
            }
            delta
        }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun flushWithPrecheck(
        chunk: List<PlaybackHistoryRecord>,
        existingScoped: Set<String>,
        legacyKeyByScopedKey: Map<String, String>,
        existingLegacyOnServer: Set<String>,
    ): Either<MiruError, BatchFlushDelta> =
        either {
            val seenInBatch = HashSet<String>(chunk.size)
            val afterTier1 = ArrayList<PlaybackHistoryRecord>(chunk.size)
            var skippedExact = 0

            for (record in chunk) {
                val key = record.externalImportKey
                val isTier1Dup =
                    key != null &&
                        (
                            key in existingScoped ||
                                legacyKeyByScopedKey[key] in existingLegacyOnServer ||
                                !seenInBatch.add(key) ||
                                (dryRun && !seenKeysAcrossDryRun.add(key))
                        )
                if (isTier1Dup) {
                    skippedExact++
                    talliesFor(record.userId).skippedExactDuplicate++
                } else {
                    afterTier1 += record
                }
            }

            var skippedSemantic = 0
            val sparseMatch =
                if (sparsePlayUpgrader != null && afterTier1.isNotEmpty()) {
                    sparsePlayUpgrader.findSparseUpgrades(afterTier1).bind()
                } else {
                    SparseUpgradeMatchResult()
                }
            sparseMatch.warnings.forEach(onWarning)

            val toUpgrade = ArrayList<PlaybackHistoryUpgrade>(sparseMatch.upgradesByIncomingRecordId.size)
            val upgradeUsers = ArrayList<String>(sparseMatch.upgradesByIncomingRecordId.size)
            val afterSparseUpgrade = ArrayList<PlaybackHistoryRecord>(afterTier1.size)
            for (record in afterTier1) {
                val upgradeSpec = sparseMatch.upgradesByIncomingRecordId[record.id]
                when {
                    upgradeSpec != null -> {
                        toUpgrade += upgradeSpec
                        upgradeUsers += record.userId
                    }
                    record.id in sparseMatch.ambiguousSkipRecordIds -> {
                        skippedSemantic++
                        talliesFor(record.userId).skippedSemanticDuplicate++
                    }
                    else -> afterSparseUpgrade += record
                }
            }

            val upgraded = commitSparseUpgrades(toUpgrade, upgradeUsers).bind()
            val upgradeRaceSkips = (toUpgrade.size - upgraded).coerceAtLeast(0)
            skippedExact += upgradeRaceSkips

            val semanticDupIds =
                if (semanticDeduplicator != null && afterSparseUpgrade.isNotEmpty()) {
                    semanticDeduplicator.findSemanticDuplicateIds(afterSparseUpgrade).bind()
                } else {
                    emptySet()
                }

            val toCommit = ArrayList<PlaybackHistoryRecord>(afterSparseUpgrade.size)
            for (record in afterSparseUpgrade) {
                if (record.id in semanticDupIds) {
                    skippedSemantic++
                    talliesFor(record.userId).skippedSemanticDuplicate++
                } else {
                    toCommit += record
                }
            }

            val committed =
                if (dryRun || toCommit.isEmpty()) {
                    for (record in toCommit) {
                        talliesFor(record.userId).imported++
                    }
                    importedCount += toCommit.size
                    toCommit.size
                } else {
                    val inserted =
                        withBackgroundWritePriority {
                            playbackHistoryRepository
                                .insertBatchIfAbsentByImportKey(toCommit)
                                .also { res ->
                                    res.onRight { count -> importedCount += count }
                                }
                        }.bind()
                    val raceDupes = (toCommit.size - inserted).coerceAtLeast(0)
                    skippedExact += raceDupes
                    recordBatchCommitTallies(toCommit, inserted)
                    inserted
                }

            BatchFlushDelta(
                batchIndex = batchIndex,
                batchSize = chunk.size,
                imported = committed,
                skippedDuplicate = skippedExact + skippedSemantic,
                upgraded = upgraded,
                skippedExactDuplicate = skippedExact,
                skippedSemanticDuplicate = skippedSemantic,
            )
        }

    private suspend fun commitSparseUpgrades(
        toUpgrade: List<PlaybackHistoryUpgrade>,
        upgradeUsers: List<String>,
    ): Either<MiruError, Int> =
        either {
            if (toUpgrade.isEmpty()) return@either 0
            if (dryRun) {
                for (userId in upgradeUsers) {
                    talliesFor(userId).upgraded++
                }
                upgradedCount += toUpgrade.size
                return@either toUpgrade.size
            }
            val upgraded =
                withBackgroundWritePriority {
                    playbackHistoryRepository
                        .upgradeSparseBatch(toUpgrade)
                        .also { res ->
                            res.onRight { count -> upgradedCount += count }
                        }
                }.bind()
            recordBatchUpgradeTallies(upgradeUsers, upgraded)
            yield()
            upgraded
        }

    private fun recordBatchUpgradeTallies(
        upgradeUsers: List<String>,
        upgraded: Int,
    ) {
        if (upgradeUsers.isEmpty()) return
        if (upgraded == upgradeUsers.size) {
            for (userId in upgradeUsers) {
                talliesFor(userId).upgraded++
            }
            return
        }
        var remaining = upgraded
        for (userId in upgradeUsers) {
            val tallies = talliesFor(userId)
            if (remaining > 0) {
                tallies.upgraded++
                remaining--
            } else {
                tallies.skippedExactDuplicate++
            }
        }
    }

    private suspend fun flushFastPath(
        chunk: List<PlaybackHistoryRecord>,
        legacyKeyByScopedKey: Map<String, String>,
        existingLegacyOnServer: Set<String>,
    ): Either<MiruError, BatchFlushDelta> =
        either {
            val filteredChunk = ArrayList<PlaybackHistoryRecord>(chunk.size)
            var skippedByLegacy = 0
            for (record in chunk) {
                val key = record.externalImportKey
                if (key != null && legacyKeyByScopedKey[key] in existingLegacyOnServer) {
                    skippedByLegacy++
                    talliesFor(record.userId).skippedExactDuplicate++
                } else {
                    filteredChunk += record
                }
            }
            val inserted =
                if (filteredChunk.isEmpty()) {
                    0
                } else {
                    withBackgroundWritePriority {
                        playbackHistoryRepository
                            .insertBatchIfAbsentByImportKey(filteredChunk)
                            .also { res ->
                                res.onRight { count -> importedCount += count }
                            }
                    }.bind()
                }
            val skippedByScoped = (filteredChunk.size - inserted).coerceAtLeast(0)
            recordBatchCommitTallies(filteredChunk, inserted)
            val totalExact = skippedByLegacy + skippedByScoped
            BatchFlushDelta(
                batchIndex = batchIndex,
                batchSize = chunk.size,
                imported = inserted,
                skippedDuplicate = totalExact,
                upgraded = 0,
                skippedExactDuplicate = totalExact,
                skippedSemanticDuplicate = 0,
            )
        }

    private fun recordBatchCommitTallies(
        candidates: List<PlaybackHistoryRecord>,
        inserted: Int,
    ) {
        if (candidates.isEmpty()) return
        if (inserted == candidates.size) {
            for (record in candidates) {
                talliesFor(record.userId).imported++
            }
            return
        }
        // Best-effort attribution when a fast-path DB insert skipped duplicates without pre-check.
        val distinctUsers = candidates.mapTo(LinkedHashSet()) { it.userId }
        if (distinctUsers.size == 1) {
            val tallies = talliesFor(distinctUsers.single())
            tallies.imported += inserted
            tallies.skippedExactDuplicate += (candidates.size - inserted).coerceAtLeast(0)
        } else {
            var remainingInserted = inserted
            for (record in candidates) {
                val tallies = talliesFor(record.userId)
                if (remainingInserted > 0) {
                    tallies.imported++
                    remainingInserted--
                } else {
                    tallies.skippedExactDuplicate++
                }
            }
        }
    }

    private fun talliesFor(userId: String): MutableUserTallies =
        userTallies.getOrPut(userId) { MutableUserTallies() }
}
