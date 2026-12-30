package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicReference

internal const val DEFAULT_USER_ROSTER_CACHE_TTL_MS = 30_000L
private const val ROSTER_CACHE_KEY = "roster"
private const val MAX_SINGLEFLIGHT_RETRIES = 3

/**
 * Snapshot of a full Silo account/profile roster pass shared across `fetchUsers()`,
 * `fetchUserRoster()`, and `fetchUserLibraryAccess()`.
 */
internal data class SiloUserRosterSnapshot(
    val users: List<MediaUser>,
    val libraryAccess: List<MediaUserLibraryAccess>,
    val complete: Boolean,
)

/**
 * Short-TTL, single-slot singleflight cache around Silo's user + profile roster fetch.
 *
 * - Complete snapshots are cached for [ttlMs] using generation-guarded writes so back-to-back
 *   `fetchUserRoster()`, `fetchUsers()`, and `fetchUserLibraryAccess()` calls share one pass.
 * - Incomplete snapshots (`complete == false`) coalesce *concurrent* callers but are not persisted
 *   so subsequent retries can recover immediately once transient profile failures clear.
 * - Upstream errors explicitly invalidate any cached entry and are shared only with concurrent
 *   in-flight callers.
 * - Cancellation-safe without a detached scope: cancelling a follower never aborts the leader,
 *   while cancelling the leader clears the slot and wakes active followers to retry.
 */
internal class SiloUserRosterCache(
    ttlMs: Long = DEFAULT_USER_ROSTER_CACHE_TTL_MS,
    clockMs: () -> Long = System::currentTimeMillis,
) {
    private val cache =
        BoundedTtlCache<String, SiloUserRosterSnapshot>(
            maxEntries = 1,
            defaultTtlMs = ttlMs,
            clock = clockMs,
        )
    private val cacheLock = Any()
    private val inFlight =
        AtomicReference<CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>?>(null)

    suspend fun getOrFetch(
        fetch: suspend () -> Either<MiruError, SiloUserRosterSnapshot>,
    ): Either<MiruError, SiloUserRosterSnapshot> {
        var attempts = 0
        while (true) {
            cache.get(ROSTER_CACHE_KEY)?.let { return Either.Right(it) }
            val existing = inFlight.get()
            if (existing != null) {
                val joined = awaitFlight(existing, canRetry = attempts < MAX_SINGLEFLIGHT_RETRIES)
                if (joined != null) return joined
                attempts++
                continue
            }

            val mine = CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>()
            val (won, expectedGeneration) =
                synchronized(cacheLock) {
                    if (inFlight.compareAndSet(null, mine)) {
                        true to cache.currentGeneration()
                    } else {
                        false to 0L
                    }
                }
            if (!won) {
                continue
            }
            return runAsLeader(mine, expectedGeneration, fetch)
        }
    }

    fun clear() {
        val pending =
            synchronized(cacheLock) {
                cache.clear()
                inFlight.getAndSet(null)
            }
        pending?.cancel(CancellationException("Silo user roster cache cleared"))
    }

    private suspend fun runAsLeader(
        mine: CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>,
        expectedGeneration: Long,
        fetch: suspend () -> Either<MiruError, SiloUserRosterSnapshot>,
    ): Either<MiruError, SiloUserRosterSnapshot> =
        try {
            val result = fetch()
            synchronized(cacheLock) {
                when {
                    result is Either.Right && result.value.complete -> {
                        cache.putIfGeneration(expectedGeneration, ROSTER_CACHE_KEY, result.value)
                    }

                    result is Either.Left &&
                        inFlight.get() === mine &&
                        cache.currentGeneration() == expectedGeneration -> {
                        cache.clear()
                    }
                }
                inFlight.compareAndSet(mine, null)
            }
            mine.complete(result)
            result
        } finally {
            synchronized(cacheLock) {
                inFlight.compareAndSet(mine, null)
            }
            if (!mine.isCompleted) {
                mine.cancel(CancellationException("Silo user roster singleflight leader aborted"))
            }
        }

    private suspend fun awaitFlight(
        deferred: CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>,
        canRetry: Boolean,
    ): Either<MiruError, SiloUserRosterSnapshot>? =
        try {
            deferred.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!canRetry) throw e
            null
        }
}
