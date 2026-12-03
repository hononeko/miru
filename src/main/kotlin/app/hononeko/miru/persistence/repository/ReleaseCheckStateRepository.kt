package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ReleaseCheckStateRecord
import app.hononeko.miru.persistence.table.ReleaseCheckStateTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update

private const val SINGLETON_ROW_ID = 1

interface ReleaseCheckStateRepository {
    suspend fun get(): Either<MiruError.PersistenceError, ReleaseCheckStateRecord?>

    suspend fun upsert(record: ReleaseCheckStateRecord): Either<MiruError.PersistenceError, ReleaseCheckStateRecord>
}

class ExposedReleaseCheckStateRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : ReleaseCheckStateRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun get(): Either<MiruError.PersistenceError, ReleaseCheckStateRecord?> =
        readDatabase.exposedReadQuery("release_check_state_get") {
            ReleaseCheckStateTable
                .selectAll()
                .where { ReleaseCheckStateTable.id eq SINGLETON_ROW_ID }
                .singleOrNull()
                ?.toReleaseCheckStateRecord()
        }

    override suspend fun upsert(record: ReleaseCheckStateRecord): Either<MiruError.PersistenceError, ReleaseCheckStateRecord> =
        database.exposedQuery("release_check_state_upsert") {
            val updated =
                ReleaseCheckStateTable.update({ ReleaseCheckStateTable.id eq SINGLETON_ROW_ID }) {
                    it[latestVersion] = record.latestVersion
                    it[latestTagName] = record.latestTagName
                    it[latestName] = record.latestName
                    it[latestBody] = record.latestBody
                    it[latestHtmlUrl] = record.latestHtmlUrl
                    it[latestPublishedAtMs] = record.latestPublishedAtMs
                    it[checkedAtMs] = record.checkedAtMs
                    it[updatedAtMs] = record.updatedAtMs
                }
            if (updated == 0) {
                ReleaseCheckStateTable.insert {
                    it[id] = SINGLETON_ROW_ID
                    it[latestVersion] = record.latestVersion
                    it[latestTagName] = record.latestTagName
                    it[latestName] = record.latestName
                    it[latestBody] = record.latestBody
                    it[latestHtmlUrl] = record.latestHtmlUrl
                    it[latestPublishedAtMs] = record.latestPublishedAtMs
                    it[checkedAtMs] = record.checkedAtMs
                    it[updatedAtMs] = record.updatedAtMs
                }
            }
            record
        }
}

private fun ResultRow.toReleaseCheckStateRecord(): ReleaseCheckStateRecord =
    ReleaseCheckStateRecord(
        latestVersion = this[ReleaseCheckStateTable.latestVersion],
        latestTagName = this[ReleaseCheckStateTable.latestTagName],
        latestName = this[ReleaseCheckStateTable.latestName],
        latestBody = this[ReleaseCheckStateTable.latestBody],
        latestHtmlUrl = this[ReleaseCheckStateTable.latestHtmlUrl],
        latestPublishedAtMs = this[ReleaseCheckStateTable.latestPublishedAtMs],
        checkedAtMs = this[ReleaseCheckStateTable.checkedAtMs],
        updatedAtMs = this[ReleaseCheckStateTable.updatedAtMs],
    )
