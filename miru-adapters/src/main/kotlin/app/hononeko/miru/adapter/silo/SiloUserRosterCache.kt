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
    private sealed interface AcquireOutcome {
        data class Cached(
            val snapshot: SiloUserRosterSnapshot,
        ) : AcquireOutcome

        data class Join(
            val deferred: CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>,
        ) : AcquireOutcome

        data class Lead(
            val deferred: CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>,
            val expectedGeneration: Long,
        ) : AcquireOutcome
    }

    private val cache =
        BoundedTtlCache<String, SiloUserRosterSnapshot>(
            maxEntries = 1,
            defaultTtlMs = ttlMs,
            clock = clockMs,
        )
    private val cacheLock = Any()
    private var inFlight: CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>? = null

    suspend fun getOrFetch(
        fetch: suspend () -> Either<MiruError, SiloUserRosterSnapshot>,
    ): Either<MiruError, SiloUserRosterSnapshot> {
        var attempts = 0
        while (true) {
            // Check cache, join any active flight, or claim leadership atomically under cacheLock
            // so a caller racing with a finishing leader observes the fresh snapshot instead of refetching.
            val outcome =
                synchronized(cacheLock) {
                    val cached = cache.get(ROSTER_CACHE_KEY)
                    val existing = inFlight
                    when {
                        cached != null -> AcquireOutcome.Cached(cached)
                        existing != null -> AcquireOutcome.Join(existing)
                        else -> {
                            val mine = CompletableDeferred<Either<MiruError, SiloUserRosterSnapshot>>()
                            inFlight = mine
                            AcquireOutcome.Lead(mine, cache.currentGeneration())
                        }
                    }
                }
            when (outcome) {
                is AcquireOutcome.Cached -> return Either.Right(outcome.snapshot)
                is AcquireOutcome.Join -> {
                    val joined = awaitFlight(outcome.deferred, canRetry = attempts < MAX_SINGLEFLIGHT_RETRIES)
                    if (joined != null) return joined
                    attempts++
                }
                is AcquireOutcome.Lead -> return runAsLeader(outcome.deferred, outcome.expectedGeneration, fetch)
            }
        }
    }

    fun clear() {
        val pending =
            synchronized(cacheLock) {
                cache.clear()
                inFlight.also { inFlight = null }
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
                        inFlight === mine &&
                        cache.currentGeneration() == expectedGeneration -> {
                        cache.clear()
                    }
                }
                if (inFlight === mine) {
                    inFlight = null
                }
            }
            mine.complete(result)
            result
        } finally {
            synchronized(cacheLock) {
                if (inFlight === mine) {
                    inFlight = null
                }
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
