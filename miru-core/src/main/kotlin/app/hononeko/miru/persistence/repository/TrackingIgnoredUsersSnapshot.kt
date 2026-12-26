package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import arrow.core.Either

/**
 * Leader-scoped in-memory snapshot of media users whose `tracking_ignored` flag is enabled.
 *
 * Caches only the small subset returned by [UserRepository.findAllTrackingIgnored] (never the full
 * `users` table), bypasses caching on standby HA followers via [isCacheActive], and is invalidated
 * post-commit on tracking toggles, on media server deletion (`ON DELETE CASCADE`), and on
 * leadership handoff.
 */
class TrackingIgnoredUsersSnapshot(
    userRepository: UserRepository,
    isCacheActive: () -> Boolean = { true },
) {
    private val snapshot = ReferenceTableSnapshot(isCacheActive) { userRepository.findAllTrackingIgnored() }

    fun generation(): Long = snapshot.generation()

    fun isCachingEnabled(): Boolean = snapshot.isCachingEnabled()

    fun invalidate() {
        snapshot.invalidate()
    }

    suspend fun allIgnoredUsers(): Either<MiruError.PersistenceError, List<UserRecord>> = snapshot.rows()

    suspend fun ignoredUsersForServer(serverId: String): Either<MiruError.PersistenceError, List<UserRecord>> =
        snapshot.rows().map { rows -> rows.filter { it.serverId == serverId } }

    override fun toString(): String = "TrackingIgnoredUsersSnapshot($snapshot)"
}
