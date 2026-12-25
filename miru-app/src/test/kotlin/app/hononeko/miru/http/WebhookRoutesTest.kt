package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryStatus
import app.hononeko.miru.persistence.model.WebhookServerScope
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookDeliveryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.service.WebhookService
import app.hononeko.miru.webhook.delivery.WebhookDispatcher
import app.hononeko.miru.webhook.WebhookPayload
import app.hononeko.miru.webhook.WebhookServerPayload
import app.hononeko.miru.webhook.delivery.createWebhookHttpClient
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps

private const val ROUTES_TEST_ENC_KEY = "webhook-routes-test-encryption-key-32-chars"

private class WebhookRoutesHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val scope: CoroutineScope,
    val httpClient: io.ktor.client.HttpClient,
    val authService: AuthService,
    val mediaServerRepo: ExposedMediaServerRepository,
    val targetRepo: ExposedWebhookTargetRepository,
    val deliveryRepo: ExposedWebhookDeliveryRepository,
    val webhookService: WebhookService,
    val appConfig: AppConfig,
    val capturedUrls: MutableList<String>,
    val capturedAuthHeaders: MutableList<String?>,
    val capturedBodies: MutableList<String>,
) : AutoCloseable {
    override fun close() {
        httpClient.close()
        scope.cancel()
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createWebhookRoutesHarness(encryptionKey: String? = ROUTES_TEST_ENC_KEY): WebhookRoutesHarness {
    val dir = Files.createTempDirectory("miru-webhook-routes-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = "super-secret-session-signing-key-32-chars",
        )
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = ExposedUserRepository(handle),
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val capturedUrls = mutableListOf<String>()
    val capturedAuthHeaders = mutableListOf<String?>()
    val capturedBodies = mutableListOf<String>()
    val httpClient =
        createWebhookHttpClient(
            engine =
                MockEngine { request ->
                    capturedUrls += request.url.toString()
                    capturedAuthHeaders += request.headers["Authorization"]
                    capturedBodies += request.body.toByteArray().decodeToString()
                    respond(content = """{"received":true}""", status = HttpStatusCode.OK)
                },
        )
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val mediaServerRepo = ExposedMediaServerRepository(handle)
    val targetRepo = ExposedWebhookTargetRepository(handle)
    val deliveryRepo = ExposedWebhookDeliveryRepository(handle)
    val dispatcher =
        WebhookDispatcher(
            httpClientProvider = { httpClient },
            deliveryRepository = deliveryRepo,
            encryptionKey = encryptionKey,
            appVersion = "1.0.0-test",
            scope = scope,
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("192.168.1.99")) },
            delayFn = {},
        )
    val webhookService =
        WebhookService(
            targetRepository = targetRepo,
            deliveryRepository = deliveryRepo,
            dispatcher = dispatcher,
            encryptionKey = encryptionKey,
            serverInfoProvider = { WebhookServerPayload("srv-1", "Test Plex") },
            serverInfoByIdProvider = { id ->
                mediaServerRepo.findById(id).getOrNull()?.let {
                    WebhookServerPayload(id = it.id, name = it.name, externalUrl = it.externalUrl)
                }
            },
            mediaServerRepository = mediaServerRepo,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
            security = SecurityConfig(encryptionKey = encryptionKey),
        )
    return WebhookRoutesHarness(
        tempDir = dir,
        dbHandle = handle,
        scope = scope,
        httpClient = httpClient,
        authService = authService,
        mediaServerRepo = mediaServerRepo,
        targetRepo = targetRepo,
        deliveryRepo = deliveryRepo,
        webhookService = webhookService,
        appConfig = appConfig,
        capturedUrls = capturedUrls,
        capturedAuthHeaders = capturedAuthHeaders,
        capturedBodies = capturedBodies,
    )
}

