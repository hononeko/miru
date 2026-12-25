package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.util.concurrent.ConcurrentHashMap

/**
 * Coalesces concurrent upstream artwork and source-original fetches on an app-owned supervised
 * [CoroutineScope] so a disconnecting HTTP caller cannot abort in-flight work shared by peers,
 * while [close] cleanly cancels all owned background work during runtime shutdown.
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

    private val inFlightCached = ConcurrentHashMap<String, Deferred<FlightOutcome<CachedArtwork>>>()
    private val inFlightOriginals = ConcurrentHashMap<String, Deferred<FlightOutcome<ArtworkData>>>()

    val isScopeActive: Boolean
        get() = executionScope.isActive

    suspend fun coalesceCached(
        key: String,
        notFoundResource: String,
        notFoundId: String,
        cacheNegativeNotFound: Boolean = true,
        fetch: suspend () -> Either<MiruError, CachedArtwork>,
    ): Either<MiruError, CachedArtwork> {
        while (true) {
            when (val cached = tieredCache.get(key)) {
                is TieredArtworkCache.LookupOutcome.Hit -> return Either.Right(cached.artwork)
                TieredArtworkCache.LookupOutcome.NegativeHit ->
                    return Either.Left(MiruError.NotFound(resource = notFoundResource, id = notFoundId))
                TieredArtworkCache.LookupOutcome.Miss -> Unit
            }
            val result =
                runOrJoin(inFlightCached, key) {
                    val fetched = fetch()
                    if (cacheNegativeNotFound && fetched is Either.Left && fetched.value is MiruError.NotFound) {
                        tieredCache.putNegative(key)
                    }
                    fetched
                }
            if (result != null) return result
        }
    }

    suspend fun coalesceOriginal(
        key: String,
        fetch: suspend () -> Either<MiruError, ArtworkData>,
    ): Either<MiruError, ArtworkData> {
        while (true) {
            val result = runOrJoin(inFlightOriginals, key, fetch)
            if (result != null) return result
        }
    }

    private suspend fun <T> runOrJoin(
        table: ConcurrentHashMap<String, Deferred<FlightOutcome<T>>>,
        key: String,
        fetch: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T>? {
        lateinit var mine: Deferred<FlightOutcome<T>>
        mine =
            executionScope.async(start = CoroutineStart.LAZY) {
                try {
                    FlightOutcome.Value(fetch())
                } catch (e: TimeoutCancellationException) {
                    FlightOutcome.TimedOut(e)
                } finally {
                    table.remove(key, mine)
                }
            }

        val running = table.putIfAbsent(key, mine)
        if (running != null) {
            mine.cancel()
            return awaitOrRetry(running, isOwner = false)
        }

        mine.invokeOnCompletion { table.remove(key, mine) }
        mine.start()
        return awaitOrRetry(mine, isOwner = true)
    }

    private suspend fun <T> awaitOrRetry(
        deferred: Deferred<FlightOutcome<T>>,
        isOwner: Boolean,
    ): Either<MiruError, T>? {
        val outcome =
            try {
                deferred.await()
            } catch (e: TimeoutCancellationException) {
                throw e
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                if (!executionScope.isActive || isOwner) {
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
}
