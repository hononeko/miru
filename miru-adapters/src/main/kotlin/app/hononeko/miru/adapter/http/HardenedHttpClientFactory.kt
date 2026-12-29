package app.hononeko.miru.adapter.http

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.BlockedOutboundHostException
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.internal.tls.OkHostnameVerifier
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.security.KeyStore
import java.util.EnumMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resumeWithException

const val DEFAULT_SHARED_CONNECT_TIMEOUT_MS = 10_000L
const val DEFAULT_SHARED_READ_TIMEOUT_MS = 10_000L
const val DEFAULT_SHARED_WRITE_TIMEOUT_MS = 10_000L
private const val DEFAULT_POOL_MAX_IDLE_CONNECTIONS = 16
private const val DEFAULT_POOL_KEEP_ALIVE_MINUTES = 5L

/**
 * OkHttp [Dns] adapter that resolves and validates every TCP connect target through
 * [OutboundUrlSafety.resolveAndValidateHost], returning IPv4 addresses first while preserving
 * multi-IP fallback across all validated addresses.
 */
data class PolicyValidatedDns(
    val policy: OutboundIpPolicy,
    val targetLabel: String = "Outbound target",
    val fieldName: String = "url",
    val provider: String = "http",
    val dnsResolver: DnsResolver = SystemDnsResolver,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        OutboundUrlSafety
            .resolveAndValidateHost(
                host = hostname,
                policy = policy,
                targetLabel = targetLabel,
                fieldName = fieldName,
                provider = provider,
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
}

/**
 * OkHttp [Dns] adapter that pins a single request strictly to pre-resolved [pinnedAddresses] for
 * [expectedHost] while still enforcing [policy] at TCP connect time.
 *
 * Structural equality on `(normalizedExpectedHost, pinnedAddresses, policy)` lets OkHttp reuse
 * warm keep-alive or HTTP/2 connections strictly when the host, policy, and validated IP list match,
 * while forcing a fresh TCP connect if DNS rebinds to a different address.
 */
class PinnedHostDns(
    expectedHost: String,
    pinnedAddresses: List<InetAddress>,
    val policy: OutboundIpPolicy,
    private val targetLabel: String = "Outbound target",
    private val fieldName: String = "url",
    private val provider: String = "http",
) : Dns {
    val normalizedExpectedHost: String = OutboundUrlSafety.normalizeHost(expectedHost)
    val pinnedAddresses: List<InetAddress> =
        pinnedAddresses.partition { it is Inet4Address }.let { (ipv4, other) -> ipv4 + other }

    override fun lookup(hostname: String): List<InetAddress> {
        val normalizedRequestHost = OutboundUrlSafety.normalizeHost(hostname)
        if (normalizedRequestHost != normalizedExpectedHost) {
            throw BlockedOutboundHostException(
                MiruError.ValidationError(
                    message = "$targetLabel host '$hostname' does not match pinned host '$normalizedExpectedHost'",
                    fieldErrors = mapOf(fieldName to "unexpected host '$hostname'"),
                ),
            )
        }
        if (pinnedAddresses.isEmpty()) {
            throw BlockedOutboundHostException(
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "No resolved addresses available for $targetLabel host '$hostname'",
                ),
            )
        }
        if (!pinnedAddresses.all { OutboundUrlSafety.isAllowedAddress(it, policy) }) {
            throw BlockedOutboundHostException(
                MiruError.ValidationError(
                    message = "$targetLabel host '$hostname' resolved to a blocked IP range for policy $policy",
                    fieldErrors = mapOf(fieldName to "resolved to a blocked IP range"),
                ),
            )
        }
        return pinnedAddresses
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PinnedHostDns) return false
        return normalizedExpectedHost == other.normalizedExpectedHost &&
            pinnedAddresses == other.pinnedAddresses &&
            policy == other.policy
    }

    override fun hashCode(): Int {
        var result = normalizedExpectedHost.hashCode()
        result = 31 * result + pinnedAddresses.hashCode()
        result = 31 * result + policy.hashCode()
        return result
    }
}

/**
 * Suspends until this OkHttp [Call] completes and cancels the underlying socket immediately when
 * the caller's coroutine is cancelled. Guarantees any response arriving after cancellation is closed.
 */