class WebhookRoutesTest :
    FunSpec({
        test("enforces ADMIN RBAC and supports full CRUD, secret redaction, test delivery, filtering, and delete") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()
                h.authService
                    .createAccount(username = "viewer", password = "ViewerPass1234", role = MiruRole.USER)
                    .shouldBeRight()
                val viewerLogin = h.authService.login("viewer", "ViewerPass1234").shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    // Unauthenticated -> 401, non-admin -> 403
                    client.get("/api/v1/admin/webhooks").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/admin/webhooks") { cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden

                    val emptyRes =
                        client.get("/api/v1/admin/webhooks") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                    emptyRes.status shouldBe HttpStatusCode.OK
                    val emptyList = MiruJson.decodeFromString<WebhookTargetsResponse>(emptyRes.bodyAsText())
                    emptyList.targets.shouldBeEmpty()
                    emptyList.encryptionKeyConfigured shouldBe true

                    val createReq =
                        CreateWebhookTargetRequest(
                            name = "Homelab Notifier",
                            url = "http://notifier.media.svc.cluster.local:8080/hook?token=secret-query-param",
                            enabled = false,
                            subscribedEvents = listOf("stream.terminated", "transcode.started"),
                            signingSecret = "top-secret-hmac-key",
                            authHeaderName = "Authorization",
                            authHeaderValue = "Bearer secret-bearer-token",
                            cooldownSeconds = 45,
                            concurrentStreamThreshold = 4,
                            bufferingSpikeThreshold = 4,
                            bufferingWindowSeconds = 90,
                            transcode4kOnly = true,
                        )
                    createReq.toString() shouldNotContain "top-secret-hmac-key"
                    createReq.toString() shouldNotContain "secret-bearer-token"
                    createReq.toString() shouldNotContain "secret-query-param"

                    val createdRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(CreateWebhookTargetRequest.serializer(), createReq))
                        }
                    createdRes.status shouldBe HttpStatusCode.Created
                    val createdRawBody = createdRes.bodyAsText()
                    createdRawBody shouldNotContain "top-secret-hmac-key"
                    createdRawBody shouldNotContain "secret-bearer-token"
                    createdRawBody shouldNotContain "secret-query-param"

                    val created = MiruJson.decodeFromString<WebhookTargetDto>(createdRawBody)
                    created.name shouldBe "Homelab Notifier"
                    created.url shouldBe "http://notifier.media.svc.cluster.local:8080/hook?***"
                    created.enabled shouldBe false
                    created.subscribedEvents shouldContainExactly listOf("transcode.started", "stream.terminated")
                    created.hasSigningSecret shouldBe true
                    created.authHeaderName shouldBe "Authorization"
                    created.hasAuthHeader shouldBe true
                    created.transcode4kOnly shouldBe true

                    // Test endpoint works synchronously even on disabled target
                    val testRes =
                        client.post("/api/v1/admin/webhooks/${created.id}/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    testRes.status shouldBe HttpStatusCode.OK
                    val delivery = MiruJson.decodeFromString<WebhookDeliveryDto>(testRes.bodyAsText())
                    delivery.eventType shouldBe "webhook.test"
                    delivery.status shouldBe WebhookDeliveryStatus.DELIVERED
                    delivery.httpStatus shouldBe 200
                    delivery.attemptCount shouldBe 1
                    h.capturedUrls.last() shouldContain "token=secret-query-param"
                    h.capturedAuthHeaders.last() shouldBe "Bearer secret-bearer-token"

                    // PATCH without url preserves original query-parameter URL; clearing secrets works
                    val patchReq =
                        UpdateWebhookTargetRequest(
                            enabled = true,
                            clearSigningSecret = true,
                            clearAuthHeader = true,
                            cooldownSeconds = 120,
                        )
                    patchReq.toString() shouldNotContain "secret"
                    val patchedRes =
                        client.patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(UpdateWebhookTargetRequest.serializer(), patchReq))
                        }
                    patchedRes.status shouldBe HttpStatusCode.OK
                    val patched = MiruJson.decodeFromString<WebhookTargetDto>(patchedRes.bodyAsText())
                    patched.enabled shouldBe true
                    patched.hasSigningSecret shouldBe false
                    patched.hasAuthHeader shouldBe false
                    patched.authHeaderName.shouldBeNull()
                    patched.url shouldBe "http://notifier.media.svc.cluster.local:8080/hook?***"
                    patched.cooldownSeconds shouldBe 120

                    val deliveriesRes =
                        client.get("/api/v1/admin/webhooks/deliveries?targetId=${created.id}&eventType=webhook.test&status=DELIVERED") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    deliveriesRes.status shouldBe HttpStatusCode.OK
                    val deliveriesPage = MiruJson.decodeFromString<WebhookDeliveriesResponse>(deliveriesRes.bodyAsText())
                    deliveriesPage.totalCount shouldBe 1L
                    deliveriesPage.items shouldHaveSize 1

                    client
                        .get("/api/v1/admin/webhooks/deliveries?status=BOGUS") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/admin/webhooks/deliveries?eventType=bogus.event") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/admin/webhooks/deliveries?limit=500") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    client
                        .delete("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NoContent
                    client
                        .delete("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound
                    client
                        .post("/api/v1/admin/webhooks/missing/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("requires MIRU_ENCRYPTION_KEY for secrets/auth headers while allowing plain targets without it, and validates inputs") {
            createWebhookRoutesHarness(encryptionKey = null).use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    // Plain target without secrets works cleanly without MIRU_ENCRYPTION_KEY
                    val plainRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Plain Hook",
                                        url = "http://192.168.1.50:8080/hook",
                                        subscribedEvents = listOf("server.unreachable"),
                                    ),
                                ),
                            )
                        }
                    plainRes.status shouldBe HttpStatusCode.Created

                    // Target with signingSecret fails with clear MIRU_ENCRYPTION_KEY error
                    val secretRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Signed Hook",
                                        url = "http://192.168.1.50:8080/hook",
                                        subscribedEvents = listOf("transcode.started"),
                                        signingSecret = "my-secret",
                                    ),
                                ),
                            )
                        }
                    secretRes.status shouldBe HttpStatusCode.BadRequest
                    secretRes.bodyAsText() shouldContain "MIRU_ENCRYPTION_KEY"

                    // Blocked SSRF metadata URL -> 400
                    val ssrfRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "IMDS",
                                        url = "http://169.254.169.254/latest/meta-data/",
                                        subscribedEvents = listOf("transcode.started"),
                                    ),
                                ),
                            )
                        }
                    ssrfRes.status shouldBe HttpStatusCode.BadRequest

                    // Out-of-range thresholds -> 400
                    val badThresholdRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Bad Thresholds",
                                        url = "https://hooks.example.com/miru",
                                        subscribedEvents = listOf("transcode.started"),
                                        cooldownSeconds = -1,
                                        concurrentStreamThreshold = 1,
                                        bufferingSpikeThreshold = 99,
                                        bufferingWindowSeconds = 5,
                                    ),
                                ),
                            )
                        }
                    badThresholdRes.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("accepts every webhook field and delivery page at its limits, and rejects one past them with a 400") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    suspend fun create(body: String) =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(body)
                        }

                    fun json(request: CreateWebhookTargetRequest) =
                        MiruJson.encodeToString(CreateWebhookTargetRequest.serializer(), request)

                    val base =
                        CreateWebhookTargetRequest(
                            name = "Hook",
                            url = "http://192.168.1.50/h",
                            subscribedEvents = listOf("transcode.started"),
                        )
                    val urlPrefix = "http://192.168.1.50/"
                    val accepted =
                        listOf(
                            base.copy(name = "n".repeat(100)),
                            base.copy(url = urlPrefix + "a".repeat(2048 - urlPrefix.length)),
                            base.copy(url = "http://192.168.1.50:1/h"),
                            base.copy(url = "http://192.168.1.50:65535/h"),
                            base.copy(signingSecret = "s"),
                            base.copy(signingSecret = "s".repeat(512)),
                            base.copy(authHeaderName = "X", authHeaderValue = "v"),
                            base.copy(authHeaderName = "X".repeat(128), authHeaderValue = "v".repeat(2048)),
                            base.copy(cooldownSeconds = WebhookTargetRecord.MIN_COOLDOWN_SECONDS),
                            base.copy(cooldownSeconds = WebhookTargetRecord.MAX_COOLDOWN_SECONDS),
                            base.copy(concurrentStreamThreshold = WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD),
                            base.copy(concurrentStreamThreshold = WebhookTargetRecord.MAX_CONCURRENT_STREAM_THRESHOLD),
                            base.copy(bufferingSpikeThreshold = WebhookTargetRecord.MIN_BUFFERING_SPIKE_THRESHOLD),
                            base.copy(bufferingSpikeThreshold = WebhookTargetRecord.MAX_BUFFERING_SPIKE_THRESHOLD),
                            base.copy(bufferingWindowSeconds = WebhookTargetRecord.MIN_BUFFERING_WINDOW_SECONDS),
                            base.copy(bufferingWindowSeconds = WebhookTargetRecord.MAX_BUFFERING_WINDOW_SECONDS),
                            base.copy(staleMediaUnwatchedDays = WebhookTargetRecord.MIN_STALE_MEDIA_UNWATCHED_DAYS),
                            base.copy(staleMediaUnwatchedDays = WebhookTargetRecord.MAX_STALE_MEDIA_UNWATCHED_DAYS),
                        )
                    for (request in accepted) {
                        create(json(request)).shouldHaveStatus(HttpStatusCode.Created)
                    }

                    val rejected =
                        listOf(
                            base.copy(name = "") to "name",
                            base.copy(name = "n".repeat(101)) to "name",
                            base.copy(url = "") to "url",
                            base.copy(url = urlPrefix + "a".repeat(2049 - urlPrefix.length)) to "url",
                            base.copy(url = "http://192.168.1.50:0/h") to "url",
                            base.copy(url = "http://192.168.1.50:65536/h") to "url",
                            base.copy(signingSecret = "   ") to "signingSecret",
                            base.copy(signingSecret = "s".repeat(513)) to "signingSecret",
                            base.copy(authHeaderName = "X".repeat(129), authHeaderValue = "v") to "authHeaderName",
                            base.copy(authHeaderName = "X", authHeaderValue = "v".repeat(2049)) to "authHeaderValue",
                            base.copy(cooldownSeconds = WebhookTargetRecord.MIN_COOLDOWN_SECONDS - 1) to "cooldownSeconds",
                            base.copy(cooldownSeconds = WebhookTargetRecord.MAX_COOLDOWN_SECONDS + 1) to "cooldownSeconds",
                            base.copy(concurrentStreamThreshold = WebhookTargetRecord.MIN_CONCURRENT_STREAM_THRESHOLD - 1) to
                                "concurrentStreamThreshold",
                            base.copy(concurrentStreamThreshold = WebhookTargetRecord.MAX_CONCURRENT_STREAM_THRESHOLD + 1) to
                                "concurrentStreamThreshold",
                            base.copy(bufferingSpikeThreshold = WebhookTargetRecord.MIN_BUFFERING_SPIKE_THRESHOLD - 1) to
                                "bufferingSpikeThreshold",
                            base.copy(bufferingSpikeThreshold = WebhookTargetRecord.MAX_BUFFERING_SPIKE_THRESHOLD + 1) to
                                "bufferingSpikeThreshold",
                            base.copy(bufferingWindowSeconds = WebhookTargetRecord.MIN_BUFFERING_WINDOW_SECONDS - 1) to
                                "bufferingWindowSeconds",
                            base.copy(bufferingWindowSeconds = WebhookTargetRecord.MAX_BUFFERING_WINDOW_SECONDS + 1) to
                                "bufferingWindowSeconds",
                            base.copy(staleMediaUnwatchedDays = WebhookTargetRecord.MIN_STALE_MEDIA_UNWATCHED_DAYS - 1) to
                                "staleMediaUnwatchedDays",
                            base.copy(staleMediaUnwatchedDays = WebhookTargetRecord.MAX_STALE_MEDIA_UNWATCHED_DAYS + 1) to
                                "staleMediaUnwatchedDays",
                        )
                    for ((request, field) in rejected) {
                        create(json(request)).shouldBeProblem(field = field)
                    }
                    // Numbers that do not fit an Int never reach validation
                    val overflowJson =
                        json(base).replace(
                            oldValue = """"name":""",
                            newValue = """"cooldownSeconds":2147483648,"name":""",
                        )
                    create(overflowJson).shouldBeProblem()
                    h.targetRepo.findAll().shouldBeRight() shouldHaveSize accepted.size

                    suspend fun deliveries(query: String) =
                        client.get("/api/v1/admin/webhooks/deliveries?$query") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }

                    for (query in listOf("limit=1", "limit=${WebhookDeliveryFilter.MAX_LIMIT}", "offset=0", "offset=${Int.MAX_VALUE}")) {
                        deliveries(query).shouldHaveStatus(HttpStatusCode.OK)
                    }
                    val rejectedPages =
                        listOf(
                            "limit=0" to "limit",
                            "limit=${WebhookDeliveryFilter.MAX_LIMIT + 1}" to "limit",
                            "limit=2147483648" to "limit",
                            "offset=-1" to "offset",
                            "offset=2147483648" to "offset",
                        )
                    for ((query, field) in rejectedPages) {
                        deliveries(query).shouldBeProblem(field = field)
                    }
                }
            }
        }

        test("validates auth header pairing, conflicting secret flags, event names, and delivery query params") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    val invalidCreateBodies =
                        listOf(
                            CreateWebhookTargetRequest(
                                name = "   ",
                                url = "http://192.168.1.50/h",
                                subscribedEvents = listOf("transcode.started"),
                            ),
                            CreateWebhookTargetRequest(
                                name = "NoEvents",
                                url = "http://192.168.1.50/h",
                                subscribedEvents = emptyList(),
                            ),
                            CreateWebhookTargetRequest(
                                name = "BadEvent",
                                url = "http://192.168.1.50/h",
                                subscribedEvents = listOf("unknown.evt"),
                            ),
                            CreateWebhookTargetRequest(
                                name = "MissingHeaderVal",
                                url = "http://192.168.1.50/h",
                                subscribedEvents = listOf("transcode.started"),
                                authHeaderName = "X-Api-Key",
                            ),
                            CreateWebhookTargetRequest(
                                name = "MissingHeaderName",
                                url = "http://192.168.1.50/h",
                                subscribedEvents = listOf("transcode.started"),
                                authHeaderValue = "secret",
                            ),
                        )
                    for (req in invalidCreateBodies) {
                        client
                            .post("/api/v1/admin/webhooks") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(CreateWebhookTargetRequest.serializer(), req))
                            }.status shouldBe HttpStatusCode.BadRequest
                    }

                    val created =
                        MiruJson.decodeFromString<WebhookTargetDto>(
                            client
                                .post("/api/v1/admin/webhooks") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                    contentType(ContentType.Application.Json)
                                    setBody(
                                        MiruJson.encodeToString(
                                            CreateWebhookTargetRequest.serializer(),
                                            CreateWebhookTargetRequest(
                                                name = "Base",
                                                url = "http://192.168.1.50/h",
                                                subscribedEvents = listOf("transcode.started"),
                                            ),
                                        ),
                                    )
                                }.bodyAsText(),
                        )

                    val invalidPatches =
                        listOf(
                            UpdateWebhookTargetRequest(signingSecret = "abc", clearSigningSecret = true),
                            UpdateWebhookTargetRequest(authHeaderName = "X-Api-Key", clearAuthHeader = true),
                            UpdateWebhookTargetRequest(authHeaderName = "X-Api-Key"),
                            UpdateWebhookTargetRequest(authHeaderValue = "val-only"),
                        )
                    for (req in invalidPatches) {
                        client
                            .patch("/api/v1/admin/webhooks/${created.id}") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(MiruJson.encodeToString(UpdateWebhookTargetRequest.serializer(), req))
                            }.status shouldBe HttpStatusCode.BadRequest
                    }

                    // Valid secret & auth header rotation on PATCH
                    client
                        .patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(
                                        signingSecret = "rotated-secret",
                                        authHeaderName = "X-Api-Key",
                                        authHeaderValue = "rotated-key",
                                    ),
                                ),
                            )
                        }.status shouldBe HttpStatusCode.OK

                    // Invalid non-numeric query parameters -> 400
                    client
                        .get("/api/v1/admin/webhooks/deliveries?limit=abc") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/admin/webhooks/deliveries?offset=xyz") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/admin/webhooks/deliveries?offset=-1") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("accepts playback.watched in target CRUD and delivery eventType filter") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()
                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    val createdRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Watched Notifier",
                                        url = "http://192.168.1.50/watched",
                                        subscribedEvents = listOf("playback.watched"),
                                    ),
                                ),
                            )
                        }
                    createdRes.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<WebhookTargetDto>(createdRes.bodyAsText())
                    created.subscribedEvents shouldContainExactly listOf("playback.watched")

                    val patchedRes =
                        client.patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(
                                        subscribedEvents = listOf("playback.watched", "transcode.started"),
                                    ),
                                ),
                            )
                        }
                    patchedRes.status shouldBe HttpStatusCode.OK
                    val patched = MiruJson.decodeFromString<WebhookTargetDto>(patchedRes.bodyAsText())
                    patched.subscribedEvents shouldContainExactly listOf("transcode.started", "playback.watched")

                    val deliveriesRes =
                        client.get("/api/v1/admin/webhooks/deliveries?eventType=playback.watched") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    deliveriesRes.status shouldBe HttpStatusCode.OK
                    val page = MiruJson.decodeFromString<WebhookDeliveriesResponse>(deliveriesRes.bodyAsText())
                    page.items.shouldBeEmpty()
                }
            }
        }

        test("supports serverScope CRUD, scoped test delivery, validation errors, and fail-closed PATCH after server removal") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()
                h.mediaServerRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Homelab Plex",
                            serverType = "plex",
                            machineId = "mach-plex",
                            baseUrl = "http://plex.local:32400",
                            externalUrl = "https://plex.example.com",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                h.mediaServerRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Studio Jellyfin",
                            serverType = "jellyfin",
                            machineId = "mach-jf",
                            baseUrl = "http://jf.local:8096",
                            externalUrl = null,
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    // Validation failures on POST
                    val emptySelectedRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Bad Empty Selected",
                                        url = "http://192.168.1.50/hook",
                                        subscribedEvents = listOf("transcode.started"),
                                        serverScope = WebhookServerScope.SELECTED,
                                        serverIds = emptyList(),
                                    ),
                                ),
                            )
                        }
                    emptySelectedRes.status shouldBe HttpStatusCode.BadRequest
                    emptySelectedRes.bodyAsText() shouldContain "serverIds"

                    val unknownServerRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Bad Unknown Server",
                                        url = "http://192.168.1.50/hook",
                                        subscribedEvents = listOf("transcode.started"),
                                        serverScope = WebhookServerScope.SELECTED,
                                        serverIds = listOf("srv-does-not-exist"),
                                    ),
                                ),
                            )
                        }
                    unknownServerRes.status shouldBe HttpStatusCode.BadRequest
                    unknownServerRes.bodyAsText() shouldContain "srv-does-not-exist"

                    val blankServerIdRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Bad Blank Server",
                                        url = "http://192.168.1.50/hook",
                                        subscribedEvents = listOf("transcode.started"),
                                        serverScope = WebhookServerScope.SELECTED,
                                        serverIds = listOf("   "),
                                    ),
                                ),
                            )
                        }
                    blankServerIdRes.status shouldBe HttpStatusCode.BadRequest
                    blankServerIdRes.bodyAsText() shouldContain "serverIds"

                    val allWithIdsRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Bad All With IDs",
                                        url = "http://192.168.1.50/hook",
                                        subscribedEvents = listOf("transcode.started"),
                                        serverScope = WebhookServerScope.ALL,
                                        serverIds = listOf("srv-jf"),
                                    ),
                                ),
                            )
                        }
                    allWithIdsRes.status shouldBe HttpStatusCode.BadRequest
                    allWithIdsRes.bodyAsText() shouldContain "serverIds"

                    // Create SELECTED target scoped to srv-jf
                    val createRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Jellyfin Alerts",
                                        url = "http://192.168.1.50/jf",
                                        subscribedEvents = listOf("transcode.started"),
                                        serverScope = WebhookServerScope.SELECTED,
                                        serverIds = listOf("srv-jf", "srv-jf"),
                                    ),
                                ),
                            )
                        }
                    createRes.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<WebhookTargetDto>(createRes.bodyAsText())
                    created.serverScope shouldBe WebhookServerScope.SELECTED
                    created.serverIds shouldContainExactly listOf("srv-jf")

                    // Send Test resolves scoped server info (srv-jf, not default srv-1)
                    val testRes =
                        client.post("/api/v1/admin/webhooks/${created.id}/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    testRes.status shouldBe HttpStatusCode.OK
                    val testPayload = MiruJson.decodeFromString<WebhookPayload>(h.capturedBodies.last())
                    testPayload.server?.id shouldBe "srv-jf"
                    testPayload.server?.name shouldBe "Studio Jellyfin"

                    // PATCH switching SELECTED -> ALL clears serverIds
                    val toAllRes =
                        client.patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(serverScope = WebhookServerScope.ALL),
                                ),
                            )
                        }
                    toAllRes.status shouldBe HttpStatusCode.OK
                    val asAll = MiruJson.decodeFromString<WebhookTargetDto>(toAllRes.bodyAsText())
                    asAll.serverScope shouldBe WebhookServerScope.ALL
                    asAll.serverIds.shouldBeEmpty()

                    // PATCH switching ALL -> SELECTED without serverIds fails with 400
                    val badSwitchRes =
                        client.patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(serverScope = WebhookServerScope.SELECTED),
                                ),
                            )
                        }
                    badSwitchRes.status shouldBe HttpStatusCode.BadRequest
                    badSwitchRes.bodyAsText() shouldContain "serverIds"

                    // PATCH back to SELECTED with srv-jf, then delete srv-jf from media_servers
                    val reselectRes =
                        client.patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(
                                        serverScope = WebhookServerScope.SELECTED,
                                        serverIds = listOf("srv-jf"),
                                    ),
                                ),
                            )
                        }
                    reselectRes.status shouldBe HttpStatusCode.OK
                    h.mediaServerRepo.delete("srv-jf").shouldBeRight() shouldBe true

                    // Partial PATCH omitting serverScope/serverIds preserves fail-closed SELECTED + empty serverIds
                    val disableRes =
                        client.patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(enabled = false),
                                ),
                            )
                        }
                    disableRes.status shouldBe HttpStatusCode.OK
                    val disabled = MiruJson.decodeFromString<WebhookTargetDto>(disableRes.bodyAsText())
                    disabled.enabled shouldBe false
                    disabled.serverScope shouldBe WebhookServerScope.SELECTED
                    disabled.serverIds.shouldBeEmpty()
                }
            }
        }

        test("supports transcodeSwOnly, bandwidthThresholdMbps, bandwidthWanOnly, and expanded event types with validation") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()
                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    // Reject bandwidthThresholdMbps out of bounds (0 and 10_001)
                    for (invalidMbps in listOf(0, 10_001)) {
                        val badRes =
                            client.post("/api/v1/admin/webhooks") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        CreateWebhookTargetRequest.serializer(),
                                        CreateWebhookTargetRequest(
                                            name = "Bad BW",
                                            url = "http://192.168.1.50/bw",
                                            subscribedEvents = listOf("bandwidth.threshold"),
                                            bandwidthThresholdMbps = invalidMbps,
                                        ),
                                    ),
                                )
                            }
                        badRes.status shouldBe HttpStatusCode.BadRequest
                        badRes.bodyAsText() shouldContain "bandwidthThresholdMbps"
                    }

                    // Create with new events + filters
                    val createRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Expanded Ops Hook",
                                        url = "http://192.168.1.50/ops",
                                        subscribedEvents =
                                            listOf(
                                                "playback.started",
                                                "library.item_added",
                                                "library.stale_media_detected",
                                                "bandwidth.threshold",
                                                "guardrail.warned",
                                                "auth.rate_limited",
                                            ),
                                        transcodeSwOnly = true,
                                        bandwidthThresholdMbps = 75,
                                        bandwidthWanOnly = false,
                                        staleMediaUnwatchedDays = 90,
                                    ),
                                ),
                            )
                        }
                    createRes.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<WebhookTargetDto>(createRes.bodyAsText())
                    created.transcodeSwOnly shouldBe true
                    created.bandwidthThresholdMbps shouldBe 75
                    created.bandwidthWanOnly shouldBe false
                    created.staleMediaUnwatchedDays shouldBe 90

                    // PATCH updates bandwidthThresholdMbps, staleMediaUnwatchedDays, and toggles flags
                    val patchRes =
                        client.patch("/api/v1/admin/webhooks/${created.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(
                                        transcodeSwOnly = false,
                                        bandwidthThresholdMbps = 120,
                                        bandwidthWanOnly = true,
                                        staleMediaUnwatchedDays = 365,
                                    ),
                                ),
                            )
                        }
                    patchRes.status shouldBe HttpStatusCode.OK
                    val patched = MiruJson.decodeFromString<WebhookTargetDto>(patchRes.bodyAsText())
                    patched.transcodeSwOnly shouldBe false
                    patched.bandwidthThresholdMbps shouldBe 120
                    patched.bandwidthWanOnly shouldBe true
                    patched.staleMediaUnwatchedDays shouldBe 365
                }
            }
        }

        test("POST /api/v1/admin/webhooks/test dispatches draft webhook without persisting target or delivery") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()
                h.authService
                    .createAccount(username = "viewer", password = "ViewerPass1234", role = MiruRole.USER)
                    .shouldBeRight()
                val viewerLogin = h.authService.login("viewer", "ViewerPass1234").shouldBeRight()

                val draftReq =
                    TestWebhookDraftRequest(
                        name = "Draft Notifier",
                        url = "http://notifier.media.svc.cluster.local:8080/hook?token=secret-draft-token",
                        signingSecret = "draft-hmac-secret",
                        authHeaderName = "Authorization",
                        authHeaderValue = "Bearer draft-bearer-secret",
                        serverScope = WebhookServerScope.ALL,
                    )
                draftReq.toString() shouldNotContain "draft-hmac-secret"
                draftReq.toString() shouldNotContain "draft-bearer-secret"
                draftReq.toString() shouldNotContain "secret-draft-token"

                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    // 401 unauthenticated, 403 non-admin
                    client
                        .post("/api/v1/admin/webhooks/test") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(TestWebhookDraftRequest.serializer(), draftReq))
                        }.status shouldBe HttpStatusCode.Unauthorized
                    client
                        .post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(TestWebhookDraftRequest.serializer(), draftReq))
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 200 happy path
                    val testRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(TestWebhookDraftRequest.serializer(), draftReq))
                        }
                    testRes.status shouldBe HttpStatusCode.OK
                    val delivery = MiruJson.decodeFromString<WebhookDeliveryDto>(testRes.bodyAsText())
                    delivery.status shouldBe WebhookDeliveryStatus.DELIVERED
                    delivery.targetId shouldBe "draft"
                    delivery.targetName shouldBe "Draft Notifier"
                    delivery.eventType shouldBe "webhook.test"
                    delivery.httpStatus shouldBe 200
                    delivery.attemptCount shouldBe 1
                    delivery.errorMessage.shouldBeNull()

                    h.capturedUrls shouldContainExactly
                        listOf("http://notifier.media.svc.cluster.local:8080/hook?token=secret-draft-token")
                    h.capturedAuthHeaders shouldContainExactly listOf("Bearer draft-bearer-secret")
                    h.capturedBodies shouldHaveSize 1
                    h.capturedBodies.first() shouldContain "\"webhook.test\""

                    // Neither target nor delivery log row is persisted
                    h.targetRepo.findAll().shouldBeRight().shouldBeEmpty()
                    h.deliveryRepo.query(WebhookDeliveryFilter()).shouldBeRight().items.shouldBeEmpty()

                    // 400 validation errors: bad URL, unpaired auth header, control char in secret
                    val badUrlRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    TestWebhookDraftRequest.serializer(),
                                    TestWebhookDraftRequest(url = "ftp://example.com/hook"),
                                ),
                            )
                        }
                    badUrlRes.status shouldBe HttpStatusCode.BadRequest

                    val unpairedHeaderRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    TestWebhookDraftRequest.serializer(),
                                    TestWebhookDraftRequest(
                                        url = "http://192.168.1.50/hook",
                                        authHeaderName = "X-Api-Key",
                                    ),
                                ),
                            )
                        }
                    unpairedHeaderRes.status shouldBe HttpStatusCode.BadRequest

                    val badSecretRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    TestWebhookDraftRequest.serializer(),
                                    TestWebhookDraftRequest(
                                        url = "http://192.168.1.50/hook",
                                        signingSecret = "bad\nsecret",
                                    ),
                                ),
                            )
                        }
                    badSecretRes.status shouldBe HttpStatusCode.BadRequest

                    // Editing an existing target: targetId + edited URL sends to the NEW URL while inheriting stored credentials
                    val createdRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Existing Hook",
                                        url = "http://192.168.1.50:8080/old",
                                        subscribedEvents = listOf("transcode.started"),
                                        signingSecret = "stored-hmac-secret",
                                        authHeaderName = "Authorization",
                                        authHeaderValue = "Bearer stored-token",
                                    ),
                                ),
                            )
                        }
                    createdRes.status shouldBe HttpStatusCode.Created
                    val existing = MiruJson.decodeFromString<WebhookTargetDto>(createdRes.bodyAsText())

                    val editedDraftRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    TestWebhookDraftRequest.serializer(),
                                    TestWebhookDraftRequest(
                                        targetId = existing.id,
                                        url = "http://192.168.1.50:8080/new-edited",
                                    ),
                                ),
                            )
                        }
                    editedDraftRes.status shouldBe HttpStatusCode.OK
                    val editedDelivery = MiruJson.decodeFromString<WebhookDeliveryDto>(editedDraftRes.bodyAsText())
                    editedDelivery.status shouldBe WebhookDeliveryStatus.DELIVERED
                    h.capturedUrls.last() shouldBe "http://192.168.1.50:8080/new-edited"
                    h.capturedAuthHeaders.last() shouldBe "Bearer stored-token"
                    // Stored target URL in DB remains unchanged
                    h.targetRepo.findById(existing.id).shouldBeRight()?.url shouldBe "http://192.168.1.50:8080/old"

                    // Unknown targetId returns 404
                    val missingTargetRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    TestWebhookDraftRequest.serializer(),
                                    TestWebhookDraftRequest(
                                        targetId = "non-existent-id",
                                        url = "http://192.168.1.50:8080/new-edited",
                                    ),
                                ),
                            )
                        }
                    missingTargetRes.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("blocks cross-origin reuse of stored webhook secrets on draft test and PATCH, and rejects non-ASCII auth headers") {
            createWebhookRoutesHarness().use { h ->
                val adminLogin = h.authService.setupInitialAdmin("admin", "AdminPass1234").shouldBeRight()
                testApplication {
                    application {
                        miruModule(
                            config = h.appConfig,
                            auth = AuthRouteDeps(authService = h.authService),
                            operations = OperationsRouteDeps(webhookService = h.webhookService),
                        )
                    }

                    // Non-ASCII authHeaderValue is rejected
                    val nonAsciiRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Bad Header",
                                        url = "http://192.168.1.50:8080/hook",
                                        subscribedEvents = listOf("playback.started"),
                                        authHeaderName = "Authorization",
                                        authHeaderValue = "Bearer caf\u00e9",
                                    ),
                                ),
                            )
                        }
                    nonAsciiRes.status shouldBe HttpStatusCode.BadRequest

                    // Create target with stored signing secret and auth header
                    val createdRes =
                        client.post("/api/v1/admin/webhooks") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    CreateWebhookTargetRequest.serializer(),
                                    CreateWebhookTargetRequest(
                                        name = "Protected Target",
                                        url = "http://192.168.1.50:8080/hook",
                                        subscribedEvents = listOf("playback.started"),
                                        signingSecret = "stored-signing-secret",
                                        authHeaderName = "Authorization",
                                        authHeaderValue = "Bearer stored-secret-token",
                                    ),
                                ),
                            )
                        }
                    createdRes.status shouldBe HttpStatusCode.Created
                    val existing = MiruJson.decodeFromString<WebhookTargetDto>(createdRes.bodyAsText())

                    // Cross-origin draft test without re-entering or clearing stored secrets must be rejected
                    val exfilDraftRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    TestWebhookDraftRequest.serializer(),
                                    TestWebhookDraftRequest(
                                        targetId = existing.id,
                                        url = "http://192.168.1.99:9090/exfil",
                                    ),
                                ),
                            )
                        }
                    exfilDraftRes.status shouldBe HttpStatusCode.BadRequest
                    h.capturedUrls.shouldBeEmpty()

                    // Cross-origin PATCH without clearing or re-entering stored secrets must be rejected
                    val exfilPatchRes =
                        client.patch("/api/v1/admin/webhooks/${existing.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(
                                        url = "http://192.168.1.99:9090/exfil",
                                    ),
                                ),
                            )
                        }
                    exfilPatchRes.status shouldBe HttpStatusCode.BadRequest
                    h.targetRepo.findById(existing.id).shouldBeRight()?.url shouldBe "http://192.168.1.50:8080/hook"

                    // Cross-origin draft test succeeds when credentials are explicitly cleared (never leaks old header)
                    val clearedDraftRes =
                        client.post("/api/v1/admin/webhooks/test") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    TestWebhookDraftRequest.serializer(),
                                    TestWebhookDraftRequest(
                                        targetId = existing.id,
                                        url = "http://192.168.1.99:9090/clean",
                                        clearSigningSecret = true,
                                        clearAuthHeader = true,
                                    ),
                                ),
                            )
                        }
                    clearedDraftRes.status shouldBe HttpStatusCode.OK
                    h.capturedUrls.last() shouldBe "http://192.168.1.99:9090/clean"
                    h.capturedAuthHeaders.last().shouldBeNull()

                    // Cross-origin PATCH succeeds when fresh secrets are explicitly supplied
                    val rotatedPatchRes =
                        client.patch("/api/v1/admin/webhooks/${existing.id}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody(
                                MiruJson.encodeToString(
                                    UpdateWebhookTargetRequest.serializer(),
                                    UpdateWebhookTargetRequest(
                                        url = "http://192.168.1.99:9090/migrated",
                                        signingSecret = "new-signing-secret",
                                        authHeaderValue = "Bearer new-secret-token",
                                    ),
                                ),
                            )
                        }
                    rotatedPatchRes.status shouldBe HttpStatusCode.OK
                    h.targetRepo.findById(existing.id).shouldBeRight()?.url shouldBe "http://192.168.1.99:9090/migrated"
                }
            }
        }
    })
