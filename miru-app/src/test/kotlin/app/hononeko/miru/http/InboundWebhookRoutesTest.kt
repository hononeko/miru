package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.PasswordHasher
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.IntegrationsConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.SeerrIntegrationConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.library.LibrarySyncTrigger
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.InboundWebhookReceiptStatus
import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.InboundWebhookRuntimeComponents
import app.hononeko.miru.runtime.OperationsRouteDeps
import app.hononeko.miru.runtime.PersistenceRuntime
import app.hononeko.miru.runtime.builtInInboundWebhookClassifiers
import app.hononeko.miru.runtime.createInboundWebhookRuntimeComponents
import app.hononeko.miru.service.GenericInboundWebhookClassifier
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.MediaRequestSyncSummary
import app.hononeko.miru.adapter.SessionReconcileTrigger
import app.hononeko.miru.service.ReportedIssueSyncService
import app.hononeko.miru.service.ReportedIssueSyncSummary
import app.hononeko.miru.service.ServerCompanionPluginService
import app.hononeko.miru.service.ServerInboundWebhookService
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHandler
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import app.hononeko.miru.webhook.inbound.engine.InboundTriggerCoordinator
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun signInboundRawBody(
    secret: String,
    timestampSec: Long,
    rawBody: ByteArray,
): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    mac.update("$timestampSec.".toByteArray(Charsets.US_ASCII))
    return "sha256=${HexFormat.of().formatHex(mac.doFinal(rawBody))}"
}

private class InboundRoutesHarness(
    val config: AppConfig,
    val authService: AuthService,
    val inboundService: InboundWebhookService,
    val rateLimiter: InboundWebhookRateLimiter,
    val leadershipState: MutableLeadershipState,
    val localTriggers: CopyOnWriteArrayList<InboundWebhookTrigger>,
    val relayedTriggers: CopyOnWriteArrayList<InboundWebhookTrigger>,
    val failRelay: AtomicBoolean,
    val sinkStopped: AtomicBoolean,
    val clockMs: AtomicLong,
    private val closeDb: () -> Unit,
) : AutoCloseable {
    override fun close() = closeDb()
}

private fun createInboundHarness(
    authMode: AuthMode = AuthMode.LOCAL,
    encryptionKey: String? = TestCredentials.encryptionKey(seed = "inbound-routes"),
    preAuthMaxFailures: Int = 3,
    postAuthMaxRequests: Int = 2,
): InboundRoutesHarness {
    val dbConfig = DatabaseConfig.Sqlite(path = ":memory:")
    val handle = DatabaseFactory.createAndMigrate(dbConfig).shouldBeRight()
    val tx = ExposedTransactionRunner(handle)
    val authConfig = AuthConfig(mode = authMode, sessionSecret = TestCredentials.sessionSecret(seed = "inbound-auth"))
    val fastHasher =
        object : PasswordHasher {
            override fun hash(password: String): String = "h:$password"

            override fun verify(
                password: String,
                encodedHash: String,
            ): Boolean = encodedHash == "h:$password"
        }
    val authService =
        AuthService(
            authConfig = authConfig,
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            preferencesRepository = ExposedUserPreferencesRepository(handle),
            userRepository = ExposedUserRepository(handle),
            passwordHasher = fastHasher,
            transactionRunner = tx,
        )
    val leadershipState = MutableLeadershipState(initialLeader = true)
    val localTriggers = CopyOnWriteArrayList<InboundWebhookTrigger>()
    val relayedTriggers = CopyOnWriteArrayList<InboundWebhookTrigger>()
    val failRelay = AtomicBoolean(false)
    val sinkStopped = AtomicBoolean(false)
    val clockMs = AtomicLong(1_798_550_000_000L)
    val relayBus =
        object : TriggerRelayBus {
            override suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit> =
                if (failRelay.get()) {
                    MiruError.ServiceUnavailable("relay unavailable", retryAfterSeconds = 2L).left()
                } else {
                    relayedTriggers += trigger
                    Unit.right()
                }

            override fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit = {}
        }
    val inboundService =
        InboundWebhookService(
            repository = ExposedInboundWebhookRepository(handle),
            triggerSink = { trigger ->
                if (sinkStopped.get()) {
                    TriggerSubmissionResult.NOT_RUNNING
                } else {
                    localTriggers.add(trigger)
                    TriggerSubmissionResult.ACCEPTED
                }
            },
            triggerRelayBus = relayBus,
            leadershipState = leadershipState,
            encryptionKey = encryptionKey,
            classifiers = listOf(GenericInboundWebhookClassifier()),
            clock = { clockMs.get() },
        )
    val rateLimiter =
        InboundWebhookRateLimiter(
            windowSeconds = 60,
            preAuthMaxRequestsPerIp = 100,
            preAuthMaxFailuresPerIp = preAuthMaxFailures,
            postAuthMaxRequestsPerEndpoint = postAuthMaxRequests,
            clock = { clockMs.get() },
        )
    val config =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080, trustProxyHeaders = true),
            database = dbConfig,
            security = SecurityConfig(encryptionKey = encryptionKey),
            session = SessionConfig(),
            auth = authConfig,
        )
    return InboundRoutesHarness(
        config = config,
        authService = authService,
        inboundService = inboundService,
        rateLimiter = rateLimiter,
        leadershipState = leadershipState,
        localTriggers = localTriggers,
        relayedTriggers = relayedTriggers,
        failRelay = failRelay,
        sinkStopped = sinkStopped,
        clockMs = clockMs,
        closeDb = { handle.close() },
    )
}