suspend fun Call.awaitResponse(): Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            Either.catch { cancel() }.fold(ifLeft = {}, ifRight = {})
        }
        enqueue(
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

/** Cancels in-flight calls, evicts idle connections, and shuts down the client's dispatcher executor. */
fun closeOkHttpClient(client: OkHttpClient) {
    Either.catch { client.dispatcher.cancelAll() }.fold(ifLeft = {}, ifRight = {})
    Either.catch { client.connectionPool.evictAll() }.fold(ifLeft = {}, ifRight = {})
    Either.catch { client.dispatcher.executorService.shutdown() }.fold(ifLeft = {}, ifRight = {})
}

/** Returns the JVM default [X509TrustManager] used by OkHttp when configuring custom SSL contexts. */
fun defaultX509TrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
}

/**
 * Manages three lazily-initialized, completely isolated [OkHttpClient] instances (each owning a
 * distinct [ConnectionPool]) — one per [OutboundIpPolicy] — so connections opened under a relaxed
 * policy can never be reused or HTTP/2-coalesced by a stricter policy.
 */
class PolicyIsolatedHttpClientPools(
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
) : AutoCloseable {
    private val lock = Any()
    private val clients = EnumMap<OutboundIpPolicy, OkHttpClient>(OutboundIpPolicy::class.java)
    private var closed = false

    val isClosed: Boolean
        get() = synchronized(lock) { closed }

    fun isInitialized(policy: OutboundIpPolicy): Boolean = synchronized(lock) { clients.containsKey(policy) }

    fun clientFor(policy: OutboundIpPolicy): OkHttpClient =
        synchronized(lock) {
            check(!closed) { "PolicyIsolatedHttpClientPools has been closed" }
            clients.getOrPut(policy) {
                HardenedHttpClientFactory.createOkHttpClient(
                    policy = policy,
                    dnsResolver = dnsResolver,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = 0L,
                    writeTimeoutMs = 0L,
                )
            }
        }

    fun connectionPoolFor(policy: OutboundIpPolicy): ConnectionPool = clientFor(policy).connectionPool

    override fun close() {
        val toClose =
            synchronized(lock) {
                if (closed) return
                closed = true
                clients.values.toList().also { clients.clear() }
            }
        toClose.forEach(::closeOkHttpClient)
    }
}

/**
 * Wraps an owned [OkHttpClient] and Ktor's `OkHttp` engine so calling [close] always releases both
 * Ktor's coroutine resources and the underlying OkHttp [ConnectionPool] and [okhttp3.Dispatcher].
 */
internal class ManagedOkHttpKtorEngine(
    val okHttpClient: OkHttpClient,
    private val delegate: HttpClientEngine,
    private val ownsClient: Boolean,
) : HttpClientEngineBase("miru-okhttp") {
    override val config: HttpClientEngineConfig
        get() = delegate.config

    override val supportedCapabilities: Set<HttpClientEngineCapability<*>> =
        setOf(HttpTimeoutCapability, WebSocketCapability, SSECapability)

    @Volatile
    private var closed: Boolean = false

    val isClosed: Boolean
        get() = closed

    @InternalAPI
    override suspend fun execute(data: HttpRequestData): HttpResponseData = delegate.execute(data)

    override fun close() {
        if (closed) return
        closed = true
        val errors = mutableListOf<Throwable>()
        Either.catch { super.close() }.onLeft { errors += it }
        Either.catch { delegate.close() }.onLeft { errors += it }
        if (ownsClient) {
            Either.catch { closeOkHttpClient(okHttpClient) }.onLeft { errors += it }
        }
        if (errors.isNotEmpty()) {
            val primary = errors.first()
            errors.drop(1).forEach { primary.addSuppressed(it) }
            throw primary
        }
    }
}

/**
 * Single source of truth for hardened outbound OkHttp and Ktor `OkHttp` clients across Miru.
 *
 * Enforces:
 * - Custom [okhttp3.Dns] delegating every TCP connect to [OutboundUrlSafety.resolveAndValidateHost],
 * - Isolated [ConnectionPool] per [OutboundIpPolicy] (never sharing keep-alive or HTTP/2 sockets across policies),
 * - `followRedirects(false)` and `followSslRedirects(false)`,
 * - `Proxy.NO_PROXY`, `CookieJar.NO_COOKIES`, no HTTP response cache,
 * - RFC 6125 [OkHostnameVerifier], and
 * - Native HTTP/2 (TLS ALPN) + HTTP/1.1 cleartext (never emits deprecated `Upgrade: h2c` headers).
 */
