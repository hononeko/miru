package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import arrow.core.Either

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
