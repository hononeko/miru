package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Coalesces concurrent upstream artwork and source-original fetches on an app-owned supervised
 * [CoroutineScope] using lightweight [CompletableDeferred] leader/follower slots so contended
 * followers avoid coroutine allocation, a disconnecting caller cannot abort in-flight work shared
 * by peers, and [close] cleanly cancels all owned background work during runtime shutdown.
 */
internal class ArtworkSingleflight(
    private val tieredCache: TieredArtworkCache,
    scope: CoroutineScope? = null,
) : AutoCloseable {
    private sealed interface FlightOutcome<out T> {
        data class Value<T>(
            val value: Either<MiruError, T>,
        ) : FlightOutcome<T>

        data class TimedOut(
            val cause: TimeoutCancellationException,
        ) : FlightOutcome<Nothing>
    }

    private val ownsScope: Boolean = scope == null
    private val executionScope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("artwork-proxy"))

    private val inFlightCached = ConcurrentHashMap<String, CompletableDeferred<FlightOutcome<CachedArtwork>>>()
    private val inFlightOriginals = ConcurrentHashMap<String, CompletableDeferred<FlightOutcome<ArtworkData>>>()

    val isScopeActive: Boolean
        get() = executionScope.isActive

    internal fun inFlightCount(): Int = inFlightCached.size + inFlightOriginals.size

    suspend fun coalesceCached(
        key: String,
        notFoundResource: String,
        notFoundId: String,
        cacheNegativeNotFound: Boolean = true,
        fetch: suspend () -> Either<MiruError, CachedArtwork>,
    ): Either<MiruError, CachedArtwork> {
        var cancellationRetries = 0
        while (true) {
            when (val cached = tieredCache.get(key)) {
                is TieredArtworkCache.LookupOutcome.Hit -> return Either.Right(cached.artwork)
                TieredArtworkCache.LookupOutcome.NegativeHit ->
                    return Either.Left(MiruError.NotFound(resource = notFoundResource, id = notFoundId))
                TieredArtworkCache.LookupOutcome.Miss -> Unit
            }
            val result =
                runOrJoin(
                    table = inFlightCached,
                    key = key,
                    canRetryOnCancel = cancellationRetries < MAX_FOLLOWER_CANCELLATION_RETRIES,
                ) {
                    val fetched = fetch()
                    if (cacheNegativeNotFound && fetched is Either.Left && fetched.value is MiruError.NotFound) {
                        tieredCache.putNegative(key)
                    }
                    fetched
                }
            if (result != null) return result
            cancellationRetries++
        }
    }

    suspend fun coalesceOriginal(
        key: String,
        fetch: suspend () -> Either<MiruError, ArtworkData>,
    ): Either<MiruError, ArtworkData> {
        var cancellationRetries = 0
        while (true) {
            val result =
                runOrJoin(
                    table = inFlightOriginals,
                    key = key,
                    canRetryOnCancel = cancellationRetries < MAX_FOLLOWER_CANCELLATION_RETRIES,
                    fetch = fetch,
                )
            if (result != null) return result
            cancellationRetries++
        }
    }

    private suspend fun <T> runOrJoin(
        table: ConcurrentHashMap<String, CompletableDeferred<FlightOutcome<T>>>,
        key: String,
        canRetryOnCancel: Boolean,
        fetch: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T>? {
        table[key]?.let { existing ->
            return awaitOrRetry(existing, isOwner = false, canRetryOnCancel = canRetryOnCancel)
        }

        val mine = CompletableDeferred<FlightOutcome<T>>()
        val running = table.putIfAbsent(key, mine)
        if (running != null) {
            return awaitOrRetry(running, isOwner = false, canRetryOnCancel = canRetryOnCancel)
        }

        val job =
            try {
                executionScope.launch {
                    try {
                        val outcome =
                            try {
                                FlightOutcome.Value(fetch())
                            } catch (e: TimeoutCancellationException) {
                                FlightOutcome.TimedOut(e)
                            }
                        table.remove(key, mine)
                        mine.complete(outcome)
                    } catch (e: CancellationException) {
                        table.remove(key, mine)
                        mine.cancel(e)
                        throw e
                    } catch (e: Throwable) {
                        table.remove(key, mine)
                        mine.completeExceptionally(e)
                    } finally {
                        table.remove(key, mine)
                    }
                }
            } catch (e: Throwable) {
                table.remove(key, mine)
                mine.completeExceptionally(e)
                throw e
            }

        job.invokeOnCompletion { cause ->
            table.remove(key, mine)
            if (!mine.isCompleted) {
                when (cause) {
                    is CancellationException -> mine.cancel(cause)
                    null -> mine.cancel(CancellationException("Artwork singleflight job completed without result"))
                    else -> mine.completeExceptionally(cause)
                }
            }
        }

        return awaitOrRetry(mine, isOwner = true, canRetryOnCancel = false)
    }

    private suspend fun <T> awaitOrRetry(
        deferred: CompletableDeferred<FlightOutcome<T>>,
        isOwner: Boolean,
        canRetryOnCancel: Boolean,
    ): Either<MiruError, T>? {
        val outcome =
            try {
                deferred.await()
            } catch (e: TimeoutCancellationException) {
                throw e
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!executionScope.isActive || isOwner || !canRetryOnCancel) {
                    throw e
                }
                return null
            }
        return when (outcome) {
            is FlightOutcome.Value -> outcome.value
            is FlightOutcome.TimedOut -> throw outcome.cause
        }
    }

    override fun close() {
        if (ownsScope) {
            executionScope.cancel("ArtworkProxyService closed")
        }
    }

    private companion object {
        const val MAX_FOLLOWER_CANCELLATION_RETRIES = 3
    }
}
