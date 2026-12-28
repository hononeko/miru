package app.hononeko.miru.webhook.delivery

import app.hononeko.miru.MiruJson
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.WebhookUrlSafety
import app.hononeko.miru.webhook.buildTestWebhookPayload

private const val DISPATCHER_TEST_ENC_KEY = "webhook-dispatcher-test-encryption-key-32chars"
private val LAN_DNS = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) }

private data class CapturedWebhookHttpRequest(
    val url: String,
    val body: String,
    val headers: Map<String, String>,
)

class WebhookDispatcherTest :
    FunSpec({
        test("signs payload with HMAC-SHA256, sends custom auth header, and persists DELIVERED row") {
            val dir = Files.createTempDirectory("miru-wh-dispatch-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val captured = CopyOnWriteArrayList<CapturedWebhookHttpRequest>()
            val httpClient =
                createWebhookHttpClient(
                    engine =
                        MockEngine { request ->
                            val body = (request.body as TextContent).text
                            captured +=
                                CapturedWebhookHttpRequest(
                                    url = request.url.toString(),
                                    body = body,
                                    headers = request.headers.entries().associate { (k, v) -> k to v.joinToString(",") },
                                )
                            respond(
                                content = """{"ok":true}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "application/json"),
                            )
                        },
                )

            try {
                val targetRepo = ExposedWebhookTargetRepository(db)
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)
                val encSecret =
                    CredentialCrypto
                        .encrypt("super-signing-secret", DISPATCHER_TEST_ENC_KEY, CredentialPurpose.WEBHOOK_SIGNING_SECRET, "wh-1")
                        .shouldBeRight()
                val encAuth =
                    CredentialCrypto
                        .encrypt("Bearer my-notifier-token", DISPATCHER_TEST_ENC_KEY, CredentialPurpose.WEBHOOK_AUTH_HEADER, "wh-1")
                        .shouldBeRight()
                val target =
                    WebhookTargetRecord(
                        id = "wh-1",
                        name = "Notifier",
                        url = "http://notifier.local:8080/hook?token=url-secret",
                        subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED),
                        encryptedSigningSecret = encSecret,
                        authHeaderName = "Authorization",
                        encryptedAuthHeaderValue = encAuth,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                targetRepo.insert(target).shouldBeRight()

                val nowMs = AtomicLong(100_000L)
                val dispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.2.3",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                        clock = { nowMs.addAndGet(15L) },
                        idGenerator = { "del-100" },
                    )
                val payload = buildTestWebhookPayload(WebhookServerPayload("srv-1", "Main Plex"), 100_000L, eventId = "evt-100")

                val record = dispatcher.dispatchTest(target, payload).shouldBeRight()
                record.id shouldBe "del-100"
                record.status shouldBe WebhookDeliveryStatus.DELIVERED
                record.attemptCount shouldBe 1
                record.httpStatus shouldBe 200
                record.errorMessage.shouldBeNull()

                captured shouldHaveSize 1
                val req = captured[0]
                req.headers[HttpHeaders.UserAgent] shouldBe "Miru/1.2.3"
                req.headers["X-Miru-Event"] shouldBe "webhook.test"
                req.headers["X-Miru-Delivery"] shouldBe "del-100"
                req.headers["Authorization"] shouldBe "Bearer my-notifier-token"
                req.headers["X-Miru-Signature-256"] shouldBe
                    WebhookUrlSafety.signPayload("super-signing-secret", req.body.toByteArray(Charsets.UTF_8))

                val decoded = MiruJson.decodeFromString<WebhookPayload>(req.body)
                decoded.schemaVersion shouldBe 1
                decoded.event shouldBe "webhook.test"

                val saved = deliveryRepo.query(WebhookDeliveryFilter(targetId = "wh-1")).shouldBeRight()
                saved.totalCount shouldBe 1L
                saved.items[0].status shouldBe WebhookDeliveryStatus.DELIVERED
            } finally {
                httpClient.close()
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("retries transient 503/408/network/DNS errors with exponential backoff and skips retries on 4xx/3xx/SSRF") {
            val dir = Files.createTempDirectory("miru-wh-retry-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val attemptCounter = AtomicInteger(0)
            var scenario = "retry-then-succeed"
            val httpClient =
                createWebhookHttpClient(
                    engine =
                        MockEngine {
                            val attempt = attemptCounter.incrementAndGet()
                            when (scenario) {
                                "retry-then-succeed" ->
                                    when (attempt) {
                                        1 -> respond(content = "busy", status = HttpStatusCode.ServiceUnavailable)
                                        2 -> throw IOException("Connection reset by peer")
                                        else -> respond(content = "ok", status = HttpStatusCode.NoContent)
                                    }

                                "408-then-succeed" ->
                                    when (attempt) {
                                        1 -> respond(content = "timeout", status = HttpStatusCode.RequestTimeout)
                                        else -> respond(content = "ok", status = HttpStatusCode.OK)
                                    }

                                "400-no-retry" ->
                                    respond(
                                        content = "bad payload " + "z".repeat(4096),
                                        status = HttpStatusCode.BadRequest,
                                    )

                                "302-no-redirect" ->
                                    respond(
                                        content = "",
                                        status = HttpStatusCode.Found,
                                        headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data"),
                                    )

                                else ->
                                    respond(content = "rate limited", status = HttpStatusCode.TooManyRequests)
                            }
                        },
                )

            try {
                val targetRepo = ExposedWebhookTargetRepository(db)
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)
                val target =
                    WebhookTargetRecord(
                        id = "wh-retry",
                        name = "Retry Hook",
                        url = "http://notifier.local:8080/hook",
                        subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED),
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                targetRepo.insert(target).shouldBeRight()

                val observedDelays = mutableListOf<Long>()
                val observedStatusesDuringRetry = mutableListOf<WebhookDeliveryStatus>()
                val idSeq = AtomicInteger(0)
                val dispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                        idGenerator = { "del-${idSeq.incrementAndGet()}" },
                        retryDelaysMs = listOf(2_000L, 6_000L),
                        delayFn = { ms ->
                            observedDelays += ms
                            val rows = deliveryRepo.query(WebhookDeliveryFilter(targetId = "wh-retry")).shouldBeRight().items
                            rows.firstOrNull()?.let { observedStatusesDuringRetry += it.status }
                        },
                        maxRetainedDeliveries = 3,
                    )

                // 1) 503 -> IOException -> 204 succeeds on attempt 3
                val delivered = dispatcher.deliverInternal(target, buildTestWebhookPayload(null, 1_000L))
                delivered.status shouldBe WebhookDeliveryStatus.DELIVERED
                delivered.attemptCount shouldBe 3
                delivered.httpStatus shouldBe 204
                observedDelays shouldContainExactly listOf(2_000L, 6_000L)
                observedStatusesDuringRetry shouldContainExactly
                    listOf(WebhookDeliveryStatus.RETRYING, WebhookDeliveryStatus.RETRYING)

                // 2) 408 Request Timeout retries and succeeds on attempt 2
                scenario = "408-then-succeed"
                attemptCounter.set(0)
                observedDelays.clear()
                val timeoutRetry = dispatcher.deliverInternal(target, buildTestWebhookPayload(null, 1_500L))
                timeoutRetry.status shouldBe WebhookDeliveryStatus.DELIVERED
                timeoutRetry.attemptCount shouldBe 2
                observedDelays shouldContainExactly listOf(2_000L)

                // 3) 400 fails immediately without retries and truncates huge error body
                scenario = "400-no-retry"
                attemptCounter.set(0)
                observedDelays.clear()
                val badReq = dispatcher.deliverInternal(target, buildTestWebhookPayload(null, 2_000L))
                badReq.status shouldBe WebhookDeliveryStatus.FAILED
                badReq.attemptCount shouldBe 1
                badReq.httpStatus shouldBe 400
                observedDelays shouldHaveSize 0
                badReq.errorMessage.shouldNotBeNull().length shouldBe 500

                // 4) 302 redirect fails immediately without retries
                scenario = "302-no-redirect"
                attemptCounter.set(0)
                val redirect = dispatcher.deliverInternal(target, buildTestWebhookPayload(null, 3_000L))
                redirect.status shouldBe WebhookDeliveryStatus.FAILED
                redirect.attemptCount shouldBe 1
                redirect.httpStatus shouldBe 302
                redirect.errorMessage.shouldNotBeNull() shouldContain "redirects are disabled"

                // 5) 429 exhausts all 3 attempts and triggers retention pruning to cap 3 rows
                scenario = "429-exhaust"
                attemptCounter.set(0)
                val exhausted = dispatcher.deliverInternal(target, buildTestWebhookPayload(null, 4_000L))
                exhausted.status shouldBe WebhookDeliveryStatus.FAILED
                exhausted.attemptCount shouldBe 3
                exhausted.httpStatus shouldBe 429
                deliveryRepo.query().shouldBeRight().totalCount shouldBe 3L

                // 6) Transient DNS UnknownHostException retries and succeeds once DNS resolves
                scenario = "408-then-succeed"
                attemptCounter.set(1) // first HTTP hit returns 200
                val dnsAttempt = AtomicInteger(0)
                val flakyDnsDispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver =
                            DnsResolver {
                                if (dnsAttempt.incrementAndGet() == 1) {
                                    throw UnknownHostException("temporary dns error")
                                }
                                listOf(InetAddress.getByName("192.168.1.50"))
                            },
                        delayFn = {},
                    )
                val dnsRecovered = flakyDnsDispatcher.deliverInternal(target, buildTestWebhookPayload(null, 4_500L))
                dnsRecovered.status shouldBe WebhookDeliveryStatus.DELIVERED
                dnsRecovered.attemptCount shouldBe 2

                // 7) SSRF DNS resolution to 169.254.169.254 blocks immediately without hitting HTTP client
                attemptCounter.set(0)
                val imdsDispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = DnsResolver { listOf(InetAddress.getByName("169.254.169.254")) },
                        delayFn = {},
                    )
                val ssrfBlocked = imdsDispatcher.deliverInternal(target, buildTestWebhookPayload(null, 5_000L))
                ssrfBlocked.status shouldBe WebhookDeliveryStatus.FAILED
                ssrfBlocked.attemptCount shouldBe 1
                attemptCounter.get() shouldBe 0

                // 8) Decryption failure when encryption key is missing or ciphertext is transplanted from another context
                val encSecret =
                    CredentialCrypto
                        .encrypt("secret-value", DISPATCHER_TEST_ENC_KEY, CredentialPurpose.WEBHOOK_SIGNING_SECRET, target.id)
                        .shouldBeRight()
                val secretTarget = target.copy(encryptedSigningSecret = encSecret)
                val noKeyDispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = null,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                    )
                val decryptFailed = noKeyDispatcher.deliverInternal(secretTarget, buildTestWebhookPayload(null, 6_000L))
                decryptFailed.status shouldBe WebhookDeliveryStatus.FAILED
                decryptFailed.errorMessage.shouldNotBeNull() shouldNotContain "secret-value"

                val transplantedMediaToken =
                    CredentialCrypto
                        .encrypt("plex-token-should-never-leak", DISPATCHER_TEST_ENC_KEY, CredentialPurpose.MEDIA_SERVER_TOKEN, "mach-1")
                        .shouldBeRight()
                val transplantedTarget =
                    target.copy(
                        authHeaderName = "Authorization",
                        encryptedAuthHeaderValue = transplantedMediaToken,
                    )
                val keyDispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                    )
                val transplantedFailed = keyDispatcher.deliverInternal(transplantedTarget, buildTestWebhookPayload(null, 7_000L))
                transplantedFailed.status shouldBe WebhookDeliveryStatus.FAILED
                transplantedFailed.errorMessage.shouldNotBeNull() shouldNotContain "plex-token-should-never-leak"
            } finally {
                httpClient.close()
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("drops events while the queue is full and delivers what is in it once a slot is free") {
            val dir = Files.createTempDirectory("miru-wh-queue-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val gate = CompletableDeferred<Unit>()
            val received = CopyOnWriteArrayList<String>()
            val mostAtOnce = AtomicInteger(0)
            val inFlight = AtomicInteger(0)
            val httpClient =
                createWebhookHttpClient(
                    engine =
                        MockEngine { request ->
                            val now = inFlight.incrementAndGet()
                            mostAtOnce.updateAndGet { maxOf(it, now) }
                            received += (request.body as TextContent).text
                            gate.await()
                            inFlight.decrementAndGet()
                            respond(content = "", status = HttpStatusCode.OK)
                        },
                )

            try {
                val target =
                    WebhookTargetRecord(
                        id = "wh-1",
                        name = "Slow",
                        url = "http://notifier.local:8080/hook",
                        subscribedEvents = listOf(WebhookEventType.SERVER_RECOVERED),
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                ExposedWebhookTargetRepository(db).insert(target).shouldBeRight()
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)
                val dispatcher =
                    WebhookDispatcher(
                        httpClientProvider = { httpClient },
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "test",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                        maxConcurrentDeliveries = 2,
                        queueCapacity = 3,
                    )

                fun payload(id: String) = WebhookPayload(event = "server.recovered", eventId = id, timestamp = "2026-11-25T00:00:00Z")

                dispatcher.start()
                dispatcher.enqueue(target, payload("sent-1")) shouldBe true
                dispatcher.enqueue(target, payload("sent-2")) shouldBe true
                withTimeout(5_000L) { while (received.size < 2) delay(10L) }

                // Both slots are taken, so three more wait and the rest are dropped
                (1..3).forEach { dispatcher.enqueue(target, payload("waiting-$it")) shouldBe true }
                delay(100L)
                dispatcher.enqueue(target, payload("dropped")) shouldBe false
                received shouldHaveSize 2

                gate.complete(Unit)
                withTimeout(5_000L) {
                    while (deliveryRepo.query(WebhookDeliveryFilter()).shouldBeRight().totalCount < 5L) delay(10L)
                }
                received shouldHaveSize 5
                received.none { "dropped" in it } shouldBe true
                mostAtOnce.get() shouldBe 2

                // The slots are free again, also after a stop and a start
                dispatcher.stop()
                dispatcher.start()
                (1..3).forEach { dispatcher.enqueue(target, payload("later-$it")) shouldBe true }
                withTimeout(5_000L) { while (received.size < 8) delay(10L) }
            } finally {
                scope.cancel()
                httpClient.close()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("passes trimmed URL and resolved pinned addresses to WebhookHttpPoster and blocks loopback DNS resolution") {
            val dir = Files.createTempDirectory("miru-wh-pinned-dispatch-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var capturedRequest: WebhookHttpRequest? = null
            var capturedPinned: List<InetAddress>? = null
            var posterCalls = 0
            val poster =
                WebhookHttpPoster { request, pinned ->
                    posterCalls++
                    capturedRequest = request
                    capturedPinned = pinned
                    WebhookHttpResponse(statusCode = 200, bodySnippet = "")
                }

            try {
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)
                val target =
                    WebhookTargetRecord(
                        id = "wh-trim",
                        name = "Trimmed",
                        url = "  http://notifier.local:8080/hook  ",
                        subscribedEvents = listOf(WebhookEventType.PLAYBACK_STARTED),
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                ExposedWebhookTargetRepository(db).insert(target).shouldBeRight()

                val dispatcher =
                    WebhookDispatcher(
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                        httpPoster = poster,
                    )
                val payload = buildTestWebhookPayload(WebhookServerPayload("srv-1", "Plex"), 1_000L, eventId = "evt-1")
                val result = dispatcher.dispatchTest(target, payload).shouldBeRight()
                result.status shouldBe WebhookDeliveryStatus.DELIVERED
                capturedRequest?.url shouldBe "http://notifier.local:8080/hook"
                capturedPinned shouldContainExactly listOf(InetAddress.getByName("192.168.1.50"))

                val loopbackDispatcher =
                    WebhookDispatcher(
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = DnsResolver { listOf(InetAddress.getByName("127.0.0.1")) },
                        httpPoster = poster,
                    )
                val blocked = loopbackDispatcher.dispatchTest(target, payload).shouldBeRight()
                blocked.status shouldBe WebhookDeliveryStatus.FAILED
                blocked.errorMessage.shouldNotBeNull().shouldContain("loopback")
                posterCalls shouldBe 1
            } finally {
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("OkHttpWebhookHttpPoster connects directly to pinned IP, preserves Host header, and truncates chunked/plain error bodies") {
            OkHttpWebhookHttpPoster(
                connectTimeoutMs = 2_000L,
                requestTimeoutMs = 2_000L,
                policy = app.hononeko.miru.domain.OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
            ).use { poster ->

            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val port = server.localPort
                val receivedRaw = CompletableDeferred<String>()
                val serverThread =
                    Thread {
                        server.accept().use { client ->
                            val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val requestLines = StringBuilder()
                            var contentLength = 0
                            while (true) {
                                val line = input.readLine() ?: break
                                requestLines.append(line).append("\r\n")
                                if (line.isEmpty()) break
                                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                    contentLength = line.substringAfter(':').trim().toInt()
                                }
                            }
                            val bodyChars = CharArray(contentLength)
                            var offset = 0
                            while (offset < contentLength) {
                                val n = input.read(bodyChars, offset, contentLength - offset)
                                if (n < 0) break
                                offset += n
                            }
                            requestLines.append(String(bodyChars, 0, offset))
                            receivedRaw.complete(requestLines.toString())

                            val chunkPayload = "bad-request-body-" + "x".repeat(200)
                            val hexSize = chunkPayload.length.toString(16)
                            val httpResp =
                                listOf(
                                    "HTTP/1.1 502 Bad Gateway",
                                    "Transfer-Encoding: chunked",
                                    "Connection: close",
                                    "",
                                    hexSize,
                                    chunkPayload,
                                    "0",
                                    "",
                                    "",
                                ).joinToString("\r\n")
                            client.getOutputStream().write(httpResp.toByteArray(Charsets.ISO_8859_1))
                            client.getOutputStream().flush()
                        }
                    }.apply { start() }

                val response =
                    poster.post(
                        request =
                            WebhookHttpRequest(
                                url = "http://unresolvable.webhook.invalid:$port/events?a=1",
                                body = """{"hello":"world"}""",
                                headers = mapOf("X-Miru-Event" to "webhook.test", "Authorization" to "Bearer tok"),
                                maxErrorSnippetBytes = 32,
                            ),
                        pinnedAddresses = listOf(InetAddress.getLoopbackAddress()),
                    )
                serverThread.join(2_000L)

                response.statusCode shouldBe 502
                response.bodySnippet.length shouldBe 32
                response.bodySnippet shouldContain "bad-request-body-"

                val rawRequest = receivedRaw.await()
                rawRequest shouldContain "POST /events?a=1 HTTP/1.1"
                rawRequest shouldContain "Host: unresolvable.webhook.invalid:$port"
                rawRequest shouldContain "X-Miru-Event: webhook.test"
                rawRequest shouldContain "Authorization: Bearer tok"
                rawRequest shouldContain """{"hello":"world"}"""
            }
            }
        }

        test("stop cancels and awaits in-flight deliveries without cancelling caller scope and remains restartable") {
            val dir = Files.createTempDirectory("miru-wh-stop-structured-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val firstStarted = CompletableDeferred<Unit>()
            val firstCancelledAndExited = AtomicBoolean(false)
            val deliveriesCompleted = AtomicInteger(0)
            val attempts = AtomicInteger(0)

            try {
                val targetRepo = ExposedWebhookTargetRepository(db)
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)
                val target =
                    WebhookTargetRecord(
                        id = "wh-stop",
                        name = "Stop Hook",
                        url = "http://notifier.local:8080/hook",
                        subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED),
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                targetRepo.insert(target).shouldBeRight()

                val dispatcher =
                    WebhookDispatcher(
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                        maxConcurrentDeliveries = 1,
                        retryDelaysMs = emptyList(),
                        httpPoster =
                            WebhookHttpPoster { _, _ ->
                                if (attempts.incrementAndGet() == 1) {
                                    firstStarted.complete(Unit)
                                    try {
                                        CompletableDeferred<Unit>().await()
                                        WebhookHttpResponse(200, "")
                                    } catch (e: CancellationException) {
                                        firstCancelledAndExited.set(true)
                                        throw e
                                    }
                                } else {
                                    deliveriesCompleted.incrementAndGet()
                                    WebhookHttpResponse(200, "")
                                }
                            },
                    )

                dispatcher.start()
                dispatcher.enqueue(target, buildTestWebhookPayload(null, 1_000L, eventId = "evt-1")).shouldBeTrue()
                withTimeout(5.seconds) { firstStarted.await() }

                dispatcher.stop()
                firstCancelledAndExited.get().shouldBeTrue()
                scope.isActive.shouldBeTrue()

                // Semaphore permit was cleanly returned; restarting processes new deliveries.
                dispatcher.start()
                dispatcher.enqueue(target, buildTestWebhookPayload(null, 2_000L, eventId = "evt-2")).shouldBeTrue()
                eventually(5.seconds) {
                    deliveriesCompleted.get() shouldBe 1
                }
                dispatcher.stop()
            } finally {
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("OkHttpWebhookHttpPoster aborts stalled HTTP socket on cancellation without retrying remaining addresses") {
            val loopback = InetAddress.getLoopbackAddress()
            OkHttpWebhookHttpPoster(
                connectTimeoutMs = 5_000L,
                requestTimeoutMs = 10_000L,
                policy = app.hononeko.miru.domain.OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
            ).use { poster ->

            ServerSocket(0, 4, loopback).use { server ->
                val port = server.localPort
                val accepted = CompletableDeferred<Unit>()
                val acceptCount = AtomicInteger(0)
                val acceptedSocket = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
                val serverThread =
                    Thread {
                        while (!server.isClosed) {
                            val client =
                                try {
                                    server.accept()
                                } catch (_: IOException) {
                                    break
                                }
                            acceptCount.incrementAndGet()
                            acceptedSocket.set(client)
                            accepted.complete(Unit)
                            // Hold socket open without replying so client blocks in read().
                            runCatching { client.getInputStream().read() }.fold(onSuccess = {}, onFailure = {})
                        }
                    }.apply { start() }

                try {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    val cancelled = AtomicBoolean(false)
                    val job =
                        scope.launch {
                            try {
                                poster.post(
                                    request =
                                        WebhookHttpRequest(
                                            url = "http://stalled.webhook.invalid:$port/hook",
                                            body = """{"ok":true}""",
                                            headers = emptyMap(),
                                        ),
                                    pinnedAddresses = listOf(loopback, loopback),
                                )
                            } catch (e: CancellationException) {
                                cancelled.set(true)
                                throw e
                            }
                        }
                    withTimeout(5.seconds) { accepted.await() }
                    val cancelStartMs = System.currentTimeMillis()
                    job.cancel()
                    withTimeout(2.seconds) { job.join() }
                    val elapsedMs = System.currentTimeMillis() - cancelStartMs

                    cancelled.get().shouldBeTrue()
                    elapsedMs shouldBeLessThan 2_000L
                    acceptCount.get() shouldBe 1
                    scope.cancel()
                } finally {
                    runCatching { acceptedSocket.get()?.close() }.fold(onSuccess = {}, onFailure = {})
                    server.close()
                    serverThread.join(2_000L)
                }
            }
            }
        }

        test("HttpClientWebhookPoster streams non-2xx snippet up to 1 KiB cap and discards 2xx response body") {
            val largeBody = "E".repeat(8_192)
            var callCount = 0
            val client =
                createWebhookHttpClient(
                    engine =
                        MockEngine {
                            when (++callCount) {
                                1 -> respond(largeBody, HttpStatusCode.OK)
                                else -> respond(largeBody, HttpStatusCode.BadGateway)
                            }
                        },
                )
            try {
                val poster = HttpClientWebhookPoster { client }
                val okResp =
                    poster.post(
                        request =
                            WebhookHttpRequest(
                                url = "https://hooks.example.com/ok",
                                body = """{"ok":true}""",
                                headers = emptyMap(),
                                maxErrorSnippetBytes = 1_024,
                            ),
                        pinnedAddresses = emptyList(),
                    )
                okResp.statusCode shouldBe 200
                okResp.bodySnippet shouldBe ""

                val errResp =
                    poster.post(
                        request =
                            WebhookHttpRequest(
                                url = "https://hooks.example.com/err",
                                body = """{"ok":false}""",
                                headers = emptyMap(),
                                maxErrorSnippetBytes = 1_024,
                            ),
                        pinnedAddresses = emptyList(),
                    )
                errResp.statusCode shouldBe 502
                errResp.bodySnippet.length shouldBe 1_024
            } finally {
                client.close()
            }
        }

        test("dispatchTest and dispatchDraftTest enforce bounded semaphore concurrency") {
            val dir = Files.createTempDirectory("miru-wh-test-concurrency-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)

            try {
                val targetRepo = ExposedWebhookTargetRepository(db)
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)
                val target =
                    WebhookTargetRecord(
                        id = "wh-conc",
                        name = "Concurrency Hook",
                        url = "http://notifier.local:8080/hook",
                        subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED),
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                targetRepo.insert(target).shouldBeRight()

                val dispatcher =
                    WebhookDispatcher(
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                        maxConcurrentDeliveries = 1,
                        retryDelaysMs = emptyList(),
                        httpPoster =
                            WebhookHttpPoster { _, _ ->
                                val now = active.incrementAndGet()
                                maxActive.accumulateAndGet(now, ::maxOf)
                                try {
                                    delay(50)
                                    WebhookHttpResponse(200, "")
                                } finally {
                                    active.decrementAndGet()
                                }
                            },
                    )

                coroutineScope {
                    val jobs =
                        listOf(
                            async(Dispatchers.IO) {
                                dispatcher.dispatchTest(target, buildTestWebhookPayload(null, 1_000L, eventId = "t-1")).shouldBeRight()
                            },
                            async(Dispatchers.IO) {
                                dispatcher
                                    .dispatchDraftTest(
                                        url = "http://notifier.local:8080/draft",
                                        targetName = "Draft Hook",
                                        signingSecret = null,
                                        authHeaderName = null,
                                        authHeaderValue = null,
                                        payload = buildTestWebhookPayload(null, 2_000L, eventId = "t-2"),
                                    ).shouldBeRight()
                            },
                            async(Dispatchers.IO) {
                                dispatcher.dispatchTest(target, buildTestWebhookPayload(null, 3_000L, eventId = "t-3")).shouldBeRight()
                            },
                        )
                    jobs.awaitAll()
                }
                maxActive.get() shouldBe 1
            } finally {
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("persists retrying and final webhook deliveries under BACKGROUND write priority") {
            val dir = Files.createTempDirectory("miru-wh-bg-priority-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val targetRepo = ExposedWebhookTargetRepository(db)
                val deliveryRepo = ExposedWebhookDeliveryRepository(db)
                val target =
                    WebhookTargetRecord(
                        id = "wh-bg",
                        name = "BG Hook",
                        url = "http://notifier.local:8080/bg",
                        subscribedEvents = listOf(WebhookEventType.PLAYBACK_STARTED),
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                targetRepo.insert(target).shouldBeRight()

                val observedPriorities = CopyOnWriteArrayList<WritePriority>()
                db.attachTelemetryListener(
                    object : DatabaseTelemetryListener {
                        override fun onWriteWait(
                            priority: WritePriority,
                            durationNanos: Long,
                        ) {
                            observedPriorities += priority
                        }
                    },
                )

                val attempt = AtomicInteger(0)
                val dispatcher =
                    WebhookDispatcher(
                        deliveryRepository = deliveryRepo,
                        encryptionKey = DISPATCHER_TEST_ENC_KEY,
                        appVersion = "1.0.0",
                        scope = scope,
                        dnsResolver = LAN_DNS,
                        retryDelaysMs = listOf(1L),
                        delayFn = {},
                        httpPoster =
                            WebhookHttpPoster { _, _ ->
                                if (attempt.incrementAndGet() == 1) {
                                    WebhookHttpResponse(503, "retry")
                                } else {
                                    WebhookHttpResponse(200, "ok")
                                }
                            },
                    )

                val delivered = dispatcher.deliverInternal(target, buildTestWebhookPayload(null, 5_000L))
                delivered.status shouldBe WebhookDeliveryStatus.DELIVERED
                delivered.attemptCount shouldBe 2
                // One retrying insert + one combined final update/prune, both at BACKGROUND priority
                observedPriorities shouldContainExactly listOf(WritePriority.BACKGROUND, WritePriority.BACKGROUND)
            } finally {
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("OkHttpWebhookHttpPoster handles fixed-length/chunked error bodies, failover, bad status lines, and unsupported schemes") {
            OkHttpWebhookHttpPoster(
                connectTimeoutMs = 2_000L,
                requestTimeoutMs = 2_000L,
                policy = app.hononeko.miru.domain.OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
            ).use { poster ->
            val loopback = InetAddress.getByName("127.0.0.1")

            // Empty pinned address list and unsupported scheme throw IOException
            shouldThrow<IOException> {
                poster.post(WebhookHttpRequest("http://example.test/hook", "{}", emptyMap()), emptyList())
            }
            shouldThrow<IOException> {
                poster.post(WebhookHttpRequest("ftp://example.test/hook", "{}", emptyMap()), listOf(loopback))
            }

            // Spin up a minimal raw TCP server to test fixed-length non-2xx, chunked non-2xx, empty response, and malformed status
            val crlf = "\r\n"
            val responses =
                ArrayDeque(
                    listOf(
                        listOf("HTTP/1.1 500 Internal Server Error", "Content-Length: 11", "BadHeaderNoColon", "", "plain-error")
                            .joinToString(crlf),
                        listOf("HTTP/1.1 502 Bad Gateway", "Transfer-Encoding: chunked", "", "5", "hello", "6;ext=1", " world", "0", "", "")
                            .joinToString(crlf),
                        listOf("HTTP/1.1 200 OK", "Content-Length: 0", "", "").joinToString(crlf),
                        listOf("NOT-HTTP", "", "").joinToString(crlf),
                        "",
                    ),
                )
            val serverSocket = ServerSocket(0, 50, loopback)
            val acceptJob =
                CoroutineScope(Dispatchers.IO).launch {
                    while (isActive && responses.isNotEmpty()) {
                        val rawResp = responses.removeFirst()
                        val client =
                            try {
                                serverSocket.accept()
                            } catch (_: IOException) {
                                break
                            }
                        client.use { s ->
                            val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            // Drain request headers
                            while (true) {
                                val line = input.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            if (rawResp.isNotEmpty()) {
                                s.getOutputStream().write(rawResp.toByteArray(Charsets.ISO_8859_1))
                                s.getOutputStream().flush()
                            }
                        }
                    }
                }

            try {
                val port = serverSocket.localPort
                // 1) Fixed-length 500 error body + malformed header ignored
                val r500 =
                    poster.post(
                        WebhookHttpRequest("http://hooks.example.test:$port", """{"a":1}""", mapOf("X-Test" to "1")),
                        listOf(loopback),
                    )
                r500.statusCode shouldBe 500
                r500.bodySnippet shouldBe "plain-error"

                // 2) Chunked 502 error body with chunk extension
                val r502 =
                    poster.post(
                        WebhookHttpRequest("http://hooks.example.test:$port/hook?x=1", """{"a":1}""", emptyMap(), maxErrorSnippetBytes = 8),
                        listOf(loopback),
                    )
                r502.statusCode shouldBe 502
                r502.bodySnippet shouldBe "hello wo"

                // 3) 200 OK returns empty snippet
                val r200 =
                    poster.post(
                        WebhookHttpRequest("http://hooks.example.test:$port/hook", "{}", emptyMap()),
                        listOf(loopback),
                    )
                r200.statusCode shouldBe 200
                r200.bodySnippet shouldBe ""

                // 4) Invalid status line throws IOException
                shouldThrow<IOException> {
                    poster.post(WebhookHttpRequest("http://hooks.example.test:$port/hook", "{}", emptyMap()), listOf(loopback))
                }

                // 5) Empty response throws IOException
                shouldThrow<IOException> {
                    poster.post(WebhookHttpRequest("http://hooks.example.test:$port/hook", "{}", emptyMap()), listOf(loopback))
                }
            } finally {
                acceptJob.cancel()
                serverSocket.close()
            }
            }
        }

        test("OkHttpWebhookHttpPoster default ALLOW_PRIVATE_BLOCK_LOOPBACK policy rejects loopback even if passed directly") {
            OkHttpWebhookHttpPoster(connectTimeoutMs = 2_000L, requestTimeoutMs = 2_000L).use { poster ->
                shouldThrow<IOException> {
                    poster.post(
                        WebhookHttpRequest("http://hooks.example.test:9999/hook", "{}", emptyMap()),
                        listOf(InetAddress.getLoopbackAddress()),
                    )
                }
            }
        }

        test("OkHttpWebhookHttpPoster enforces Accept-Encoding identity and ignores Host override headers") {
            val loopback = InetAddress.getByName("127.0.0.1")
            val serverSocket = ServerSocket(0, 5, loopback)
            val capturedHeaders = java.util.concurrent.ConcurrentHashMap<String, String>()
            val acceptJob =
                CoroutineScope(Dispatchers.IO).launch {
                    val client =
                        try {
                            serverSocket.accept()
                        } catch (_: IOException) {
                            return@launch
                        }
                    client.use { s ->
                        val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                            val colon = line.indexOf(':')
                            if (colon > 0) {
                                capturedHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                            }
                        }
                        val crlf = "\r\n"
                        val resp = listOf("HTTP/1.1 200 OK", "Content-Length: 0", "", "").joinToString(crlf)
                        s.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                        s.getOutputStream().flush()
                    }
                }
            OkHttpWebhookHttpPoster(
                connectTimeoutMs = 2_000L,
                requestTimeoutMs = 2_000L,
                policy = app.hononeko.miru.domain.OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
            ).use { poster ->
                try {
                    val port = serverSocket.localPort
                    val response =
                        poster.post(
                            WebhookHttpRequest(
                                url = "http://hooks.example.test:$port/hook",
                                body = "{}",
                                headers =
                                    mapOf(
                                        HttpHeaders.AcceptEncoding to "gzip, br",
                                        HttpHeaders.Host to "evil.example.test",
                                        "X-Custom-Header" to "preserved",
                                    ),
                            ),
                            listOf(loopback),
                        )
                    response.statusCode shouldBe 200
                    capturedHeaders["accept-encoding"] shouldBe "identity"
                    capturedHeaders["host"] shouldBe "hooks.example.test:$port"
                    capturedHeaders["x-custom-header"] shouldBe "preserved"
                } finally {
                    acceptJob.cancel()
                    serverSocket.close()
                }
            }
        }
    })
