package app.hononeko.miru.webhook.delivery

import app.hononeko.miru.artwork.runtime.PinnedIpSSLSocketFactory
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

private const val HTTP_DEFAULT_PORT = 80
private const val HTTP_OK_MIN = 200
private const val HTTP_OK_MAX = 299
private const val MAX_HEADER_LINE_BYTES = 8_192
private const val MAX_RESPONSE_HEADERS = 128
private const val READ_BUFFER_BYTES = 1_024
private const val CR_BYTE = '\r'.code
private const val LF_BYTE = '\n'.code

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
                        readTruncatedBodySnippet(response, request.maxErrorSnippetBytes)
                    }
                WebhookHttpResponse(statusCode = statusCode, bodySnippet = snippet)
            }

    private suspend fun readTruncatedBodySnippet(
        response: HttpResponse,
        maxBytes: Int,
    ): String =
        try {
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(maxBytes)
            var total = 0
            while (total < buffer.size) {
                val read = channel.readAvailable(buffer, total, buffer.size - total)
                if (read <= 0) break
                total += read
            }
            if (total == 0) "" else String(buffer, 0, total, Charsets.UTF_8).trim()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }
}

/**
 * Delivers outbound webhook POST requests directly to the DNS-validated [InetAddress] with
 * [Proxy.NO_PROXY] and redirects disabled, closing DNS-rebinding TOCTOU windows for both
 * `http://` (pinned TCP socket with explicit `Host` header) and `https://` (pinned SSLSocketFactory
 * with TLS SNI and strict `HTTPS` hostname verification).
 */
