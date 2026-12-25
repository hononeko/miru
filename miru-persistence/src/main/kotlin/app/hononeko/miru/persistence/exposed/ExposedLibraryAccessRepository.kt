package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.UserLibraryAccessTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

class ExposedLibraryAccessRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : LibraryAccessRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit> =
        database.exposedQuery("library_replace_user_access") {
            UserLibraryAccessTable.deleteWhere { UserLibraryAccessTable.serverId eq serverId }

            val deduplicated = linkedMapOf<String, UserLibraryAccessRecord>()
            for (record in records) {
                val externalId = record.externalUserId.trim()
                if (externalId.isEmpty()) continue
                val existing = deduplicated[externalId]
                deduplicated[externalId] =
                    if (existing == null) {
                        record.copy(
                            serverId = serverId,
                            externalUserId = externalId,
                            sectionKeys =
                                if (record.allLibraries) {
                                    emptySet()
                                } else {
                                    record.sectionKeys.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                                },
                        )
                    } else {
                        val combinedAll = existing.allLibraries || record.allLibraries
                        val combinedKeys =
                            if (combinedAll) {
                                emptySet()
                            } else {
                                existing.sectionKeys + record.sectionKeys.map { it.trim() }.filter { it.isNotEmpty() }
                            }
                        existing.copy(
                            allLibraries = combinedAll,
                            sectionKeys = combinedKeys,
                            updatedAtMs = maxOf(existing.updatedAtMs, record.updatedAtMs),
                        )
                    }
            }

            for (record in deduplicated.values) {
                val encodedKeys =
                    if (record.allLibraries) {
                        "[]"
                    } else {
                        MiruJson.encodeToString(record.sectionKeys.sorted())
                    }
                UserLibraryAccessTable.insert {
                    it[UserLibraryAccessTable.serverId] = serverId
                    it[externalUserId] = record.externalUserId
                    it[allLibraries] = record.allLibraries
                    it[sectionKeysJson] = encodedKeys
                    it[updatedAtMs] = record.updatedAtMs
                }
            }
        }

    override suspend fun findUserLibraryAccessByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<UserLibraryAccessRecord>> =
        readDatabase.exposedReadQuery("library_find_user_access_by_server") {
            UserLibraryAccessTable
                .selectAll()
                .where { UserLibraryAccessTable.serverId eq serverId }
                .orderBy(UserLibraryAccessTable.externalUserId to SortOrder.ASC)
                .map { it.toUserLibraryAccessRecord() }
        }

    override suspend fun findAccessibleLibrariesForMediaUsers(
        mediaUserIds: Set<String>,
    ): Either<MiruError.PersistenceError, ResolvedLibraryAccess> {
        if (mediaUserIds.isEmpty()) {
            return Either.Right(ResolvedLibraryAccess.EMPTY)
        }
        return readDatabase.exposedReadQuery("library_find_accessible_for_users") {
            val userRows =
                UsersTable
                    .select(
                        UsersTable.id,
                        UsersTable.serverId,
                        UsersTable.externalUserId,
                        UsersTable.isAdmin,
                    ).where { (UsersTable.id inList mediaUserIds) and UsersTable.deactivatedAtMs.isNull() }
                    .toList()

            if (userRows.isEmpty()) {
                return@exposedReadQuery ResolvedLibraryAccess.EMPTY
            }

            val allLibrariesServerIds = linkedSetOf<String>()
            val pendingUserPairs = linkedSetOf<Pair<String, String>>()
            for (row in userRows) {
                val serverId = row[UsersTable.serverId]
                if (row[UsersTable.isAdmin]) {
                    allLibrariesServerIds += serverId
                } else {
                    pendingUserPairs += serverId to row[UsersTable.externalUserId]
                }
            }

            val filteredPending = pendingUserPairs.filter { (serverId, _) -> serverId !in allLibrariesServerIds }
            if (filteredPending.isEmpty()) {
                return@exposedReadQuery ResolvedLibraryAccess(
                    allLibrariesServerIds = allLibrariesServerIds,
                    allowedSections = emptySet(),
                )
            }

            val pendingByServer = filteredPending.groupBy({ it.first }, { it.second })
            val allowedSections = linkedSetOf<Pair<String, String>>()

            val accessRows =
                UserLibraryAccessTable
                    .selectAll()
                    .where { UserLibraryAccessTable.serverId inList pendingByServer.keys }
                    .map { it.toUserLibraryAccessRecord() }

            for (record in accessRows) {
                val targetExternalIds = pendingByServer[record.serverId].orEmpty()
                if (record.externalUserId !in targetExternalIds) continue

                if (record.allLibraries) {
                    allLibrariesServerIds += record.serverId
                } else {
                    for (sectionKey in record.sectionKeys) {
                        allowedSections += record.serverId to sectionKey
                    }
                }
            }

            ResolvedLibraryAccess(
                allLibrariesServerIds = allLibrariesServerIds,
                allowedSections = allowedSections,
            )
        }
    }

    override suspend fun findSectionKeysByRatingKey(
        ratingKey: String,
    ): Either<MiruError.PersistenceError, Set<Pair<String, String>>> {
        val trimmedKey = ratingKey.trim()
        if (trimmedKey.isEmpty()) {
            return Either.Right(emptySet())
        }
        return readDatabase.exposedReadQuery("library_find_sections_by_rating_key") {
            val livePairs = linkedSetOf<Pair<String, String>>()
            val liveServerIds = linkedSetOf<String>()

            MediaItemsCacheTable
                .select(MediaItemsCacheTable.serverId, MediaItemsCacheTable.sectionKey)
                .where { MediaItemsCacheTable.ratingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[MediaItemsCacheTable.serverId].trim()
                    val sectionKey = row[MediaItemsCacheTable.sectionKey].trim()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty()) {
                        livePairs += serverId to sectionKey
                        liveServerIds += serverId
                    }
                }

            MediaItemsCacheTable
                .select(MediaItemsCacheTable.serverId, MediaItemsCacheTable.sectionKey)
                .where { MediaItemsCacheTable.grandparentRatingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[MediaItemsCacheTable.serverId].trim()
                    val sectionKey = row[MediaItemsCacheTable.sectionKey].trim()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty()) {
                        livePairs += serverId to sectionKey
                        liveServerIds += serverId
                    }
                }

            val result = linkedSetOf<Pair<String, String>>()
            result.addAll(livePairs)

            // Only consult active sessions and playback history for servers that have no authoritative
            // live media_items_cache row for this ratingKey, so moving/recycling keys into a restricted
            // library section cannot inherit stale shared-section authorization from history.
            ActiveSessionsTable
                .select(ActiveSessionsTable.serverId, ActiveSessionsTable.librarySectionKey)
                .where { ActiveSessionsTable.ratingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[ActiveSessionsTable.serverId].trim()
                    val sectionKey = row[ActiveSessionsTable.librarySectionKey]?.trim().orEmpty()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty() && serverId !in liveServerIds) {
                        result += serverId to sectionKey
                    }
                }

            (HistoryMediaDimTable innerJoin PlaybackHistoryTable)
                .select(HistoryMediaDimTable.serverId, HistoryMediaDimTable.librarySectionKey)
                .withDistinct()
                .where { HistoryMediaDimTable.ratingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[HistoryMediaDimTable.serverId].trim()
                    val sectionKey = row[HistoryMediaDimTable.librarySectionKey]?.trim().orEmpty()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty() && serverId !in liveServerIds) {
                        result += serverId to sectionKey
                    }
                }

            result
        }
    }

    override suspend fun findSectionKeyForRatingKey(
        serverId: String,
        ratingKey: String,
    ): Either<MiruError.PersistenceError, String?> {
        val trimmedServerId = serverId.trim()
        val trimmedKey = ratingKey.trim()
        if (trimmedServerId.isEmpty() || trimmedKey.isEmpty()) {
            return Either.Right(null)
        }
        return readDatabase.exposedReadQuery("library_find_section_key_for_rating_key") {
            val direct =
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.sectionKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq trimmedServerId) and
                            (MediaItemsCacheTable.ratingKey eq trimmedKey)
                    }.limit(1)
                    .firstOrNull()
                    ?.get(MediaItemsCacheTable.sectionKey)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            if (direct != null) {
                direct
            } else {
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.sectionKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq trimmedServerId) and
                            (MediaItemsCacheTable.grandparentRatingKey eq trimmedKey)
                    }.limit(1)
                    .firstOrNull()
                    ?.get(MediaItemsCacheTable.sectionKey)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
        }
    }
}
