package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ExcludedLibraryRecord
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import arrow.core.Either

/**
 * Serves `server_excluded_libraries` lookups from an in-memory snapshot; live session polling,
 * library sync, and library read queries consult this small reference table on every pass.
 *
 * Every write delegates to [delegate] and invalidates the snapshot after commit.
 */
class CachingLibraryExclusionRepository(
    private val delegate: LibraryExclusionRepository,
    isCacheActive: () -> Boolean = { true },
) : LibraryExclusionRepository {
    private val snapshot = ReferenceTableSnapshot(isCacheActive) { delegate.findAll() }

    fun snapshotGeneration(): Long = snapshot.generation()

    fun invalidateCache() {
        snapshot.invalidate()
    }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExcludedLibraryRecord>> = snapshot.rows()

    override suspend fun findByServer(serverId: String): Either<MiruError.PersistenceError, Set<String>> =
        snapshot.rows().map { rows ->
            rows
                .asSequence()
                .filter { it.serverId == serverId }
                .mapTo(LinkedHashSet()) { it.sectionKey }
        }

    override suspend fun countByServer(): Either<MiruError.PersistenceError, Map<String, Int>> =
        snapshot.rows().map { rows ->
            val counts = LinkedHashMap<String, Int>()
            for (row in rows) {
                counts[row.serverId] = (counts[row.serverId] ?: 0) + 1
            }
            counts
        }

    override suspend fun replaceForServer(
        serverId: String,
        sectionKeys: Set<String>,
        excludedAtMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>> =
        try {
            val result = delegate.replaceForServer(serverId, sectionKeys, excludedAtMs)
            runAfterTransactionCommit(snapshot::invalidate)
            result
        } catch (t: Throwable) {
            snapshot.invalidate()
            throw t
        }

    override fun toString(): String = "CachingLibraryExclusionRepository($snapshot)"
}
