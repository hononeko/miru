package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.adapter.http.awaitResponse
import app.hononeko.miru.adapter.http.closeOkHttpClient
import app.hononeko.miru.adapter.http.readBoundedBodyBytes
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

private const val EXTERNAL_AVATAR_PROVIDER = "avatar"
private const val ARTWORK_ACCEPT_HEADER = "image/*, */*;q=0.8"
private const val READ_BUFFER_BYTES = 8_192
private const val REDIRECT_MIN = 300
private const val REDIRECT_MAX = 399
private const val HTTP_OK_MAX = 299

data class ExternalAvatarHttpResponse(
    val statusCode: Int,
    val contentType: String?,
    val contentLength: Long?,
    val locationHeader: String?,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExternalAvatarHttpResponse) return false
        return statusCode == other.statusCode &&
            contentType == other.contentType &&
            contentLength == other.contentLength &&
            locationHeader == other.locationHeader &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + (contentLength?.hashCode() ?: 0)
        result = 31 * result + (locationHeader?.hashCode() ?: 0)
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

fun interface ExternalAvatarFetcher {
    suspend fun get(
        url: String,
        pinnedAddresses: List<InetAddress>,
    ): Either<MiruError, ExternalAvatarHttpResponse>
}

internal class HttpClientExternalAvatarFetcher(
    private val client: HttpClient,
    private val maxBytes: Int = OkHttpHttpsAvatarFetcher.DEFAULT_MAX_BYTES,
) : ExternalAvatarFetcher {
    override suspend fun get(
        url: String,
        pinnedAddresses: List<InetAddress>,
    ): Either<MiruError, ExternalAvatarHttpResponse> =
        try {
            client
                .prepareGet(url) {
                    header(HttpHeaders.Accept, ARTWORK_ACCEPT_HEADER)
                }.execute { response ->
                    val statusCode = response.status.value
                    val contentLength = response.contentLength()
                    val contentType = response.contentType()?.toString()
                    val locationHeader = response.headers[HttpHeaders.Location]
                    if (!response.status.isSuccess()) {
                        ExternalAvatarHttpResponse(
                            statusCode = statusCode,
                            contentType = contentType,
                            contentLength = contentLength,
                            locationHeader = locationHeader,
                            bytes = ByteArray(0),
                        ).right()
                    } else {
                        readBoundedBodyBytes(
                            response = response,
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            maxBytes = maxBytes,
                            payloadLabel = "External avatar payload",
                        ).map { bytes ->
                            ExternalAvatarHttpResponse(
                                statusCode = statusCode,
                                contentType = contentType,
                                contentLength = contentLength,
                                locationHeader = locationHeader,
                                bytes = bytes,
                            )
                        }
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResponseException) {
            if (e.response.status == HttpStatusCode.NotFound) {
                ExternalAvatarHttpResponse(
                    statusCode = HttpStatusCode.NotFound.value,
                    contentType = null,
                    contentLength = null,
                    locationHeader = null,
                    bytes = ByteArray(0),
                ).right()
            } else {
                MiruError
                    .UpstreamUnavailable(
                        provider = EXTERNAL_AVATAR_PROVIDER,
                        message = "External avatar host returned HTTP ${e.response.status.value}",
                        cause = null,
                    ).left()
            }
        } catch (e: Exception) {
            MiruError
                .UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "Failed to fetch external user avatar",
                    cause = null,
                ).left()
        }
}

/**
 * Fetches external HTTPS avatars via [HardenedHttpClientFactory]'s DNS-pinned OkHttp client while
 * preserving TLS SNI, RFC 6125 certificate verification, `Proxy.NO_PROXY`, `CookieJar.NO_COOKIES`,
 * disabled redirects, `Accept-Encoding: identity` (preserving exact binary byte lengths), and
 * streaming bounded body reads.
 */
class OkHttpHttpsAvatarFetcher(
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val policy: OutboundIpPolicy = OutboundIpPolicy.PUBLIC_ONLY,
    sslSocketFactory: SSLSocketFactory? = null,
    trustManager: X509TrustManager? = null,
    baseClient: OkHttpClient? = null,
    private val provider: String = EXTERNAL_AVATAR_PROVIDER,
    private val targetLabel: String = "External avatar host",
    private val payloadLabel: String = "External avatar payload",
) : ExternalAvatarFetcher,
    AutoCloseable {
    private val ownsBaseClient = baseClient == null
    private val sharedBaseClient: OkHttpClient =
        baseClient ?: HardenedHttpClientFactory.createOkHttpClient(
            policy = policy,
            targetLabel = targetLabel,
            fieldName = "url",
            provider = provider,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = requestTimeoutMs,
            writeTimeoutMs = requestTimeoutMs,
            sslSocketFactory = sslSocketFactory,
            trustManager = trustManager,
        )

    override suspend fun get(
        url: String,
        pinnedAddresses: List<InetAddress>,
    ): Either<MiruError, ExternalAvatarHttpResponse> {
        val uri = Either.catch { URI(url) }.getOrNull()
        val expectedHost = uri?.host?.takeIf { it.isNotBlank() }
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true) || expectedHost == null) {
            return MiruError
                .UpstreamUnavailable(
                    provider = provider,
                    message = "$targetLabel URL must be a valid https:// URL",
                ).left()
        }
        if (pinnedAddresses.isEmpty()) {
            return MiruError
                .UpstreamUnavailable(
                    provider = provider,
                    message = "Failed to fetch $payloadLabel: no validated addresses available",
                ).left()
        }

        val okRequest =
            Request
                .Builder()
                .url(url)
                .header(HttpHeaders.Accept, ARTWORK_ACCEPT_HEADER)
                .header(HttpHeaders.AcceptEncoding, "identity")
                .get()
                .build()

        val pinnedClient =
            HardenedHttpClientFactory.createPinnedOkHttpClient(
                baseClient = sharedBaseClient,
                expectedHost = expectedHost,
                pinnedAddresses = pinnedAddresses,
                policy = policy,
                targetLabel = targetLabel,
                fieldName = "url",
                provider = provider,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = requestTimeoutMs,
                writeTimeoutMs = requestTimeoutMs,
            )

        return try {
            pinnedClient.newCall(okRequest).awaitResponse().use { response ->
                val statusCode = response.code
                val contentType = response.header(HttpHeaders.ContentType)
                val contentLength = response.header(HttpHeaders.ContentLength)?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
                val locationHeader = response.header(HttpHeaders.Location)

                if (statusCode in REDIRECT_MIN..REDIRECT_MAX || statusCode > HTTP_OK_MAX) {
                    ExternalAvatarHttpResponse(
                        statusCode = statusCode,
                        contentType = contentType,
                        contentLength = contentLength,
                        locationHeader = locationHeader,
                        bytes = ByteArray(0),
                    ).right()
                } else if (contentLength != null && contentLength > maxBytes) {
                    MiruError
                        .UpstreamUnavailable(
                            provider = provider,
                            message = "$payloadLabel exceeds maximum size",
                        ).left()
                } else {
                    val bytes = readBoundedBytes(response.body.source(), maxBytes)
                    if (bytes == null) {
                        MiruError
                            .UpstreamUnavailable(
                                provider = provider,
                                message = "$payloadLabel exceeds maximum size",
                            ).left()
                    } else {
                        ExternalAvatarHttpResponse(
                            statusCode = statusCode,
                            contentType = contentType,
                            contentLength = contentLength,
                            locationHeader = locationHeader,
                            bytes = bytes,
                        ).right()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            MiruError
                .UpstreamUnavailable(
                    provider = provider,
                    message = "Failed to fetch $payloadLabel",
                    cause = null,
                ).left()
        }
    }

    override fun close() {
        if (ownsBaseClient) {
            closeOkHttpClient(sharedBaseClient)
        }
    }

    private fun readBoundedBytes(
        source: BufferedSource,
        limit: Int,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = source.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) {
                return null
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
        const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000L
        const val DEFAULT_MAX_BYTES = 8 * 1024 * 1024
    }
}
