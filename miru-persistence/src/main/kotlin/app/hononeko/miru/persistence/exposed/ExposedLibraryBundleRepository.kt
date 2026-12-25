package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.LibraryBundleMemberRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.table.LibraryBundleMembersTable
import app.hononeko.miru.persistence.table.LibraryBundlesTable
import arrow.core.Either
import arrow.core.raise.either
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import app.hononeko.miru.persistence.repository.LibraryBundleRepository

class ExposedLibraryBundleRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : LibraryBundleRepository {
    constructor(handle: DatabaseHandle) : this(handle.database, handle.readDatabase)

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<LibraryBundleRecord>> =
        readDatabase.exposedReadQuery("library_bundle_find_all") {
            val bundles =
                LibraryBundlesTable
                    .selectAll()
                    .orderBy(LibraryBundlesTable.name to SortOrder.ASC, LibraryBundlesTable.id to SortOrder.ASC)
                    .toList()
            if (bundles.isEmpty()) return@exposedReadQuery emptyList()

            val membersByBundle =
                LibraryBundleMembersTable
                    .selectAll()
                    .orderBy(
                        LibraryBundleMembersTable.createdAtMs to SortOrder.ASC,
                        LibraryBundleMembersTable.serverId to SortOrder.ASC,
                        LibraryBundleMembersTable.sectionKey to SortOrder.ASC,
                    ).map { it.toLibraryBundleMemberRecord() }
                    .groupBy { it.bundleId }

            bundles.map { row ->
                val bundleId = row[LibraryBundlesTable.id]
                LibraryBundleRecord(
                    id = bundleId,
                    name = row[LibraryBundlesTable.name],
                    sectionType = row[LibraryBundlesTable.sectionType],
                    members = membersByBundle[bundleId].orEmpty(),
                    createdAtMs = row[LibraryBundlesTable.createdAtMs],
                    updatedAtMs = row[LibraryBundlesTable.updatedAtMs],
                )
            }
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, LibraryBundleRecord?> =
        readDatabase.exposedReadQuery("library_bundle_find_by_id") {
            val row =
                LibraryBundlesTable
                    .selectAll()
                    .where { LibraryBundlesTable.id eq id }
                    .singleOrNull()
                    ?: return@exposedReadQuery null
            val members =
                LibraryBundleMembersTable
                    .selectAll()
                    .where { LibraryBundleMembersTable.bundleId eq id }
                    .orderBy(
                        LibraryBundleMembersTable.createdAtMs to SortOrder.ASC,
                        LibraryBundleMembersTable.serverId to SortOrder.ASC,
                        LibraryBundleMembersTable.sectionKey to SortOrder.ASC,
                    ).map { it.toLibraryBundleMemberRecord() }
            LibraryBundleRecord(
                id = row[LibraryBundlesTable.id],
                name = row[LibraryBundlesTable.name],
                sectionType = row[LibraryBundlesTable.sectionType],
                members = members,
                createdAtMs = row[LibraryBundlesTable.createdAtMs],
                updatedAtMs = row[LibraryBundlesTable.updatedAtMs],
            )
        }

    override suspend fun create(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long,
    ): Either<MiruError, LibraryBundleRecord> =
        either {
            val normalizedMembers = normalizeMemberRefs(members)
            val result =
                database.exposedQuery("library_bundle_create") {
                    LibraryBundlesTable.insert {
                        it[LibraryBundlesTable.id] = id
                        it[LibraryBundlesTable.name] = name
                        it[LibraryBundlesTable.sectionType] = sectionType
                        it[LibraryBundlesTable.createdAtMs] = nowMs
                        it[LibraryBundlesTable.updatedAtMs] = nowMs
                    }
                    if (normalizedMembers.isNotEmpty()) {
                        LibraryBundleMembersTable.batchInsert(normalizedMembers) { member ->
                            this[LibraryBundleMembersTable.bundleId] = id
                            this[LibraryBundleMembersTable.serverId] = member.serverId
                            this[LibraryBundleMembersTable.sectionKey] = member.sectionKey
                            this[LibraryBundleMembersTable.createdAtMs] = nowMs
                        }
                    }
                    LibraryBundleRecord(
                        id = id,
                        name = name,
                        sectionType = sectionType,
                        members =
                            normalizedMembers.map {
                                LibraryBundleMemberRecord(
                                    bundleId = id,
                                    serverId = it.serverId,
                                    sectionKey = it.sectionKey,
                                    createdAtMs = nowMs,
                                )
                            },
                        createdAtMs = nowMs,
                        updatedAtMs = nowMs,
                    )
                }
            result.fold(
                ifLeft = { err ->
                    if (err.isUniqueViolation) {
                        raise(MiruError.Conflict("One or more selected libraries already belong to another bundle"))
                    }
                    raise(err)
                },
                ifRight = { it },
            )
        }

    override suspend fun update(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long,
    ): Either<MiruError, LibraryBundleRecord> =
        either {
            val normalizedMembers = normalizeMemberRefs(members)
            val result =
                database.exposedQuery("library_bundle_update") {
                    val existing =
                        LibraryBundlesTable
                            .selectAll()
                            .where { LibraryBundlesTable.id eq id }
                            .singleOrNull()
                            ?: return@exposedQuery null
                    val createdAtMs = existing[LibraryBundlesTable.createdAtMs]
                    LibraryBundlesTable.update({ LibraryBundlesTable.id eq id }) {
                        it[LibraryBundlesTable.name] = name
                        it[LibraryBundlesTable.sectionType] = sectionType
                        it[LibraryBundlesTable.updatedAtMs] = nowMs
                    }
                    LibraryBundleMembersTable.deleteWhere { LibraryBundleMembersTable.bundleId eq id }
                    if (normalizedMembers.isNotEmpty()) {
                        LibraryBundleMembersTable.batchInsert(normalizedMembers) { member ->
                            this[LibraryBundleMembersTable.bundleId] = id
                            this[LibraryBundleMembersTable.serverId] = member.serverId
                            this[LibraryBundleMembersTable.sectionKey] = member.sectionKey
                            this[LibraryBundleMembersTable.createdAtMs] = nowMs
                        }
                    }
                    LibraryBundleRecord(
                        id = id,
                        name = name,
                        sectionType = sectionType,
                        members =
                            normalizedMembers.map {
                                LibraryBundleMemberRecord(
                                    bundleId = id,
                                    serverId = it.serverId,
                                    sectionKey = it.sectionKey,
                                    createdAtMs = nowMs,
                                )
                            },
                        createdAtMs = createdAtMs,
                        updatedAtMs = nowMs,
                    )
                }
            result.fold(
                ifLeft = { err ->
                    if (err.isUniqueViolation) {
                        raise(MiruError.Conflict("One or more selected libraries already belong to another bundle"))
                    }
                    raise(err)
                },
                ifRight = { updated ->
                    updated ?: raise(MiruError.NotFound(resource = "Library bundle", id = id))
                },
            )
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("library_bundle_delete") {
            LibraryBundlesTable.deleteWhere { LibraryBundlesTable.id eq id } > 0
        }

    private fun normalizeMemberRefs(members: List<LibraryBundleMemberRefRecord>): List<LibraryBundleMemberRefRecord> =
        members
            .mapNotNull { member ->
                val serverId = member.serverId.trim()
                val sectionKey = member.sectionKey.trim()
                if (serverId.isEmpty() || sectionKey.isEmpty()) null else LibraryBundleMemberRefRecord(serverId, sectionKey)
            }.distinct()
}
