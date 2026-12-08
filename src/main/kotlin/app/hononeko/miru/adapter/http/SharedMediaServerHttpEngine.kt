package app.hononeko.miru.adapter.http

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.time.Duration

internal const val DEFAULT_SHARED_CONNECT_TIMEOUT_MS = 10_000L
internal const val MAX_UPSTREAM_ARTWORK_BYTES = 8 * 1024 * 1024
internal const val MAX_ARTWORK_DIMENSION = 2_000
private const val ARTWORK_READ_CHUNK_BYTES = 8 * 1024
private const val ARTWORK_INITIAL_BUFFER_CAP_BYTES = 64 * 1024

/**
 * Streams an upstream artwork HTTP body in bounded chunks, rejecting payloads whose declared
 * `Content-Length` or actual streamed size exceeds [maxBytes] before buffering them in memory.
 */
internal suspend fun readBoundedArtworkBytes(
    response: HttpResponse,
    provider: String,
    maxBytes: Int = MAX_UPSTREAM_ARTWORK_BYTES,
    sanitizeMessage: (String?) -> String = { it.orEmpty() },
): Either<MiruError, ByteArray> {
    val declaredLength = response.contentLength()
    if (declaredLength != null && declaredLength > maxBytes) {
        return MiruError
            .UpstreamUnavailable(
                provider = provider,
                message = "Artwork payload from $provider exceeds maximum size ($maxBytes bytes)",
            ).left()
    }
    return try {
        val channel = response.bodyAsChannel()
        val initialCapacity =
            declaredLength
                ?.coerceIn(0L, maxBytes.toLong())
                ?.toInt()
                ?.coerceAtMost(ARTWORK_INITIAL_BUFFER_CAP_BYTES)
                ?: ARTWORK_READ_CHUNK_BYTES
        val output = ByteArrayOutputStream(initialCapacity)
        val buffer = ByteArray(ARTWORK_READ_CHUNK_BYTES)
        var total = 0
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                return MiruError
                    .UpstreamUnavailable(
                        provider = provider,
                        message = "Artwork payload from $provider exceeds maximum size ($maxBytes bytes)",
                    ).left()
            }
            output.write(buffer, 0, read)
        }
        output.toByteArray().right()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        MiruError
            .UpstreamUnavailable(
                provider = provider,
                message = "Failed to read artwork bytes from $provider: ${sanitizeMessage(e.message)}",
                cause = e,
            ).left()
    }
}

/**
 * Creates a hardened Ktor `Java` [HttpClientEngine] with transport-level redirects disabled
 * (`Redirect.NEVER`) and no `CookieHandler` configured so cookies can never bleed across servers.
 */
internal fun createHardenedMediaServerEngine(
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
): HttpClientEngine =
    Java.create {
        config {
            connectTimeout(Duration.ofMillis(connectTimeoutMs))
            followRedirects(java.net.http.HttpClient.Redirect.NEVER)
        }
    }

/**
 * Builds a hardened [HttpClient] that either borrows a caller-owned [engine] (so calling
 * `HttpClient.close()` tears down only the per-server wrapper without closing the shared engine) or
 * creates a client-owned hardened `Java` engine when [engine] is `null` (so standalone callers do
 * not leak selector threads when the client is closed).
 */
internal fun createHardenedMediaServerHttpClient(
    engine: HttpClientEngine? = null,
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient =
    if (engine != null) {
        HttpClient(engine) {
            configure()
        }
    } else {
        HttpClient(Java) {
            engine {
                config {
                    connectTimeout(Duration.ofMillis(connectTimeoutMs))
                    followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                }
            }
            configure()
        }
    }

/**
 * Lazily-initialized, process-shared [HttpClientEngine] for media server REST and WebSocket traffic.
 *
 * Security and lifecycle invariants:
 * - No `CookieHandler` is installed on the underlying `java.net.http.HttpClient` and no `HttpCookies`
 *   plugin is installed on per-server clients, preventing cookie leakage across media servers.
 * - Transport-level redirects are disabled (`Redirect.NEVER`) alongside Ktor's `followRedirects = false`.
 * - No credentials or default request headers are attached at the engine layer; each per-server
 *   adapter injects its own credentials only after [ServerOriginGuard] / origin validation.
 * - Per-server `HttpClient(sharedEngine.engine)` wrappers do not own this engine: closing one server's
 *   client or runtime leaves sibling servers and this shared engine fully operational. Only [close]
 *   (invoked on application shutdown) tears down the underlying engine.
 */
class SharedMediaServerHttpEngine(
    private val engineFactory: () -> HttpClientEngine = { createHardenedMediaServerEngine() },
) : AutoCloseable {
    private val lock = Any()

    @Volatile
    private var instance: HttpClientEngine? = null

    @Volatile
    private var closed: Boolean = false

    val isInitialized: Boolean
        get() = instance != null

    val isClosed: Boolean
        get() = closed

    val engine: HttpClientEngine
        get() =
            synchronized(lock) {
                check(!closed) { "SharedMediaServerHttpEngine has been closed" }
                instance ?: engineFactory().also { instance = it }
            }

    override fun close() {
        val current =
            synchronized(lock) {
                closed = true
                instance.also { instance = null }
            }
        current?.close()
    }
}
