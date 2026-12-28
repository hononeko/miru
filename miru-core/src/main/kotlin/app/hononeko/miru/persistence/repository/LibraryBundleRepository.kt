package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import arrow.core.Either

/** Read-only CQRS port for `library_bundles`. */
interface LibraryBundleReadRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<LibraryBundleRecord>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, LibraryBundleRecord?>
}

/** Write-only CQRS port for `library_bundles`. */
interface LibraryBundleWriteRepository {
    suspend fun create(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long = System.currentTimeMillis(),
    ): Either<MiruError, LibraryBundleRecord>

    suspend fun update(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long = System.currentTimeMillis(),
    ): Either<MiruError, LibraryBundleRecord>

    suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean>
}

interface LibraryBundleRepository :
    LibraryBundleReadRepository,
    LibraryBundleWriteRepository
