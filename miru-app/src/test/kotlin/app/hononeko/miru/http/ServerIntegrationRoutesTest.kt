package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.CreatedRemoteWebhookChannel
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.RemoteWebhookChannelSummary
import app.hononeko.miru.adapter.RemoteWebhookTestResult
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerWebhookAutoConfigCapability
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedReportedIssueRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.IntegrationRouteDeps
import app.hononeko.miru.service.GenericInboundWebhookClassifier
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.ServerInboundWebhookService
import app.hononeko.miru.service.ServerIntegrationConfigService
import app.hononeko.miru.service.SiloInboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundTriggerSink
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.file.Files

private val SERVER_INT_SESSION_SECRET = TestCredentials.sessionSecret(seed = "server-integration-routes")

class ServerIntegrationRoutesTest :
    FunSpec({
        test("GET and PUT /api/v1/admin/integrations/servers enforce RBAC, leaderOnly, and persist feature toggles") {
            val dir = Files.createTempDirectory("miru-server-int-routes-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = SERVER_INT_SESSION_SECRET)
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(1024, 1, 1)),
                        authConfig = authConfig,
                        preferencesRepository = ExposedUserPreferencesRepository(handle),
                    )
                val adminAccount = authService.setupInitialAdmin("admin", TestCredentials.password(seed = "si-admin")).shouldBeRight()
                val viewerAccount =
                    authService
                        .createAccount("viewer", TestCredentials.password(seed = "si-viewer"), role = MiruRole.USER)
                        .shouldBeRight()
                val adminKey =
                    authService
                        .createApiKey(adminAccount.principal.accountId, "admin-key", role = MiruRole.ADMIN)
                        .shouldBeRight()
                        .rawKey
                val userKey =
                    authService
                        .createApiKey(viewerAccount.account.id, "user-key", role = MiruRole.USER)
                        .shouldBeRight()
                        .rawKey

                val serverRepo = ExposedMediaServerRepository(handle)
                val reqRepo = ExposedMediaRequestRepository(handle)
                val issueRepo = ExposedReportedIssueRepository(handle)

                val serverId = "srv-silo-routes"
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = serverId,
                            name = "Home Silo",
                            serverType = "SILO",
                            machineId = "mach-silo-routes",
                            baseUrl = "http://silo.local:8080",
                            externalUrl = "https://silo.example.com",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                reqRepo
                    .upsertSourceStatus(
                        MediaRequestSourceStatusRecord(
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            serverId = serverId,
                            requestsEnabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            effectiveDecisions = CanonicalRequestDecisionKind.entries.toSet(),
                            lastSyncedAtMs = 10_000L,
                        ),
                    ).shouldBeRight()
                issueRepo
                    .upsertSourceStatus(
                        ReportedIssueSourceStatusRecord(
                            sourceType = "silo",
                            sourceInstanceId = serverId,
                            serverId = serverId,
                            reportingEnabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            openCount = 1,
                            lastSyncedAtMs = 10_000L,
                        ),
                    ).shouldBeRight()

                val siloRef =
                    CanonicalSourceRef(
                        providerType = "silo",
                        instanceId = serverId,
                        displayName = "Home Silo",
                        serverId = serverId,
                        externalBaseUrl = "https://silo.example.com",
                    )
                val reqProvider =
                    mockk<CanonicalRequestProvider> {
                        every { source } returns siloRef
                        every { isEnabled } returns true
                        every { capabilities } returns
                            CanonicalRequestCapabilities(supportedDecisions = CanonicalRequestDecisionKind.entries.toSet())
                        every { buildDeepLinkUrl(any(), any(), any(), any()) } returns "https://silo.example.com/admin/requests"
                    }
                val issueProvider =
                    mockk<CanonicalIssueProvider> {
                        every { source } returns siloRef
                        every { isEnabled } returns true
                    }
                val reqRegistry =
                    object : CanonicalRequestSourceRegistry {
                        override suspend fun listSources() = listOf(reqProvider).right()

                        override suspend fun findSource(providerType: String, instanceId: String) =
                            reqProvider.takeIf { providerType == "silo" && instanceId == serverId }.right()

                        override suspend fun availability() = CanonicalSourceAvailability(1, 1).right()
                    }
                val issueRegistry =
                    object : CanonicalIssueSourceRegistry {
                        override suspend fun listSources() = listOf(issueProvider).right()

                        override suspend fun findSource(providerType: String, instanceId: String) =
                            issueProvider.takeIf { providerType == "silo" && instanceId == serverId }.right()

                        override suspend fun availability() = CanonicalSourceAvailability(1, 1).right()
                    }
                val serverIntService =
                    ServerIntegrationConfigService(
                        requestSourceRegistry = reqRegistry,
                        issueSourceRegistry = issueRegistry,
                        mediaRequestRepository = reqRepo,
                        reportedIssueRepository = issueRepo,
                        usesManagedRealtimeKeyProvider = { it == serverId },
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                val inboundRepo = ExposedInboundWebhookRepository(handle)
                val inboundService =
                    InboundWebhookService(
                        repository = inboundRepo,
                        triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                        encryptionKey = TestCredentials.encryptionKey(seed = "server-int-routes"),
                        classifiers = listOf(GenericInboundWebhookClassifier(), SiloInboundWebhookClassifier()),
                    )
                val remoteWebhookCap =
                    mockk<ServerWebhookAutoConfigCapability> {
                        every { classifierKey } returns "silo"
                        every { authMode } returns InboundWebhookAuthMode.HMAC_SHA256
                        every { hmacScheme } returns InboundWebhookHmacScheme.SILO_V1
                        every { requiresHttpsUrl } returns true
                        coEvery { listRemoteWebhookChannels() } returns emptyList<RemoteWebhookChannelSummary>().right()
                        coEvery { createRemoteWebhookChannel(any()) } returns
                            CreatedRemoteWebhookChannel(
                                id = "silo-ch-http-1",
                                name = "Miru",
                                urlHost = "miru.example.com",
                                signingSecret = "silo_http_test_secret_0123456789",
                            ).right()
                        coEvery { testRemoteWebhookChannel("silo-ch-http-1") } returns
                            RemoteWebhookTestResult(ok = true, httpStatus = 200, durationMs = 24L).right()
                        coEvery { rotateRemoteWebhookSecret("silo-ch-http-1") } returns
                            "silo_http_rotated_secret_987654321".right()
                        coEvery { deleteRemoteWebhookChannel("silo-ch-http-1") } returns Unit.right()
                    }
                val mockAdapter =
                    mockk<MediaServerAdapter> {
                        every { webhookAutoConfig } returns remoteWebhookCap
                    }
                val serverInboundWebhookService =
                    ServerInboundWebhookService(
                        mediaServerRepository = serverRepo,
                        adapterResolver = ServerAdapterResolver.of(adapterForServer = { if (it == serverId) mockAdapter else null }),
                        inboundWebhookService = inboundService,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            integrations =
                                IntegrationRouteDeps(
                                    serverIntegrationConfigService = serverIntService,
                                    serverInboundWebhookService = serverInboundWebhookService,
                                ),
                        )
                    }

                    // Auth & RBAC
                    client.get("/api/v1/admin/integrations/servers").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/integrations/servers") { header("X-Api-Key", userKey) }.status shouldBe
                        HttpStatusCode.Forbidden

                    // GET lists Home Silo with both capabilities enabled
                    val listRes = client.get("/api/v1/admin/integrations/servers") { header("X-Api-Key", adminKey) }
                    listRes.status shouldBe HttpStatusCode.OK
                    val listed = MiruJson.decodeFromString(ServerIntegrationsConfigResponse.serializer(), listRes.bodyAsText())
                    listed.servers shouldHaveSize 1
                    listed.servers.single().requestsEnabled shouldBe true
                    listed.servers.single().issuesEnabled shouldBe true
                    listed.servers.single().usesManagedRealtimeKey shouldBe true

                    // PUT disables requests & issues and enables viewer links
                    val putRes =
                        client.put("/api/v1/admin/integrations/servers/silo/$serverId") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"requestsEnabled":false,"issuesEnabled":false,"showExternalUrlToViewers":true}""")
                        }
                    putRes.status shouldBe HttpStatusCode.OK
                    val updated = MiruJson.decodeFromString(ServerIntegrationConfigDto.serializer(), putRes.bodyAsText())
                    updated.requestsEnabled shouldBe false
                    updated.issuesEnabled shouldBe false
                    updated.showExternalUrlToViewers shouldBe true
                    updated.requestsAccessMode shouldBe "DISABLED"
                    updated.issuesAccessMode shouldBe "DISABLED"

                    // Unknown server -> 404
                    client
                        .put("/api/v1/admin/integrations/servers/silo/missing-id") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"requestsEnabled":false}""")
                        }.status shouldBe HttpStatusCode.NotFound

                    // Inbound webhook auto-configure lifecycle (GET status -> POST auto-configure -> POST test -> POST rotate -> DELETE)
                    val statusRes =
                        client.get("/api/v1/admin/integrations/servers/silo/$serverId/inbound-webhook") {
                            header("X-Api-Key", adminKey)
                        }
                    statusRes.status shouldBe HttpStatusCode.OK
                    val initialStatus =
                        MiruJson.decodeFromString(ServerInboundWebhookStatusResponse.serializer(), statusRes.bodyAsText())
                    initialStatus.supportsAutoConfig shouldBe true
                    initialStatus.endpoint shouldBe null

                    val autoRes =
                        client.post("/api/v1/admin/integrations/servers/silo/$serverId/inbound-webhook/auto-configure") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"https://miru.example.com","includeLibraryCatalog":true,"sendTest":true}""")
                        }
                    autoRes.status shouldBe HttpStatusCode.Created
                    val autoConfigured =
                        MiruJson.decodeFromString(AutoConfigureServerInboundWebhookResponse.serializer(), autoRes.bodyAsText())
                    autoConfigured.endpoint.hmacScheme shouldBe InboundWebhookHmacScheme.SILO_V1
                    autoConfigured.endpoint.externalWebhookId shouldBe "silo-ch-http-1"
                    autoConfigured.testResult?.ok shouldBe true

                    val testRes =
                        client.post("/api/v1/admin/integrations/servers/silo/$serverId/inbound-webhook/test") {
                            header("X-Api-Key", adminKey)
                        }
                    testRes.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(TestServerInboundWebhookResponse.serializer(), testRes.bodyAsText())
                        .testResult
                        .httpStatus shouldBe 200

                    val rotateRes =
                        client.post("/api/v1/admin/integrations/servers/silo/$serverId/inbound-webhook/rotate-secret") {
                            header("X-Api-Key", adminKey)
                        }
                    rotateRes.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(InboundWebhookEndpointDto.serializer(), rotateRes.bodyAsText())
                        .secretPrefix shouldBe "silo_http_ro"

                    val deleteRes =
                        client.delete("/api/v1/admin/integrations/servers/silo/$serverId/inbound-webhook") {
                            header("X-Api-Key", adminKey)
                        }
                    deleteRes.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString(RemoveServerInboundWebhookResponse.serializer(), deleteRes.bodyAsText())
                        .removed shouldBe true
                }

                // Follower mode blocks PUT and inbound-webhook mutations with 503 Service Unavailable
                val follower =
                    object : LeadershipState {
                        override val isLeader: Boolean = false
                        override val state = MutableStateFlow(false)
                    }
                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            serverOptions = HttpServerOptions(leadershipState = follower),
                            auth = AuthRouteDeps(authService = authService),
                            integrations =
                                IntegrationRouteDeps(
                                    serverIntegrationConfigService = serverIntService,
                                    serverInboundWebhookService = serverInboundWebhookService,
                                ),
                        )
                    }
                    client
                        .put("/api/v1/admin/integrations/servers/silo/$serverId") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"requestsEnabled":true}""")
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                    client
                        .post("/api/v1/admin/integrations/servers/silo/$serverId/inbound-webhook/auto-configure") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"miruBaseUrl":"https://miru.example.com"}""")
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
