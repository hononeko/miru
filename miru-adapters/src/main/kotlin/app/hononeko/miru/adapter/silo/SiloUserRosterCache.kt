package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicReference

internal const val DEFAULT_USER_ROSTER_CACHE_TTL_MS = 30_000L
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
 * Lock-free, short-TTL singleflight cache around Silo's user + profile roster fetch backed by an
 * immutable [RosterState] in an [AtomicReference].
 *
 * - Complete snapshots (`complete == true`) are cached for [ttlMs] using generation-guarded CAS
 *   transitions so back-to-back and concurrent `fetchUserRoster()`, `fetchUsers()`, and
 *   `fetchUserLibraryAccess()` calls share one upstream pass without TOCTOU refetches.
 * - Incomplete snapshots (`complete == false`) coalesce *concurrent* callers but are not persisted
 *   so subsequent retries can recover immediately once transient profile failures clear.
 * - Upstream errors clear cached state only when the leader is still active at the same generation.
 * - Cancellation-safe without a detached scope or `CancellationException` catching: cancelling a
 *   follower propagates untouched without aborting the leader, while leader aborts and [clear]
 *   complete the deferred with [FlightOutcome.Retry] so active followers retry cleanly.
 */
internal class SiloUserRosterCache(
    private val ttlMs: Long = DEFAULT_USER_ROSTER_CACHE_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class CachedSnapshot(
        val value: SiloUserRosterSnapshot,
        val expiresAtMs: Long,
    ) {
        fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs
    }

    private sealed interface FlightOutcome {
        data class Completed(
            val result: Either<MiruError, SiloUserRosterSnapshot>,
        ) : FlightOutcome

        data object Retry : FlightOutcome
    }

    private data class RosterState(
        val cached: CachedSnapshot? = null,
        val inFlight: CompletableDeferred<FlightOutcome>? = null,
        val generation: Long = 0L,
    )

    private val stateRef = AtomicReference(RosterState())

    suspend fun getOrFetch(
        fetch: suspend () -> Either<MiruError, SiloUserRosterSnapshot>,
    ): Either<MiruError, SiloUserRosterSnapshot> {
        var retries = 0
        while (true) {
            val nowMs = clockMs()
            val current = stateRef.get()
            val cached = current.cached
            if (cached != null && !cached.isExpired(nowMs)) {
                return Either.Right(cached.value)
            }
            val activeFlight = current.inFlight
            if (activeFlight != null) {
                when (val outcome = activeFlight.await()) {
                    is FlightOutcome.Completed -> return outcome.result
                    FlightOutcome.Retry -> {
                        if (retries >= MAX_SINGLEFLIGHT_RETRIES) {
                            // Repeated clear()/leader aborts: run directly on the caller's own
                            // coroutine without caching instead of throwing a synthetic cancellation.
                            return fetch()
                        }
                        retries++
                    }
                }
                continue
            }

            val mine = CompletableDeferred<FlightOutcome>()
            val next = current.copy(cached = null, inFlight = mine)
            if (stateRef.compareAndSet(current, next)) {
                return runAsLeader(mine, expectedGeneration = current.generation, fetch)
            }
        }
    }

    fun clear() {
        val previous =
            stateRef.getAndUpdate { current ->
                RosterState(cached = null, inFlight = null, generation = current.generation + 1L)
            }
        previous.inFlight?.complete(FlightOutcome.Retry)
    }

    private suspend fun runAsLeader(
        mine: CompletableDeferred<FlightOutcome>,
        expectedGeneration: Long,
        fetch: suspend () -> Either<MiruError, SiloUserRosterSnapshot>,
    ): Either<MiruError, SiloUserRosterSnapshot> =
        try {
            val result = fetch()
            val expiresAtMs =
                if (result is Either.Right && result.value.complete) clockMs() + ttlMs else 0L
            stateRef.updateAndGet { current ->
                when {
                    current.inFlight !== mine -> current
                    result is Either.Right && result.value.complete && current.generation == expectedGeneration ->
                        current.copy(
                            cached = CachedSnapshot(value = result.value, expiresAtMs = expiresAtMs),
                            inFlight = null,
                        )

                    result is Either.Left && current.generation == expectedGeneration ->
                        current.copy(
                            cached = null,
                            inFlight = null,
                            generation = current.generation + 1L,
                        )

                    else -> current.copy(inFlight = null)
                }
            }
            mine.complete(FlightOutcome.Completed(result))
            result
        } finally {
            stateRef.updateAndGet { current ->
                if (current.inFlight === mine) current.copy(inFlight = null) else current
            }
            mine.complete(FlightOutcome.Retry)
        }
}
