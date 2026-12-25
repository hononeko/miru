package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.BackupS3ConfigRecord
import app.hononeko.miru.persistence.model.BackupS3StorageMode
import app.hononeko.miru.persistence.table.BackupS3ConfigTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.BackupS3ConfigRepository

private const val SINGLETON_ROW_ID = 1

class ExposedBackupS3ConfigRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : BackupS3ConfigRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun get(): Either<MiruError.PersistenceError, BackupS3ConfigRecord?> =
        readDatabase.exposedReadQuery("backup_s3_config_get") {
            BackupS3ConfigTable
                .selectAll()
                .where { BackupS3ConfigTable.id eq SINGLETON_ROW_ID }
                .singleOrNull()
                ?.toBackupS3ConfigRecord()
        }

    override suspend fun upsert(record: BackupS3ConfigRecord): Either<MiruError.PersistenceError, BackupS3ConfigRecord> =
        database.exposedQuery("backup_s3_config_upsert") {
            val updated =
                BackupS3ConfigTable.update({ BackupS3ConfigTable.id eq SINGLETON_ROW_ID }) {
                    it[enabled] = record.enabled
                    it[endpoint] = record.endpoint
                    it[region] = record.region
                    it[bucket] = record.bucket
                    it[prefix] = record.prefix
                    it[forcePathStyle] = record.forcePathStyle
                    it[storageMode] = record.storageMode.name
                    it[clientEncryption] = record.clientEncryption
                    it[encryptedAccessKeyId] = record.encryptedAccessKeyId
                    it[encryptedSecretAccessKey] = record.encryptedSecretAccessKey
                    it[retentionCount] = record.retentionCount
                    it[retentionDays] = record.retentionDays
                    it[updatedAtMs] = record.updatedAtMs
                }
            if (updated == 0) {
                BackupS3ConfigTable.insert {
                    it[id] = SINGLETON_ROW_ID
                    it[enabled] = record.enabled
                    it[endpoint] = record.endpoint
                    it[region] = record.region
                    it[bucket] = record.bucket
                    it[prefix] = record.prefix
                    it[forcePathStyle] = record.forcePathStyle
                    it[storageMode] = record.storageMode.name
                    it[clientEncryption] = record.clientEncryption
                    it[encryptedAccessKeyId] = record.encryptedAccessKeyId
                    it[encryptedSecretAccessKey] = record.encryptedSecretAccessKey
                    it[retentionCount] = record.retentionCount
                    it[retentionDays] = record.retentionDays
                    it[updatedAtMs] = record.updatedAtMs
                }
            }
            record
        }

    override suspend fun delete(): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("backup_s3_config_delete") {
            BackupS3ConfigTable.deleteWhere { BackupS3ConfigTable.id eq SINGLETON_ROW_ID } > 0
        }
}

private fun ResultRow.toBackupS3ConfigRecord(): BackupS3ConfigRecord =
    BackupS3ConfigRecord(
        enabled = this[BackupS3ConfigTable.enabled],
        endpoint = this[BackupS3ConfigTable.endpoint],
        region = this[BackupS3ConfigTable.region],
        bucket = this[BackupS3ConfigTable.bucket],
        prefix = this[BackupS3ConfigTable.prefix],
        forcePathStyle = this[BackupS3ConfigTable.forcePathStyle],
        storageMode = BackupS3StorageMode.parse(this[BackupS3ConfigTable.storageMode]) ?: BackupS3StorageMode.MIRROR,
        clientEncryption = this[BackupS3ConfigTable.clientEncryption],
        encryptedAccessKeyId = this[BackupS3ConfigTable.encryptedAccessKeyId],
        encryptedSecretAccessKey = this[BackupS3ConfigTable.encryptedSecretAccessKey],
        retentionCount = this[BackupS3ConfigTable.retentionCount],
        retentionDays = this[BackupS3ConfigTable.retentionDays],
        updatedAtMs = this[BackupS3ConfigTable.updatedAtMs],
    )
