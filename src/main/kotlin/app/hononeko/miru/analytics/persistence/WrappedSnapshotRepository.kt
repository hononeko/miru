package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.table.WrappedInsightsSnapshotsTable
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

    suspend fun deleteByViewerScopeKeys(viewerScopeKeys: Collection<String>): Either<MiruError.PersistenceError, Int>

    suspend fun deleteAll(): Either<MiruError.PersistenceError, Int>
}

class ExposedWrappedSnapshotRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : WrappedSnapshotRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun find(
        viewerScopeKey: String,
        utcYear: Int,
        timeZoneId: String,
    ): Either<MiruError.PersistenceError, WrappedSnapshotRecord?> =
        readDatabase.exposedReadQuery("wrapped_snapshot_find") {
            WrappedInsightsSnapshotsTable
                .selectAll()
                .where {
                    (WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey) and
                        (WrappedInsightsSnapshotsTable.utcYear eq utcYear) and
                        (WrappedInsightsSnapshotsTable.timeZoneId eq timeZoneId)
                }.singleOrNull()
                ?.toWrappedSnapshotRecord()
        }

    override suspend fun upsert(record: WrappedSnapshotRecord): Either<MiruError.PersistenceError, WrappedSnapshotRecord> =
        database.exposedQuery("wrapped_snapshot_upsert") {
            val updated =
                WrappedInsightsSnapshotsTable.update({
                    (WrappedInsightsSnapshotsTable.viewerScopeKey eq record.viewerScopeKey) and
                        (WrappedInsightsSnapshotsTable.utcYear eq record.utcYear) and
                        (WrappedInsightsSnapshotsTable.timeZoneId eq record.timeZoneId)
                }) {
                    it[detectorVersion] = record.detectorVersion
                    it[payloadJson] = record.payloadJson
                    it[computedAtMs] = record.computedAtMs
                    it[sourcePlayCount] = record.sourcePlayCount
                    it[sourceMaxStoppedAtMs] = record.sourceMaxStoppedAtMs
                }
            if (updated == 0) {
                WrappedInsightsSnapshotsTable.insert {
                    it[viewerScopeKey] = record.viewerScopeKey
                    it[utcYear] = record.utcYear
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
        database.exposedQuery("wrapped_snapshot_delete_by_viewer") {
            WrappedInsightsSnapshotsTable.deleteWhere {
                WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey
            }
        }

    override suspend fun deleteByViewerScopeKeys(viewerScopeKeys: Collection<String>): Either<MiruError.PersistenceError, Int> {
        val keys = viewerScopeKeys.distinct()
        if (keys.isEmpty()) return Either.Right(0)
        return database.exposedQuery("wrapped_snapshot_delete_by_viewers") {
            WrappedInsightsSnapshotsTable.deleteWhere {
                WrappedInsightsSnapshotsTable.viewerScopeKey inList keys
            }
        }
    }

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("wrapped_snapshot_delete_all") {
            WrappedInsightsSnapshotsTable.deleteAll()
        }
}

private fun ResultRow.toWrappedSnapshotRecord(): WrappedSnapshotRecord =
    WrappedSnapshotRecord(
        viewerScopeKey = this[WrappedInsightsSnapshotsTable.viewerScopeKey],
        utcYear = this[WrappedInsightsSnapshotsTable.utcYear],
        timeZoneId = this[WrappedInsightsSnapshotsTable.timeZoneId],
        detectorVersion = this[WrappedInsightsSnapshotsTable.detectorVersion],
        payloadJson = this[WrappedInsightsSnapshotsTable.payloadJson],
        computedAtMs = this[WrappedInsightsSnapshotsTable.computedAtMs],
        sourcePlayCount = this[WrappedInsightsSnapshotsTable.sourcePlayCount],
        sourceMaxStoppedAtMs = this[WrappedInsightsSnapshotsTable.sourceMaxStoppedAtMs],
    )