class PinnedWebhookHttpPoster(
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val requestTimeoutMs: Int = DEFAULT_REQUEST_TIMEOUT_MS,
    private val sslContext: SSLContext = SSLContext.getDefault(),
) : WebhookHttpPoster {
    override suspend fun post(
        request: WebhookHttpRequest,
        pinnedAddresses: List<InetAddress>,
    ): WebhookHttpResponse =
        withContext(Dispatchers.IO) {
            val uri = URI(request.url)
            val scheme = uri.scheme?.lowercase().orEmpty()
            val bodyBytes = request.body.toByteArray(Charsets.UTF_8)
            var lastFailure: Exception? = null

            for (address in pinnedAddresses) {
                currentCoroutineContext().ensureActive()
                try {
                    return@withContext when (scheme) {
                        "https" ->
                            executePinnedHttpsPost(
                                uri = uri,
                                request = request,
                                bodyBytes = bodyBytes,
                                pinnedAddress = address,
                            )

                        "http" ->
                            executePinnedHttpPost(
                                uri = uri,
                                request = request,
                                bodyBytes = bodyBytes,
                                pinnedAddress = address,
                            )

                        else -> throw IOException("Unsupported webhook scheme '$scheme'")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    lastFailure = e
                }
            }

            throw lastFailure ?: IOException("No resolved addresses available for webhook delivery")
        }

    private suspend fun executePinnedHttpsPost(
        uri: URI,
        request: WebhookHttpRequest,
        bodyBytes: ByteArray,
        pinnedAddress: InetAddress,
    ): WebhookHttpResponse {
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
                connection.readTimeout = requestTimeoutMs
                connection.useCaches = false
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bodyBytes.size)
                connection.setRequestProperty(HttpHeaders.ContentType, "application/json; charset=utf-8")
                connection.setRequestProperty(HttpHeaders.Connection, "close")
                for ((name, value) in request.headers) {
                    connection.setRequestProperty(name, value)
                }
                connection.sslSocketFactory = socketFactory
                connection.hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()

                connection.outputStream.use { out ->
                    out.write(bodyBytes)
                    out.flush()
                }

                val statusCode = connection.responseCode
                val snippet =
                    if (statusCode in HTTP_OK_MIN..HTTP_OK_MAX) {
                        ""
                    } else {
                        val stream = connection.errorStream ?: safeInputStream(connection)
                        if (stream != null) readBoundedSnippet(stream, request.maxErrorSnippetBytes) else ""
                    }
                WebhookHttpResponse(statusCode = statusCode, bodySnippet = snippet)
            } finally {
                connection.disconnect()
            }
        }
    }

    private suspend fun executePinnedHttpPost(
        uri: URI,
        request: WebhookHttpRequest,
        bodyBytes: ByteArray,
        pinnedAddress: InetAddress,
    ): WebhookHttpResponse {
        val port = uri.port.takeIf { it > 0 } ?: HTTP_DEFAULT_PORT
        val hostHeader = formatHostHeader(uri = uri, defaultPort = HTTP_DEFAULT_PORT)
        val requestTarget = buildRequestTarget(uri)

        return Socket(Proxy.NO_PROXY).use { socket ->
            withIoCancellationHook(onCancel = { Either.catch { socket.close() }.fold(ifLeft = {}, ifRight = {}) }) {
                socket.connect(InetSocketAddress(pinnedAddress, port), connectTimeoutMs)
                socket.soTimeout = requestTimeoutMs

                val headerBlock =
                    buildString {
                        append("POST ").append(requestTarget).append(" HTTP/1.1\r\n")
                        append("Host: ").append(hostHeader).append("\r\n")
                        append("Content-Type: application/json; charset=utf-8\r\n")
                        append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                        append("Connection: close\r\n")
                        for ((name, value) in request.headers) {
                            append(name).append(": ").append(value).append("\r\n")
                        }
                        append("\r\n")
                    }.toByteArray(Charsets.ISO_8859_1)

                val output = socket.getOutputStream()
                output.write(headerBlock)
                output.write(bodyBytes)
                output.flush()

                val input = BufferedInputStream(socket.getInputStream())
                val statusLine = readHeaderLine(input) ?: throw IOException("Empty HTTP response from webhook target")
                val statusCode = parseStatusCode(statusLine)
                val isChunked = readResponseHeadersIsChunked(input)

                val snippet =
                    if (statusCode in HTTP_OK_MIN..HTTP_OK_MAX) {
                        ""
                    } else if (isChunked) {
                        readBoundedChunkedSnippet(input, request.maxErrorSnippetBytes)
                    } else {
                        readBoundedSnippet(input, request.maxErrorSnippetBytes)
                    }
                WebhookHttpResponse(statusCode = statusCode, bodySnippet = snippet)
            }
        }
    }

    private suspend inline fun <T> withIoCancellationHook(
        crossinline onCancel: () -> Unit,
        crossinline block: () -> T,
    ): T =
        coroutineScope {
            val completed = AtomicBoolean(false)
            val watcher =
                launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!completed.get()) {
                            onCancel()
                        }
                    }
                }
            try {
                block()
            } finally {
                completed.set(true)
                watcher.cancel()
            }
        }

    private fun readResponseHeadersIsChunked(input: InputStream): Boolean {
        var isChunked = false
        var headerCount = 0
        while (headerCount < MAX_RESPONSE_HEADERS) {
            val line = readHeaderLine(input) ?: break
            if (line.isEmpty()) break
            headerCount++
            if (isChunkedTransferEncodingHeader(line)) {
                isChunked = true
            }
        }
        return isChunked
    }

    private fun isChunkedTransferEncodingHeader(line: String): Boolean {
        val colonIdx = line.indexOf(':')
        if (colonIdx <= 0) return false
        val name = line.substring(0, colonIdx).trim()
        return name.equals(HttpHeaders.TransferEncoding, ignoreCase = true) &&
            line.substring(colonIdx + 1).contains("chunked", ignoreCase = true)
    }

    private fun formatHostHeader(
        uri: URI,
        defaultPort: Int,
    ): String {
        val rawHost = uri.host.orEmpty()
        val formattedHost =
            if (rawHost.contains(':') && !rawHost.startsWith('[')) {
                "[$rawHost]"
            } else {
                rawHost
            }
        val port = uri.port
        return if (port > 0 && port != defaultPort) "$formattedHost:$port" else formattedHost
    }

    private fun buildRequestTarget(uri: URI): String {
        val path = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val query = uri.rawQuery
        return if (query.isNullOrEmpty()) path else "$path?$query"
    }

    private fun parseStatusCode(statusLine: String): Int {
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/")) {
            throw IOException("Malformed HTTP status line from webhook target")
        }
        return parts[1].toIntOrNull()
            ?: throw IOException("Invalid HTTP status code from webhook target")
    }

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        var prevCr = false
        while (out.size() < MAX_HEADER_LINE_BYTES) {
            val next = input.read()
            if (next < 0) {
                return if (out.size() == 0) null else out.toString(Charsets.ISO_8859_1)
            }
            if (next == LF_BYTE) {
                val raw = out.toByteArray()
                val end = if (prevCr && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, end, Charsets.ISO_8859_1)
            }
            prevCr = next == CR_BYTE
            out.write(next)
        }
        throw IOException("Webhook response header line exceeded $MAX_HEADER_LINE_BYTES bytes")
    }

    private fun readBoundedSnippet(
        input: InputStream,
        maxBytes: Int,
    ): String =
        try {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(minOf(READ_BUFFER_BYTES, maxBytes))
            while (out.size() < maxBytes) {
                val remaining = maxBytes - out.size()
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                out.write(buf, 0, read)
            }
            if (out.size() == 0) "" else out.toString(Charsets.UTF_8).trim()
        } catch (_: IOException) {
            ""
        }

    private fun readBoundedChunkedSnippet(
        input: InputStream,
        maxBytes: Int,
    ): String =
        try {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(minOf(READ_BUFFER_BYTES, maxBytes))
            while (out.size() < maxBytes) {
                val sizeLine = readHeaderLine(input)?.substringBefore(';')?.trim() ?: break
                val chunkSize = sizeLine.toIntOrNull(16) ?: break
                if (chunkSize <= 0) break
                var remainingInChunk = chunkSize
                while (remainingInChunk > 0 && out.size() < maxBytes) {
                    val toRead = minOf(buf.size, remainingInChunk, maxBytes - out.size())
                    val read = input.read(buf, 0, toRead)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    remainingInChunk -= read
                }
                if (out.size() >= maxBytes) break
                // Consume trailing CRLF after chunk payload
                readHeaderLine(input)
            }
            if (out.size() == 0) "" else out.toString(Charsets.UTF_8).trim()
        } catch (_: IOException) {
            ""
        }

    private fun safeInputStream(connection: HttpsURLConnection): InputStream? =
        try {
            connection.inputStream
        } catch (_: IOException) {
            null
        }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000
    }
}
