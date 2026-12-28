package app.hononeko.miru.adapter.http

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.charset
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream

internal const val MAX_UPSTREAM_ARTWORK_BYTES = 8 * 1024 * 1024
internal const val MAX_ARTWORK_DIMENSION = 2_000
private const val STREAM_READ_CHUNK_BYTES = 8 * 1024
private const val STREAM_INITIAL_BUFFER_CAP_BYTES = 64 * 1024

/**
 * Streams an upstream HTTP response body in bounded chunks, rejecting payloads whose declared
 * `Content-Length` or actual streamed size exceeds [maxBytes] before buffering them in memory.
 * Must be invoked inside a streaming `HttpStatement.execute { response -> ... }` block so the
 * response body is not pre-buffered by Ktor's `call.save()`.
 */
suspend fun readBoundedBodyBytes(
    response: HttpResponse,
    provider: String,
    maxBytes: Int,
    payloadLabel: String = "Response payload",
    sanitizeMessage: (String?) -> String = { it.orEmpty() },
    attachCause: Boolean = false,
): Either<MiruError, ByteArray> {
    val declaredLength = response.contentLength()
    if (declaredLength != null && declaredLength > maxBytes) {
        Either.catch { response.bodyAsChannel().cancel(null) }.fold(ifLeft = {}, ifRight = {})
        return MiruError
            .UpstreamUnavailable(
                provider = provider,
                message = "$payloadLabel from $provider exceeds maximum size ($maxBytes bytes)",
                reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
            ).left()
    }
    return try {
        val initialCapacity =
            declaredLength
                ?.coerceIn(0L, maxBytes.toLong())
                ?.toInt()
                ?.coerceAtMost(STREAM_INITIAL_BUFFER_CAP_BYTES)
                ?: STREAM_READ_CHUNK_BYTES
        val bytes =
            streamBoundedChannelBytes(
                channel = response.bodyAsChannel(),
                maxBytes = maxBytes,
                initialCapacity = initialCapacity,
                truncateOnOverflow = false,
            )
        bytes?.right()
            ?: MiruError
                .UpstreamUnavailable(
                    provider = provider,
                    message = "$payloadLabel from $provider exceeds maximum size ($maxBytes bytes)",
                    reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                ).left()
    } catch (e: CancellationException) {
        // Always propagate structured cancellation of the caller's coroutine. Ktor 3's
        // DefaultTransform cancels the response job with CancellationException("Receive failed",
        // cause = IOException/ClosedByteChannelException) on upstream read failure; when the caller
        // is still active, unwrap the underlying I/O cause and map it cleanly instead of leaking it.
        currentCoroutineContext().ensureActive()
        val unwrapped = unwrapNonCancellationCauseOrNull(e) ?: throw e
        mapBoundedReadFailure(
            cause = unwrapped,
            provider = provider,
            payloadLabel = payloadLabel,
            sanitizeMessage = sanitizeMessage,
            attachCause = attachCause,
        ).left()
    } catch (e: Exception) {
        mapBoundedReadFailure(
            cause = e,
            provider = provider,
            payloadLabel = payloadLabel,
            sanitizeMessage = sanitizeMessage,
            attachCause = attachCause,
        ).left()
    }
}

/**
 * Streams at most [maxBytes] from [response] for diagnostic error snippets, cancelling the
 * remaining channel cleanly once the limit is reached and returning `""` on non-cancellation I/O
 * failures. Must be invoked inside a streaming `HttpStatement.execute { response -> ... }` block.
 */
suspend fun readBoundedBodyPrefixText(
    response: HttpResponse,
    maxBytes: Int,
): String {
    if (maxBytes <= 0) return ""
    return try {
        val bytes =
            streamBoundedChannelBytes(
                channel = response.bodyAsChannel(),
                maxBytes = maxBytes,
                initialCapacity = minOf(maxBytes, STREAM_READ_CHUNK_BYTES),
                truncateOnOverflow = true,
            ) ?: return ""
        if (bytes.isEmpty()) "" else String(bytes, response.charset() ?: Charsets.UTF_8).trim()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (unwrapNonCancellationCauseOrNull(e) == null) throw e
        ""
    } catch (_: Exception) {
        ""
    }
}

private suspend fun streamBoundedChannelBytes(
    channel: io.ktor.utils.io.ByteReadChannel,
    maxBytes: Int,
    initialCapacity: Int,
    truncateOnOverflow: Boolean,
): ByteArray? {
    val output = ByteArrayOutputStream(initialCapacity.coerceAtLeast(0))
    val buffer = ByteArray(STREAM_READ_CHUNK_BYTES)
    var total = 0
    var truncatedByLimit = false
    while (true) {
        val readLimit = if (truncateOnOverflow) minOf(buffer.size, maxBytes - total) else buffer.size
        if (readLimit <= 0) {
            truncatedByLimit = true
            channel.cancel(null)
            break
        }
        val read = channel.readAvailable(buffer, 0, readLimit)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) {
            channel.cancel(null)
            return null
        }
        output.write(buffer, 0, read)
        if (truncateOnOverflow && total >= maxBytes) {
            truncatedByLimit = true
            channel.cancel(null)
            break
        }
    }
    if (!truncatedByLimit) {
        channel.closedCause?.let { throw it }
    }
    return output.toByteArray()
}

