package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import arrow.core.Either

interface LibraryBundleRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<LibraryBundleRecord>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, LibraryBundleRecord?>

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
