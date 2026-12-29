package app.hononeko.miru.adapter.http

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.domain.BlockedOutboundHostException
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.plugins.websocket.WebSocketCapability
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeout
import okhttp3.CookieJar
import okhttp3.Protocol
import okhttp3.internal.tls.OkHostnameVerifier
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.UnknownHostException

private data class CapturedRawHttpRequest(
    val requestLine: String,
    val headers: Map<String, String>,
)

class SharedMediaServerHttpEngineTest :
    FunSpec({
        fun startSingleShotRawHttpServer(
            responseBody: String = """{"ok":true}""",
        ): Pair<ServerSocket, () -> CapturedRawHttpRequest> {
            val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
            server.soTimeout = 5_000
            val accept = {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                    val requestLine = reader.readLine().orEmpty()
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                        }
                    }
                    // Simulate Node.js / Seerr behavior: only answer when no Upgrade: h2c header is sent.
                    val hasUpgrade = "upgrade" in headers || headers["connection"]?.lowercase()?.contains("upgrade") == true
                    if (!hasUpgrade) {
                        val payload = responseBody.toByteArray(Charsets.UTF_8)
                        val headersBlock =
                            listOf(
                                "HTTP/1.1 200 OK",
                                "Content-Type: application/json",
                                "Content-Length: ${payload.size}",
                                "Connection: close",
                            ).joinToString(separator = "\r\n", postfix = "\r\n\r\n")
                        socket.getOutputStream().write(headersBlock.toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().write(payload)
                        socket.getOutputStream().flush()
                    }
                    CapturedRawHttpRequest(requestLine = requestLine, headers = headers)
                }
            }
            return server to accept
        }

        test("cleartext http:// requests use HTTP/1.1 without deprecated Upgrade: h2c headers (shared and standalone clients)") {
            val sharedEngine = SharedMediaServerHttpEngine()
            try {
                // 1. SharedMediaServerHttpEngine path (used by Seerr, Plex, Jellyfin, Silo, Tracearr)
                val (sharedServer, acceptShared) = startSingleShotRawHttpServer("""{"pageInfo":{"pages":1}}""")
                try {
                    val capturedDeferred = async(Dispatchers.IO) { acceptShared() }
                    val client =
                        createHardenedMediaServerHttpClient(engine = sharedEngine.engine) {
                            install(HttpTimeout) {
                                requestTimeoutMillis = 5_000
                                connectTimeoutMillis = 5_000
                            }
                        }
                    try {
                        val response = client.get("http://127.0.0.1:${sharedServer.localPort}/api/v1/request?take=1&skip=0")
                        response.status shouldBe HttpStatusCode.OK
                        response.bodyAsText() shouldBe """{"pageInfo":{"pages":1}}"""
                    } finally {
                        client.close()
                    }

                    val captured = capturedDeferred.await()
                    captured.requestLine shouldEndWith "HTTP/1.1"
                    captured.headers.keys shouldNotContain "upgrade"
                    captured.headers.keys shouldNotContain "http2-settings"
                    captured.headers["connection"].orEmpty().lowercase() shouldNotContain "upgrade"

                    val managedEngine = sharedEngine.engine.shouldBeInstanceOf<ManagedOkHttpKtorEngine>()
                    managedEngine.isClosed shouldBe false
                    managedEngine.supportedCapabilities shouldContainExactly
                        setOf(
                            io.ktor.client.plugins.HttpTimeoutCapability,
                            WebSocketCapability,
                            SSECapability,
                        )
                } finally {
                    sharedServer.close()
                }

                // 2. Standalone client path (engine = null) closes its owned engine cleanly
                val (standaloneServer, acceptStandalone) = startSingleShotRawHttpServer("""{"status":"ok"}""")
                try {
                    val capturedDeferred = async(Dispatchers.IO) { acceptStandalone() }
                    val standaloneClient =
                        createHardenedMediaServerHttpClient(engine = null) {
                            install(HttpTimeout) {
                                requestTimeoutMillis = 5_000
                                connectTimeoutMillis = 5_000
                            }
                        }
                    val ownedEngine = standaloneClient.engine.shouldBeInstanceOf<ManagedOkHttpKtorEngine>()
                    try {
                        val response = standaloneClient.get("http://127.0.0.1:${standaloneServer.localPort}/api/v1/status")
                        response.status shouldBe HttpStatusCode.OK
                        response.bodyAsText() shouldBe """{"status":"ok"}"""
                    } finally {
                        standaloneClient.close()
                    }

                    // Ktor closes managed engines asynchronously in clientJob.invokeOnCompletion
                    // once in-flight HttpTimeout/request child coroutines finish unwinding.
                    withTimeout(5_000) { standaloneClient.coroutineContext.job.join() }
                    ownedEngine.isClosed shouldBe true
                    val captured = capturedDeferred.await()
                    captured.requestLine shouldEndWith "HTTP/1.1"
                    captured.headers.keys shouldNotContain "upgrade"
                    captured.headers.keys shouldNotContain "http2-settings"
                } finally {
                    standaloneServer.close()
                }
            } finally {
                sharedEngine.close()
                sharedEngine.isClosed shouldBe true
            }
        }

        test("PolicyIsolatedHttpClientPools allocates distinct ConnectionPool per OutboundIpPolicy and closes cleanly") {
            PolicyIsolatedHttpClientPools().use { pools ->
                val publicClient = pools.clientFor(OutboundIpPolicy.PUBLIC_ONLY)
                val lanClient = pools.clientFor(OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK)
                val localClient = pools.clientFor(OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK)

                (publicClient.connectionPool === lanClient.connectionPool) shouldBe false
                (publicClient.connectionPool === localClient.connectionPool) shouldBe false
                (lanClient.connectionPool === localClient.connectionPool) shouldBe false

                pools.connectionPoolFor(OutboundIpPolicy.PUBLIC_ONLY) shouldBe publicClient.connectionPool
                pools.isInitialized(OutboundIpPolicy.PUBLIC_ONLY) shouldBe true

                listOf(publicClient, lanClient, localClient).forEach { client ->
                    client.followRedirects shouldBe false
                    client.followSslRedirects shouldBe false
                    client.proxy shouldBe Proxy.NO_PROXY
                    client.cookieJar shouldBe CookieJar.NO_COOKIES
                    client.cache shouldBe null
                    client.hostnameVerifier shouldBe OkHostnameVerifier
                    client.protocols shouldContainExactly listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
                }
            }
        }

        test("PolicyValidatedDns and PinnedHostDns enforce OutboundIpPolicy and preserve multi-IP IPv4-first ordering") {
            val v6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
            val v4 = InetAddress.getByName("93.184.216.34")
            val privateIp = InetAddress.getByName("192.168.1.20")
            val loopback = InetAddress.getByName("127.0.0.1")
            val imds = InetAddress.getByName("169.254.169.254")

            val publicDns = PolicyValidatedDns(OutboundIpPolicy.PUBLIC_ONLY, dnsResolver = DnsResolver { listOf(v6, v4) })
            publicDns.lookup("example.com") shouldContainExactly listOf(v4, v6)

            shouldThrow<BlockedOutboundHostException> {
                PolicyValidatedDns(OutboundIpPolicy.PUBLIC_ONLY, dnsResolver = DnsResolver { listOf(privateIp) }).lookup("lan.test")
            }.error.shouldBeInstanceOf<MiruError.ValidationError>()

            shouldThrow<BlockedOutboundHostException> {
                PolicyValidatedDns(OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK, dnsResolver = DnsResolver { listOf(loopback) })
                    .lookup("loop.test")
            }.error.shouldBeInstanceOf<MiruError.ValidationError>()

            shouldThrow<BlockedOutboundHostException> {
                PolicyValidatedDns(OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK, dnsResolver = DnsResolver { listOf(imds) })
                    .lookup("imds.test")
            }.error.shouldBeInstanceOf<MiruError.ValidationError>()

            shouldThrow<UnknownHostException> {
                PolicyValidatedDns(
                    OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
                    dnsResolver = DnsResolver { throw UnknownHostException("nxdomain") },
                ).lookup("missing.test")
            }

            // PinnedHostDns equality matches same (host, IPs, policy) and differs when IPs rebind
            val pinA = PinnedHostDns("Example.COM", listOf(v4), OutboundIpPolicy.PUBLIC_ONLY)
            val pinASame = PinnedHostDns("example.com.", listOf(v4), OutboundIpPolicy.PUBLIC_ONLY)
            val pinRebound = PinnedHostDns("example.com", listOf(InetAddress.getByName("93.184.216.35")), OutboundIpPolicy.PUBLIC_ONLY)
            (pinA == pinASame) shouldBe true
            pinA.hashCode() shouldBe pinASame.hashCode()
            (pinA == pinRebound) shouldBe false
            (pinA == PinnedHostDns("example.com", listOf(v4), OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK)) shouldBe false

            pinA.lookup("example.com") shouldContainExactly listOf(v4)
            PinnedHostDns("example.com", listOf(v6, v4), OutboundIpPolicy.PUBLIC_ONLY)
                .lookup("example.com") shouldContainExactly listOf(v4, v6)
            shouldThrow<BlockedOutboundHostException> { pinA.lookup("other.com") }
            shouldThrow<BlockedOutboundHostException> {
                PinnedHostDns("example.com", emptyList(), OutboundIpPolicy.PUBLIC_ONLY).lookup("example.com")
            }
            shouldThrow<BlockedOutboundHostException> {
                PinnedHostDns("example.com", listOf(loopback), OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK).lookup("example.com")
            }
        }

        test("HardenedHttpClientFactory blocks IP literals and blocked hostnames even though OkHttp skips Dns.lookup for literals") {
            val blockedUrls =
                mapOf(
                    OutboundIpPolicy.PUBLIC_ONLY to
                        listOf("http://127.0.0.1:8080/", "http://[::1]:8080/", "http://192.168.1.10/", "http://169.254.169.254/"),
                    OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK to
                        listOf(
                            "http://127.0.0.1:8080/",
                            "http://[::1]:8080/",
                            "http://localhost:8080/",
                            "http://[::ffff:169.254.169.254]/",
                        ),
                    OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK to
                        listOf("http://169.254.169.254/", "http://[::ffff:169.254.169.254]/", "http://metadata.google.internal/"),
                )
            for ((policy, urls) in blockedUrls) {
                val client = HardenedHttpClientFactory.createOkHttpClient(policy = policy)
                try {
                    for (url in urls) {
                        val req = okhttp3.Request.Builder().url(url).build()
                        shouldThrow<BlockedOutboundHostException> {
                            client.newCall(req).execute()
                        }.error.shouldBeInstanceOf<MiruError.ValidationError>()
                    }
                } finally {
                    closeOkHttpClient(client)
                }
            }
        }

        test("HardenedHttpClientFactory blocks simulated DNS rebinding before opening a TCP socket") {
            val (server, accept) = startSingleShotRawHttpServer("""{"shouldNotReach":true}""")
            try {
                val calls = java.util.concurrent.atomic.AtomicInteger(0)
                val rebindingDns =
                    DnsResolver {
                        if (calls.incrementAndGet() == 1) {
                            listOf(InetAddress.getByName("93.184.216.34"))
                        } else {
                            listOf(InetAddress.getByName("127.0.0.1"))
                        }
                    }
                val client =
                    HardenedHttpClientFactory.createOkHttpClient(
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
                        dnsResolver = rebindingDns,
                    )
                try {
                    // Simulate pre-flight validation passing on call #1
                    rebindingDns.resolveAll("rebind.example.test") shouldContainExactly listOf(InetAddress.getByName("93.184.216.34"))
                    // TCP connect on call #2 resolves 127.0.0.1 -> BlockedOutboundHostException before socket connect
                    val req = okhttp3.Request.Builder().url("http://rebind.example.test:${server.localPort}/hook").build()
                    val ex = shouldThrow<BlockedOutboundHostException> { client.newCall(req).execute() }
                    ex.error.shouldBeInstanceOf<MiruError.ValidationError>()
                    // Server socket must never receive a connection
                    server.soTimeout = 100
                    shouldThrow<java.net.SocketTimeoutException> { accept() }
                } finally {
                    closeOkHttpClient(client)
                }
            } finally {
                server.close()
            }
        }

        test("HardenedHttpClientFactory creates engine supporting HTTP timeouts, WebSockets, and SSE with zero cookies/redirects") {
            val engine = createHardenedMediaServerEngine(connectTimeoutMs = 5_000L)
            try {
                val managed = engine.shouldBeInstanceOf<ManagedOkHttpKtorEngine>()
                managed.okHttpClient.followRedirects shouldBe false
                managed.okHttpClient.followSslRedirects shouldBe false
                managed.okHttpClient.cookieJar shouldBe CookieJar.NO_COOKIES
                managed.okHttpClient.proxy shouldBe Proxy.NO_PROXY
                managed.okHttpClient.hostnameVerifier shouldBe OkHostnameVerifier
                managed.okHttpClient.protocols shouldContainExactly listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
                managed.supportedCapabilities shouldContainExactly
                    setOf(
                        io.ktor.client.plugins.HttpTimeoutCapability,
                        WebSocketCapability,
                        SSECapability,
                    )
            } finally {
                engine.close()
                // Idempotent close
                engine.close()
            }
        }

        test("readBoundedBodyText enforces Content-Length, streamed limits, charset decoding, and sanitized I/O errors") {
            val mockEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/ok" ->
                            respond(
                                content = "héllo",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
                            )

                        "/oversized-header" ->
                            respond(
                                content = "tiny",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentLength, "99999"),
                            )

                        "/oversized-stream" ->
                            respond(
                                content = "a".repeat(256),
                                status = HttpStatusCode.OK,
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            HttpClient(mockEngine).use { client ->
                val ok =
                    client.prepareGet("http://example.test/ok").execute { resp ->
                        readBoundedBodyText(resp, provider = "test", maxBytes = 128)
                    }
                ok.shouldBeRight() shouldBe "héllo"

                val hdrErr =
                    client
                        .prepareGet("http://example.test/oversized-header")
                        .execute { resp -> readBoundedBodyText(resp, provider = "test", maxBytes = 128) }
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                hdrErr.message shouldContain "exceeds maximum size"

                val streamErr =
                    client
                        .prepareGet("http://example.test/oversized-stream")
                        .execute { resp -> readBoundedBodyText(resp, provider = "test", maxBytes = 128) }
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                streamErr.message shouldContain "exceeds maximum size"
            }

            // Truncated response from a real socket exercises I/O error sanitization without attaching cause.
            // Hold the socket open until HttpStatement.execute enters its body block so Ktor's Java engine
            // does not race and abort fetchStreamingResponse before readBoundedBodyText is invoked.
            val brokenServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
            brokenServer.soTimeout = 5_000
            val allowTruncateClose = CompletableDeferred<Unit>()
            val serveBroken =
                async(Dispatchers.IO) {
                    brokenServer.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val headersBlock =
                            listOf(
                                "HTTP/1.1 200 OK",
                                "Content-Type: text/plain",
                                "Content-Length: 100",
                            ).joinToString(separator = "\r\n", postfix = "\r\n\r\n")
                        socket.getOutputStream().write(headersBlock.toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().write("partial".toByteArray(Charsets.US_ASCII))
                        socket.getOutputStream().flush()
                        withTimeout(5_000) { allowTruncateClose.await() }
                    }
                }
            try {
                createHardenedMediaServerHttpClient(engine = null) {
                    install(HttpTimeout) {
                        requestTimeoutMillis = 5_000
                        connectTimeoutMillis = 5_000
                    }
                }.use { realClient ->
                    val ioErr =
                        realClient
                            .prepareGet("http://127.0.0.1:${brokenServer.localPort}/truncated")
                            .execute { resp ->
                                allowTruncateClose.complete(Unit)
                                readBoundedBodyText(
                                    response = resp,
                                    provider = "test",
                                    maxBytes = 128,
                                    sanitizeMessage = { "sanitized-io-error" },
                                    attachCause = false,
                                )
                            }.shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    ioErr.message shouldContain "sanitized-io-error"
                    ioErr.cause shouldBe null
                }
                serveBroken.await()
            } finally {
                allowTruncateClose.complete(Unit)
                brokenServer.close()
            }
        }

        test("readBoundedBodyText surfaces pre-closed channel closedCause without leaking raw message") {
            val failedEngine =
                MockEngine {
                    val brokenChannel = ByteChannel(autoFlush = true)
                    brokenChannel.cancel(IOException("truncated-stream-secret"))
                    respond(
                        content = brokenChannel,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
                    )
                }
            HttpClient(failedEngine) { useDefaultTransformers = false }.use { client ->
                val preClosedErr =
                    client
                        .prepareGet("http://example.test/pre-closed")
                        .execute { resp ->
                            readBoundedBodyText(
                                response = resp,
                                provider = "test",
                                maxBytes = 128,
                                sanitizeMessage = { "redacted-close-cause" },
                                attachCause = false,
                            )
                        }.shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                preClosedErr.message shouldContain "redacted-close-cause"
                preClosedErr.message shouldNotContain "truncated-stream-secret"
                preClosedErr.cause shouldBe null
            }
        }

        test("readBoundedBodyText unwraps Ktor DefaultTransform receive CancellationException while propagating caller cancellation") {
            val receiveCancelledEngine =
                MockEngine { req ->
                    val brokenChannel = ByteChannel(autoFlush = true)
                    val underlying =
                        if (req.url.encodedPath == "/timeout") {
                            java.net.SocketTimeoutException("read-timed-out-secret")
                        } else {
                            ClosedByteChannelException(IOException("fixed content-length: 100, bytes received: 7"))
                        }
                    brokenChannel.cancel(CancellationException("Receive failed", underlying))
                    respond(
                        content = brokenChannel,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
                    )
                }
            HttpClient(receiveCancelledEngine) { useDefaultTransformers = false }.use { client ->
                val ioErr =
                    client
                        .prepareGet("http://example.test/truncated")
                        .execute { resp ->
                            readBoundedBodyText(
                                response = resp,
                                provider = "test",
                                maxBytes = 128,
                                sanitizeMessage = { "sanitized-ktor-cancel" },
                                attachCause = false,
                            )
                        }.shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                ioErr.reason shouldBe UpstreamFailureReason.NETWORK_ERROR
                ioErr.message shouldContain "sanitized-ktor-cancel"
                ioErr.cause shouldBe null

                val timeoutErr =
                    client
                        .prepareGet("http://example.test/timeout")
                        .execute { resp ->
                            readBoundedBodyText(
                                response = resp,
                                provider = "test",
                                maxBytes = 128,
                                sanitizeMessage = { "sanitized-timeout" },
                                attachCause = false,
                            )
                        }.shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                timeoutErr.reason shouldBe UpstreamFailureReason.TIMEOUT
                timeoutErr.message shouldContain "sanitized-timeout"
                timeoutErr.cause shouldBe null
            }

            // Pure CancellationException (no underlying I/O cause) must still propagate.
            val pureCancelEngine =
                MockEngine {
                    val cancelledChannel = ByteChannel(autoFlush = true)
                    cancelledChannel.cancel(CancellationException("caller cancelled"))
                    respond(
                        content = cancelledChannel,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
                    )
                }
            HttpClient(pureCancelEngine) { useDefaultTransformers = false }.use { client ->
                shouldThrow<CancellationException> {
                    client.prepareGet("http://example.test/cancel").execute { resp ->
                        readBoundedBodyText(response = resp, provider = "test", maxBytes = 128)
                    }
                }
            }
        }

        test("readBoundedBodyPrefixText truncates oversized bodies cleanly and returns empty on I/O errors while propagating cancel") {
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/long" -> respond("  0123456789abcdef  ", HttpStatusCode.BadGateway)
                        "/empty" -> respond("", HttpStatusCode.InternalServerError)
                        "/io" -> {
                            val broken = ByteChannel(autoFlush = true)
                            broken.cancel(CancellationException("Receive failed", IOException("reset")))
                            respond(broken, HttpStatusCode.BadGateway)
                        }
                        else -> {
                            val cancelled = ByteChannel(autoFlush = true)
                            cancelled.cancel(CancellationException("caller cancelled"))
                            respond(cancelled, HttpStatusCode.BadGateway)
                        }
                    }
                }

            HttpClient(engine) { useDefaultTransformers = false }.use { client ->
                val truncated =
                    client.prepareGet("http://example.test/long").execute { resp ->
                        readBoundedBodyPrefixText(resp, maxBytes = 8)
                    }
                truncated shouldBe "012345"

                val zeroLimit =
                    client.prepareGet("http://example.test/long").execute { resp ->
                        readBoundedBodyPrefixText(resp, maxBytes = 0)
                    }
                zeroLimit shouldBe ""

                val empty =
                    client.prepareGet("http://example.test/empty").execute { resp ->
                        readBoundedBodyPrefixText(resp, maxBytes = 64)
                    }
                empty shouldBe ""

                val ioErr =
                    client.prepareGet("http://example.test/io").execute { resp ->
                        readBoundedBodyPrefixText(resp, maxBytes = 64)
                    }
                ioErr shouldBe ""

                shouldThrow<CancellationException> {
                    client.prepareGet("http://example.test/cancel").execute { resp ->
                        readBoundedBodyPrefixText(resp, maxBytes = 64)
                    }
                }
            }
        }

        test("createPinnedOkHttpClient blocks literal IP and blocked hostnames even with an unhardened custom baseClient") {
            val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
            val accepted = java.util.concurrent.atomic.AtomicBoolean(false)
            val acceptJob =
                async(Dispatchers.IO) {
                    try {
                        server.accept().use {
                            accepted.set(true)
                        }
                    } catch (_: IOException) {
                        // Expected when server socket closes without accepting any connection.
                    }
                }
            val rawBaseClient = okhttp3.OkHttpClient()
            try {
                val pinned =
                    HardenedHttpClientFactory.createPinnedOkHttpClient(
                        baseClient = rawBaseClient,
                        expectedHost = "127.0.0.1",
                        pinnedAddresses = listOf(InetAddress.getLoopbackAddress()),
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_BLOCK_LOOPBACK,
                        targetLabel = "Webhook target",
                        fieldName = "url",
                        provider = "webhook",
                    )
                val ipReq = okhttp3.Request.Builder().url("http://127.0.0.1:${server.localPort}/hook").build()
                shouldThrow<BlockedOutboundHostException> {
                    pinned.newCall(ipReq).execute().close()
                }
                val hostReq = okhttp3.Request.Builder().url("http://localhost:${server.localPort}/hook").build()
                shouldThrow<BlockedOutboundHostException> {
                    pinned.newCall(hostReq).execute().close()
                }
                accepted.get() shouldBe false
            } finally {
                server.close()
                acceptJob.cancel()
                closeOkHttpClient(rawBaseClient)
            }
        }
    })
