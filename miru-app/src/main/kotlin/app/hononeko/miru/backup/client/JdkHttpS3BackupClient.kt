package app.hononeko.miru.backup.client

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.backup.S3BackupClient
import app.hononeko.miru.backup.S3BackupObject
import app.hononeko.miru.backup.S3ConnectionTestResult
import app.hononeko.miru.backup.S3DownloadStream
import app.hononeko.miru.backup.S3EndpointUrlSafety
import app.hononeko.miru.backup.S3SigV4Signer
import app.hononeko.miru.backup.S3TargetSettings
import app.hononeko.miru.domain.BlockedOutboundHostException
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.internal.tls.OkHostnameVerifier
import okio.BufferedSink
import okio.source
import org.slf4j.LoggerFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.resumeWithException

private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 15L
private const val DEFAULT_METADATA_TIMEOUT_SECONDS = 30L
private const val DEFAULT_TRANSFER_TIMEOUT_MINUTES = 10L
private const val DEFAULT_POOL_MAX_IDLE_CONNECTIONS = 8
private const val DEFAULT_POOL_KEEP_ALIVE_MINUTES = 5L
private const val DEFAULT_MULTIPART_THRESHOLD_BYTES = 64L * 1024L * 1024L
private const val DEFAULT_MULTIPART_PART_SIZE_BYTES = 16 * 1024 * 1024
private const val MAX_LIST_PAGES = 50
private const val MAX_ERROR_BODY_BYTES = 8 * 1024
private const val HTTP_OK = 200
private const val HTTP_NO_CONTENT = 204
private const val HTTP_MULTIPLE_CHOICES = 300
private const val HTTP_BAD_REQUEST = 400
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_INTERNAL_SERVER_ERROR = 500
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val NANOS_PER_MILLI = 1_000_000L
private const val SHA256_HEX_LENGTH = 64

private val MIRU_S3_ARCHIVE_FILENAME_REGEX =
    Regex("""^miru-backup-[a-zA-Z0-9._-]+\.db\.gz(?:\.enc)?$""")

private val EMPTY_BYTES = ByteArray(0)

private class ResponseClosingInputStream(
    private val response: Response,
) : FilterInputStream(response.body.byteStream()) {
    override fun close() {
        try {
            super.close()
        } finally {
            Either.catch { response.close() }.fold(ifLeft = {}, ifRight = {})
        }
    }
}

/**
 * S3-compatible client built on DNS-pinned [OkHttpClient] + [S3SigV4Signer].
 *
 * Enforces disabled redirects, `Proxy.NO_PROXY`, `CookieJar.NO_COOKIES`, RFC 6125 hostname
 * verification, `Accept-Encoding: identity` (preventing auto-gzip injection or transparent
 * decompression of `.db.gz`/`.db.gz.enc` archives), DNS-validated TCP connects via
 * [OutboundUrlSafety] (closing DNS-rebinding TOCTOU), XXE-hardened XML parsing, streaming
 * downloads/uploads (`Path` `RequestBody` without buffering multi-GB archives in heap), and
 * S3 Multipart Upload (with automatic `AbortMultipartUpload` on failure) for large archives.
 */
