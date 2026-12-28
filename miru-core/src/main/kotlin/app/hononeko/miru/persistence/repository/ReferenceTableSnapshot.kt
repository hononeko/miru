package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.isInActiveWriteTransaction
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import arrow.core.Either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Read-only metadata exposed by repositories backed by a [ReferenceTableSnapshot], enabling
 * downstream caches to track snapshot generations across decorator layers without coupling to
 * concrete caching repository implementations.
 */
interface ReferenceSnapshotMetadata {
    fun snapshotGeneration(): Long

    fun isCachingEnabled(): Boolean
}

/**
 * The full contents of a small reference table, loaded on first use and kept until [invalidate].
 *
 * Callers invalidate after every write to the table. Each load is tagged with the generation it started in and
 * only counts while that is still the current generation, so a load that raced a write can never be served after
 * the write returns. Even when [isCacheActive] returns `false` (e.g. standby followers), concurrent callers
 * coalesce onto a single in-flight load without persisting the result across sequential calls.
 * Reads inside an active write transaction always bypass both the cached snapshot and single-flight coalescing
 * so callers observe their own uncommitted writes and rolled-back transactions can never poison the cache.
 * Rows may carry secrets (encrypted tokens), so [toString] never prints them.
 */
class ReferenceTableSnapshot<T>(
    private val isCacheActive: () -> Boolean = { true },
    private val ttlMs: Long? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val load: suspend () -> Either<MiruError.PersistenceError, List<T>>,
) {
    init {
        require(ttlMs == null || ttlMs > 0L) { "ttlMs must be > 0 when provided" }
    }

    private class Loaded<T>(
        val generation: Long,
        val loadedAtMs: Long,
        val rows: List<T>,
    )

    private class InFlightLoad<T>(
        val generation: Long,
        val deferred: CompletableDeferred<Either<MiruError.PersistenceError, List<T>>>,
    )

    private val generation = AtomicLong()
    private val loaded = AtomicReference<Loaded<T>?>(null)

    // Single-flight: concurrent reads share one query both when caching is active and on standby followers.
    private val inFlight = AtomicReference<InFlightLoad<T>?>(null)

    /** Bumped by every [invalidate]; lets readers that derive data from these rows tell when they changed. */
    fun generation(): Long = generation.get()

    /** Returns whether in-memory snapshot caching is active (`false` on HA standby followers). */
    fun isCachingEnabled(): Boolean = isCacheActive()

    suspend fun rows(): Either<MiruError.PersistenceError, List<T>> {
        if (isInActiveWriteTransaction()) {
            return load().map { it.toList() }
        }
        var cancellationRetries = 0
        while (true) {
            val active = isCacheActive()
            if (active) {
                current()?.let { return Either.Right(it) }
            }
            val currentGen = generation.get()
            val existing = inFlight.get()
            if (existing != null && existing.generation == currentGen) {
                val shared =
                    try {
                        existing.deferred.await()
                    } catch (ce: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (cancellationRetries++ >= MAX_FOLLOWER_CANCELLATION_RETRIES) throw ce
                        continue
                    }
                return shared
            }

            val candidate = InFlightLoad<T>(currentGen, CompletableDeferred())
            if (!inFlight.compareAndSet(existing, candidate)) {
                continue
            }

            return leadLoad(candidate)
        }
    }

    /**
     * Executes [write] and invalidates this snapshot after commit when [shouldInvalidate] returns `true`.
     *
     * Inside an active write transaction, invalidation is deferred via [runAfterTransactionCommit] so
     * clean rollbacks preserve the cached snapshot; on thrown exceptions, invalidation runs immediately.
     */
    suspend fun <R> invalidatingAfter(
        shouldInvalidate: (R) -> Boolean = { true },
        write: suspend () -> R,
    ): R =
        try {
            val result = write()
            if (shouldInvalidate(result)) {
                runAfterTransactionCommit(::invalidate)
            }
            result
        } catch (t: Throwable) {
            invalidate()
            throw t
        }

    private suspend fun leadLoad(
        flight: InFlightLoad<T>,
    ): Either<MiruError.PersistenceError, List<T>> {
        var outcome: Either<MiruError.PersistenceError, List<T>>? = null
        var failure: Throwable? = null
        try {
            if (isCacheActive()) {
                current()?.let { cached ->
                    val hit = Either.Right(cached)
                    outcome = hit
                    return hit
                }
            }
            val startedIn = flight.generation
            val result =
                load().map { rows ->
                    val snapshot = rows.toList()
                    val loadedAtMs = if (ttlMs != null) clock() else 0L
                    if (isCacheActive() && generation.get() == startedIn) {
                        loaded.updateAndGet { prev ->
                            if (prev == null || prev.generation <= startedIn) Loaded(startedIn, loadedAtMs, snapshot) else prev
                        }
                        if (generation.get() != startedIn) {
                            loaded.updateAndGet { prev -> if (prev?.generation == startedIn) null else prev }
                        }
                    }
                    snapshot
                }
            outcome = result
            return result
        } catch (ce: CancellationException) {
            failure = ce
            throw ce
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            // Clear inFlight strictly before waking waiters so retries never join a completed deferred.
            inFlight.compareAndSet(flight, null)
            val finished = outcome
            val thrown = failure
            when {
                finished != null -> flight.deferred.complete(finished)
                thrown is CancellationException -> flight.deferred.cancel(thrown)
                thrown != null -> flight.deferred.completeExceptionally(thrown)
                else -> flight.deferred.cancel()
            }
        }
    }

    fun invalidate() {
        generation.incrementAndGet()
        loaded.set(null)
        inFlight.set(null)
    }

    private fun current(): List<T>? {
        val entry = loaded.get() ?: return null
        if (entry.generation != generation.get()) return null
        val maxAge = ttlMs
        if (maxAge != null && (clock() - entry.loadedAtMs) >= maxAge) {
            loaded.compareAndSet(entry, null)
            return null
        }
        return entry.rows
    }

    override fun toString(): String = "ReferenceTableSnapshot(loaded=${current()?.size ?: "no"})"

    private companion object {
        const val MAX_FOLLOWER_CANCELLATION_RETRIES = 3
    }
}
