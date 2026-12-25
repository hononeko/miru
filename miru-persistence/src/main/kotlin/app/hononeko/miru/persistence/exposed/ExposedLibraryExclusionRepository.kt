package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ExcludedLibraryRecord
import app.hononeko.miru.persistence.table.ServerExcludedLibrariesTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository

class ExposedLibraryExclusionRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : LibraryExclusionRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExcludedLibraryRecord>> =
        readDatabase.exposedReadQuery("library_exclusion_find_all") {
            ServerExcludedLibrariesTable
                .selectAll()
                .orderBy(
                    ServerExcludedLibrariesTable.serverId to SortOrder.ASC,
                    ServerExcludedLibrariesTable.sectionKey to SortOrder.ASC,
                ).map { it.toExcludedLibraryRecord() }
        }

    override suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, Set<String>> =
        readDatabase.exposedReadQuery("library_exclusion_find_by_server") {
            ServerExcludedLibrariesTable
                .selectAll()
                .where { ServerExcludedLibrariesTable.serverId eq serverId }
                .orderBy(ServerExcludedLibrariesTable.sectionKey to SortOrder.ASC)
                .mapTo(LinkedHashSet()) { it[ServerExcludedLibrariesTable.sectionKey] }
        }

    override suspend fun countByServer(): Either<MiruError.PersistenceError, Map<String, Int>> =
        readDatabase.exposedReadQuery("library_exclusion_count_by_server") {
            val counts = LinkedHashMap<String, Int>()
            ServerExcludedLibrariesTable
                .selectAll()
                .forEach { row ->
                    val sid = row[ServerExcludedLibrariesTable.serverId]
                    counts[sid] = (counts[sid] ?: 0) + 1
                }
            counts
        }

    override suspend fun replaceForServer(
        serverId: String,
        sectionKeys: Set<String>,
        excludedAtMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>> {
        val normalized =
            sectionKeys
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toCollection(LinkedHashSet())
        return database.exposedQuery("library_exclusion_replace_for_server") {
            val existingByKey =
                ServerExcludedLibrariesTable
                    .selectAll()
                    .where { ServerExcludedLibrariesTable.serverId eq serverId }
                    .associate { it[ServerExcludedLibrariesTable.sectionKey] to it[ServerExcludedLibrariesTable.excludedAtMs] }

            ServerExcludedLibrariesTable.deleteWhere { ServerExcludedLibrariesTable.serverId eq serverId }
            if (normalized.isNotEmpty()) {
                ServerExcludedLibrariesTable.batchInsert(normalized) { key ->
                    this[ServerExcludedLibrariesTable.serverId] = serverId
                    this[ServerExcludedLibrariesTable.sectionKey] = key
                    this[ServerExcludedLibrariesTable.excludedAtMs] = existingByKey[key] ?: excludedAtMs
                }
            }
            normalized
        }
    }
}
