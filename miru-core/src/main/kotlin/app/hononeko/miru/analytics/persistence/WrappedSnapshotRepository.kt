package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/** Persisted snapshot of computed Personal Wrapped patterns for one `(viewerScopeKey, utcYear, timeZoneId)`. */
data class WrappedSnapshotRecord(
    val viewerScopeKey: String,
    val utcYear: Int,
    val timeZoneId: String,
    val detectorVersion: Int,
    val payloadJson: String,
    val computedAtMs: Long,
    val sourcePlayCount: Long,
    val sourceMaxStoppedAtMs: Long?,
)

interface WrappedSnapshotRepository {
    suspend fun find(
        viewerScopeKey: String,
        utcYear: Int,
        timeZoneId: String,
    ): Either<MiruError.PersistenceError, WrappedSnapshotRecord?>

    suspend fun upsert(record: WrappedSnapshotRecord): Either<MiruError.PersistenceError, WrappedSnapshotRecord>

    suspend fun deleteByViewerScopeKey(viewerScopeKey: String): Either<MiruError.PersistenceError, Int>

    suspend fun deleteByViewerScopeKeyAndYear(
        viewerScopeKey: String,
        utcYear: Int,
    ): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    suspend fun deleteByViewerScopeKeys(viewerScopeKeys: Collection<String>): Either<MiruError.PersistenceError, Int>

    suspend fun deleteForYear(utcYear: Int): Either<MiruError.PersistenceError, Int> = deleteAll()

    suspend fun deleteAll(): Either<MiruError.PersistenceError, Int>
}
