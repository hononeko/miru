package app.hononeko.miru.adapter.http

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.http.isSecure
import io.ktor.utils.io.InternalAPI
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
    attachCause: Boolean = true,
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
                cause = if (attachCause) e else null,
            ).left()
    }
}

private fun createHardenedJavaEngine(
    connectTimeoutMs: Long,
    protocolVersion: java.net.http.HttpClient.Version,
): HttpClientEngine =
    Java.create {
        this.protocolVersion = protocolVersion
        config {
            version(protocolVersion)
            connectTimeout(Duration.ofMillis(connectTimeoutMs))
            followRedirects(java.net.http.HttpClient.Redirect.NEVER)
        }
    }

/**
 * Ktor [HttpClientEngine] wrapping hardened `Java` engines with scheme-aware HTTP protocol selection
 * matching RFC 9113, `curl`, OkHttp, and browsers:
 *
 * - Cleartext `http://` / `ws://` requests route through an `HTTP_1_1` engine so Java's
 *   `HttpClient` never emits the deprecated RFC 7540 `Upgrade: h2c` / `HTTP2-Settings` headers,
 *   which cause Node.js/Next.js/Express servers with `'upgrade'` listeners (such as Seerr) to hang
 *   until request timeout.
 * - Secure `https://` / `wss://` requests route through an `HTTP_2` engine so TLS ALPN negotiates
 *   HTTP/2 when supported and cleanly falls back to HTTP/1.1 otherwise.
 *
 * Delegate engines are initialized lazily on first use for each scheme and share the hardened
 * transport defaults (`Redirect.NEVER`, no `CookieHandler`).
 */
internal class SchemeAwareJavaHttpEngine(
    private val connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
    override val config: HttpClientEngineConfig = HttpClientEngineConfig(),
    private val cleartextEngineFactory: () -> HttpClientEngine = {
        createHardenedJavaEngine(
            connectTimeoutMs = connectTimeoutMs,
            protocolVersion = java.net.http.HttpClient.Version.HTTP_1_1,
        )
    },
    private val tlsEngineFactory: () -> HttpClientEngine = {
        createHardenedJavaEngine(
            connectTimeoutMs = connectTimeoutMs,
            protocolVersion = java.net.http.HttpClient.Version.HTTP_2,
        )
    },
) : HttpClientEngineBase("miru-scheme-aware-http") {
    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> =
        setOf(HttpTimeoutCapability, WebSocketCapability, SSECapability)

    private val lock = Any()

    @Volatile
    private var cleartextEngine: HttpClientEngine? = null

    @Volatile
    private var tlsEngine: HttpClientEngine? = null

    @Volatile
    private var closed: Boolean = false

    val isCleartextInitialized: Boolean
        get() = cleartextEngine != null

    val isTlsInitialized: Boolean
        get() = tlsEngine != null

    val isClosed: Boolean
        get() = closed

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val delegate = engineFor(isSecure = data.url.protocol.isSecure())
        return delegate.execute(data)
    }

    private fun engineFor(isSecure: Boolean): HttpClientEngine {
        val existing = if (isSecure) tlsEngine else cleartextEngine
        if (existing != null) return existing
        return synchronized(lock) {
            check(!closed) { "SchemeAwareJavaHttpEngine has been closed" }
            if (isSecure) {
                tlsEngine ?: tlsEngineFactory().also { tlsEngine = it }
            } else {
                cleartextEngine ?: cleartextEngineFactory().also { cleartextEngine = it }
            }
        }
    }

    override fun close() {
        val enginesToClose =
            synchronized(lock) {
                if (closed) return
                closed = true
                listOfNotNull(cleartextEngine, tlsEngine).also {
                    cleartextEngine = null
                    tlsEngine = null
                }
            }
        val closeErrors = mutableListOf<Throwable>()
        Either.catch { super.close() }.onLeft { closeErrors += it }
        for (engine in enginesToClose) {
            Either.catch { engine.close() }.onLeft { closeErrors += it }
        }
        if (closeErrors.isNotEmpty()) {
            val primary = closeErrors.first()
            closeErrors.drop(1).forEach { primary.addSuppressed(it) }
            throw primary
        }
    }
}

internal class SchemeAwareJavaHttpEngineFactory(
    private val connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
) : HttpClientEngineFactory<HttpClientEngineConfig> {
    override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine =
        SchemeAwareJavaHttpEngine(
            connectTimeoutMs = connectTimeoutMs,
            config = HttpClientEngineConfig().apply(block),
        )
}

/**
 * Creates a hardened scheme-aware Ktor `Java` [HttpClientEngine] with transport-level redirects
 * disabled (`Redirect.NEVER`), no `CookieHandler` configured so cookies can never bleed across
 * servers, `HTTP_1_1` on cleartext `http://` (preventing deprecated `Upgrade: h2c` hangs), and
 * `HTTP_2` (TLS ALPN negotiation) on `https://`.
 */
internal fun createHardenedMediaServerEngine(
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
): HttpClientEngine = SchemeAwareJavaHttpEngine(connectTimeoutMs = connectTimeoutMs)

/**
 * Builds a hardened [HttpClient] that either borrows a caller-owned [engine] (so calling
 * `HttpClient.close()` tears down only the per-server wrapper without closing the shared engine) or
 * creates a client-owned hardened scheme-aware `Java` engine when [engine] is `null` (so standalone
 * callers do not leak selector threads when the client is closed).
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
        HttpClient(SchemeAwareJavaHttpEngineFactory(connectTimeoutMs)) {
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
