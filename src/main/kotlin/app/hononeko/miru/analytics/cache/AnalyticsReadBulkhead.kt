package app.hononeko.miru.analytics.cache

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Bounded coroutine concurrency bulkhead guarding expensive uncached analytics computations
 * (`overview`, `clients`, `transcode-causes`, `heatmap`, `wrapped`, `highlights`, `storage-roi`).
 *
 * - Cache hits and in-flight single-flight waiters bypass this bulkhead completely.
 * - Re-entrant nested analytics computations on the same coroutine (e.g. `WrappedStatsService`
 *   invoking `WrappedPatternsService`) reuse the outer permit without deadlocking.
 * - When all permits remain occupied past [acquireTimeoutMs], callers receive
 *   [MiruError.ServiceUnavailable] with [retryAfterSeconds] (HTTP `503` + `Retry-After`).
 */
class AnalyticsReadBulkhead(
    val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    val acquireTimeoutMs: Long = DEFAULT_ACQUIRE_TIMEOUT_MS,
    val retryAfterSeconds: Long = DEFAULT_RETRY_AFTER_SECONDS,
) {
    init {
        require(maxConcurrent >= 1) { "maxConcurrent must be >= 1" }
        require(acquireTimeoutMs >= 0L) { "acquireTimeoutMs must be >= 0" }
        require(retryAfterSeconds >= 1L) { "retryAfterSeconds must be >= 1" }
    }

    private val semaphore = Semaphore(maxConcurrent)

    private object HeldKey : CoroutineContext.Key<HeldContext>

    private class HeldContext(
        val owner: AnalyticsReadBulkhead,
    ) : AbstractCoroutineContextElement(HeldKey)

    val availablePermits: Int
        get() = semaphore.availablePermits

    val inFlightCount: Int
        get() = (maxConcurrent - semaphore.availablePermits).coerceAtLeast(0)

    suspend fun <T> withPermit(
        operation: String,
        block: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> {
        if (coroutineContext[HeldKey]?.owner === this) {
            return block()
        }
        val acquired =
            if (acquireTimeoutMs <= 0L) {
                semaphore.tryAcquire()
            } else {
                withTimeoutOrNull(acquireTimeoutMs) {
                    semaphore.acquire()
                    true
                } ?: false
            }
        if (!acquired) {
            return Either.Left(
                MiruError.ServiceUnavailable(
                    message = "Analytics read concurrency limit reached while computing $operation; please retry shortly",
                    retryAfterSeconds = retryAfterSeconds,
                ),
            )
        }
        return try {
            withContext(HeldContext(this)) {
                block()
            }
        } finally {
            semaphore.release()
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT = 4
        const val DEFAULT_ACQUIRE_TIMEOUT_MS = 5_000L
        const val DEFAULT_RETRY_AFTER_SECONDS = 3L
    }
}
