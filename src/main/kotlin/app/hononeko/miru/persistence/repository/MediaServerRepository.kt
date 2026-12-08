package app.hononeko.miru.persistence.repository

import app.hononeko.miru.persistence.rollup.applyRollupStateAfterServerDelete
import app.hononeko.miru.persistence.rollup.snapshotServerRollupTotalsBeforeDelete
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlCountAll
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.isUniqueConstraintViolation
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.table.LibrarySectionsTable
import app.hononeko.miru.persistence.table.MediaServersTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.sql.Connection
import java.sql.SQLException
import java.util.Locale

data class ServerDataCounts(
    val plays: Long = 0L,
    val users: Long = 0L,
    val libraries: Long = 0L,
)

interface MediaServerRepository {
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
        updatedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun countServerData(id: String): Either<MiruError.PersistenceError, ServerDataCounts>

    suspend fun countAllServerData(): Either<MiruError.PersistenceError, Map<String, ServerDataCounts>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findBySlug(slug: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findByIdOrSlug(ref: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findByMachineId(machineId: String): Either<MiruError.PersistenceError, MediaServerRecord?>

    suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaServerRecord>>

    suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean>
}

class ExposedMediaServerRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : MediaServerRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun upsert(server: MediaServerRecord): Either<MiruError.PersistenceError, MediaServerRecord> {
        val autoSlug = server.slug.trim().isEmpty()
        val maxAttempts = if (autoSlug) MAX_AUTO_SLUG_RETRY_ATTEMPTS else 1
        var lastError: MiruError.PersistenceError? = null
        repeat(maxAttempts) { attempt ->
            val result =
                database.exposedQuery("media_server_upsert") {
                    upsertLocked(server)
                }
            when (result) {
                is Either.Right -> return result
                is Either.Left -> {
                    lastError = result.value
                    val canRetry =
                        autoSlug &&
                            attempt + 1 < maxAttempts &&
                            isUniqueConstraintViolation(result.value.cause)
                    if (!canRetry) {
                        return result
                    }
                }
            }
        }
        return Either.Left(lastError ?: MiruError.PersistenceError("media_server_upsert", "Failed to upsert media server"))
    }

    private fun upsertLocked(server: MediaServerRecord): MediaServerRecord {
        updateExistingServerById(server)?.let { return it }
        updateExistingServerByMachineId(server)?.let { return it }

        val resolvedSlug = resolveNewServerSlug(server)
        MediaServersTable.upsert(
            MediaServersTable.machineId,
            onUpdate = {
                it[MediaServersTable.name] = insertValue(MediaServersTable.name)
                it[MediaServersTable.serverType] = insertValue(MediaServersTable.serverType)
                it[MediaServersTable.baseUrl] = insertValue(MediaServersTable.baseUrl)
                it[MediaServersTable.externalUrl] =
                    coalesce(insertValue(MediaServersTable.externalUrl), MediaServersTable.externalUrl)
                it[MediaServersTable.encryptedToken] =
                    coalesce(insertValue(MediaServersTable.encryptedToken), MediaServersTable.encryptedToken)
                it[MediaServersTable.clientIdentifier] =
                    coalesce(insertValue(MediaServersTable.clientIdentifier), MediaServersTable.clientIdentifier)
                it[MediaServersTable.pollIntervalSeconds] =
                    coalesce(insertValue(MediaServersTable.pollIntervalSeconds), MediaServersTable.pollIntervalSeconds)
                it[MediaServersTable.websocketEnabled] =
                    coalesce(insertValue(MediaServersTable.websocketEnabled), MediaServersTable.websocketEnabled)
                it[MediaServersTable.updatedAtMs] = insertValue(MediaServersTable.updatedAtMs)
            },
        ) {
            it[id] = server.id
            it[slug] = resolvedSlug
            it[name] = server.name
            it[serverType] = server.serverType
            it[machineId] = server.machineId
            it[baseUrl] = server.baseUrl
            it[externalUrl] = server.externalUrl
            it[encryptedToken] = server.encryptedToken
            it[clientIdentifier] = server.clientIdentifier
            it[pollIntervalSeconds] = server.pollIntervalSeconds
            it[websocketEnabled] = server.websocketEnabled
            it[createdAtMs] = server.createdAtMs
            it[updatedAtMs] = server.updatedAtMs
        }
        return MediaServersTable
            .selectAll()
            .where { MediaServersTable.machineId eq server.machineId }
            .singleOrNull()
            ?.toMediaServerRecord()
            ?: throw SQLException("Upserted media server '${server.machineId}' could not be reloaded")
    }

    private fun updateExistingServerById(server: MediaServerRecord): MediaServerRecord? {
        val updatedRows =
            MediaServersTable.update({ MediaServersTable.id eq server.id }) {
                it[name] = server.name
                it[serverType] = server.serverType
                it[machineId] = server.machineId
                it[baseUrl] = server.baseUrl
                if (server.externalUrl != null) {
                    it[externalUrl] = server.externalUrl
                }
                if (server.encryptedToken != null) {
                    it[encryptedToken] = server.encryptedToken
                }
                if (server.clientIdentifier != null) {
                    it[clientIdentifier] = server.clientIdentifier
                }
                if (server.pollIntervalSeconds != null) {
                    it[pollIntervalSeconds] = server.pollIntervalSeconds
                }
                if (server.websocketEnabled != null) {
                    it[websocketEnabled] = server.websocketEnabled
                }
                it[updatedAtMs] = server.updatedAtMs
            }
        if (updatedRows == 0) {
            return null
        }
        return MediaServersTable
            .selectAll()
            .where { MediaServersTable.id eq server.id }
            .singleOrNull()
            ?.toMediaServerRecord()
            ?: throw SQLException("Upserted media server '${server.id}' could not be reloaded")
    }

    private fun updateExistingServerByMachineId(server: MediaServerRecord): MediaServerRecord? {
        val updatedRows =
            MediaServersTable.update({ MediaServersTable.machineId eq server.machineId }) {
                it[name] = server.name
                it[serverType] = server.serverType
                it[baseUrl] = server.baseUrl
                if (server.externalUrl != null) {
                    it[externalUrl] = server.externalUrl
                }
                if (server.encryptedToken != null) {
                    it[encryptedToken] = server.encryptedToken
                }
                if (server.clientIdentifier != null) {
                    it[clientIdentifier] = server.clientIdentifier
                }
                if (server.pollIntervalSeconds != null) {
                    it[pollIntervalSeconds] = server.pollIntervalSeconds
                }
                if (server.websocketEnabled != null) {
                    it[websocketEnabled] = server.websocketEnabled
                }
                it[updatedAtMs] = server.updatedAtMs
            }
        if (updatedRows == 0) {
            return null
        }
        return MediaServersTable
            .selectAll()
            .where { MediaServersTable.machineId eq server.machineId }
            .singleOrNull()
            ?.toMediaServerRecord()
            ?: throw SQLException("Upserted media server '${server.machineId}' could not be reloaded")
    }

    private fun resolveNewServerSlug(server: MediaServerRecord): String {
        val explicit = server.slug.trim().lowercase(Locale.ROOT)
        if (explicit.isNotEmpty()) {
            return explicit
        }
        val existingSlugs =
            MediaServersTable
                .select(MediaServersTable.slug)
                .map { it[MediaServersTable.slug] }
                .toSet()
        return MediaServerSlug.generateUnique(server.name, server.serverType, existingSlugs)
    }

    override suspend fun updateCredentials(
        id: String,
        name: String,
        baseUrl: String,
        encryptedToken: String?,
        clientIdentifier: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        database.exposedQuery("media_server_update_credentials") {
            val updatedRows =
                MediaServersTable.update({ MediaServersTable.id eq id }) {
                    it[MediaServersTable.name] = name
                    it[MediaServersTable.baseUrl] = baseUrl
                    it[MediaServersTable.encryptedToken] = encryptedToken
                    it[MediaServersTable.clientIdentifier] = clientIdentifier
                    it[MediaServersTable.updatedAtMs] = updatedAtMs
                }
            if (updatedRows > 0) {
                MediaServersTable
                    .selectAll()
                    .where { MediaServersTable.id eq id }
                    .singleOrNull()
                    ?.toMediaServerRecord()
            } else {
                null
            }
        }

    override suspend fun clearCredentials(
        id: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        database.exposedQuery("media_server_clear_credentials") {
            val updatedRows =
                MediaServersTable.update({ MediaServersTable.id eq id }) {
                    it[MediaServersTable.encryptedToken] = null
                    it[MediaServersTable.updatedAtMs] = updatedAtMs
                }
            if (updatedRows > 0) {
                MediaServersTable
                    .selectAll()
                    .where { MediaServersTable.id eq id }
                    .singleOrNull()
                    ?.toMediaServerRecord()
            } else {
                null
            }
        }

    override suspend fun updateExternalUrl(
        id: String,
        externalUrl: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        updateSettings(
            id = id,
            externalUrl = ExternalUrlUpdate.Set(externalUrl),
            slug = SlugUpdate.Unchanged,
            updatedAtMs = updatedAtMs,
        )

    override suspend fun updateSlug(
        id: String,
        slug: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        updateSettings(
            id = id,
            externalUrl = ExternalUrlUpdate.Unchanged,
            slug = SlugUpdate.Set(slug.trim().lowercase(Locale.ROOT)),
            updatedAtMs = updatedAtMs,
        )

    override suspend fun updateSettings(
        id: String,
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
        name: NameUpdate,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> {
        if (externalUrl is ExternalUrlUpdate.Unchanged && slug is SlugUpdate.Unchanged && name is NameUpdate.Unchanged) {
            return findById(id)
        }
        return database.exposedQuery("media_server_update_settings") {
            val updatedRows =
                MediaServersTable.update({ MediaServersTable.id eq id }) {
                    if (externalUrl is ExternalUrlUpdate.Set) {
                        it[MediaServersTable.externalUrl] = externalUrl.value
                    }
                    if (slug is SlugUpdate.Set) {
                        it[MediaServersTable.slug] = slug.value.trim().lowercase(Locale.ROOT)
                    }
                    if (name is NameUpdate.Set) {
                        it[MediaServersTable.name] = name.value.trim()
                    }
                    it[MediaServersTable.updatedAtMs] = updatedAtMs
                }
            if (updatedRows > 0) {
                MediaServersTable
                    .selectAll()
                    .where { MediaServersTable.id eq id }
                    .singleOrNull()
                    ?.toMediaServerRecord()
            } else {
                null
            }
        }
    }

    override suspend fun countServerData(id: String): Either<MiruError.PersistenceError, ServerDataCounts> =
        readDatabase.exposedReadQuery("media_server_count_data") {
            ServerDataCounts(
                plays = PlaybackHistoryTable.selectAll().where { PlaybackHistoryTable.serverId eq id }.count(),
                users = UsersTable.selectAll().where { UsersTable.serverId eq id }.count(),
                libraries = LibrarySectionsTable.selectAll().where { LibrarySectionsTable.serverId eq id }.count(),
            )
        }

    override suspend fun countAllServerData(): Either<MiruError.PersistenceError, Map<String, ServerDataCounts>> =
        readDatabase.exposedReadQuery("media_server_count_all_data") {
            val playCountExpr = SqlCountAll
            val playsByServer =
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.serverId, playCountExpr)
                    .groupBy(PlaybackHistoryTable.serverId)
                    .associate { row -> row[PlaybackHistoryTable.serverId] to row[playCountExpr] }

            val userCountExpr = UsersTable.id.count()
            val usersByServer =
                UsersTable
                    .select(UsersTable.serverId, userCountExpr)
                    .groupBy(UsersTable.serverId)
                    .associate { row -> row[UsersTable.serverId] to row[userCountExpr] }

            val libCountExpr = LibrarySectionsTable.sectionKey.count()
            val librariesByServer =
                LibrarySectionsTable
                    .select(LibrarySectionsTable.serverId, libCountExpr)
                    .groupBy(LibrarySectionsTable.serverId)
                    .associate { row -> row[LibrarySectionsTable.serverId] to row[libCountExpr] }

            val allIds = playsByServer.keys + usersByServer.keys + librariesByServer.keys
            allIds.associateWith { sid ->
                ServerDataCounts(
                    plays = playsByServer[sid] ?: 0L,
                    users = usersByServer[sid] ?: 0L,
                    libraries = librariesByServer[sid] ?: 0L,
                )
            }
        }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        readDatabase.exposedReadQuery("media_server_find_by_id") {
            MediaServersTable
                .selectAll()
                .where { MediaServersTable.id eq id }
                .singleOrNull()
                ?.toMediaServerRecord()
        }

    override suspend fun findBySlug(slug: String): Either<MiruError.PersistenceError, MediaServerRecord?> {
        val normalized = slug.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) {
            return Either.Right(null)
        }
        return readDatabase.exposedReadQuery("media_server_find_by_slug") {
            MediaServersTable
                .selectAll()
                .where { MediaServersTable.slug eq normalized }
                .singleOrNull()
                ?.toMediaServerRecord()
        }
    }

    override suspend fun findByIdOrSlug(ref: String): Either<MiruError.PersistenceError, MediaServerRecord?> {
        val trimmed = ref.trim()
        if (trimmed.isEmpty()) {
            return Either.Right(null)
        }
        val normalizedSlug = trimmed.lowercase(Locale.ROOT)
        return readDatabase.exposedReadQuery("media_server_find_by_id_or_slug") {
            val matches =
                MediaServersTable
                    .selectAll()
                    .where { (MediaServersTable.id eq trimmed) or (MediaServersTable.slug eq normalizedSlug) }
                    .map { it.toMediaServerRecord() }
            matches.firstOrNull { it.id == trimmed } ?: matches.firstOrNull { it.slug == normalizedSlug }
        }
    }

    override suspend fun findByMachineId(machineId: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        readDatabase.exposedReadQuery("media_server_find_by_machine_id") {
            MediaServersTable
                .selectAll()
                .where { MediaServersTable.machineId eq machineId }
                .singleOrNull()
                ?.toMediaServerRecord()
        }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaServerRecord>> =
        readDatabase.exposedReadQuery("media_server_find_all") {
            MediaServersTable
                .selectAll()
                .orderBy(MediaServersTable.createdAtMs to SortOrder.ASC, MediaServersTable.id to SortOrder.ASC)
                .map { it.toMediaServerRecord() }
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("media_server_delete") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            val affectedEntityIds = MediaGraphStore.findEntityIdsByLiveServer(jdbc, id)
            val deletedTotals = snapshotServerRollupTotalsBeforeDelete(id)
            val deleted = MediaServersTable.deleteWhere { MediaServersTable.id eq id } > 0
            if (deleted) {
                applyRollupStateAfterServerDelete(deletedTotals)
                if (affectedEntityIds.isNotEmpty()) {
                    MediaGraphStore.refreshEntitiesLiveState(jdbc, isPostgresJdbc(jdbc), affectedEntityIds)
                }
            }
            deleted
        }

    private companion object {
        const val MAX_AUTO_SLUG_RETRY_ATTEMPTS = 8
    }
}
