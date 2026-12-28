package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import arrow.core.Either

/** Read-only CQRS port for media-server users. */
interface UserReadRepository {
    suspend fun findById(id: String): Either<MiruError.PersistenceError, UserRecord?>

    suspend fun findByIds(ids: Collection<String>): Either<MiruError.PersistenceError, List<UserRecord>>

    suspend fun findByExternalId(
        serverId: String,
        externalUserId: String,
    ): Either<MiruError.PersistenceError, UserRecord?>

    suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<UserRecord>>

    suspend fun findAll(): Either<MiruError.PersistenceError, List<UserRecord>>

    /** Returns all media-server users whose [UserRecord.trackingIgnored] flag is enabled. */
    suspend fun findAllTrackingIgnored(): Either<MiruError.PersistenceError, List<UserRecord>> =
        findAll().map { users -> users.filter(UserRecord::trackingIgnored) }
}

/** Write-only CQRS port for media-server user mutations. */
interface UserWriteRepository {
    /**
     * Writes everything a media server knows about the user. Never overwrites admin-managed
     * [UserRecord.alias] or [UserRecord.trackingIgnored] on existing rows.
     */
    suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord>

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

    /** Updates [UserRecord.trackingIgnored] for media user [id]. Returns the updated record, or null when [id] does not exist. */
    suspend fun updateTrackingIgnored(
        id: String,
        ignored: Boolean,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> =
        Either.Left(
            MiruError.PersistenceError(
                operation = "user_update_tracking_ignored",
                message = "updateTrackingIgnored is not implemented by ${this::class.simpleName}",
            ),
        )
}

interface UserRepository :
    UserReadRepository,
    UserWriteRepository
