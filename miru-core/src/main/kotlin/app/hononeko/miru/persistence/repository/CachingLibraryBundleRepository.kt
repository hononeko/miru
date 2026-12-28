package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import arrow.core.Either

/**
 * Snapshot-cached [LibraryBundleRepository] backed by [ReferenceTableSnapshot].
 *
 * Invalidates cleanly after commit on create/update/delete, on persistence errors or thrown
 * exceptions, or on external server cascade via [invalidateCache].
 */
class CachingLibraryBundleRepository(
    private val delegate: LibraryBundleRepository,
    isCacheActive: () -> Boolean = { true },
) : LibraryBundleRepository {
    private val snapshot = ReferenceTableSnapshot(isCacheActive) { delegate.findAll() }

    fun snapshotGeneration(): Long = snapshot.generation()

    fun invalidateCache() {
        snapshot.invalidate()
    }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<LibraryBundleRecord>> = snapshot.rows()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, LibraryBundleRecord?> =
        snapshot.rows().map { rows -> rows.firstOrNull { it.id == id } }

    override suspend fun create(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long,
    ): Either<MiruError, LibraryBundleRecord> =
        snapshot.invalidatingAfter(shouldInvalidate = ::shouldInvalidateBundleMutation) {
            delegate.create(id, name, sectionType, members, nowMs)
        }

    override suspend fun update(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long,
    ): Either<MiruError, LibraryBundleRecord> =
        snapshot.invalidatingAfter(shouldInvalidate = ::shouldInvalidateBundleMutation) {
            delegate.update(id, name, sectionType, members, nowMs)
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        snapshot.invalidatingAfter { delegate.delete(id) }

    private fun shouldInvalidateBundleMutation(result: Either<MiruError, LibraryBundleRecord>): Boolean =
        result.isRight() || result.leftOrNull() is MiruError.PersistenceError
}