@Suppress("LongParameterList")
class JdkHttpS3BackupClient(
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val allowLoopbackForTests: Boolean = false,
    private val multipartThresholdBytes: Long = DEFAULT_MULTIPART_THRESHOLD_BYTES,
    private val multipartPartSizeBytes: Int = DEFAULT_MULTIPART_PART_SIZE_BYTES,
    private val clock: () -> Instant = Instant::now,
    private val nanoClock: () -> Long = System::nanoTime,
    private val metadataTimeout: Duration = Duration.ofSeconds(DEFAULT_METADATA_TIMEOUT_SECONDS),
    private val transferTimeout: Duration = Duration.ofMinutes(DEFAULT_TRANSFER_TIMEOUT_MINUTES),
    okHttpClient: OkHttpClient? = null,
    private val ownsHttpClient: Boolean = okHttpClient == null,
    sslSocketFactory: SSLSocketFactory? = null,
    trustManager: X509TrustManager? = null,
) : S3BackupClient,
    AutoCloseable {
    private val logger = LoggerFactory.getLogger(JdkHttpS3BackupClient::class.java)
    private val ipPolicy: OutboundIpPolicy =
        if (allowLoopbackForTests) {
            OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK
        } else {
            OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK
        }

    private val httpClient: OkHttpClient =
        okHttpClient ?: buildDefaultS3OkHttpClient(sslSocketFactory, trustManager)

    private fun buildDefaultS3OkHttpClient(
        sslSocketFactory: SSLSocketFactory?,
        trustManager: X509TrustManager?,
    ): OkHttpClient =
        OkHttpClient
            .Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .hostnameVerifier(OkHostnameVerifier)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectionPool(
                ConnectionPool(
                    DEFAULT_POOL_MAX_IDLE_CONNECTIONS,
                    DEFAULT_POOL_KEEP_ALIVE_MINUTES,
                    TimeUnit.MINUTES,
                ),
            ).addInterceptor { chain ->
                // OkHttp skips Dns.lookup for IP literal hosts, so enforce ipPolicy explicitly here too.
                val host = chain.request().url.host
                val literalIp = OutboundUrlSafety.parseLiteralIpAddress(host)
                if (OutboundUrlSafety.isBlockedHostname(host, ipPolicy) ||
                    (literalIp != null && !OutboundUrlSafety.isAllowedAddress(literalIp, ipPolicy))
                ) {
                    throw BlockedOutboundHostException(
                        MiruError.ValidationError(
                            message = "S3 endpoint host '$host' is blocked for SSRF protection",
                            fieldErrors = mapOf("endpoint" to "host '$host' is blocked for SSRF protection"),
                        ),
                    )
                }
                chain.proceed(chain.request())
            }.dns(
                Dns { hostname ->
                    OutboundUrlSafety
                        .resolveAndValidateHost(
                            host = hostname,
                            policy = ipPolicy,
                            targetLabel = "S3 endpoint",
                            fieldName = "endpoint",
                            provider = "s3",
                            resolveAll = dnsResolver::resolveAll,
                        ).fold(
                            ifLeft = { err ->
                                val dnsCause = (err as? MiruError.UpstreamUnavailable)?.cause as? UnknownHostException
                                if (dnsCause != null) {
                                    throw dnsCause
                                }
                                throw BlockedOutboundHostException(err)
                            },
                            ifRight = { addresses ->
                                val (ipv4, other) = addresses.partition { it is Inet4Address }
                                ipv4 + other
                            },
                        )
                },
            ).apply {
                if (sslSocketFactory != null && trustManager != null) {
                    sslSocketFactory(sslSocketFactory, trustManager)
                }
            }.build()

    override fun close() {
        if (ownsHttpClient) {
            Either.catch { httpClient.dispatcher.cancelAll() }.fold(ifLeft = {}, ifRight = {})
            Either.catch { httpClient.connectionPool.evictAll() }.fold(ifLeft = {}, ifRight = {})
            Either.catch { httpClient.dispatcher.executorService.shutdown() }.fold(ifLeft = {}, ifRight = {})
        }
    }

    override suspend fun testConnection(target: S3TargetSettings): Either<MiruError, S3ConnectionTestResult> =
        either {
            val startNanos = nanoClock()
            val safetyErr = validateEndpointBeforeRequest(target).leftOrNull()
            if (safetyErr != null) {
                if (safetyErr is MiruError.UpstreamUnavailable) {
                    return@either failureTestResult(startNanos, safetyErr, target)
                }
                return@either S3ConnectionTestResult(
                    ok = false,
                    latencyMs = elapsedMs(startNanos),
                    message = safetyErr.message,
                    hint = "Verify the S3 endpoint URL and ensure it does not point to a blocked loopback or metadata address.",
                )
            }

            val headResp =
                sendBytesRequest(
                    target = target,
                    method = "HEAD",
                    objectKey = null,
                    queryParams = emptyList(),
                    body = null,
                    contentType = null,
                    timeout = metadataTimeout,
                ).fold(
                    ifLeft = { err -> return@either failureTestResult(startNanos, err, target) },
                    ifRight = { it },
                )
            if (headResp.statusCode !in HTTP_OK until HTTP_MULTIPLE_CHOICES) {
                return@either httpStatusTestResult(startNanos, headResp, target, operation = "HeadBucket")
            }

            val listParams =
                buildList {
                    add("list-type" to "2")
                    add("max-keys" to "1")
                    if (target.prefix.isNotEmpty()) {
                        add("prefix" to target.prefix)
                    }
                }
            val listResp =
                sendBytesRequest(
                    target = target,
                    method = "GET",
                    objectKey = null,
                    queryParams = listParams,
                    body = null,
                    contentType = null,
                    timeout = metadataTimeout,
                ).fold(
                    ifLeft = { err -> return@either failureTestResult(startNanos, err, target) },
                    ifRight = { it },
                )
            if (listResp.statusCode !in HTTP_OK until HTTP_MULTIPLE_CHOICES) {
                return@either httpStatusTestResult(startNanos, listResp, target, operation = "ListObjectsV2")
            }

            S3ConnectionTestResult(
                ok = true,
                latencyMs = elapsedMs(startNanos),
                message = "Connected to bucket '${target.bucket}' (${target.region})",
                hint = null,
            )
        }

    override suspend fun uploadFile(
        target: S3TargetSettings,
        key: String,
        filePath: Path,
        contentType: String,
        sha256Hex: String,
    ): Either<MiruError, Unit> =
        either {
            validateEndpointBeforeRequest(target).bind()
            val fileSize =
                Either
                    .catch { Files.size(filePath) }
                    .mapLeft { ex -> MiruError.InternalError("Failed to stat backup file before S3 upload: ${ex.message}", cause = ex) }
                    .bind()
            if (fileSize > multipartThresholdBytes) {
                uploadFileMultipart(target, key, filePath, contentType).bind()
            } else {
                uploadFileSinglePart(target, key, filePath, contentType, sha256Hex).bind()
            }
        }

    override suspend fun uploadBytes(
        target: S3TargetSettings,
        key: String,
        bytes: ByteArray,
        contentType: String,
    ): Either<MiruError, Unit> =
        either {
            validateEndpointBeforeRequest(target).bind()
            val resp =
                sendBytesRequest(
                    target = target,
                    method = "PUT",
                    objectKey = key,
                    queryParams = emptyList(),
                    body = bytes,
                    contentType = contentType,
                    timeout = metadataTimeout,
                ).bind()
            ensureSuccessStatus(resp, "PutObject", key).bind()
        }

    override suspend fun downloadBytes(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, ByteArray?> =
        either {
            validateEndpointBeforeRequest(target).bind()
            val resp =
                sendBytesRequest(
                    target = target,
                    method = "GET",
                    objectKey = key,
                    queryParams = emptyList(),
                    body = null,
                    contentType = null,
                    timeout = metadataTimeout,
                ).bind()
            if (resp.statusCode == HTTP_NOT_FOUND) {
                return@either null
            }
            ensureSuccessStatus(resp, "GetObject", key).bind()
            resp.body
        }

    override suspend fun listBackups(target: S3TargetSettings): Either<MiruError, List<S3BackupObject>> =
        either {
            validateEndpointBeforeRequest(target).bind()
            val results = mutableListOf<S3BackupObject>()
            var continuationToken: String? = null
            var pages = 0

            while (pages < MAX_LIST_PAGES) {
                currentCoroutineContext().ensureActive()
                val params =
                    buildList {
                        add("list-type" to "2")
                        if (target.prefix.isNotEmpty()) {
                            add("prefix" to target.prefix)
                        }
                        if (!continuationToken.isNullOrEmpty()) {
                            add("continuation-token" to continuationToken)
                        }
                    }
                val resp =
                    sendBytesRequest(
                        target = target,
                        method = "GET",
                        objectKey = null,
                        queryParams = params,
                        body = null,
                        contentType = null,
                        timeout = metadataTimeout,
                    ).bind()
                ensureSuccessStatus(resp, "ListObjectsV2", target.prefix).bind()

                val page = parseListObjectsResponse(resp.body, target.prefix).bind()
                results += page.objects
                if (!page.isTruncated || page.nextContinuationToken.isNullOrEmpty()) {
                    break
                }
                continuationToken = page.nextContinuationToken
                pages++
            }
            results.sortedWith(compareByDescending<S3BackupObject> { it.lastModifiedMs }.thenByDescending { it.key })
        }

    override suspend fun headBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3BackupObject?> =
        either {
            validateEndpointBeforeRequest(target).bind()
            val filename = extractMiruBackupFilenameForHead(key, target.prefix) ?: return@either null
            val resp =
                sendBytesRequest(
                    target = target,
                    method = "HEAD",
                    objectKey = key,
                    queryParams = emptyList(),
                    body = null,
                    contentType = null,
                    timeout = metadataTimeout,
                ).bind()
            if (resp.statusCode == HTTP_NOT_FOUND) {
                return@either null
            }
            ensureSuccessStatus(resp, "HeadObject", key).bind()
            val sizeBytes = resp.firstHeader("content-length")?.trim()?.toLongOrNull() ?: 0L
            val lastModifiedMs =
                resp
                    .firstHeader("last-modified")
                    ?.trim()
                    ?.let { raw ->
                        Either
                            .catch { ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
                            .getOrNull()
                    } ?: 0L
            val etag = resp.firstHeader("etag")?.trim()?.trim('"')
            S3BackupObject(
                key = key,
                filename = filename,
                sizeBytes = sizeBytes,
                lastModifiedMs = lastModifiedMs,
                etag = etag,
                encrypted = filename.endsWith(".db.gz.enc"),
            )
        }

    override suspend fun openDownloadStream(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, S3DownloadStream> =
        either {
            validateEndpointBeforeRequest(target).bind()
            val req =
                buildSignedRequest(
                    target = target,
                    method = "GET",
                    objectKey = key,
                    queryParams = emptyList(),
                    payloadSha256 = S3SigV4Signer.EMPTY_PAYLOAD_SHA256,
                    requestBody = null,
                    contentType = null,
                ).bind()

            val response =
                executeCall(req, transferTimeout)
                    .mapLeft { ex -> mapTransportError("GetObject", ex) }
                    .bind()

            val status = response.code
            if (status == HTTP_NOT_FOUND) {
                Either.catch { response.close() }.fold(ifLeft = {}, ifRight = {})
                raise(MiruError.NotFound(resource = "S3Backup", id = key))
            }
            if (status !in HTTP_OK until HTTP_MULTIPLE_CHOICES) {
                val errBody = response.use { readBoundedErrorBody(it.body.byteStream()) }
                raise(mapS3HttpError("GetObject", key, status, errBody))
            }
            val sizeBytes = response.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }
            val contentType =
                response.header("Content-Type")
                    ?: if (key.endsWith(".enc")) "application/octet-stream" else "application/gzip"
            val etag = response.header("ETag")?.trim('"')
            S3DownloadStream(
                sizeBytes = sizeBytes,
                contentType = contentType,
                etag = etag,
                stream = ResponseClosingInputStream(response),
            )
        }

    override suspend fun deleteBackup(
        target: S3TargetSettings,
        key: String,
    ): Either<MiruError, Unit> =
        either {
            validateEndpointBeforeRequest(target).bind()
            val resp =
                sendBytesRequest(
                    target = target,
                    method = "DELETE",
                    objectKey = key,
                    queryParams = emptyList(),
                    body = null,
                    contentType = null,
                    timeout = metadataTimeout,
                ).bind()
            if (resp.statusCode != HTTP_NOT_FOUND && resp.statusCode != HTTP_NO_CONTENT) {
                ensureSuccessStatus(resp, "DeleteObject", key).bind()
            }

            // Best-effort cleanup of paired .meta.json sidecar object
            val sidecarKey = sidecarKeyForArchiveKey(key)
            if (sidecarKey != null) {
                sendBytesRequest(
                    target = target,
                    method = "DELETE",
                    objectKey = sidecarKey,
                    queryParams = emptyList(),
                    body = null,
                    contentType = null,
                    timeout = metadataTimeout,
                ).onLeft { err ->
                    logger.debug("Best-effort S3 sidecar delete failed for '{}': {}", sidecarKey, err.message)
                }
            }
        }

    private suspend fun uploadFileSinglePart(
        target: S3TargetSettings,
        key: String,
        filePath: Path,
        contentType: String,
        sha256Hex: String,
    ): Either<MiruError, Unit> =
        either {
            val fileSize =
                Either
                    .catch { Files.size(filePath) }
                    .mapLeft { ex -> MiruError.InternalError("Failed to stat backup file before S3 upload: ${ex.message}", cause = ex) }
                    .bind()
            val payloadHash = sha256Hex.takeIf { it.length == SHA256_HEX_LENGTH } ?: S3SigV4Signer.UNSIGNED_PAYLOAD
            val streamingBody = streamingFileRequestBody(filePath, fileSize, contentType)
            val req =
                buildSignedRequest(
                    target = target,
                    method = "PUT",
                    objectKey = key,
                    queryParams = emptyList(),
                    payloadSha256 = payloadHash,
                    requestBody = streamingBody,
                    contentType = contentType,
                ).bind()

            val rawResponse =
                executeCall(req, transferTimeout)
                    .mapLeft { ex -> mapTransportError("PutObject", ex) }
                    .bind()
                    .use { response ->
                        RawHttpResponse(
                            statusCode = response.code,
                            body = response.body.bytes(),
                            headers = response.headers.toMultimap(),
                        )
                    }

            ensureSuccessStatus(rawResponse, "PutObject", key).bind()
        }

    private fun streamingFileRequestBody(
        filePath: Path,
        fileSize: Long,
        contentType: String,
    ): RequestBody {
        val mediaType = contentType.toMediaTypeOrNull()
        return object : RequestBody() {
            override fun contentType(): MediaType? = mediaType

            override fun contentLength(): Long = fileSize

            override fun writeTo(sink: BufferedSink) {
                Files.newInputStream(filePath, StandardOpenOption.READ).source().use { source ->
                    sink.writeAll(source)
                }
            }
        }
    }

    private suspend fun uploadFileMultipart(
        target: S3TargetSettings,
        key: String,
        filePath: Path,
        contentType: String,
    ): Either<MiruError, Unit> =
        either {
            val initResp =
                sendBytesRequest(
                    target = target,
                    method = "POST",
                    objectKey = key,
                    queryParams = listOf("uploads" to ""),
                    body = ByteArray(0),
                    contentType = contentType,
                    timeout = metadataTimeout,
                ).bind()
            ensureSuccessStatus(initResp, "CreateMultipartUpload", key).bind()
            val uploadId = parseUploadId(initResp.body).bind()

            var completed = false
            try {
                val uploadedParts = mutableListOf<Pair<Int, String>>()
                val partBuffer = ByteArray(multipartPartSizeBytes)

                withContext(Dispatchers.IO) {
                    Files.newInputStream(filePath, StandardOpenOption.READ).use { rawIn ->
                        BufferedInputStream(rawIn).use { input ->
                            var partNumber = 1
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val readLen = readFullyUpTo(input, partBuffer)
                                if (readLen <= 0) break
                                val partBytes =
                                    if (readLen == partBuffer.size) partBuffer else partBuffer.copyOf(readLen)
                                val partResp =
                                    sendBytesRequest(
                                        target = target,
                                        method = "PUT",
                                        objectKey = key,
                                        queryParams =
                                            listOf(
                                                "partNumber" to partNumber.toString(),
                                                "uploadId" to uploadId,
                                            ),
                                        body = partBytes,
                                        contentType = "application/octet-stream",
                                        timeout = transferTimeout,
                                    ).bind()
                                ensureSuccessStatus(partResp, "UploadPart", "$key#$partNumber").bind()
                                val etag =
                                    partResp.firstHeader("etag")?.trim()
                                        ?: raise(
                                            MiruError.UpstreamUnavailable(
                                                provider = "s3",
                                                message = "S3 UploadPart response missing ETag header for part $partNumber",
                                            ),
                                        )
                                uploadedParts += partNumber to etag
                                partNumber++
                            }
                        }
                    }
                }

                ensure(uploadedParts.isNotEmpty()) {
                    MiruError.InternalError("Multipart upload produced zero parts for $key")
                }

                val completeXml =
                    buildString {
                        append("<CompleteMultipartUpload>")
                        for ((partNum, etag) in uploadedParts) {
                            append("<Part><PartNumber>")
                            append(partNum)
                            append("</PartNumber><ETag>")
                            append(escapeXml(etag))
                            append("</ETag></Part>")
                        }
                        append("</CompleteMultipartUpload>")
                    }.toByteArray(StandardCharsets.UTF_8)

                val completeResp =
                    sendBytesRequest(
                        target = target,
                        method = "POST",
                        objectKey = key,
                        queryParams = listOf("uploadId" to uploadId),
                        body = completeXml,
                        contentType = "application/xml",
                        timeout = metadataTimeout,
                    ).bind()
                ensureSuccessStatus(completeResp, "CompleteMultipartUpload", key).bind()
                completed = true
            } finally {
                if (!completed) {
                    withContext(NonCancellable) {
                        abortMultipartUploadBestEffort(target, key, uploadId)
                    }
                }
            }
        }

    private suspend fun abortMultipartUploadBestEffort(
        target: S3TargetSettings,
        key: String,
        uploadId: String,
    ) {
        sendBytesRequest(
            target = target,
            method = "DELETE",
            objectKey = key,
            queryParams = listOf("uploadId" to uploadId),
            body = null,
            contentType = null,
            timeout = metadataTimeout,
        ).onLeft { err ->
            logger.warn("Failed to abort incomplete S3 multipart upload '{}' for '{}': {}", uploadId, key, err.message)
        }
    }

    private suspend fun executeCall(
        request: Request,
        timeout: Duration,
    ): Either<Throwable, Response> =
        Either.catch {
            val callClient =
                httpClient
                    .newBuilder()
                    .callTimeout(timeout.toMillis().coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                    .readTimeout(timeout.toMillis().coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                    .writeTimeout(timeout.toMillis().coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                    .build()
            val call = callClient.newCall(request)
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    Either.catch { call.cancel() }.fold(ifLeft = {}, ifRight = {})
                }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(e)
                            }
                        }

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            if (!continuation.isActive) {
                                Either.catch { response.close() }.fold(ifLeft = {}, ifRight = {})
                                return
                            }
                            continuation.resume(response) { _, value, _ ->
                                Either.catch { value.close() }.fold(ifLeft = {}, ifRight = {})
                            }
                        }
                    },
                )
            }
        }

    private suspend fun sendBytesRequest(
        target: S3TargetSettings,
        method: String,
        objectKey: String?,
        queryParams: List<Pair<String, String>>,
        body: ByteArray?,
        contentType: String?,
        timeout: Duration,
    ): Either<MiruError, RawHttpResponse> =
        either {
            val upperMethod = method.uppercase()
            val payloadSha256 =
                if (body == null || body.isEmpty()) {
                    S3SigV4Signer.EMPTY_PAYLOAD_SHA256
                } else {
                    S3SigV4Signer.sha256Hex(body)
                }
            val needsRequestBody = upperMethod == "PUT" || upperMethod == "POST"
            val mediaType = contentType?.takeIf { it.isNotBlank() }?.toMediaTypeOrNull()
            val requestBody =
                when {
                    body != null && body.isNotEmpty() -> body.toRequestBody(mediaType)
                    needsRequestBody -> EMPTY_BYTES.toRequestBody(mediaType)
                    else -> null
                }
            val req =
                buildSignedRequest(
                    target = target,
                    method = upperMethod,
                    objectKey = objectKey,
                    queryParams = queryParams,
                    payloadSha256 = payloadSha256,
                    requestBody = requestBody,
                    contentType = contentType,
                ).bind()

            executeCall(req, timeout)
                .mapLeft { ex -> mapTransportError(method, ex) }
                .bind()
                .use { response ->
                    RawHttpResponse(
                        statusCode = response.code,
                        body = response.body.bytes(),
                        headers = response.headers.toMultimap(),
                    )
                }
        }

    private fun buildSignedRequest(
        target: S3TargetSettings,
        method: String,
        objectKey: String?,
        queryParams: List<Pair<String, String>>,
        payloadSha256: String,
        requestBody: RequestBody?,
        contentType: String?,
    ): Either<MiruError, Request> =
        either {
            val endpointUri =
                Either
                    .catch { URI(target.endpoint.trimEnd('/')) }
                    .mapLeft { ex ->
                        MiruError.ValidationError("Invalid S3 endpoint URL: ${ex.message}")
                    }.bind()
            val scheme =
                endpointUri.scheme?.lowercase()
                    ?: raise(MiruError.ValidationError("S3 endpoint URL missing scheme"))
            val endpointHost =
                endpointUri.host?.takeIf { it.isNotBlank() }
                    ?: raise(MiruError.ValidationError("S3 endpoint URL missing host"))
            if (!target.forcePathStyle && S3EndpointUrlSafety.isIpLiteralHost(endpointHost)) {
                raise(
                    MiruError.ValidationError(
                        message = "Path-style access is required when the S3 endpoint uses an IP address",
                        fieldErrors = mapOf("forcePathStyle" to "must be enabled for IP address endpoints"),
                    ),
                )
            }
            val port = endpointUri.port
            val isDefaultPort =
                port == -1 ||
                    (scheme == "http" && port == HTTP_DEFAULT_PORT) ||
                    (scheme == "https" && port == HTTPS_DEFAULT_PORT)

            val requestHost = if (target.forcePathStyle) endpointHost else "${target.bucket}.$endpointHost"
            val hostHeader = if (isDefaultPort) requestHost else "$requestHost:$port"
            val basePath = endpointUri.rawPath.orEmpty().trimEnd('/')
            val keySegment = objectKey?.trimStart('/')?.takeIf { it.isNotEmpty() }
            val rawPath =
                if (target.forcePathStyle) {
                    if (keySegment != null) "$basePath/${target.bucket}/$keySegment" else "$basePath/${target.bucket}"
                } else {
                    if (keySegment != null) "$basePath/$keySegment" else basePath.ifEmpty { "/" }
                }

            val canonicalPath = S3SigV4Signer.encodeCanonicalPath(rawPath)
            val canonicalQuery = S3SigV4Signer.encodeCanonicalQuery(queryParams)
            val fullUriStr =
                buildString {
                    append(scheme).append("://").append(hostHeader).append(canonicalPath)
                    if (canonicalQuery.isNotEmpty()) {
                        append('?').append(canonicalQuery)
                    }
                }
            val requestUri =
                Either
                    .catch { URI(fullUriStr) }
                    .mapLeft { ex -> MiruError.ValidationError("Failed to build S3 request URI: ${ex.message}") }
                    .bind()
            if (requestUri.host.isNullOrBlank()) {
                raise(MiruError.ValidationError("Failed to build S3 request URI: invalid host '$requestHost'"))
            }

            val headersToSign = linkedMapOf("host" to hostHeader)
            if (!contentType.isNullOrBlank()) {
                headersToSign["content-type"] = contentType
            }

            val signed =
                S3SigV4Signer.sign(
                    method = method,
                    canonicalPath = rawPath,
                    queryParams = queryParams,
                    headers = headersToSign,
                    payloadSha256 = payloadSha256,
                    accessKeyId = target.accessKeyId,
                    secretAccessKey = target.secretAccessKey,
                    region = target.region,
                    timestamp = clock(),
                )

            Either
                .catch {
                    val builder =
                        Request
                            .Builder()
                            .url(fullUriStr)
                            // Prevent OkHttp BridgeInterceptor from injecting Accept-Encoding: gzip or
                            // transparently decompressing .db.gz / .db.gz.enc archives.
                            .header("Accept-Encoding", "identity")
                            .header("Authorization", signed.authorization)
                            .header("x-amz-date", signed.amzDate)
                            .header("x-amz-content-sha256", signed.contentSha256)
                    if (!contentType.isNullOrBlank()) {
                        builder.header("Content-Type", contentType)
                    }
                    builder.method(method.uppercase(), requestBody).build()
                }.mapLeft { ex -> MiruError.ValidationError("Failed to build S3 HTTP request: ${ex.message}") }
                .bind()
        }

    private fun validateEndpointBeforeRequest(target: S3TargetSettings): Either<MiruError, Unit> =
        if (allowLoopbackForTests) {
            Either.Right(Unit)
        } else {
            S3EndpointUrlSafety
                .resolveAndValidateRequestHost(
                    endpoint = target.endpoint,
                    bucket = target.bucket,
                    forcePathStyle = target.forcePathStyle,
                    dnsResolver = dnsResolver,
                ).map { }
        }

    private fun parseListObjectsResponse(
        xmlBytes: ByteArray,
        prefix: String,
    ): Either<MiruError, ListObjectsPage> =
        either {
            val doc = parseXmlSecure(xmlBytes).bind()
            val root = doc.documentElement
            val isTruncated = firstChildText(root, "IsTruncated").equals("true", ignoreCase = true)
            val nextToken = firstChildText(root, "NextContinuationToken")?.takeIf { it.isNotBlank() }

            val objects = mutableListOf<S3BackupObject>()
            val contentNodes = root.getElementsByTagName("Contents")
            for (i in 0 until contentNodes.length) {
                val elem = contentNodes.item(i) as? Element ?: continue
                val key = firstChildText(elem, "Key") ?: continue
                val filename = extractMiruBackupFilename(key, prefix) ?: continue
                val sizeBytes = firstChildText(elem, "Size")?.toLongOrNull() ?: 0L
                val lastModifiedMs =
                    firstChildText(elem, "LastModified")
                        ?.let { raw -> Either.catch { Instant.parse(raw).toEpochMilli() }.getOrNull() }
                        ?: 0L
                val etag = firstChildText(elem, "ETag")?.trim('"')
                objects +=
                    S3BackupObject(
                        key = key,
                        filename = filename,
                        sizeBytes = sizeBytes,
                        lastModifiedMs = lastModifiedMs,
                        etag = etag,
                        encrypted = filename.endsWith(".db.gz.enc"),
                    )
            }
            ListObjectsPage(
                objects = objects,
                isTruncated = isTruncated,
                nextContinuationToken = nextToken,
            )
        }

    private fun parseUploadId(xmlBytes: ByteArray): Either<MiruError, String> =
        either {
            val doc = parseXmlSecure(xmlBytes).bind()
            firstChildText(doc.documentElement, "UploadId")?.takeIf { it.isNotBlank() }
                ?: raise(MiruError.UpstreamUnavailable(provider = "s3", message = "S3 CreateMultipartUpload response missing UploadId"))
        }

    private fun parseXmlSecure(xmlBytes: ByteArray): Either<MiruError, Document> =
        Either
            .catch {
                val factory = DocumentBuilderFactory.newInstance()
                factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                factory.isXIncludeAware = false
                factory.isExpandEntityReferences = false
                factory.isNamespaceAware = false
                factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
            }.mapLeft { ex ->
                val sanitized = UrlRedactor.sanitizeErrorMessage(ex.message ?: ex.javaClass.simpleName, fallback = "Unknown S3 error")
                MiruError.UpstreamUnavailable(
                    provider = "s3",
                    message = "Failed to parse S3 XML response: $sanitized",
                    cause = ex,
                )
            }

    private fun parseS3ErrorCodeAndMessage(body: ByteArray): Pair<String?, String?> {
        if (body.isEmpty()) return null to null
        val doc = parseXmlSecure(body).getOrNull() ?: return null to null
        val root = doc.documentElement ?: return null to null
        return firstChildText(root, "Code") to firstChildText(root, "Message")
    }

    private fun ensureSuccessStatus(
        resp: RawHttpResponse,
        operation: String,
        key: String,
    ): Either<MiruError, Unit> =
        either {
            if (resp.statusCode !in HTTP_OK until HTTP_MULTIPLE_CHOICES) {
                raise(mapS3HttpError(operation, key, resp.statusCode, resp.body))
            }
        }

    private fun mapS3HttpError(
        operation: String,
        key: String,
        status: Int,
        body: ByteArray,
    ): MiruError {
        val (code, xmlMsg) = parseS3ErrorCodeAndMessage(body)
        val detail =
            listOfNotNull(code, xmlMsg)
                .joinToString(": ")
                .ifBlank { "HTTP $status" }
                .let { UrlRedactor.sanitizeErrorMessage(it, fallback = "HTTP $status") }
        val reason =
            when {
                status == HTTP_TOO_MANY_REQUESTS -> UpstreamFailureReason.RATE_LIMITED
                status >= HTTP_INTERNAL_SERVER_ERROR -> UpstreamFailureReason.SERVER_ERROR
                status in HTTP_BAD_REQUEST until HTTP_INTERNAL_SERVER_ERROR -> UpstreamFailureReason.CLIENT_ERROR
                else -> UpstreamFailureReason.UNSPECIFIED
            }
        return MiruError.UpstreamUnavailable(
            provider = "s3",
            message = "S3 $operation failed for '$key' (HTTP $status - $detail)",
            reason = reason,
            httpStatusCode = status,
        )
    }

    private fun mapTransportError(
        operation: String,
        ex: Throwable,
    ): MiruError {
        if (ex is BlockedOutboundHostException) {
            return ex.error
        }
        return MiruError.UpstreamUnavailable(
            provider = "s3",
            message =
                "S3 $operation request failed: " +
                    UrlRedactor.sanitizeErrorMessage(ex.message ?: ex.javaClass.simpleName, fallback = "Unknown S3 error"),
            cause = ex,
            reason =
                if (ex is SocketTimeoutException || ex is java.io.InterruptedIOException) {
                    UpstreamFailureReason.TIMEOUT
                } else {
                    UpstreamFailureReason.NETWORK_ERROR
                },
        )
    }

    private fun failureTestResult(
        startNanos: Long,
        err: MiruError,
        target: S3TargetSettings,
    ): S3ConnectionTestResult {
        val cause = (err as? MiruError.UpstreamUnavailable)?.cause
        val hint =
            when {
                err is MiruError.ValidationError ->
                    "Enable Force Path-Style for IP-based endpoints or verify the S3 endpoint URL and bucket settings."

                cause is UnknownHostException && !target.forcePathStyle ->
                    "DNS lookup failed for '${target.bucket}.${URI(target.endpoint).host}'. " +
                        "If using MinIO, Garage, or Ceph RGW, enable Force Path-Style."

                cause is UnknownHostException ->
                    "DNS lookup failed. Verify the endpoint hostname is reachable from the Miru host/cluster."

                cause is SSLException ->
                    "TLS handshake failed. Verify the endpoint certificate chain or scheme (https vs http)."

                else ->
                    "Check network connectivity, firewall/NetworkPolicy egress rules, and endpoint URL."
            }
        return S3ConnectionTestResult(
            ok = false,
            latencyMs = elapsedMs(startNanos),
            message = err.message,
            hint = hint,
        )
    }

    private fun httpStatusTestResult(
        startNanos: Long,
        resp: RawHttpResponse,
        target: S3TargetSettings,
        operation: String,
    ): S3ConnectionTestResult {
        val (code, xmlMsg) = parseS3ErrorCodeAndMessage(resp.body)
        val detail = listOfNotNull(code, xmlMsg).joinToString(": ").ifBlank { "HTTP ${resp.statusCode}" }
        val hint =
            when {
                code.equals("RequestTimeTooSkewed", ignoreCase = true) ->
                    "System clock skew detected by S3. Synchronize the host clock with NTP."

                resp.statusCode == HTTP_FORBIDDEN || code.equals("SignatureDoesNotMatch", ignoreCase = true) ->
                    "Access denied or signature mismatch. Verify Access Key ID, Secret Access Key, " +
                        "region ('${target.region}'), and bucket IAM permissions " +
                        "(s3:ListBucket, s3:GetObject, s3:PutObject, s3:DeleteObject)."

                resp.statusCode == HTTP_NOT_FOUND || code.equals("NoSuchBucket", ignoreCase = true) ->
                    "Bucket '${target.bucket}' was not found. Confirm bucket name, region, and whether Force Path-Style should be toggled."

                resp.statusCode in HTTP_MULTIPLE_CHOICES until HTTP_BAD_REQUEST ->
                    "S3 returned a redirect (HTTP ${resp.statusCode}). Check the endpoint region or set the exact regional endpoint URL."

                else ->
                    "Verify endpoint URL, region, bucket permissions, and path-style setting."
            }
        val sanitizedDetail = UrlRedactor.sanitizeErrorMessage(detail, fallback = "HTTP ${resp.statusCode}")
        return S3ConnectionTestResult(
            ok = false,
            latencyMs = elapsedMs(startNanos),
            message = "S3 $operation failed (HTTP ${resp.statusCode}: $sanitizedDetail)",
            hint = hint,
        )
    }

    private fun elapsedMs(startNanos: Long): Long = ((nanoClock() - startNanos).coerceAtLeast(0L)) / NANOS_PER_MILLI

    private fun readBoundedErrorBody(stream: InputStream): ByteArray =
        Either
            .catch {
                stream.use { it.readNBytes(MAX_ERROR_BODY_BYTES) }
            }.getOrNull() ?: ByteArray(0)

    private fun readFullyUpTo(
        input: BufferedInputStream,
        buffer: ByteArray,
    ): Int {
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    private fun firstChildText(
        parent: Element,
        tagName: String,
    ): String? {
        val nodes = parent.getElementsByTagName(tagName)
        if (nodes.length == 0) return null
        return nodes.item(0)?.textContent?.trim()
    }

    private data class RawHttpResponse(
        val statusCode: Int,
        val body: ByteArray,
        val headers: Map<String, List<String>>,
    ) {
        fun firstHeader(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
    }

    private data class ListObjectsPage(
        val objects: List<S3BackupObject>,
        val isTruncated: Boolean,
        val nextContinuationToken: String?,
    )

    companion object {
        fun extractMiruBackupFilename(
            key: String,
            prefix: String,
        ): String? {
            if (prefix.isNotEmpty() && !key.startsWith(prefix)) return null
            val relative = if (prefix.isNotEmpty()) key.removePrefix(prefix) else key
            if ('/' in relative) return null
            return relative.takeIf { !it.contains("..") && MIRU_S3_ARCHIVE_FILENAME_REGEX.matches(it) }
        }

        fun extractMiruBackupFilenameForHead(
            key: String,
            prefix: String,
        ): String? {
            if (key.isEmpty() || key.startsWith('/') || key.endsWith('/')) return null
            if (prefix.isNotEmpty() && !key.startsWith(prefix)) return null
            if (key.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
            val filename = key.substringAfterLast('/')
            return filename.takeIf { !it.contains("..") && MIRU_S3_ARCHIVE_FILENAME_REGEX.matches(it) }
        }

        fun sidecarKeyForArchiveKey(key: String): String? =
            when {
                key.endsWith(".db.gz.enc") -> key.removeSuffix(".db.gz.enc") + ".meta.json"
                key.endsWith(".db.gz") -> key.removeSuffix(".db.gz") + ".meta.json"
                else -> null
            }

        private fun escapeXml(raw: String): String =
            raw
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
    }
}
