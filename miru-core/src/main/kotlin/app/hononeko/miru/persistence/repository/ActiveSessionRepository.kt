package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import arrow.core.Either
import arrow.core.raise.either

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

    suspend fun deleteByServerAndUsers(
        serverId: String,
        userIds: Set<String>,
    ): Either<MiruError.PersistenceError, Int> =
        either {
            if (userIds.isEmpty()) return@either 0
            val matching = findByServer(serverId).bind().filter { it.userId in userIds }
            var deleted = 0
            for (session in matching) {
                if (deleteByKey(session.key).bind()) {
                    deleted++
                }
            }
            deleted
        }

    suspend fun deleteStaleMissing(
        serverId: String,
        activeKeys: Set<ActiveSessionKey>,
    ): Either<MiruError.PersistenceError, Int>
}
