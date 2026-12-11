package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.withBackgroundWritePriority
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

/** Result of flushing a single batch into [HistoryBatchImportSink]. */
data class BatchFlushDelta(
    val batchIndex: Int,
    val batchSize: Int,
    val imported: Int,
    val skippedDuplicate: Int,
)

/**
 * Bounded-memory outbound sink that buffers [PlaybackHistoryRecord] entries and flushes them
 * idempotently via [PlaybackWriteRepository.insertBatchIfAbsentByImportKey] (or counts new vs.
 * duplicate rows in `dryRun` mode without writing).
 */
class HistoryBatchImportSink(
    private val playbackHistoryRepository: PlaybackWriteRepository,
    private val dryRun: Boolean,
    private val batchSize: Int,
    private val legacyKeyResolver: LegacyImportKeyResolver? = null,
    private val onBatchFlushed: (BatchFlushDelta) -> Unit = {},
) {
    private val buffer = ArrayList<PlaybackHistoryRecord>(batchSize.coerceAtLeast(1))
    private var batchIndex: Int = 0

    var importedCount: Int = 0
        private set

    var skippedDuplicateCount: Int = 0
        private set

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
                if (serverId != null && legacyKeyByScopedKey.isNotEmpty()) {
                    playbackHistoryRepository
                        .findExistingImportKeysForServer(serverId, legacyKeyByScopedKey.values.toSet())
                        .bind()
                } else {
                    emptySet()
                }

            val delta =
                if (dryRun) {
                    val existingScoped = playbackHistoryRepository.findExistingImportKeys(scopedKeys).bind()
                    val seenInChunk = hashSetOf<String>()
                    var existingCount = 0
                    for (record in chunk) {
                        val key = record.externalImportKey
                        val isDup =
                            key != null &&
                                (
                                    key in existingScoped ||
                                        legacyKeyByScopedKey[key] in existingLegacyOnServer ||
                                        !seenInChunk.add(key)
                                )
                        if (isDup) existingCount++
                    }
                    BatchFlushDelta(
                        batchIndex = batchIndex,
                        batchSize = chunk.size,
                        imported = chunk.size - existingCount,
                        skippedDuplicate = existingCount,
                    )
                } else {
                    val filteredChunk =
                        if (existingLegacyOnServer.isEmpty()) {
                            chunk
                        } else {
                            chunk.filter { record ->
                                val key = record.externalImportKey
                                key == null || legacyKeyByScopedKey[key] !in existingLegacyOnServer
                            }
                        }
                    val skippedByLegacy = chunk.size - filteredChunk.size
                    val inserted =
                        if (filteredChunk.isEmpty()) {
                            0
                        } else {
                            withBackgroundWritePriority {
                                playbackHistoryRepository.insertBatchIfAbsentByImportKey(filteredChunk)
                            }.bind()
                        }
                    yield()
                    BatchFlushDelta(
                        batchIndex = batchIndex,
                        batchSize = chunk.size,
                        imported = inserted,
                        skippedDuplicate = skippedByLegacy + (filteredChunk.size - inserted),
                    )
                }

            importedCount += delta.imported
            skippedDuplicateCount += delta.skippedDuplicate
            onBatchFlushed(delta)
            delta
        }
}
