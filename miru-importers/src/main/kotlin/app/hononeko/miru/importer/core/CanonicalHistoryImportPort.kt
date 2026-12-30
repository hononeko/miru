package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import java.security.MessageDigest

private const val FALLBACK_HASH_HEX_LENGTH = 32
private const val KEY_FIELD_SEPARATOR = '\u001F'

/**
 * Deterministic `external_import_key` builder shared across all canonical importers.
 *
 * - Sources with native play/session IDs produce `"<source>:<serverId>:<sourcePlayId>"` (preserving
 *   existing `"tautulli:<serverId>:<refId>"` and `"tracearr:<serverId>:<chainId>"` keys verbatim).
 * - Sources lacking a native play ID derive a deterministic 128-bit SHA-256 fallback key from
 *   `(source, serverId, externalUserId, mediaKey, startedAtMs)` so re-imports remain idempotent.
 */
object CanonicalImportKeyBuilder {
    fun resolveImportKey(
        source: String,
        serverId: String,
        play: CanonicalImportRecord.Play,
    ): String {
        val baseSource = source.trim().lowercase()
        val normalizedSource = if (play.isSynthesizedSparse) "$baseSource-inferred" else baseSource
        val nativeId = play.sourcePlayId?.trim()?.takeIf { it.isNotEmpty() }
        if (nativeId != null) {
            return "$normalizedSource:$serverId:$nativeId"
        }
        return deterministicFallbackKey(
            source = normalizedSource,
            serverId = serverId,
            externalUserId = play.userExternalId.trim(),
            mediaKey = play.media.ratingKey.trim(),
            startedAtMs = play.startedAtMs,
        )
    }

    fun deterministicFallbackKey(
        source: String,
        serverId: String,
        externalUserId: String,
        mediaKey: String,
        startedAtMs: Long,
    ): String {
        val normalizedSource = source.trim().lowercase()
        val payload =
            buildString {
                append(normalizedSource).append(KEY_FIELD_SEPARATOR)
                append(serverId).append(KEY_FIELD_SEPARATOR)
                append(externalUserId).append(KEY_FIELD_SEPARATOR)
                append(mediaKey).append(KEY_FIELD_SEPARATOR)
                append(startedAtMs)
            }
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        val hex = CharArray(FALLBACK_HASH_HEX_LENGTH)
        val digits = "0123456789abcdef"
        for (i in 0 until FALLBACK_HASH_HEX_LENGTH / 2) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return "$normalizedSource:$serverId:hash:${String(hex)}"
    }
}

/**
 * Streaming in-process writer handed to importers inside [CanonicalHistoryImportPort.importStream]
 * so canonical records flow directly into Miru's persistence sink in O(1) memory with zero JSON overhead.
 */
interface CanonicalImportWriter {
    suspend fun emitUser(user: CanonicalImportRecord.User): Either<MiruError, Unit>

    suspend fun emitPlay(play: CanonicalImportRecord.Play): Either<MiruError, Unit>
}

/**
 * Unified inbound Anti-Corruption Layer (ACL) boundary for external historical importers.
 *
 * Completely free of Miru persistence and analytics types so source-specific importers (Tautulli,
 * Tracearr, future sources) translate strictly into [CanonicalImportRecord] DTOs and delegate
 * server resolution, user upsert, normalization, bounded-memory batched persistence, idempotency,
 * and post-import cache/snapshot invalidation to this port.
 */
interface CanonicalHistoryImportPort {
    suspend fun listTargetServers(): Either<MiruError, List<CanonicalImportTargetServer>>

    suspend fun findTargetServerById(id: String): Either<MiruError, CanonicalImportTargetServer?>

    suspend fun findTargetServerByMachineId(machineId: String): Either<MiruError, CanonicalImportTargetServer?>

    suspend fun createPlaceholderServer(
        request: CanonicalPlaceholderServerRequest,
    ): Either<MiruError, CanonicalImportTargetServer>

    suspend fun listExistingUsers(serverId: String): Either<MiruError, List<CanonicalExistingUserHint>>

    /** Batch-loads cached media metadata hints from `media_items_cache` for [ratingKeys] on [serverId]. */
    suspend fun findCachedMediaHints(
        serverId: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError, Map<String, CanonicalMediaCacheHint>> = Either.Right(emptyMap())

    /** Counts sparse native plays (`plex-native:` / `jellyfin-native:`) on [serverId] via partial index. */
    suspend fun countSparseNativePlays(serverId: String): Either<MiruError, Long> = Either.Right(0L)

    /**
     * Opens a streaming canonical import session for [manifest] and [options].
     *
     * Validates [manifest] up front, invokes [produce] to emit canonical users and plays in O(1)
     * memory, flushes remaining batches, updates user `lastSeenAtMs`, and triggers post-import
     * invalidation when [CanonicalImportOptions.invalidateAfterImport] is true and plays were committed.
     */
    suspend fun importStream(
        manifest: CanonicalImportRecord.Manifest,
        options: CanonicalImportOptions,
        produce: suspend (CanonicalImportWriter) -> Either<MiruError, Unit>,
    ): Either<MiruError, CanonicalImportResult>

    /**
     * Convenience overload ingesting a [Sequence] of [CanonicalImportRecord] beginning with a
     * [CanonicalImportRecord.Manifest] (useful for NDJSON pipelines and contract tests).
     */
    suspend fun importRecords(
        records: Sequence<CanonicalImportRecord>,
        options: CanonicalImportOptions,
    ): Either<MiruError, CanonicalImportResult>

    /** Triggers post-import snapshot invalidation and query-planner optimization for multi-server runs. */
    suspend fun notifyHistoryImported()
}