class InboundWebhookRoutesTest :
    FunSpec({
        test("enforces admin CRUD, leaderOnly mutations, relative receiverPath, one-time secret, and atomic rotation") {
            createInboundHarness().use { h ->
                val adminPassword = TestCredentials.password(seed = "admin-inb")
                val viewerPassword = TestCredentials.password(seed = "viewer-inb")
                val adminSetup = runBlocking { h.authService.setupInitialAdmin("admin", adminPassword).shouldBeRight() }
                val viewer =
                    runBlocking {
                        h.authService.createAccount("viewer", viewerPassword, role = MiruRole.USER).shouldBeRight()
                    }
                val viewerKey =
                    runBlocking {
                        h.authService.createApiKey(viewer.account.id, "vk", role = MiruRole.USER).shouldBeRight().rawKey
                    }

                testApplication {
                    application {
                        miruModule(
                            config = h.config,
                            serverOptions = HttpServerOptions(leadershipState = h.leadershipState),
                            auth = AuthRouteDeps(authService = h.authService),
                            operations =
                                OperationsRouteDeps(
                                    inboundWebhookService = h.inboundService,
                                    inboundWebhookRateLimiter = h.rateLimiter,
                                ),
                        )
                    }

                    // RBAC checks
                    client.get("/api/v1/admin/webhooks/inbound").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/webhooks/inbound") { header("X-Api-Key", viewerKey) }.status shouldBe
                        HttpStatusCode.Forbidden
                    client.get("/api/v1/admin/webhooks/inbound/receipts").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/webhooks/inbound/receipts") { header("X-Api-Key", viewerKey) }.status shouldBe
                        HttpStatusCode.Forbidden

                    // Create bearer endpoint as admin (with spoofed Host header: receiverPath MUST remain relative)
                    val createResp =
                        client.post("/api/v1/admin/webhooks/inbound") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                            header(HttpHeaders.Host, "evil.example.com")
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateInboundWebhookEndpointRequest(
                                        name = "Seerr Receiver",
                                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                                    ),
                                ),
                            )
                        }
                    createResp.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<CreateInboundWebhookEndpointResponse>(createResp.bodyAsText())
                    created.endpoint.receiverPath shouldBe "/api/v1/webhooks/inbound/${created.endpoint.id}"
                    created.endpoint.receiverPath shouldNotContain "evil.example.com"
                    created.endpoint.hasSecret shouldBe true

                    // GET never exposes plaintext secret
                    val listResp =
                        client.get("/api/v1/admin/webhooks/inbound") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    listResp.status shouldBe HttpStatusCode.OK
                    listResp.bodyAsText() shouldNotContain created.secret
                    val listed = MiruJson.decodeFromString<InboundWebhookListResponse>(listResp.bodyAsText())
                    listed.encryptionKeyConfigured shouldBe true
                    listed.endpoints.size shouldBe 1

                    // Rotate secret invalidates old token immediately
                    val rotateResp =
                        client.post("/api/v1/admin/webhooks/inbound/${created.endpoint.id}/rotate-secret") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    rotateResp.status shouldBe HttpStatusCode.OK
                    val rotated = MiruJson.decodeFromString<RotateInboundWebhookSecretResponse>(rotateResp.bodyAsText())
                    (rotated.secret != created.secret) shouldBe true

                    client
                        .post(created.endpoint.receiverPath) {
                            header(HttpHeaders.Authorization, "Bearer ${created.secret}")
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client
                        .post(created.endpoint.receiverPath) {
                            header(HttpHeaders.Authorization, "Bearer ${rotated.secret}")
                        }.status shouldBe HttpStatusCode.Accepted

                    // PATCH & DELETE blocked with 503 + Retry-After on standby follower
                    h.leadershipState.setLeader(false)
                    val followerPatch =
                        client.patch("/api/v1/admin/webhooks/inbound/${created.endpoint.id}") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateInboundWebhookEndpointRequest(enabled = false)))
                        }
                    followerPatch.status shouldBe HttpStatusCode.ServiceUnavailable
                    followerPatch.headers[HttpHeaders.RetryAfter] shouldBe "2"

                    h.leadershipState.setLeader(true)
                    client
                        .delete("/api/v1/admin/webhooks/inbound/${created.endpoint.id}") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }.status shouldBe HttpStatusCode.NoContent
                }
            }
        }

        test("enforces AuthAccess.INBOUND_WEBHOOK in AUTH_MODE=NONE, CSRF exemption, 415/413/429, TestPing, HMAC, and HA relay") {
            createInboundHarness(authMode = AuthMode.NONE, preAuthMaxFailures = 2, postAuthMaxRequests = 2).use { h ->
                testApplication {
                    application {
                        miruModule(
                            config = h.config,
                            serverOptions = HttpServerOptions(leadershipState = h.leadershipState),
                            auth = AuthRouteDeps(authService = h.authService),
                            operations =
                                OperationsRouteDeps(
                                    inboundWebhookService = h.inboundService,
                                    inboundWebhookRateLimiter = h.rateLimiter,
                                ),
                        )
                    }

                    // Provision HEADER_TOKEN and HMAC_SHA256 endpoints (AUTH_MODE=NONE lets admin CRUD run directly)
                    val hdrCreated =
                        MiruJson.decodeFromString<CreateInboundWebhookEndpointResponse>(
                            client
                                .post("/api/v1/admin/webhooks/inbound") {
                                    contentType(ContentType.Application.Json)
                                    setBody(
                                        MiruJson.encodeToString(
                                            CreateInboundWebhookEndpointRequest(
                                                name = "Header Hook",
                                                allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                                                authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                                                authHeaderName = "X-Hook-Secret",
                                            ),
                                        ),
                                    )
                                }.bodyAsText(),
                        )
                    val hmacCreated =
                        MiruJson.decodeFromString<CreateInboundWebhookEndpointResponse>(
                            client
                                .post("/api/v1/admin/webhooks/inbound") {
                                    contentType(ContentType.Application.Json)
                                    setBody(
                                        MiruJson.encodeToString(
                                            CreateInboundWebhookEndpointRequest(
                                                name = "HMAC Hook",
                                                allowedTopics = listOf(InboundWebhookTopic.REPORTED_ISSUES),
                                                authMode = InboundWebhookAuthMode.HMAC_SHA256,
                                            ),
                                        ),
                                    )
                                }.bodyAsText(),
                        )

                    // 1. Even in AUTH_MODE=NONE, missing credentials -> 401 Unauthorized (never relaxes!)
                    client
                        .post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.1")
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // 2. CsrfGuard exempts /api/v1/webhooks/inbound/* even with cross-site Origin (HEADER_TOKEN & HMAC)
                    //    while dot-segment traversal to /api/v1/admin/webhooks/inbound remains CSRF-blocked!
                    client
                        .post("/api/v1/webhooks/inbound/../admin/webhooks/inbound") {
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://evil.example.com")
                            contentType(ContentType.Application.Json)
                            setBody("{}")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Empty body with no Content-Type + cross-site Origin + X-Miru-Test: true -> 200 OK TestPing
                    val pingResp =
                        client.post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.10")
                            header("Sec-Fetch-Site", "cross-site")
                            header(HttpHeaders.Origin, "https://seerr.example.com")
                            header("X-Hook-Secret", hdrCreated.secret)
                            header("X-Miru-Test", "true")
                        }
                    pingResp.status shouldBe HttpStatusCode.OK
                    val pingBody = MiruJson.decodeFromString<InboundWebhookReceiptResponse>(pingResp.bodyAsText())
                    pingBody.status shouldBe "test_ping"
                    pingBody.topics shouldBe emptyList()
                    h.localTriggers shouldBe emptyList()

                    // Receipt immediately persisted on TestPing
                    val afterPing =
                        MiruJson.decodeFromString<InboundWebhookListResponse>(
                            client.get("/api/v1/admin/webhooks/inbound").bodyAsText(),
                        )
                    val pingedEp = afterPing.endpoints.single { it.id == hdrCreated.endpoint.id }
                    pingedEp.lastReceivedAtMs.shouldNotBeNull()
                    pingedEp.lastEventLabel shouldBe "test"

                    // 3. Non-identity Content-Encoding -> 415 Unsupported Media Type (even with >16 KiB body)
                    val gzipResp =
                        client.post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.11")
                            header(HttpHeaders.ContentEncoding, "gzip")
                            setBody(ByteArray(20_000) { 0x61 })
                        }
                    gzipResp.status shouldBe HttpStatusCode.UnsupportedMediaType

                    // 4. >16 KiB body -> 413 Payload Too Large; exact 16 KiB raw binary HMAC -> 202 Accepted
                    val oversizedResp =
                        client.post(hmacCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.12")
                            setBody(ByteArray(16_385) { 0x42 })
                        }
                    oversizedResp.status shouldBe HttpStatusCode.PayloadTooLarge

                    val exact16k = ByteArray(16_384) { idx -> (idx % 251).toByte() }
                    val tsSec = h.clockMs.get() / 1_000L
                    val hmacResp =
                        client.post(hmacCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.13")
                            header(HttpHeaders.ContentEncoding, "identity")
                            header("X-Miru-Timestamp", tsSec.toString())
                            header("X-Miru-Signature-256", signInboundRawBody(hmacCreated.secret, tsSec, exact16k))
                            setBody(exact16k)
                        }
                    hmacResp.status shouldBe HttpStatusCode.Accepted
                    val hmacBody = MiruJson.decodeFromString<InboundWebhookReceiptResponse>(hmacResp.bodyAsText())
                    hmacBody.topics shouldContainExactly listOf(InboundWebhookTopic.REPORTED_ISSUES)
                    hmacBody.relayed shouldBe false
                    h.localTriggers.map { it.topic } shouldContainExactly listOf(InboundWebhookTopic.REPORTED_ISSUES)

                    // 5. Attacker IP hitting pre-auth failure limit gets 429 + Retry-After WITHOUT exhausting valid endpoint quota
                    val wrongSecret = TestCredentials.webhookSecret(seed = "wrong-hdr-secret")
                    repeat(2) {
                        client
                            .post(hdrCreated.endpoint.receiverPath) {
                                header(HttpHeaders.XForwardedFor, "203.0.113.99")
                                header("X-Hook-Secret", wrongSecret)
                            }.status shouldBe HttpStatusCode.Unauthorized
                    }
                    val lockedIpResp =
                        client.post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "203.0.113.99")
                            header("X-Hook-Secret", hdrCreated.secret)
                        }
                    lockedIpResp.status shouldBe HttpStatusCode.TooManyRequests
                    lockedIpResp.headers[HttpHeaders.RetryAfter].shouldNotBeNull()

                    // Locked-out IP sending unsupported Content-Encoding gets 429 BEFORE 415/DB lookup,
                    // and flooding unsupported Content-Encoding trips the pre-auth failure lockout too.
                    client
                        .post("/api/v1/webhooks/inbound/aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa") {
                            header(HttpHeaders.XForwardedFor, "203.0.113.99")
                            header(HttpHeaders.ContentEncoding, "gzip")
                        }.status shouldBe HttpStatusCode.TooManyRequests

                    repeat(2) { idx ->
                        client
                            .post("/api/v1/webhooks/inbound/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbb0$idx") {
                                header(HttpHeaders.XForwardedFor, "203.0.113.100")
                                header(HttpHeaders.ContentEncoding, "gzip")
                            }.status shouldBe HttpStatusCode.UnsupportedMediaType
                    }
                    client
                        .post("/api/v1/webhooks/inbound/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbb99") {
                            header(HttpHeaders.XForwardedFor, "203.0.113.100")
                            header(HttpHeaders.ContentEncoding, "gzip")
                        }.status shouldBe HttpStatusCode.TooManyRequests

                    // Valid sender on clean IP still has remaining post-auth quota (used 1 of 2 on TestPing)
                    client
                        .post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.20")
                            header("X-Hook-Secret", hdrCreated.secret)
                        }.status shouldBe HttpStatusCode.Accepted
                    // 3rd authenticated request exceeds post-auth per-endpoint limit (2)
                    val epLimitResp =
                        client.post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.21")
                            header("X-Hook-Secret", hdrCreated.secret)
                        }
                    epLimitResp.status shouldBe HttpStatusCode.TooManyRequests
                    epLimitResp.headers[HttpHeaders.RetryAfter].shouldNotBeNull()

                    // 6. Follower mode (followerSafe): relays via TriggerRelayBus -> 202 (relayed=true), or 503 on failure
                    h.leadershipState.setLeader(false)
                    h.clockMs.addAndGet(65_000L) // clear rate-limit window
                    val relayedResp =
                        client.post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.30")
                            header("X-Hook-Secret", hdrCreated.secret)
                        }
                    relayedResp.status shouldBe HttpStatusCode.Accepted
                    MiruJson.decodeFromString<InboundWebhookReceiptResponse>(relayedResp.bodyAsText()).relayed shouldBe true
                    h.relayedTriggers.size shouldBe 1

                    h.failRelay.set(true)
                    val relayErrResp =
                        client.post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.31")
                            header("X-Hook-Secret", hdrCreated.secret)
                        }
                    relayErrResp.status shouldBe HttpStatusCode.ServiceUnavailable
                    relayErrResp.headers[HttpHeaders.RetryAfter] shouldBe "2"

                    // 7. Leader with stopped coordinator returns 503 + Retry-After instead of silently dropping with 202
                    h.leadershipState.setLeader(true)
                    h.clockMs.addAndGet(65_000L) // clear post-auth endpoint window
                    h.sinkStopped.set(true)
                    val stoppedResp =
                        client.post(hdrCreated.endpoint.receiverPath) {
                            header(HttpHeaders.XForwardedFor, "198.51.100.32")
                            header("X-Hook-Secret", hdrCreated.secret)
                        }
                    stoppedResp.status shouldBe HttpStatusCode.ServiceUnavailable
                    stoppedResp.headers[HttpHeaders.RetryAfter] shouldBe "2"

                    // 8. Admin receipts query endpoint exposes recorded failures (401/413/415/429/503) & successes
                    //    with secret-free diagnostics, status/endpoint filtering, and validation checks.
                    val badStatusResp = client.get("/api/v1/admin/webhooks/inbound/receipts?status=BOGUS")
                    badStatusResp.status shouldBe HttpStatusCode.BadRequest

                    val allReceiptsResp = client.get("/api/v1/admin/webhooks/inbound/receipts?limit=50")
                    allReceiptsResp.status shouldBe HttpStatusCode.OK
                    val allReceipts =
                        MiruJson.decodeFromString<InboundWebhookReceiptListResponse>(allReceiptsResp.bodyAsText())
                    (allReceipts.totalCount >= 4L) shouldBe true
                    allReceipts.items.any { it.status == InboundWebhookReceiptStatus.TEST_PING && it.httpStatus == 200 } shouldBe true
                    allReceipts.items.any { it.status == InboundWebhookReceiptStatus.ACCEPTED && it.httpStatus == 202 } shouldBe true
                    allReceipts.items.any { it.status == InboundWebhookReceiptStatus.FAILED && it.httpStatus == 401 } shouldBe true
                    allReceipts.items.any { it.status == InboundWebhookReceiptStatus.FAILED && it.httpStatus == 503 } shouldBe true
                    allReceipts.items.forEach { item ->
                        item.errorMessage.orEmpty() shouldNotContain hdrCreated.secret
                        item.errorMessage.orEmpty() shouldNotContain hmacCreated.secret
                    }

                    val failedOnlyResp =
                        client.get(
                            "/api/v1/admin/webhooks/inbound/receipts?status=FAILED&endpointId=${hdrCreated.endpoint.id}",
                        )
                    failedOnlyResp.status shouldBe HttpStatusCode.OK
                    val failedOnly =
                        MiruJson.decodeFromString<InboundWebhookReceiptListResponse>(failedOnlyResp.bodyAsText())
                    (failedOnly.totalCount >= 1L) shouldBe true
                    failedOnly.items.all {
                        it.status == InboundWebhookReceiptStatus.FAILED && it.endpointId == hdrCreated.endpoint.id
                    } shouldBe true
                }
            }
        }

        test("composite inbound-webhook-receiver lifecycle strictly orders coordinator before relay on start and reverse on stop") {
            val events = CopyOnWriteArrayList<String>()
            val coordinator =
                InboundTriggerCoordinator(
                    initialHandlers =
                        mapOf(
                            InboundWebhookTopic.MEDIA_REQUESTS to
                                listOf(
                                    InboundWebhookHandler {
                                        delay(50.milliseconds)
                                        events += "handler:completed"
                                        Unit.right()
                                    },
                                ),
                        ),
                    debounceDelay = 10.milliseconds,
                    minCooldown = 10.milliseconds,
                )
            val relayBus =
                object : TriggerRelayBus {
                    override suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit> = Unit.right()

                    override fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit = {}

                    override fun start() {
                        // Coordinator must already be running when relayBus.start() is invoked.
                        val accepted =
                            coordinator.submit(
                                InboundWebhookTrigger(
                                    endpointId = "ep-order",
                                    topic = InboundWebhookTopic.MEDIA_REQUESTS,
                                    receivedAtMs = 1L,
                                ),
                            ) == TriggerSubmissionResult.ACCEPTED
                        events += "relay:start(coordinatorAccepted=$accepted)"
                    }

                    override suspend fun stop() {
                        events += "relay:stop"
                    }
                }
            val dbForLifecycle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            val inboundService =
                InboundWebhookService(
                    repository = ExposedInboundWebhookRepository(dbForLifecycle),
                    triggerSink = coordinator,
                    triggerRelayBus = relayBus,
                )
            val components =
                InboundWebhookRuntimeComponents(
                    coordinator = coordinator,
                    rateLimiter = InboundWebhookRateLimiter(),
                    service = inboundService,
                    serverInboundWebhookService =
                        ServerInboundWebhookService(
                            mediaServerRepository = mockk(relaxed = true),
                            adapterResolver = ServerAdapterResolver.of(adapterForServer = { null }),
                            inboundWebhookService = inboundService,
                        ),
                    serverCompanionPluginService =
                        ServerCompanionPluginService(
                            mediaServerRepository = mockk(relaxed = true),
                            adapterResolver = ServerAdapterResolver.of(adapterForServer = { null }),
                            inboundWebhookService = inboundService,
                        ),
                    triggerRelayBus = relayBus,
                    unregisterRelayListener = {},
                )
            val lifecycle = components.toLeaderManagedLifecycle()
            lifecycle.start()
            delay(25.milliseconds) // handler is now in-flight
            lifecycle.stop()

            events.shouldContainExactly("relay:start(coordinatorAccepted=true)", "relay:stop", "handler:completed")
            components.toCloseable().close()
        }

        test(
            "createInboundWebhookRuntimeComponents wires topic handlers to syncAllAfterActive, " +
                "syncSourceAfterActive, and librarySyncTrigger",
        ) {
            val requestsCalled = CompletableDeferred<Boolean>()
            val targetedRequestCalled = CompletableDeferred<Pair<String, String>>()
            val issuesCalled = CompletableDeferred<Boolean>()
            val targetedIssueCalled = CompletableDeferred<Pair<String, String>>()
            val catalogServerCalled = CompletableDeferred<String?>()
            val sessionServerCalled = CompletableDeferred<String?>()
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            val persistenceRuntime =
                mockk<PersistenceRuntime> {
                    every { inboundWebhookRepository } returns ExposedInboundWebhookRepository(db)
                    every { mediaServerRepository } returns mockk(relaxed = true)
                }
            val requestSync =
                mockk<MediaRequestSyncService> {
                    coEvery { syncAllAfterActive(any()) } coAnswers {
                        val predicate = firstArg<() -> Boolean>()
                        requestsCalled.complete(predicate())
                        MediaRequestSyncSummary().right()
                    }
                    coEvery { syncSourceAfterActive(any(), any(), any()) } coAnswers {
                        targetedRequestCalled.complete(firstArg<String>() to secondArg<String>())
                        MediaRequestSyncSummary().right()
                    }
                }
            val issueSync =
                mockk<ReportedIssueSyncService> {
                    coEvery { syncAllAfterActive(any()) } coAnswers {
                        val predicate = firstArg<() -> Boolean>()
                        issuesCalled.complete(predicate())
                        ReportedIssueSyncSummary().right()
                    }
                    coEvery { syncSourceAfterActive(any(), any(), any()) } coAnswers {
                        targetedIssueCalled.complete(firstArg<String>() to secondArg<String>())
                        ReportedIssueSyncSummary().right()
                    }
                }
            val librarySyncTrigger =
                object : LibrarySyncTrigger {
                    private val summary =
                        LibrarySyncSummary(
                            mode = LibrarySyncMode.FAST,
                            syncedSections = 1,
                            totalItemsSynced = 0,
                            snapshotsCreated = 0,
                            prunedItems = 0,
                            syncedAtMs = 1L,
                        )

                    override suspend fun triggerSync(
                        deep: Boolean,
                        sectionKey: String?,
                    ) = summary.right()

                    override suspend fun triggerSync(
                        deep: Boolean,
                        sectionKey: String?,
                        serverId: String?,
                    ) = summary.also { catalogServerCalled.complete(serverId) }.right()
                }
            val cleanup = StartupCleanupStack()
            val appConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret(seed = "runtime-wire")),
                )
            val components =
                createInboundWebhookRuntimeComponents(
                    appConfig = appConfig,
                    persistenceRuntime = persistenceRuntime,
                    adapterResolver = ServerAdapterResolver.of(adapterForServer = { null }),
                    librarySyncTrigger = librarySyncTrigger,
                    sessionReconcileTrigger =
                        SessionReconcileTrigger { sid ->
                            sessionServerCalled.complete(sid)
                            Unit.right()
                        },
                    mediaRequestSyncService = requestSync,
                    reportedIssueSyncService = issueSync,
                    leadershipState = MutableLeadershipState(initialLeader = true),
                    triggerRelayBus = TriggerRelayBus.Noop,
                    metricsTelemetry = null,
                    cleanup = cleanup,
                )
            val lifecycle = components.toLeaderManagedLifecycle()
            lifecycle.start()
            try {
                components.coordinator.submit(
                    InboundWebhookTrigger(
                        endpointId = "ep-req",
                        topic = InboundWebhookTopic.MEDIA_REQUESTS,
                        receivedAtMs = 1L,
                    ),
                ) shouldBe TriggerSubmissionResult.ACCEPTED
                components.coordinator.submit(
                    InboundWebhookTrigger(
                        endpointId = "ep-req-silo",
                        topic = InboundWebhookTopic.MEDIA_REQUESTS,
                        sourceType = "silo",
                        sourceInstanceId = "silo-1",
                        receivedAtMs = 2L,
                    ),
                ) shouldBe TriggerSubmissionResult.ACCEPTED
                components.coordinator.submit(
                    InboundWebhookTrigger(
                        endpointId = "ep-iss",
                        topic = InboundWebhookTopic.REPORTED_ISSUES,
                        receivedAtMs = 3L,
                    ),
                ) shouldBe TriggerSubmissionResult.ACCEPTED
                components.coordinator.submit(
                    InboundWebhookTrigger(
                        endpointId = "ep-iss-silo",
                        topic = InboundWebhookTopic.REPORTED_ISSUES,
                        sourceType = "silo",
                        sourceInstanceId = "silo-1",
                        receivedAtMs = 4L,
                    ),
                ) shouldBe TriggerSubmissionResult.ACCEPTED
                components.coordinator.submit(
                    InboundWebhookTrigger(
                        endpointId = "ep-cat-silo",
                        topic = InboundWebhookTopic.LIBRARY_CATALOG,
                        sourceType = "silo",
                        sourceInstanceId = "silo-1",
                        receivedAtMs = 5L,
                    ),
                ) shouldBe TriggerSubmissionResult.ACCEPTED
                components.coordinator.submit(
                    InboundWebhookTrigger(
                        endpointId = "ep-sess-silo",
                        topic = InboundWebhookTopic.LIVE_SESSIONS,
                        sourceType = "silo",
                        sourceInstanceId = "silo-1",
                        receivedAtMs = 6L,
                    ),
                ) shouldBe TriggerSubmissionResult.ACCEPTED

                withTimeout(10.seconds) {
                    requestsCalled.await() shouldBe true
                    targetedRequestCalled.await() shouldBe ("silo" to "silo-1")
                    issuesCalled.await() shouldBe true
                    targetedIssueCalled.await() shouldBe ("silo" to "silo-1")
                    catalogServerCalled.await() shouldBe "silo-1"
                    sessionServerCalled.await() shouldBe "silo-1"
                }
            } finally {
                lifecycle.stop()
                components.toCloseable().close()
                db.close()
            }
        }

        test("builtInInboundWebhookClassifiers gates Seerr classifier on ENABLE_SEERR_INTEGRATION") {
            val baseConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret(seed = "classifier-gate")),
                )

            val disabledKeys =
                builtInInboundWebhookClassifiers(
                    baseConfig.copy(integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = false))),
                ).map { it.classifierKey }
            disabledKeys shouldContainExactly listOf("generic", "silo")

            val enabledKeys =
                builtInInboundWebhookClassifiers(
                    baseConfig.copy(integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = true))),
                ).map { it.classifierKey }
            enabledKeys shouldContainExactly listOf("generic", "silo", "seerr")
        }
    })
