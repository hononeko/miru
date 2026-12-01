package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.table.PersonalHighlightsSnapshotsTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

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

class ExposedPersonalHighlightsSnapshotRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : PersonalHighlightsSnapshotRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun find(
        viewerScopeKey: String,
        windowKey: String,
        timeZoneId: String,
    ): Either<MiruError.PersistenceError, PersonalHighlightsSnapshotRecord?> =
        readDatabase.exposedReadQuery("personal_highlights_snapshot_find") {
            PersonalHighlightsSnapshotsTable
                .selectAll()
                .where {
                    (PersonalHighlightsSnapshotsTable.viewerScopeKey eq viewerScopeKey) and
                        (PersonalHighlightsSnapshotsTable.windowKey eq windowKey) and
                        (PersonalHighlightsSnapshotsTable.timeZoneId eq timeZoneId)
                }.singleOrNull()
                ?.toPersonalHighlightsSnapshotRecord()
        }

    override suspend fun upsert(
        record: PersonalHighlightsSnapshotRecord,
    ): Either<MiruError.PersistenceError, PersonalHighlightsSnapshotRecord> =
        database.exposedQuery("personal_highlights_snapshot_upsert") {
            val updated =
                PersonalHighlightsSnapshotsTable.update({
                    (PersonalHighlightsSnapshotsTable.viewerScopeKey eq record.viewerScopeKey) and
                        (PersonalHighlightsSnapshotsTable.windowKey eq record.windowKey) and
                        (PersonalHighlightsSnapshotsTable.timeZoneId eq record.timeZoneId)
                }) {
                    it[detectorVersion] = record.detectorVersion
                    it[payloadJson] = record.payloadJson
                    it[computedAtMs] = record.computedAtMs
                    it[sourcePlayCount] = record.sourcePlayCount
                    it[sourceMaxStoppedAtMs] = record.sourceMaxStoppedAtMs
                }
            if (updated == 0) {
                PersonalHighlightsSnapshotsTable.insert {
                    it[viewerScopeKey] = record.viewerScopeKey
                    it[windowKey] = record.windowKey
                    it[timeZoneId] = record.timeZoneId
                    it[detectorVersion] = record.detectorVersion
                    it[payloadJson] = record.payloadJson
                    it[computedAtMs] = record.computedAtMs
                    it[sourcePlayCount] = record.sourcePlayCount
                    it[sourceMaxStoppedAtMs] = record.sourceMaxStoppedAtMs
                }
            }
            record
        }

    override suspend fun deleteByViewerScopeKey(viewerScopeKey: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("personal_highlights_snapshot_delete_by_viewer") {
            PersonalHighlightsSnapshotsTable.deleteWhere {
                PersonalHighlightsSnapshotsTable.viewerScopeKey eq viewerScopeKey
            }
        }

    override suspend fun deleteByViewerScopeKeys(viewerScopeKeys: Collection<String>): Either<MiruError.PersistenceError, Int> {
        val keys = viewerScopeKeys.distinct()
        if (keys.isEmpty()) return Either.Right(0)
        return database.exposedQuery("personal_highlights_snapshot_delete_by_viewers") {
            PersonalHighlightsSnapshotsTable.deleteWhere {
                PersonalHighlightsSnapshotsTable.viewerScopeKey inList keys
            }
        }
    }

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("personal_highlights_snapshot_delete_all") {
            PersonalHighlightsSnapshotsTable.deleteAll()
        }
}

private fun ResultRow.toPersonalHighlightsSnapshotRecord(): PersonalHighlightsSnapshotRecord =
    PersonalHighlightsSnapshotRecord(
        viewerScopeKey = this[PersonalHighlightsSnapshotsTable.viewerScopeKey],
        windowKey = this[PersonalHighlightsSnapshotsTable.windowKey],
        timeZoneId = this[PersonalHighlightsSnapshotsTable.timeZoneId],
        detectorVersion = this[PersonalHighlightsSnapshotsTable.detectorVersion],
        payloadJson = this[PersonalHighlightsSnapshotsTable.payloadJson],
        computedAtMs = this[PersonalHighlightsSnapshotsTable.computedAtMs],
        sourcePlayCount = this[PersonalHighlightsSnapshotsTable.sourcePlayCount],
        sourceMaxStoppedAtMs = this[PersonalHighlightsSnapshotsTable.sourceMaxStoppedAtMs],
    )