object HardenedHttpClientFactory {
    @Suppress("LongParameterList")
    fun configureBuilder(
        builder: OkHttpClient.Builder,
        policy: OutboundIpPolicy,
        dnsResolver: DnsResolver = SystemDnsResolver,
        targetLabel: String = "Outbound target",
        fieldName: String = "url",
        provider: String = "http",
        connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Long = DEFAULT_SHARED_READ_TIMEOUT_MS,
        writeTimeoutMs: Long = DEFAULT_SHARED_WRITE_TIMEOUT_MS,
        callTimeoutMs: Long = 0L,
        connectionPool: ConnectionPool? = null,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
        extraInterceptor: Interceptor? = null,
    ): OkHttpClient.Builder {
        builder
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .hostnameVerifier(OkHostnameVerifier)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .connectTimeout(connectTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .writeTimeout(writeTimeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .connectionPool(
                connectionPool ?: ConnectionPool(
                    DEFAULT_POOL_MAX_IDLE_CONNECTIONS,
                    DEFAULT_POOL_KEEP_ALIVE_MINUTES,
                    TimeUnit.MINUTES,
                ),
            ).addInterceptor(literalIpPolicyInterceptor(policy, targetLabel, fieldName))
            .dns(
                PolicyValidatedDns(
                    policy = policy,
                    targetLabel = targetLabel,
                    fieldName = fieldName,
                    provider = provider,
                    dnsResolver = dnsResolver,
                ),
            )
        if (sslSocketFactory != null) {
            builder.sslSocketFactory(sslSocketFactory, trustManager ?: defaultX509TrustManager())
        }
        if (extraInterceptor != null) {
            builder.addInterceptor(extraInterceptor)
        }
        return builder
    }

    /**
     * OkHttp skips [Dns.lookup] for literal IPv4/IPv6 hosts (`127.0.0.1`, `::1`, `169.254.169.254`,
     * `::ffff:169.254.169.254`), so this interceptor enforces [policy] and blocked-hostname rules
     * before any socket connect even for literal-IP URLs.
     */
    private fun literalIpPolicyInterceptor(
        policy: OutboundIpPolicy,
        targetLabel: String,
        fieldName: String,
    ): Interceptor =
        Interceptor { chain ->
            val host = chain.request().url.host
            if (OutboundUrlSafety.isBlockedHostname(host, policy)) {
                throw BlockedOutboundHostException(
                    MiruError.ValidationError(
                        message = "$targetLabel host '$host' is blocked for SSRF protection",
                        fieldErrors = mapOf(fieldName to "host '$host' is blocked for SSRF protection"),
                    ),
                )
            }
            val literalIp = OutboundUrlSafety.parseLiteralIpAddress(host)
            if (literalIp != null && !OutboundUrlSafety.isAllowedAddress(literalIp, policy)) {
                throw BlockedOutboundHostException(
                    MiruError.ValidationError(
                        message = "$targetLabel IP literal '$host' is blocked for policy $policy",
                        fieldErrors = mapOf(fieldName to "target IP address is in a blocked range"),
                    ),
                )
            }
            chain.proceed(chain.request())
        }

    @Suppress("LongParameterList")
    fun createOkHttpClient(
        policy: OutboundIpPolicy,
        dnsResolver: DnsResolver = SystemDnsResolver,
        targetLabel: String = "Outbound target",
        fieldName: String = "url",
        provider: String = "http",
        connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Long = DEFAULT_SHARED_READ_TIMEOUT_MS,
        writeTimeoutMs: Long = DEFAULT_SHARED_WRITE_TIMEOUT_MS,
        callTimeoutMs: Long = 0L,
        connectionPool: ConnectionPool? = null,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
        extraInterceptor: Interceptor? = null,
    ): OkHttpClient =
        configureBuilder(
            builder = OkHttpClient.Builder(),
            policy = policy,
            dnsResolver = dnsResolver,
            targetLabel = targetLabel,
            fieldName = fieldName,
            provider = provider,
            connectTimeoutMs = connectTimeoutMs,
            readTimeoutMs = readTimeoutMs,
            writeTimeoutMs = writeTimeoutMs,
            callTimeoutMs = callTimeoutMs,
            connectionPool = connectionPool,
            sslSocketFactory = sslSocketFactory,
            trustManager = trustManager,
            extraInterceptor = extraInterceptor,
        ).build()

    @Suppress("LongParameterList")
    fun createPinnedOkHttpClient(
        baseClient: OkHttpClient,
        expectedHost: String,
        pinnedAddresses: List<InetAddress>,
        policy: OutboundIpPolicy,
        targetLabel: String = "Outbound target",
        fieldName: String = "url",
        provider: String = "http",
        connectTimeoutMs: Long? = null,
        readTimeoutMs: Long? = null,
        writeTimeoutMs: Long? = null,
        callTimeoutMs: Long? = null,
    ): OkHttpClient =
        baseClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .proxy(Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .hostnameVerifier(OkHostnameVerifier)
            .addInterceptor(literalIpPolicyInterceptor(policy, targetLabel, fieldName))
            .dns(
                PinnedHostDns(
                    expectedHost = expectedHost,
                    pinnedAddresses = pinnedAddresses,
                    policy = policy,
                    targetLabel = targetLabel,
                    fieldName = fieldName,
                    provider = provider,
                ),
            ).apply {
                connectTimeoutMs?.let { connectTimeout(it.coerceAtLeast(1L), TimeUnit.MILLISECONDS) }
                readTimeoutMs?.let { readTimeout(it.coerceAtLeast(0L), TimeUnit.MILLISECONDS) }
                writeTimeoutMs?.let { writeTimeout(it.coerceAtLeast(0L), TimeUnit.MILLISECONDS) }
                callTimeoutMs?.let { callTimeout(it.coerceAtLeast(0L), TimeUnit.MILLISECONDS) }
            }.build()

    @Suppress("LongParameterList")
    fun createKtorEngine(
        policy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
        dnsResolver: DnsResolver = SystemDnsResolver,
        targetLabel: String = "Outbound target",
        fieldName: String = "url",
        provider: String = "http",
        connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Long = 0L,
        writeTimeoutMs: Long = 0L,
        connectionPool: ConnectionPool? = null,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
        preconfiguredClient: OkHttpClient? = null,
    ): HttpClientEngine {
        val ownsClient = preconfiguredClient == null
        val okClient =
            preconfiguredClient ?: createOkHttpClient(
                policy = policy,
                dnsResolver = dnsResolver,
                targetLabel = targetLabel,
                fieldName = fieldName,
                provider = provider,
                connectTimeoutMs = connectTimeoutMs,
                readTimeoutMs = readTimeoutMs,
                writeTimeoutMs = writeTimeoutMs,
                connectionPool = connectionPool,
                sslSocketFactory = sslSocketFactory,
                trustManager = trustManager,
            )
        val delegate =
            OkHttp.create {
                preconfigured = okClient
            }
        return ManagedOkHttpKtorEngine(
            okHttpClient = okClient,
            delegate = delegate,
            ownsClient = ownsClient,
        )
    }

    @Suppress("LongParameterList")
    fun createKtorClient(
        engine: HttpClientEngine? = null,
        policy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
        dnsResolver: DnsResolver = SystemDnsResolver,
        targetLabel: String = "Outbound target",
        fieldName: String = "url",
        provider: String = "http",
        connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Long = 0L,
        writeTimeoutMs: Long = 0L,
        connectionPool: ConnectionPool? = null,
        sslSocketFactory: SSLSocketFactory? = null,
        trustManager: X509TrustManager? = null,
        configure: HttpClientConfig<*>.() -> Unit,
    ): HttpClient =
        if (engine != null) {
            HttpClient(engine) {
                configure()
            }
        } else {
            val ownedEngine =
                createKtorEngine(
                    policy = policy,
                    dnsResolver = dnsResolver,
                    targetLabel = targetLabel,
                    fieldName = fieldName,
                    provider = provider,
                    connectTimeoutMs = connectTimeoutMs,
                    readTimeoutMs = readTimeoutMs,
                    writeTimeoutMs = writeTimeoutMs,
                    connectionPool = connectionPool,
                    sslSocketFactory = sslSocketFactory,
                    trustManager = trustManager,
                )
            HttpClient(ownedEngine) {
                configure()
            }.also { client ->
                client.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion {
                    Either.catch { ownedEngine.close() }.fold(ifLeft = {}, ifRight = {})
                }
            }
        }
}
