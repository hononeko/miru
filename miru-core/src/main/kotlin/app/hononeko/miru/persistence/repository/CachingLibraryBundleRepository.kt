package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import arrow.core.Either

/**
 * Snapshot-cached [LibraryBundleRepository] backed by [ReferenceTableSnapshot].
 *
 * Invalidates cleanly after commit on create/update/delete or external server cascade via [invalidateCache].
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
        delegate.create(id, name, sectionType, members, nowMs).also { result ->
            if (result.isRight()) {
                runAfterTransactionCommit(snapshot::invalidate)
            }
        }

    override suspend fun update(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long,
    ): Either<MiruError, LibraryBundleRecord> =
        delegate.update(id, name, sectionType, members, nowMs).also { result ->
            if (result.isRight()) {
                runAfterTransactionCommit(snapshot::invalidate)
            }
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        delegate.delete(id).also { result ->
            if (result.isRight()) {
                runAfterTransactionCommit(snapshot::invalidate)
            }
        }
}
