package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.BackupSettingsRecord
import app.hononeko.miru.persistence.table.BackupSettingsTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.BackupSettingsRepository

private const val SINGLETON_ROW_ID = 1

class ExposedBackupSettingsRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : BackupSettingsRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun get(): Either<MiruError.PersistenceError, BackupSettingsRecord?> =
        readDatabase.exposedReadQuery("backup_settings_get") {
            BackupSettingsTable
                .selectAll()
                .where { BackupSettingsTable.id eq SINGLETON_ROW_ID }
                .singleOrNull()
                ?.toBackupSettingsRecord()
        }

    override suspend fun upsert(record: BackupSettingsRecord): Either<MiruError.PersistenceError, BackupSettingsRecord> =
        database.exposedQuery("backup_settings_upsert") {
            val updated =
                BackupSettingsTable.update({ BackupSettingsTable.id eq SINGLETON_ROW_ID }) {
                    it[retentionCount] = record.retentionCount
                    it[retentionDays] = record.retentionDays
                    it[updatedAtMs] = record.updatedAtMs
                }
            if (updated == 0) {
                BackupSettingsTable.insert {
                    it[id] = SINGLETON_ROW_ID
                    it[retentionCount] = record.retentionCount
                    it[retentionDays] = record.retentionDays
                    it[updatedAtMs] = record.updatedAtMs
                }
            }
            record
        }
}

private fun ResultRow.toBackupSettingsRecord(): BackupSettingsRecord =
    BackupSettingsRecord(
        retentionCount = this[BackupSettingsTable.retentionCount],
        retentionDays = this[BackupSettingsTable.retentionDays],
        updatedAtMs = this[BackupSettingsTable.updatedAtMs],
    )