private fun unwrapNonCancellationCauseOrNull(exception: CancellationException): Throwable? {
    var current: Throwable = exception
    while (current is CancellationException) {
        val next = current.cause ?: return null
        if (next === current) return null
        current = next
    }
    return current
}

private fun mapBoundedReadFailure(
    cause: Throwable,
    provider: String,
    payloadLabel: String,
    sanitizeMessage: (String?) -> String,
    attachCause: Boolean,
): MiruError.UpstreamUnavailable {
    val reason =
        when (cause) {
            is java.net.SocketTimeoutException,
            is java.net.http.HttpTimeoutException,
            -> UpstreamFailureReason.TIMEOUT

            else -> UpstreamFailureReason.NETWORK_ERROR
        }
    return MiruError.UpstreamUnavailable(
        provider = provider,
        message = "Failed to read $payloadLabel from $provider: ${sanitizeMessage(cause.message)}",
        cause = if (attachCause) cause else null,
        reason = reason,
    )
}

/**
 * Streams an upstream HTTP response body in bounded chunks up to [maxBytes] and decodes it as text
 * using the response charset (defaulting to UTF-8). Must be invoked inside a streaming
 * `HttpStatement.execute { response -> ... }` block.
 */
suspend fun readBoundedBodyText(
    response: HttpResponse,
    provider: String,
    maxBytes: Int,
    payloadLabel: String = "Response payload",
    sanitizeMessage: (String?) -> String = { it.orEmpty() },
    attachCause: Boolean = false,
): Either<MiruError, String> =
    readBoundedBodyBytes(
        response = response,
        provider = provider,
        maxBytes = maxBytes,
        payloadLabel = payloadLabel,
        sanitizeMessage = sanitizeMessage,
        attachCause = attachCause,
    ).map { bytes -> String(bytes, response.charset() ?: Charsets.UTF_8) }

/**
 * Streams an upstream artwork HTTP body in bounded chunks, rejecting payloads whose declared
 * `Content-Length` or actual streamed size exceeds [maxBytes] before buffering them in memory.
 */
internal suspend fun readBoundedArtworkBytes(
    response: HttpResponse,
    provider: String,
    maxBytes: Int = MAX_UPSTREAM_ARTWORK_BYTES,
    sanitizeMessage: (String?) -> String = { it.orEmpty() },
    attachCause: Boolean = false,
): Either<MiruError, ByteArray> =
    readBoundedBodyBytes(
        response = response,
        provider = provider,
        maxBytes = maxBytes,
        payloadLabel = "Artwork payload",
        sanitizeMessage = sanitizeMessage,
        attachCause = attachCause,
    )

/**
 * Creates a hardened OkHttp-backed Ktor [HttpClientEngine] via [HardenedHttpClientFactory] with
 * transport-level redirects disabled, direct connections (`Proxy.NO_PROXY`), no cookies or cache,
 * DNS pinning via [OutboundUrlSafety], native HTTP/2 (ALPN) on TLS, and clean HTTP/1.1 on cleartext
 * `http://` (without emitting deprecated `Upgrade: h2c` headers).
 */
fun createHardenedMediaServerEngine(
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
    policy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
    dnsResolver: DnsResolver = SystemDnsResolver,
): HttpClientEngine =
    HardenedHttpClientFactory.createKtorEngine(
        policy = policy,
        dnsResolver = dnsResolver,
        targetLabel = "Media server",
        fieldName = "baseUrl",
        provider = "media-server",
        connectTimeoutMs = connectTimeoutMs,
    )

/**
 * Builds a hardened [HttpClient] that either borrows a caller-owned [engine] (so calling
 * `HttpClient.close()` tears down only the per-server wrapper without closing the shared engine) or
 * creates a client-owned hardened OkHttp engine when [engine] is `null` (so standalone callers do
 * not leak pools or dispatcher threads when the client is closed).
 */
fun createHardenedMediaServerHttpClient(
    engine: HttpClientEngine? = null,
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
    policy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
    dnsResolver: DnsResolver = SystemDnsResolver,
    configure: HttpClientConfig<*>.() -> Unit,
): HttpClient =
    HardenedHttpClientFactory.createKtorClient(
        engine = engine,
        policy = policy,
        dnsResolver = dnsResolver,
        targetLabel = "Media server",
        fieldName = "baseUrl",
        provider = "media-server",
        connectTimeoutMs = connectTimeoutMs,
        configure = configure,
    )

/**
 * Lazily-initialized, process-shared [HttpClientEngine] for media server REST and WebSocket traffic.
 *
 * Security and lifecycle invariants:
 * - No cookie jar or HTTP response cache is installed on the underlying OkHttp client, preventing
 *   cookie or cache leakage across media servers.
 * - Transport-level redirects are disabled (`followRedirects(false)`, `followSslRedirects(false)`),
 *   system HTTP proxies are bypassed (`Proxy.NO_PROXY`), and every TCP connect is validated against
 *   [OutboundIpPolicy] via [PolicyValidatedDns].
 * - No credentials or default request headers are attached at the engine layer; each per-server
 *   adapter injects its own credentials only after [ServerOriginGuard] / origin validation.
 * - Per-server `HttpClient(sharedEngine.engine)` wrappers do not own this engine: closing one server's
 *   client or runtime leaves sibling servers and this shared engine fully operational. Only [close]
 *   (invoked on application shutdown) tears down the underlying engine and connection pool.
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
