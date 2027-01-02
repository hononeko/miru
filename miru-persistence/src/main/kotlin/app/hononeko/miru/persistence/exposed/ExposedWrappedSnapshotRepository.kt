package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.table.WrappedInsightsSnapshotsTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRecord
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository

class ExposedWrappedSnapshotRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val maxTimeZonesPerViewerYear: Int = DEFAULT_MAX_TIMEZONES_PER_VIEWER_YEAR,
    private val maxSnapshotsPerViewer: Int = DEFAULT_MAX_SNAPSHOTS_PER_VIEWER,
) : WrappedSnapshotRepository {
    constructor(
        handle: DatabaseHandle,
        maxTimeZonesPerViewerYear: Int = DEFAULT_MAX_TIMEZONES_PER_VIEWER_YEAR,
        maxSnapshotsPerViewer: Int = DEFAULT_MAX_SNAPSHOTS_PER_VIEWER,
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        maxTimeZonesPerViewerYear = maxTimeZonesPerViewerYear,
        maxSnapshotsPerViewer = maxSnapshotsPerViewer,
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
                evictExcessSnapshots(record.viewerScopeKey, record.utcYear)
            }
            record
        }

    private fun evictExcessSnapshots(
        viewerScopeKey: String,
        utcYear: Int,
    ) {
        if (maxTimeZonesPerViewerYear > 0) {
            val staleTzIds =
                WrappedInsightsSnapshotsTable
                    .select(WrappedInsightsSnapshotsTable.timeZoneId)
                    .where {
                        (WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey) and
                            (WrappedInsightsSnapshotsTable.utcYear eq utcYear)
                    }.orderBy(
                        WrappedInsightsSnapshotsTable.computedAtMs to SortOrder.DESC,
                        WrappedInsightsSnapshotsTable.timeZoneId to SortOrder.ASC,
                    ).drop(maxTimeZonesPerViewerYear)
                    .map { it[WrappedInsightsSnapshotsTable.timeZoneId] }
            for (oldTz in staleTzIds) {
                WrappedInsightsSnapshotsTable.deleteWhere {
                    (WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey) and
                        (WrappedInsightsSnapshotsTable.utcYear eq utcYear) and
                        (WrappedInsightsSnapshotsTable.timeZoneId eq oldTz)
                }
            }
        }
        if (maxSnapshotsPerViewer > 0) {
            val stalePairs =
                WrappedInsightsSnapshotsTable
                    .select(WrappedInsightsSnapshotsTable.utcYear, WrappedInsightsSnapshotsTable.timeZoneId)
                    .where { WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey }
                    .orderBy(
                        WrappedInsightsSnapshotsTable.computedAtMs to SortOrder.DESC,
                        WrappedInsightsSnapshotsTable.utcYear to SortOrder.DESC,
                        WrappedInsightsSnapshotsTable.timeZoneId to SortOrder.ASC,
                    ).drop(maxSnapshotsPerViewer)
                    .map { it[WrappedInsightsSnapshotsTable.utcYear] to it[WrappedInsightsSnapshotsTable.timeZoneId] }
            for ((oldYear, oldTz) in stalePairs) {
                WrappedInsightsSnapshotsTable.deleteWhere {
                    (WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey) and
                        (WrappedInsightsSnapshotsTable.utcYear eq oldYear) and
                        (WrappedInsightsSnapshotsTable.timeZoneId eq oldTz)
                }
            }
        }
    }

    override suspend fun deleteByViewerScopeKey(viewerScopeKey: String): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("wrapped_snapshot_delete_by_viewer") {
            WrappedInsightsSnapshotsTable.deleteWhere {
                WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey
            }
        }

    override suspend fun deleteByViewerScopeKeyAndYear(
        viewerScopeKey: String,
        utcYear: Int,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("wrapped_snapshot_delete_by_viewer_and_year") {
            WrappedInsightsSnapshotsTable.deleteWhere {
                (WrappedInsightsSnapshotsTable.viewerScopeKey eq viewerScopeKey) and
                    (WrappedInsightsSnapshotsTable.utcYear eq utcYear)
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

    override suspend fun deleteForYear(utcYear: Int): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("wrapped_snapshot_delete_for_year") {
            WrappedInsightsSnapshotsTable.deleteWhere {
                WrappedInsightsSnapshotsTable.utcYear eq utcYear
            }
        }

    override suspend fun deleteAll(): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("wrapped_snapshot_delete_all") {
            WrappedInsightsSnapshotsTable.deleteAll()
        }

    companion object {
        const val DEFAULT_MAX_TIMEZONES_PER_VIEWER_YEAR: Int = 4
        const val DEFAULT_MAX_SNAPSHOTS_PER_VIEWER: Int = 32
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
