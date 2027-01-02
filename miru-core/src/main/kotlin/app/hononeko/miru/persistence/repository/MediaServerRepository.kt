package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AllowSelfLinkingUpdate
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.SlugUpdate
import arrow.core.Either

data class ServerDataCounts(
    val plays: Long = 0L,
    val users: Long = 0L,
    val libraries: Long = 0L,
)

/** Read-only CQRS port for `media_servers` lookups and per-server data counts. */
interface MediaServerReadRepository {
    suspend fun countServerData(id: String): Either<MiruError.PersistenceError, ServerDataCounts>

    suspend fun countAllServerData(): Either<MiruError.PersistenceError, Map<String, ServerDataCounts>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findBySlug(slug: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findByIdOrSlug(ref: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findByMachineId(machineId: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaServerRecord>>
}

/** Write-only CQRS port for `media_servers` mutations and deletions. */
interface MediaServerWriteRepository {
    suspend fun upsert(server: MediaServerRecord): Either<MiruError.PersistenceError, MediaServerRecord>

    suspend fun updateCredentials(
        id: String,
        name: String,
        baseUrl: String,
        encryptedToken: String?,
        clientIdentifier: String?,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, MediaServerRecord?>

    /**
     * Clears [MediaServerRecord.encryptedToken] for [id] while preserving the server row and all
     * child history, users, and libraries so disconnecting keeps historical telemetry intact.
     */
    suspend fun clearCredentials(
        id: String,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun updateExternalUrl(
        id: String,
        externalUrl: String?,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun updateSlug(
        id: String,
        slug: String,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun updateSettings(
        id: String,
        externalUrl: ExternalUrlUpdate = ExternalUrlUpdate.Unchanged,
        slug: SlugUpdate = SlugUpdate.Unchanged,
        name: NameUpdate = NameUpdate.Unchanged,
        allowSelfLinking: AllowSelfLinkingUpdate = AllowSelfLinkingUpdate.Unchanged,
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean>
}

interface MediaServerRepository :
    MediaServerReadRepository,
    MediaServerWriteRepository
