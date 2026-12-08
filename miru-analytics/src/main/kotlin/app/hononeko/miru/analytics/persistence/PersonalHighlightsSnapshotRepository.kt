package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/** Persisted snapshot of computed Timely Personal Highlights for one `(viewerScopeKey, windowKey, timeZoneId)`. */
data class PersonalHighlightsSnapshotRecord(
    val viewerScopeKey: String,
    val windowKey: String,
    val timeZoneId: String,
    val detectorVersion: Int,
    val payloadJson: String,
    val computedAtMs: Long,
    val sourcePlayCount: Long,
    val sourceMaxStoppedAtMs: Long?,
)

interface PersonalHighlightsSnapshotRepository {
    suspend fun find(
        viewerScopeKey: String,
        windowKey: String,
        timeZoneId: String,
    ): Either<MiruError.PersistenceError, PersonalHighlightsSnapshotRecord?>

    suspend fun upsert(record: PersonalHighlightsSnapshotRecord): Either<MiruError.PersistenceError, PersonalHighlightsSnapshotRecord>

    suspend fun deleteByViewerScopeKey(viewerScopeKey: String): Either<MiruError.PersistenceError, Int>

    suspend fun deleteByViewerScopeKeys(viewerScopeKeys: Collection<String>): Either<MiruError.PersistenceError, Int>

    suspend fun deleteAll(): Either<MiruError.PersistenceError, Int>
}
