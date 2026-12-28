package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ExcludedLibraryRecord
import arrow.core.Either

/** Read-only CQRS port for `server_excluded_libraries`. */
interface LibraryExclusionReadRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<ExcludedLibraryRecord>>

    suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, Set<String>>

    suspend fun countByServer(): Either<MiruError.PersistenceError, Map<String, Int>>
}

/** Write-only CQRS port for `server_excluded_libraries`. */
interface LibraryExclusionWriteRepository {
    suspend fun replaceForServer(
        serverId: String,
        sectionKeys: Set<String>,
        excludedAtMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, Set<String>>
}

interface LibraryExclusionRepository :
    LibraryExclusionReadRepository,
    LibraryExclusionWriteRepository
