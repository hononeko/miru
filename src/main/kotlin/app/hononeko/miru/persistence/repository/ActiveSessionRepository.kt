package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import arrow.core.Either
import arrow.core.raise.either
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

interface ActiveSessionRepository {
    suspend fun upsert(session: ActiveSessionRecord): Either<MiruError.PersistenceError, Unit>

    suspend fun upsertBatch(sessions: List<ActiveSessionRecord>): Either<MiruError.PersistenceError, Unit> =
        either {
            for (session in sessions) {
                upsert(session).bind()
            }
        }

    suspend fun findByKey(key: ActiveSessionKey): Either<MiruError.PersistenceError, ActiveSessionRecord?>

    suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<ActiveSessionRecord>>

    suspend fun findAll(): Either<MiruError.PersistenceError, List<ActiveSessionRecord>>

    suspend fun deleteByKey(key: ActiveSessionKey): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteStaleMissing(
        serverId: String,
        activeKeys: Set<ActiveSessionKey>,
    ): Either<MiruError.PersistenceError, Int>
}

class ExposedActiveSessionRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : ActiveSessionRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun upsert(session: ActiveSessionRecord): Either<MiruError.PersistenceError, Unit> =
        database
            .exposedQuery("active_session_upsert") {
                ActiveSessionsTable.upsert(
                    ActiveSessionsTable.serverId,
                    ActiveSessionsTable.sessionKey,
                    ActiveSessionsTable.ratingKey,
                ) { statement ->
                    applySessionColumns(statement, session)
                }
            }.map { }

    override suspend fun upsertBatch(sessions: List<ActiveSessionRecord>): Either<MiruError.PersistenceError, Unit> {
        if (sessions.isEmpty()) return Either.Right(Unit)
        // Deduplicate by composite PK (last-write-wins) for PostgreSQL reWriteBatchedInserts ON CONFLICT safety.
        val deduplicated =
            if (sessions.size <= 1) {
                sessions
            } else {
                LinkedHashMap<ActiveSessionKey, ActiveSessionRecord>(sessions.size)
                    .apply { sessions.forEach { put(it.key, it) } }
                    .values
                    .toList()
            }
        return database
            .exposedQuery("active_session_upsert_batch") {
                deduplicated.chunked(BATCH_SIZE).forEach { chunk ->
                    ActiveSessionsTable.batchUpsert(
                        data = chunk,
                        ActiveSessionsTable.serverId,
                        ActiveSessionsTable.sessionKey,
                        ActiveSessionsTable.ratingKey,
                        shouldReturnGeneratedValues = false,
                    ) { session ->
                        applySessionColumns(this, session)
                    }
                }
            }.map { }
    }

    private fun applySessionColumns(
        statement: UpdateBuilder<*>,
        session: ActiveSessionRecord,
    ) {
        statement[ActiveSessionsTable.serverId] = session.serverId
        statement[ActiveSessionsTable.sessionKey] = session.sessionKey
        statement[ActiveSessionsTable.ratingKey] = session.media.ratingKey
        statement[ActiveSessionsTable.sessionId] = session.sessionId
        statement[ActiveSessionsTable.userId] = session.userId
        statement[ActiveSessionsTable.mediaType] = session.media.mediaType
        statement[ActiveSessionsTable.title] = session.media.title
        statement[ActiveSessionsTable.parentTitle] = session.media.parentTitle
        statement[ActiveSessionsTable.grandparentTitle] = session.media.grandparentTitle
        statement[ActiveSessionsTable.parentIndex] = session.media.parentIndex
        statement[ActiveSessionsTable.mediaIndex] = session.media.mediaIndex
        statement[ActiveSessionsTable.year] = session.media.year
        statement[ActiveSessionsTable.thumbPath] = session.media.thumbPath
        statement[ActiveSessionsTable.librarySectionKey] = session.media.librarySectionKey
        statement[ActiveSessionsTable.durationMs] = session.media.durationMs
        statement[ActiveSessionsTable.viewOffsetMs] = session.viewOffsetMs
        statement[ActiveSessionsTable.state] = session.state
        statement[ActiveSessionsTable.streamDecision] = session.streamTech.streamDecision
        statement[ActiveSessionsTable.videoDecision] = session.streamTech.videoDecision
        statement[ActiveSessionsTable.audioDecision] = session.streamTech.audioDecision
        statement[ActiveSessionsTable.hwTranscode] = session.streamTech.hwTranscode
        statement[ActiveSessionsTable.videoCodec] = session.streamTech.videoCodec
        statement[ActiveSessionsTable.audioCodec] = session.streamTech.audioCodec
        statement[ActiveSessionsTable.videoResolution] = session.streamTech.videoResolution
        statement[ActiveSessionsTable.bandwidthKbps] = session.streamTech.bandwidthKbps
        statement[ActiveSessionsTable.transcodeVideoCodec] = session.streamTech.transcodeVideoCodec
        statement[ActiveSessionsTable.transcodeAudioCodec] = session.streamTech.transcodeAudioCodec
        statement[ActiveSessionsTable.container] = session.streamTech.container
        statement[ActiveSessionsTable.transcodeContainer] = session.streamTech.transcodeContainer
        statement[ActiveSessionsTable.subtitleDecision] = session.streamTech.subtitleDecision
        statement[ActiveSessionsTable.subtitleCodec] = session.streamTech.subtitleCodec
        statement[ActiveSessionsTable.transcodeVideoResolution] = session.streamTech.transcodeVideoResolution
        statement[ActiveSessionsTable.audioChannels] = session.streamTech.audioChannels
        statement[ActiveSessionsTable.transcodeAudioChannels] = session.streamTech.transcodeAudioChannels
        statement[ActiveSessionsTable.hdrToneMapped] = session.streamTech.hdrToneMapped
        statement[ActiveSessionsTable.serverTranscodeReasons] = session.streamTech.serverTranscodeReasons
        statement[ActiveSessionsTable.playerName] = session.player.playerName
        statement[ActiveSessionsTable.playerPlatform] = session.player.playerPlatform
        statement[ActiveSessionsTable.playerProduct] = session.player.playerProduct
        statement[ActiveSessionsTable.playerMachineId] = session.player.playerMachineId
        statement[ActiveSessionsTable.ipAddress] = session.player.ipAddress
        statement[ActiveSessionsTable.location] = session.player.location
        statement[ActiveSessionsTable.startedAtMs] = session.startedAtMs
        statement[ActiveSessionsTable.lastSeenAtMs] = session.lastSeenAtMs
        statement[ActiveSessionsTable.pausedDurationSec] = session.pausedDurationSec
        statement[ActiveSessionsTable.missedPolls] = session.missedPolls
        statement[ActiveSessionsTable.providerGuid] = session.media.providerGuid
        statement[ActiveSessionsTable.grandparentProviderGuid] = session.media.grandparentProviderGuid
    }

    override suspend fun findByKey(key: ActiveSessionKey): Either<MiruError.PersistenceError, ActiveSessionRecord?> =
        readDatabase.exposedReadQuery("active_session_find_by_key") {
            ActiveSessionsTable
                .selectAll()
                .where {
                    (ActiveSessionsTable.serverId eq key.serverId) and
                        (ActiveSessionsTable.sessionKey eq key.sessionKey) and
                        (ActiveSessionsTable.ratingKey eq key.ratingKey)
                }.singleOrNull()
                ?.toActiveSessionRecord()
        }

    override suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, List<ActiveSessionRecord>> =
        readDatabase.exposedReadQuery("active_session_find_by_server") {
            ActiveSessionsTable
                .selectAll()
                .where { ActiveSessionsTable.serverId eq serverId }
                .orderBy(
                    ActiveSessionsTable.startedAtMs to SortOrder.DESC,
                    ActiveSessionsTable.sessionKey to SortOrder.ASC,
                    ActiveSessionsTable.ratingKey to SortOrder.ASC,
                ).map { it.toActiveSessionRecord() }
        }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ActiveSessionRecord>> =
        readDatabase.exposedReadQuery("active_session_find_all") {
            ActiveSessionsTable
                .selectAll()
                .orderBy(
                    ActiveSessionsTable.startedAtMs to SortOrder.DESC,
                    ActiveSessionsTable.serverId to SortOrder.ASC,
                    ActiveSessionsTable.sessionKey to SortOrder.ASC,
                    ActiveSessionsTable.ratingKey to SortOrder.ASC,
                ).map { it.toActiveSessionRecord() }
        }

    override suspend fun deleteByKey(key: ActiveSessionKey): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("active_session_delete_by_key") {
            ActiveSessionsTable.deleteWhere {
                (ActiveSessionsTable.serverId eq key.serverId) and
                    (ActiveSessionsTable.sessionKey eq key.sessionKey) and
                    (ActiveSessionsTable.ratingKey eq key.ratingKey)
            } > 0
        }

    override suspend fun deleteStaleMissing(
        serverId: String,
        activeKeys: Set<ActiveSessionKey>,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("active_session_delete_stale_missing") {
            val serverActiveKeys = activeKeys.filterTo(HashSet()) { it.serverId == serverId }
            if (serverActiveKeys.isEmpty()) {
                return@exposedQuery ActiveSessionsTable.deleteWhere { ActiveSessionsTable.serverId eq serverId }
            }

            val existingKeys =
                ActiveSessionsTable
                    .select(ActiveSessionsTable.sessionKey, ActiveSessionsTable.ratingKey)
                    .where { ActiveSessionsTable.serverId eq serverId }
                    .map { row ->
                        ActiveSessionKey(
                            serverId = serverId,
                            sessionKey = row[ActiveSessionsTable.sessionKey],
                            ratingKey = row[ActiveSessionsTable.ratingKey],
                        )
                    }

            val staleKeys = existingKeys.filter { it !in serverActiveKeys }
            var deleted = 0
            for (key in staleKeys) {
                deleted +=
                    ActiveSessionsTable.deleteWhere {
                        (ActiveSessionsTable.serverId eq key.serverId) and
                            (ActiveSessionsTable.sessionKey eq key.sessionKey) and
                            (ActiveSessionsTable.ratingKey eq key.ratingKey)
                    }
            }
            deleted
        }

    private companion object {
        const val BATCH_SIZE = 500
    }
}
