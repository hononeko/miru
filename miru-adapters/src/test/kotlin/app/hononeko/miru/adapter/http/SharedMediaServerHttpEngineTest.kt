package app.hononeko.miru.adapter.http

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
import io.ktor.client.engine.java.JavaHttpConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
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
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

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

                    val schemeEngine = sharedEngine.engine.shouldBeInstanceOf<SchemeAwareJavaHttpEngine>()
                    schemeEngine.isCleartextInitialized shouldBe true
                    schemeEngine.isTlsInitialized shouldBe false
                    schemeEngine.isClosed shouldBe false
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
                    val ownedEngine = standaloneClient.engine.shouldBeInstanceOf<SchemeAwareJavaHttpEngine>()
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

        test("SchemeAwareJavaHttpEngine routes http:// to cleartext engine, https:// to TLS engine, initializes lazily, and closes both") {
            val cleartextCreations = AtomicInteger(0)
            val tlsCreations = AtomicInteger(0)
            val cleartextCalls = AtomicInteger(0)
            val tlsCalls = AtomicInteger(0)

            val schemeEngine =
                SchemeAwareJavaHttpEngine(
                    cleartextEngineFactory = {
                        cleartextCreations.incrementAndGet()
                        MockEngine {
                            cleartextCalls.incrementAndGet()
                            respond(content = "cleartext-ok", status = HttpStatusCode.OK)
                        }
                    },
                    tlsEngineFactory = {
                        tlsCreations.incrementAndGet()
                        MockEngine {
                            tlsCalls.incrementAndGet()
                            respond(content = "tls-ok", status = HttpStatusCode.OK)
                        }
                    },
                )

            schemeEngine.isCleartextInitialized shouldBe false
            schemeEngine.isTlsInitialized shouldBe false

            val client = HttpClient(schemeEngine)
            try {
                // Cleartext request initializes only the cleartext engine
                client.get("http://seerr-ui.media:5055/api/v1/status").bodyAsText() shouldBe "cleartext-ok"
                client.get("http://plex.local:32400/identity").bodyAsText() shouldBe "cleartext-ok"
                cleartextCreations.get() shouldBe 1
                cleartextCalls.get() shouldBe 2
                tlsCreations.get() shouldBe 0
                schemeEngine.isCleartextInitialized shouldBe true
                schemeEngine.isTlsInitialized shouldBe false

                // Secure request lazily initializes the TLS (HTTP/2 ALPN) engine
                client.get("https://seerr.example.com/api/v1/status").bodyAsText() shouldBe "tls-ok"
                client.get("https://plex.example.com/identity").bodyAsText() shouldBe "tls-ok"
                tlsCreations.get() shouldBe 1
                tlsCalls.get() shouldBe 2
                schemeEngine.isTlsInitialized shouldBe true
            } finally {
                client.close()
            }

            // Closing borrowed HttpClient must not close SchemeAwareJavaHttpEngine
            schemeEngine.isClosed shouldBe false
            schemeEngine.close()
            schemeEngine.isClosed shouldBe true
            // Idempotent close
            schemeEngine.close()

            shouldThrow<IllegalStateException> {
                HttpClient(schemeEngine).get("http://seerr-ui.media:5055/api/v1/status")
            }
        }

        test("createHardenedJavaEngine configures Redirect.NEVER, NO_PROXY, and no CookieHandler for HTTP/1.1 and HTTP/2") {
            val versions =
                listOf(
                    java.net.http.HttpClient.Version.HTTP_1_1,
                    java.net.http.HttpClient.Version.HTTP_2,
                )
            for (expectedVersion in versions) {
                val engine = createHardenedJavaEngine(connectTimeoutMs = 5_000L, protocolVersion = expectedVersion)
                try {
                    val javaConfig = engine.config.shouldBeInstanceOf<JavaHttpConfig>()
                    javaConfig.protocolVersion shouldBe expectedVersion

                    val builder = java.net.http.HttpClient.newBuilder()
                    configureHardenedJavaHttpClientBuilder(
                        builder = builder,
                        connectTimeoutMs = 5_000L,
                        protocolVersion = expectedVersion,
                    )
                    val built = builder.build()

                    built.version() shouldBe expectedVersion
                    built.followRedirects() shouldBe java.net.http.HttpClient.Redirect.NEVER
                    built.cookieHandler().isPresent shouldBe false
                    built.proxy().isPresent shouldBe true
                    built.proxy().get().select(URI("https://example.com")) shouldContainExactly listOf(Proxy.NO_PROXY)
                } finally {
                    engine.close()
                }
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
    })
