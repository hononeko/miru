package app.hononeko.miru.backup.client

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.domain.BlockedOutboundHostException
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.flatMap
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.internal.tls.OkHostnameVerifier
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 15L
private const val DEFAULT_POOL_MAX_IDLE_CONNECTIONS = 8
private const val DEFAULT_POOL_KEEP_ALIVE_MINUTES = 5L
private const val MAX_ERROR_BODY_BYTES = 8 * 1024
private const val RESPONSE_BUFFER_BYTES = 16 * 1024

/**
 * Fallback hardened [OkHttpClient] builder used when [JdkHttpS3BackupClient] is constructed
 * directly without an injected client (production wiring in `ServiceFactories.createS3BackupClient`
 * injects `HardenedHttpClientFactory.createOkHttpClient`; `backup..` stays isolated from `adapter..`
 * per `ArchitectureBoundaryTest`).
 */
internal fun buildDefaultS3OkHttpClient(
    ipPolicy: OutboundIpPolicy,
    dnsResolver: DnsResolver,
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

internal fun readBoundedS3ErrorBody(stream: InputStream): ByteArray =
    Either
        .catch {
            stream.use { it.readNBytes(MAX_ERROR_BODY_BYTES) }
        }.getOrNull() ?: ByteArray(0)

internal fun readBoundedS3ResponseBody(
    stream: InputStream,
    maxBytes: Int,
    operation: String,
    mapError: (String, Throwable) -> MiruError,
): Either<MiruError, ByteArray> =
    Either
        .catch {
            stream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(minOf(maxBytes, RESPONSE_BUFFER_BYTES))
                var total = 0
                while (true) {
                    val remaining = maxBytes - total
                    val toRead = if (remaining > 0) minOf(buffer.size, remaining) else 1
                    val read = input.read(buffer, 0, toRead)
                    if (read < 0) break
                    if (total + read > maxBytes) {
                        return@catch null
                    }
                    out.write(buffer, 0, read)
                    total += read
                }
                out.toByteArray()
            }
        }.mapLeft { ex -> mapError(operation, ex) }
        .flatMap { bytes ->
            if (bytes == null) {
                Either.Left(
                    MiruError.UpstreamUnavailable(
                        provider = "s3",
                        message = "S3 $operation response exceeded maximum allowed size of $maxBytes bytes",
                        reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                    ),
                )
            } else {
                Either.Right(bytes)
            }
        }
