package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.table.ExternalIntegrationsTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository

class ExposedExternalIntegrationRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : ExternalIntegrationRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>> =
        readDatabase.exposedReadQuery("external_integrations_find_all") {
            ExternalIntegrationsTable
                .selectAll()
                .orderBy(ExternalIntegrationsTable.integrationType to SortOrder.ASC)
                .map { it.toExternalIntegrationRecord() }
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        readDatabase.exposedReadQuery("external_integrations_find_by_id") {
            ExternalIntegrationsTable
                .selectAll()
                .where { ExternalIntegrationsTable.id eq id }
                .singleOrNull()
                ?.toExternalIntegrationRecord()
        }

    override suspend fun findByType(type: IntegrationType): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        readDatabase.exposedReadQuery("external_integrations_find_by_type") {
            ExternalIntegrationsTable
                .selectAll()
                .where { ExternalIntegrationsTable.integrationType eq type.name }
                .singleOrNull()
                ?.toExternalIntegrationRecord()
        }

    override suspend fun upsert(record: ExternalIntegrationRecord): Either<MiruError.PersistenceError, ExternalIntegrationRecord> =
        database.exposedQuery("external_integrations_upsert") {
            val updated =
                ExternalIntegrationsTable.update({ ExternalIntegrationsTable.id eq record.id }) {
                    it[integrationType] = record.integrationType.name
                    it[baseUrl] = record.baseUrl
                    it[encryptedSecret] = record.encryptedSecret
                    it[configJson] = record.configJson
                    it[enabled] = record.enabled
                    it[updatedAtMs] = record.updatedAtMs
                }
            if (updated == 0) {
                ExternalIntegrationsTable.insert {
                    it[id] = record.id
                    it[integrationType] = record.integrationType.name
                    it[baseUrl] = record.baseUrl
                    it[encryptedSecret] = record.encryptedSecret
                    it[configJson] = record.configJson
                    it[enabled] = record.enabled
                    it[createdAtMs] = record.createdAtMs
                    it[updatedAtMs] = record.updatedAtMs
                }
            }
            record
        }

    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("external_integrations_delete_by_type") {
            ExternalIntegrationsTable.deleteWhere { ExternalIntegrationsTable.integrationType eq type.name } > 0
        }
}

private fun ResultRow.toExternalIntegrationRecord(): ExternalIntegrationRecord {
    val rawType = this[ExternalIntegrationsTable.integrationType]
    val type =
        IntegrationType.parse(rawType)
            ?: throw IllegalStateException("Unknown external integration type '$rawType'")
    return ExternalIntegrationRecord(
        id = this[ExternalIntegrationsTable.id],
        integrationType = type,
        baseUrl = this[ExternalIntegrationsTable.baseUrl],
        encryptedSecret = this[ExternalIntegrationsTable.encryptedSecret],
        configJson = this[ExternalIntegrationsTable.configJson],
        enabled = this[ExternalIntegrationsTable.enabled],
        createdAtMs = this[ExternalIntegrationsTable.createdAtMs],
        updatedAtMs = this[ExternalIntegrationsTable.updatedAtMs],
    )
}
