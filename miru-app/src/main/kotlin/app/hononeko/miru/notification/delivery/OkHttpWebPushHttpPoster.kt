package app.hononeko.miru.notification.delivery

import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.adapter.http.awaitResponse
import app.hononeko.miru.adapter.http.closeOkHttpClient
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.notification.engine.WebPushHttpRequest
import app.hononeko.miru.notification.engine.WebPushHttpResponse
import app.hononeko.miru.notification.engine.WebPushPoster
import io.ktor.http.HttpHeaders
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

private const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
private const val DEFAULT_READ_TIMEOUT_MS = 10_000L
private const val MAX_PINNED_ADDRESSES_PER_ATTEMPT = 3
private const val MAX_IPV4_WHEN_DUAL_STACK = 2
private const val MAX_ERROR_SNIPPET_BYTES = 256
private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()

/**
 * Delivers encrypted RFC 8291 Web Push POST requests via [HardenedHttpClientFactory]'s DNS-pinned
 * OkHttp client with `Proxy.NO_PROXY`, redirects disabled, `CookieJar.NO_COOKIES`, TLS SNI, and
 * RFC 6125 hostname verification.
 */
class OkHttpWebPushHttpPoster(
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
    private val policy: OutboundIpPolicy = OutboundIpPolicy.PUBLIC_ONLY,
    sslSocketFactory: SSLSocketFactory? = null,
    trustManager: X509TrustManager? = null,
    baseClient: OkHttpClient? = null,
) : WebPushPoster,
    AutoCloseable {
    private val ownsBaseClient = baseClient == null
    private val sharedBaseClient: OkHttpClient =
        baseClient ?: HardenedHttpClientFactory.createOkHttpClient(
            policy = policy,
            targetLabel = "Web Push endpoint",
            fieldName = "endpoint",
            provider = "webpush",
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            writeTimeoutMs = readTimeoutMs,
            sslSocketFactory = sslSocketFactory,
            trustManager = trustManager,
        )

    override suspend fun post(
        request: WebPushHttpRequest,
        pinnedAddresses: List<InetAddress>,
    ): WebPushHttpResponse {
        val uri = URI(request.endpointUrl)
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw IOException("Web Push endpoints must use https://")
        }
        val expectedHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IOException("Web Push endpoint URL is missing a host")
        val boundedAddresses = selectBoundedAddresses(pinnedAddresses)
        if (boundedAddresses.isEmpty()) {
            throw IOException("No resolved addresses available for Web Push delivery")
        }

        val okRequest =
            Request
                .Builder()
                .url(request.endpointUrl)
                .header(HttpHeaders.AcceptEncoding, "identity")
                .header(HttpHeaders.ContentEncoding, "aes128gcm")
                .header(HttpHeaders.Authorization, request.authorizationHeader)
                .header("TTL", request.ttlSeconds.toString())
                .header("Urgency", request.urgency)
                .post(request.encryptedBody.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
                .build()

        val pinnedClient =
            HardenedHttpClientFactory.createPinnedOkHttpClient(
                baseClient = sharedBaseClient,
                expectedHost = expectedHost,
                pinnedAddresses = boundedAddresses,
                policy = policy,
                targetLabel = "Web Push endpoint",
                fieldName = "endpoint",
                provider = "webpush",
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                writeTimeoutMs = readTimeoutMs,
            )

        pinnedClient.newCall(okRequest).awaitResponse().use { response ->
            val statusCode = response.code
            val snippet =
                if (statusCode in HTTP_OK_MIN..HTTP_OK_MAX) {
                    null
                } else {
                    readBoundedErrorSnippet(response.body.source())
                }
            return WebPushHttpResponse(statusCode = statusCode, errorBodySnippet = snippet)
        }
    }

    override fun close() {
        if (ownsBaseClient) {
            closeOkHttpClient(sharedBaseClient)
        }
    }

    private fun readBoundedErrorSnippet(source: BufferedSource): String? {
        val raw =
            try {
                source.request(MAX_ERROR_SNIPPET_BYTES.toLong())
                val toRead = minOf(source.buffer.size, MAX_ERROR_SNIPPET_BYTES.toLong()).toInt()
                if (toRead <= 0) return null
                source.buffer.copy().readByteArray(toRead.toLong()).toString(Charsets.UTF_8)
            } catch (_: IOException) {
                return null
            }
        val cleaned =
            buildString(raw.length) {
                var lastWasSpace = true
                for (ch in raw) {
                    if (ch.isISOControl() || ch.isWhitespace()) {
                        if (!lastWasSpace) {
                            append(' ')
                            lastWasSpace = true
                        }
                    } else {
                        append(ch)
                        lastWasSpace = false
                    }
                }
            }.trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    internal companion object {
        /**
         * Prioritizes IPv4 addresses while reserving at least one non-IPv4 fallback when both
         * families are present, so dual-stack pods on IPv4-only nodes connect immediately while
         * IPv6-only pods still retain an IPv6 route.
         */
        internal fun selectBoundedAddresses(pinnedAddresses: List<InetAddress>): List<InetAddress> {
            val (ipv4, other) = pinnedAddresses.partition { it is Inet4Address }
            if (ipv4.isEmpty() || other.isEmpty()) {
                return (ipv4 + other).take(MAX_PINNED_ADDRESSES_PER_ATTEMPT)
            }
            val ipv4Selection = ipv4.take(MAX_IPV4_WHEN_DUAL_STACK)
            val remainingSlots = (MAX_PINNED_ADDRESSES_PER_ATTEMPT - ipv4Selection.size).coerceAtLeast(1)
            return ipv4Selection + other.take(remainingSlots)
        }
    }
}
