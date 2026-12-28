package app.hononeko.miru.webhook.delivery

import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.adapter.http.awaitResponse
import app.hononeko.miru.adapter.http.closeOkHttpClient
import app.hononeko.miru.adapter.http.readBoundedBodyPrefixText
import app.hononeko.miru.domain.OutboundIpPolicy
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val SNIPPET_BUFFER_BYTES = 1_024
private val WEBHOOK_JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

data class WebhookHttpRequest(
    val url: String,
    val body: String,
    val headers: Map<String, String>,
    val maxErrorSnippetBytes: Int = DEFAULT_MAX_ERROR_SNIPPET_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_ERROR_SNIPPET_BYTES = 1_024
    }
}

data class WebhookHttpResponse(
    val statusCode: Int,
    val bodySnippet: String,
)

fun interface WebhookHttpPoster {
    suspend fun post(
        request: WebhookHttpRequest,
        pinnedAddresses: List<InetAddress>,
    ): WebhookHttpResponse
}

internal class HttpClientWebhookPoster(
    private val httpClientProvider: () -> HttpClient,
) : WebhookHttpPoster {
    override suspend fun post(
        request: WebhookHttpRequest,
        pinnedAddresses: List<InetAddress>,
    ): WebhookHttpResponse =
        httpClientProvider()
            .preparePost(request.url) {
                contentType(ContentType.Application.Json.withParameter("charset", "utf-8"))
                for ((name, value) in request.headers) {
                    header(name, value)
                }
                setBody(request.body)
            }.execute { response ->
                val statusCode = response.status.value
                val snippet =
                    if (statusCode in HTTP_OK_MIN..HTTP_OK_MAX) {
                        ""
                    } else {
                        readBoundedBodyPrefixText(response, request.maxErrorSnippetBytes)
                    }
                WebhookHttpResponse(statusCode = statusCode, bodySnippet = snippet)
            }
}

/**
 * Delivers outbound webhook POST requests via [HardenedHttpClientFactory]'s DNS-pinned OkHttp
 * client with redirects disabled, `Proxy.NO_PROXY`, `CookieJar.NO_COOKIES`, RFC 6125 hostname
 * verification, multi-IP fallback, and coroutine-cancellation-safe socket teardown.
 */
class OkHttpWebhookHttpPoster(
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val policy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
    sslSocketFactory: SSLSocketFactory? = null,
    trustManager: X509TrustManager? = null,
    baseClient: OkHttpClient? = null,
) : WebhookHttpPoster,
    AutoCloseable {
    private val ownsBaseClient = baseClient == null
    private val sharedBaseClient: OkHttpClient =
        baseClient ?: HardenedHttpClientFactory.createOkHttpClient(
            policy = policy,
            targetLabel = "Webhook target",
            fieldName = "url",
            provider = "webhook",
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = requestTimeoutMs,
            writeTimeoutMs = requestTimeoutMs,
            sslSocketFactory = sslSocketFactory,
            trustManager = trustManager,
        )

    override suspend fun post(
        request: WebhookHttpRequest,
        pinnedAddresses: List<InetAddress>,
    ): WebhookHttpResponse {
        val uri = URI(request.url)
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") {
            throw IOException("Unsupported webhook scheme '$scheme'")
        }
        val expectedHost = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IOException("Webhook target URL is missing a host")

        val bodyBytes = request.body.toByteArray(Charsets.UTF_8)
        val okRequest =
            Request
                .Builder()
                .url(request.url)
                .apply {
                    for ((name, value) in request.headers) {
                        if (name.equals(HttpHeaders.Host, ignoreCase = true) ||
                            name.equals(HttpHeaders.AcceptEncoding, ignoreCase = true)
                        ) {
                            continue
                        }
                        header(name, value)
                    }
                }.header(HttpHeaders.AcceptEncoding, "identity")
                .post(bodyBytes.toRequestBody(WEBHOOK_JSON_MEDIA_TYPE))
                .build()

        val pinnedClient =
            HardenedHttpClientFactory.createPinnedOkHttpClient(
                baseClient = sharedBaseClient,
                expectedHost = expectedHost,
                pinnedAddresses = pinnedAddresses,
                policy = policy,
                targetLabel = "Webhook target",
                fieldName = "url",
                provider = "webhook",
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = requestTimeoutMs,
                writeTimeoutMs = requestTimeoutMs,
            )

        return pinnedClient.newCall(okRequest).awaitResponse().use { response ->
            val statusCode = response.code
            val snippet =
                if (statusCode in HTTP_OK_MIN..HTTP_OK_MAX) {
                    ""
                } else {
                    readBoundedSnippet(response.body.source(), request.maxErrorSnippetBytes)
                }
            WebhookHttpResponse(statusCode = statusCode, bodySnippet = snippet)
        }
    }

    override fun close() {
        if (ownsBaseClient) {
            closeOkHttpClient(sharedBaseClient)
        }
    }

    private fun readBoundedSnippet(
        source: BufferedSource,
        maxBytes: Int,
    ): String {
        if (maxBytes <= 0) return ""
        return Either
            .catch {
                val out = ByteArrayOutputStream(minOf(maxBytes, SNIPPET_BUFFER_BYTES))
                val buffer = ByteArray(minOf(maxBytes, SNIPPET_BUFFER_BYTES))
                while (out.size() < maxBytes) {
                    val remaining = maxBytes - out.size()
                    val read = source.read(buffer, 0, minOf(buffer.size, remaining))
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                if (out.size() == 0) "" else out.toString(Charsets.UTF_8).trim()
            }.getOrNull()
            .orEmpty()
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
        const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000L
    }
}
