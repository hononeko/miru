package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.AuthAccountsTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.longParam
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.sql.SQLException

interface UserRepository {
    /** Writes everything a media server knows about the user. It never writes [UserRecord.alias], which stays as it is. */
    suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, UserRecord?>

    suspend fun findByIds(ids: Collection<String>): Either<MiruError.PersistenceError, List<UserRecord>>

    suspend fun findByExternalId(
        serverId: String,
        externalUserId: String,
    ): Either<MiruError.PersistenceError, UserRecord?>

    suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<UserRecord>>

    suspend fun findAll(): Either<MiruError.PersistenceError, List<UserRecord>>

    suspend fun updateLastSeen(
        id: String,
        lastSeenAtMs: Long,
        updatedAtMs: Long = lastSeenAtMs,
    ): Either<MiruError.PersistenceError, Boolean>

    /** Sets the user's alias, or clears it when [alias] is null. Returns the updated user, or null when there is none with [id]. */
    suspend fun updateAlias(
        id: String,
        alias: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?>

    /** Sets the user's alias only when they have none yet, so an alias an admin chose stays. Returns whether it was set. */
    suspend fun setAliasIfUnset(
        id: String,
        alias: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean>
}

class ExposedUserRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : UserRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord> =
        database.exposedQuery("user_upsert") {
            val updatedRows =
                UsersTable.update({ UsersTable.id eq user.id }) {
                    it[serverId] = user.serverId
                    it[externalUserId] = user.externalUserId
                    it[username] = user.username
                    it[displayName] = user.displayName
                    it[email] = user.email
                    it[thumbUrl] = user.thumbUrl
                    it[isAdmin] = user.isAdmin
                    if (user.lastSeenAtMs != null) {
                        it[lastSeenAtMs] = user.lastSeenAtMs
                    }
                    it[updatedAtMs] = user.updatedAtMs
                    it[deactivatedAtMs] = user.deactivatedAtMs
                }

            if (updatedRows > 0) {
                UsersTable
                    .selectAll()
                    .where { UsersTable.id eq user.id }
                    .singleOrNull()
                    ?.toUserRecord()
                    ?: throw SQLException("Upserted user '${user.id}' could not be reloaded")
            } else {
                UsersTable.upsert(
                    UsersTable.serverId,
                    UsersTable.externalUserId,
                    onUpdate = {
                        it[UsersTable.username] = insertValue(UsersTable.username)
                        it[UsersTable.displayName] = insertValue(UsersTable.displayName)
                        it[UsersTable.email] = insertValue(UsersTable.email)
                        it[UsersTable.thumbUrl] = insertValue(UsersTable.thumbUrl)
                        it[UsersTable.isAdmin] = insertValue(UsersTable.isAdmin)
                        it[UsersTable.lastSeenAtMs] = coalesce(insertValue(UsersTable.lastSeenAtMs), UsersTable.lastSeenAtMs)
                        it[UsersTable.updatedAtMs] = insertValue(UsersTable.updatedAtMs)
                        it[UsersTable.deactivatedAtMs] = insertValue(UsersTable.deactivatedAtMs)
                    },
                ) {
                    it[id] = user.id
                    it[serverId] = user.serverId
                    it[externalUserId] = user.externalUserId
                    it[username] = user.username
                    it[displayName] = user.displayName
                    it[email] = user.email
                    it[thumbUrl] = user.thumbUrl
                    it[isAdmin] = user.isAdmin
                    it[lastSeenAtMs] = user.lastSeenAtMs
                    it[createdAtMs] = user.createdAtMs
                    it[updatedAtMs] = user.updatedAtMs
                    it[deactivatedAtMs] = user.deactivatedAtMs
                }
                UsersTable
                    .selectAll()
                    .where { (UsersTable.serverId eq user.serverId) and (UsersTable.externalUserId eq user.externalUserId) }
                    .singleOrNull()
                    ?.toUserRecord()
                    ?: throw SQLException("Upserted user '${user.serverId}/${user.externalUserId}' could not be reloaded")
            }
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, UserRecord?> =
        readDatabase.exposedReadQuery("user_find_by_id") {
            UsersTable
                .selectAll()
                .where { UsersTable.id eq id }
                .singleOrNull()
                ?.toUserRecord()
        }

    override suspend fun findByIds(ids: Collection<String>): Either<MiruError.PersistenceError, List<UserRecord>> {
        val uniqueIds = ids.distinct()
        if (uniqueIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("user_find_by_ids") {
            UsersTable
                .selectAll()
                .where { UsersTable.id inList uniqueIds }
                .map { it.toUserRecord() }
        }
    }

    override suspend fun findByExternalId(
        serverId: String,
        externalUserId: String,
    ): Either<MiruError.PersistenceError, UserRecord?> =
        readDatabase.exposedReadQuery("user_find_by_external_id") {
            UsersTable
                .selectAll()
                .where { (UsersTable.serverId eq serverId) and (UsersTable.externalUserId eq externalUserId) }
                .singleOrNull()
                ?.toUserRecord()
        }

    override suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<UserRecord>> =
        readDatabase.exposedReadQuery("user_find_by_server") {
            UsersTable
                .selectAll()
                .where { UsersTable.serverId eq serverId }
                .orderBy(UsersTable.username to SortOrder.ASC, UsersTable.id to SortOrder.ASC)
                .map { it.toUserRecord() }
        }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<UserRecord>> =
        readDatabase.exposedReadQuery("user_find_all") {
            UsersTable
                .selectAll()
                .orderBy(UsersTable.username to SortOrder.ASC, UsersTable.id to SortOrder.ASC)
                .map { it.toUserRecord() }
        }

    override suspend fun updateLastSeen(
        id: String,
        lastSeenAtMs: Long,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("user_update_last_seen") {
            UsersTable.update({ UsersTable.id eq id }) {
                it[UsersTable.lastSeenAtMs] = longParam(lastSeenAtMs)
                it[UsersTable.updatedAtMs] = updatedAtMs
            } > 0
        }

    override suspend fun updateAlias(
        id: String,
        alias: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> =
        database.exposedQuery("user_update_alias") {
            val linkedAccountId =
                AuthAccountMediaUsersTable
                    .select(AuthAccountMediaUsersTable.accountId)
                    .where { AuthAccountMediaUsersTable.mediaUserId eq id }
                    .limit(1)
                    .singleOrNull()
                    ?.get(AuthAccountMediaUsersTable.accountId)
            val updatedRows =
                if (linkedAccountId != null) {
                    // Linked media users keep their custom name on the Miru account, never stranded in users.alias.
                    AuthAccountsTable.update({ AuthAccountsTable.id eq linkedAccountId }) {
                        it[AuthAccountsTable.displayName] = alias
                        it[AuthAccountsTable.updatedAtMs] = updatedAtMs
                    }
                    UsersTable.update({ UsersTable.id eq id }) {
                        it[UsersTable.alias] = null
                        it[UsersTable.updatedAtMs] = updatedAtMs
                    }
                } else {
                    UsersTable.update({ UsersTable.id eq id }) {
                        it[UsersTable.alias] = alias
                        it[UsersTable.updatedAtMs] = updatedAtMs
                    }
                }
            if (updatedRows == 0) {
                null
            } else {
                UsersTable
                    .selectAll()
                    .where { UsersTable.id eq id }
                    .singleOrNull()
                    ?.toUserRecord()
            }
        }

    override suspend fun setAliasIfUnset(
        id: String,
        alias: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("user_set_alias_if_unset") {
            val isLinked =
                AuthAccountMediaUsersTable
                    .select(AuthAccountMediaUsersTable.accountId)
                    .where { AuthAccountMediaUsersTable.mediaUserId eq id }
                    .limit(1)
                    .any()
            if (isLinked) {
                false
            } else {
                UsersTable.update({ (UsersTable.id eq id) and UsersTable.alias.isNull() }) {
                    it[UsersTable.alias] = alias
                    it[UsersTable.updatedAtMs] = updatedAtMs
                } > 0
            }
        }
}
