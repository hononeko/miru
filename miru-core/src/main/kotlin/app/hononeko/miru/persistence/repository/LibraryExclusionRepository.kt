package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ExcludedLibraryRecord
import arrow.core.Either

interface LibraryExclusionRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<ExcludedLibraryRecord>>

    suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, Set<String>>

    suspend fun countByServer(): Either<MiruError.PersistenceError, Map<String, Int>>

    suspend fun replaceForServer(
        serverId: String,
        sectionKeys: Set<String>,
        excludedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, Set<String>>
}
