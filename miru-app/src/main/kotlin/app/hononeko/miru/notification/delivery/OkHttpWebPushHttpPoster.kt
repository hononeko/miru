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
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

private const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
private const val DEFAULT_READ_TIMEOUT_MS = 10_000L
private const val MAX_PINNED_ADDRESSES_PER_ATTEMPT = 3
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
        val boundedAddresses = pinnedAddresses.take(MAX_PINNED_ADDRESSES_PER_ATTEMPT)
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
            return WebPushHttpResponse(statusCode = response.code)
        }
    }

    override fun close() {
        if (ownsBaseClient) {
            closeOkHttpClient(sharedBaseClient)
        }
    }
}
