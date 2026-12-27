package app.hononeko.miru.notification.delivery

import app.hononeko.miru.artwork.runtime.PinnedIpSSLSocketFactory
import app.hononeko.miru.notification.WebPushHttpRequest
import app.hononeko.miru.notification.WebPushHttpResponse
import app.hononeko.miru.notification.WebPushPoster
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

private const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
private const val DEFAULT_READ_TIMEOUT_MS = 10_000
private const val MAX_PINNED_ADDRESSES_PER_ATTEMPT = 3

/**
 * Delivers encrypted RFC 8291 Web Push POST requests directly to DNS-validated public [InetAddress]
 * targets with [Proxy.NO_PROXY], redirects disabled, TLS SNI, and strict HTTPS hostname verification.
 */
class PinnedWebPushHttpPoster(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val sslContext: SSLContext = SSLContext.getDefault(),
) : WebPushPoster {
    override suspend fun post(
        request: WebPushHttpRequest,
        pinnedAddresses: List<InetAddress>,
    ): WebPushHttpResponse =
        withContext(Dispatchers.IO) {
            val uri = URI(request.endpointUrl)
            if (!uri.scheme.equals("https", ignoreCase = true)) {
                throw IOException("Web Push endpoints must use https://")
            }
            var lastFailure: Exception? = null
            for (address in pinnedAddresses.take(MAX_PINNED_ADDRESSES_PER_ATTEMPT)) {
                currentCoroutineContext().ensureActive()
                try {
                    return@withContext executePinnedHttpsPost(uri, request, address)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    lastFailure = e
                }
            }
            throw lastFailure ?: IOException("No resolved addresses available for Web Push delivery")
        }

    private suspend fun executePinnedHttpsPost(
        uri: URI,
        request: WebPushHttpRequest,
        pinnedAddress: InetAddress,
    ): WebPushHttpResponse {
        val expectedHost = uri.host?.lowercase()?.trimEnd('.').orEmpty()
        val connection = uri.toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        val socketFactory =
            PinnedIpSSLSocketFactory(
                delegate = sslContext.socketFactory,
                pinnedAddress = pinnedAddress,
                expectedHost = expectedHost,
                connectTimeoutMs = connectTimeoutMs,
            )
        return withIoCancellationHook(onCancel = { socketFactory.cancelActiveSockets() }) {
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = "POST"
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.useCaches = false
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(request.encryptedBody.size)
                connection.setRequestProperty(HttpHeaders.ContentType, "application/octet-stream")
                connection.setRequestProperty(HttpHeaders.ContentEncoding, "aes128gcm")
                connection.setRequestProperty(HttpHeaders.Authorization, request.authorizationHeader)
                connection.setRequestProperty("TTL", request.ttlSeconds.toString())
                connection.setRequestProperty("Urgency", request.urgency)
                connection.setRequestProperty(HttpHeaders.Connection, "close")
                connection.sslSocketFactory = socketFactory
                connection.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()

                connection.outputStream.use { out ->
                    out.write(request.encryptedBody)
                    out.flush()
                }

                val statusCode = connection.responseCode
                WebPushHttpResponse(statusCode = statusCode)
            } finally {
                connection.disconnect()
            }
        }
    }

    private suspend inline fun <T> withIoCancellationHook(
        crossinline onCancel: () -> Unit,
        crossinline block: () -> T,
    ): T =
        coroutineScope {
            val done = AtomicBoolean(false)
            val watcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!done.get()) {
                            onCancel()
                        }
                    }
                }
            try {
                block()
            } finally {
                done.set(true)
                watcher.cancel()
            }
        }
}
