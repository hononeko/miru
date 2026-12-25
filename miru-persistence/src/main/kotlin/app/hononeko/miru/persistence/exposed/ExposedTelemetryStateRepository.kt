package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.TelemetryStateRecord
import app.hononeko.miru.persistence.table.TelemetryStateTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.TelemetryStateRepository

private const val SINGLETON_ROW_ID = 1

class ExposedTelemetryStateRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : TelemetryStateRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun get(): Either<MiruError.PersistenceError, TelemetryStateRecord?> =
        readDatabase.exposedReadQuery("telemetry_state_get") {
            TelemetryStateTable
                .selectAll()
                .where { TelemetryStateTable.id eq SINGLETON_ROW_ID }
                .singleOrNull()
                ?.toTelemetryStateRecord()
        }

    override suspend fun getOrCreate(
        installationId: String,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, TelemetryStateRecord> {
        val inserted =
            database.exposedQuery("telemetry_state_get_or_create") {
                val existing =
                    TelemetryStateTable
                        .selectAll()
                        .where { TelemetryStateTable.id eq SINGLETON_ROW_ID }
                        .singleOrNull()
                        ?.toTelemetryStateRecord()
                if (existing != null) {
                    existing
                } else {
                    TelemetryStateTable.insert {
                        it[id] = SINGLETON_ROW_ID
                        it[TelemetryStateTable.installationId] = installationId
                        it[lastSentAtMs] = null
                        it[lastSentVersion] = null
                        it[createdAtMs] = nowMs
                        it[updatedAtMs] = nowMs
                    }
                    TelemetryStateRecord(
                        installationId = installationId,
                        lastSentAtMs = null,
                        lastSentVersion = null,
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    )
                }
            }
        return when (inserted) {
            is Either.Right -> inserted
            is Either.Left ->
                if (inserted.value.isUniqueViolation) {
                    database
                        .exposedQuery("telemetry_state_get_after_race") {
                            TelemetryStateTable
                                .selectAll()
                                .where { TelemetryStateTable.id eq SINGLETON_ROW_ID }
                                .singleOrNull()
                                ?.toTelemetryStateRecord()
                        }.fold(
                            ifLeft = { Either.Left(it) },
                            ifRight = { record ->
                                if (record != null) {
                                    Either.Right(record)
                                } else {
                                    Either.Left(inserted.value)
                                }
                            },
                        )
                } else {
                    inserted
                }
        }
    }

    override suspend fun recordSent(
        version: String,
        sentAtMs: Long,
    ): Either<MiruError.PersistenceError, TelemetryStateRecord?> =
        database.exposedQuery("telemetry_state_record_sent") {
            val updated =
                TelemetryStateTable.update({ TelemetryStateTable.id eq SINGLETON_ROW_ID }) {
                    it[lastSentAtMs] = sentAtMs
                    it[lastSentVersion] = version
                    it[updatedAtMs] = sentAtMs
                }
            if (updated == 0) {
                null
            } else {
                TelemetryStateTable
                    .selectAll()
                    .where { TelemetryStateTable.id eq SINGLETON_ROW_ID }
                    .singleOrNull()
                    ?.toTelemetryStateRecord()
            }
        }
}

private fun ResultRow.toTelemetryStateRecord(): TelemetryStateRecord =
    TelemetryStateRecord(
        installationId = this[TelemetryStateTable.installationId],
        lastSentAtMs = this[TelemetryStateTable.lastSentAtMs],
        lastSentVersion = this[TelemetryStateTable.lastSentVersion],
        createdAtMs = this[TelemetryStateTable.createdAtMs],
        updatedAtMs = this[TelemetryStateTable.updatedAtMs],
    )
