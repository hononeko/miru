package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedExternalIntegrationRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files

class CompositeCanonicalSourceRegistriesTest :
    FunSpec({
        val encryptionKey = TestCredentials.token(prefix = "enc", byteLength = 32, seed = "composite-registry-enc")
        val siloKey = TestCredentials.siloApiKey(seed = "composite-silo")
        val seerrKey = TestCredentials.apiKey(prefix = "seerr", seed = "composite-seerr")

        fun testAppConfig(
            seerrEnabled: Boolean,
            mediaRequestsEnabled: Boolean = true,
            reportedIssuesEnabled: Boolean = true,
        ): AppConfig =
            AppConfigLoader
                .load(
                    env =
                        mapOf(
                            "DB_ENGINE" to "sqlite",
                            "AUTH_MODE" to "none",
                            "MIRU_ENCRYPTION_KEY" to encryptionKey,
                            "ENABLE_SEERR_INTEGRATION" to seerrEnabled.toString(),
                            "ENABLE_MEDIA_REQUESTS" to mediaRequestsEnabled.toString(),
                            "ENABLE_REPORTED_ISSUES" to reportedIssuesEnabled.toString(),
                        ),
                ).shouldBeRight()

        fun createSiloMockEngine(): MockEngine =
            MockEngine { req ->
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                when (req.url.encodedPath) {
                    "/api/v2/admin/server/status" -> respond("""{"started_at":"2026-12-20T00:00:00Z"}""", HttpStatusCode.OK, jsonHeaders)
                    "/api/v2/system/identity" -> respond("""{"server_id":"silo-mid-1"}""", HttpStatusCode.OK, jsonHeaders)
                    "/api/v2/system/info" -> respond("""{"server_version":"2.5.0","api_major":2}""", HttpStatusCode.OK, jsonHeaders)
                    "/api/v2/theme/branding" -> respond("""{"server_name":"Home Silo"}""", HttpStatusCode.OK, jsonHeaders)
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }

        test("zero-source install returns empty lists and availability hasAnySource=false") {
            val dir = Files.createTempDirectory("miru-canon-empty-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val sharedEngine = SharedMediaServerHttpEngine()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val extRepo = ExposedExternalIntegrationRepository(db)
                val mediaRegistry = MediaServerRegistry(mediaServerRepository = serverRepo)
                val integrationRuntime =
                    createIntegrationRuntime(
                        appConfig = testAppConfig(seerrEnabled = false),
                        externalIntegrationRepository = extRepo,
                        mediaServerHttpEngine = sharedEngine,
                    )

                val reqRegistry = CompositeCanonicalRequestSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)
                val issueRegistry = CompositeCanonicalIssueSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)

                reqRegistry.listSources().shouldBeRight().shouldBeEmpty()
                reqRegistry.findSource("silo", "missing").shouldBeRight().shouldBeNull()
                reqRegistry.availability().shouldBeRight().hasAnySource shouldBe false

                issueRegistry.listSources().shouldBeRight().shouldBeEmpty()
                issueRegistry.findSource("seerr", "missing").shouldBeRight().shouldBeNull()
                issueRegistry.availability().shouldBeRight().hasAnySource shouldBe false
            } finally {
                sharedEngine.close()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("enabled-but-unconfigured Seerr is omitted from listSources and reported via availability") {
            val dir = Files.createTempDirectory("miru-canon-unconf-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val sharedEngine = SharedMediaServerHttpEngine()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val extRepo = ExposedExternalIntegrationRepository(db)
                val mediaRegistry = MediaServerRegistry(mediaServerRepository = serverRepo)
                val integrationRuntime =
                    createIntegrationRuntime(
                        appConfig = testAppConfig(seerrEnabled = true),
                        externalIntegrationRepository = extRepo,
                        mediaServerHttpEngine = sharedEngine,
                    )

                val reqRegistry = CompositeCanonicalRequestSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)
                val issueRegistry = CompositeCanonicalIssueSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)

                reqRegistry.listSources().shouldBeRight().shouldBeEmpty()
                val reqAvail = reqRegistry.availability().shouldBeRight()
                reqAvail.configuredSourceCount shouldBe 0
                reqAvail.enabledSourceCount shouldBe 0
                reqAvail.hasAnySource shouldBe true
                reqAvail.unconfiguredEnabledIntegrations shouldContainExactly listOf(CanonicalUnconfiguredSource("seerr", "Seerr"))

                issueRegistry.listSources().shouldBeRight().shouldBeEmpty()
                issueRegistry.availability().shouldBeRight().unconfiguredEnabledIntegrations shouldContainExactly
                    listOf(CanonicalUnconfiguredSource("seerr", "Seerr"))
            } finally {
                sharedEngine.close()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("discovers Silo + Seerr dynamically, refreshes server metadata, and isolates broken Seerr encryption keys") {
            val dir = Files.createTempDirectory("miru-canon-both-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val sharedEngine = SharedMediaServerHttpEngine()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val userRepo = ExposedUserRepository(db)
                val extRepo = ExposedExternalIntegrationRepository(db)

                val siloProvider = SiloMediaServerProvider(httpClientEngineFactory = ::createSiloMockEngine)
                val siloRuntime =
                    ServerInstanceRuntime(
                        provider = siloProvider,
                        options =
                            app.hononeko.miru.adapter.ServerRuntimeOptions(
                                websocketEnabled = false,
                                staticConfig = StaticServerConfig(baseUrl = "http://silo.local:8096", secret = siloKey),
                            ),
                        databaseHandle = db,
                        mediaServerRepository = serverRepo,
                        userRepository = userRepo,
                    )
                siloRuntime.initialize().shouldBeRight() shouldBe true
                val siloServerId = siloRuntime.serverIdProvider().shouldBeRight()

                // Update Silo displayName and externalUrl in DB without reopening adapter
                val existingSilo = serverRepo.findById(siloServerId).shouldBeRight().shouldNotBeNull()
                serverRepo.upsert(
                    existingSilo.copy(
                        name = "Renamed Silo",
                        externalUrl = "https://silo.example.com",
                        updatedAtMs = existingSilo.updatedAtMs + 10L,
                    ),
                ).shouldBeRight()

                // Persist Seerr encrypted with a DIFFERENT key to simulate broken/rotated encryption key
                val differentKey = TestCredentials.token(prefix = "wrong", byteLength = 32, seed = "other-enc-key")
                val encryptedSeerr =
                    CredentialCrypto
                        .encrypt(
                            plaintext = seerrKey,
                            encryptionKey = differentKey,
                            purpose = CredentialPurpose.EXTERNAL_INTEGRATION_SECRET,
                            recordId = "ext-seerr-1",
                        ).shouldBeRight()
                extRepo.upsert(
                    ExternalIntegrationRecord(
                        id = "ext-seerr-1",
                        integrationType = IntegrationType.SEERR,
                        baseUrl = "http://seerr.local:5055",
                        encryptedSecret = encryptedSeerr,
                        configJson = """{"externalUrl":"https://seerr.example.com"}""",
                        enabled = true,
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

                val mediaRegistry =
                    MediaServerRegistry(
                        mediaServerRepository = serverRepo,
                        providers = mapOf(MediaServerProviderCatalog.SILO to siloProvider),
                        staticRuntimes = listOf(siloRuntime),
                    )
                val integrationRuntime =
                    createIntegrationRuntime(
                        appConfig = testAppConfig(seerrEnabled = true),
                        externalIntegrationRepository = extRepo,
                        mediaServerHttpEngine = sharedEngine,
                    )

                val reqRegistry = CompositeCanonicalRequestSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)
                val issueRegistry = CompositeCanonicalIssueSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)

                // listSources succeeds without decrypting Seerr's corrupt secret, surfacing both Silo and Seerr
                val reqSources = reqRegistry.listSources().shouldBeRight()
                reqSources shouldHaveSize 2
                val foundSilo = reqRegistry.findSource("silo", siloServerId).shouldBeRight().shouldNotBeNull()
                foundSilo.source.displayName shouldBe "Renamed Silo"
                foundSilo.source.serverId shouldBe siloServerId
                foundSilo.buildDeepLinkUrl() shouldBe "https://silo.example.com/admin/requests"

                val foundSeerr = reqRegistry.findSource("seerr", "ext-seerr-1").shouldBeRight().shouldNotBeNull()
                foundSeerr.buildDeepLinkUrl() shouldBe "https://seerr.example.com/requests"
                // Corrupt encryption key only fails lazily when Seerr actually attempts a network call
                foundSeerr.fetchStatus().shouldBeLeft()

                // Availability reflects both configured and enabled sources (and matches single-pass discover())
                val reqDiscovery = reqRegistry.discover().shouldBeRight()
                reqDiscovery.providers shouldHaveSize 2
                val avail = reqDiscovery.availability
                avail.configuredSourceCount shouldBe 2
                avail.enabledSourceCount shouldBe 2
                avail.unconfiguredEnabledIntegrations.shouldBeEmpty()
                reqRegistry.availability().shouldBeRight() shouldBe avail

                // Same dynamic discovery holds for issues
                val issueDiscovery = issueRegistry.discover().shouldBeRight()
                val issueSources = issueDiscovery.providers
                issueSources shouldHaveSize 2
                issueDiscovery.availability.configuredSourceCount shouldBe 2
                issueRegistry.findSource("silo", siloServerId).shouldBeRight().shouldNotBeNull()
                    .buildDeepLinkUrl("iss-9") shouldBe "https://silo.example.com/admin/issues?issue=iss-9"
                issueRegistry.findSource("seerr", "ext-seerr-1").shouldBeRight().shouldNotBeNull()
                    .buildDeepLinkUrl("77") shouldBe "https://seerr.example.com/issues/77"

                // Disabling Seerr in DB surfaces DISABLED on new lookups AND rejects stale handles with Conflict
                extRepo.upsert(
                    ExternalIntegrationRecord(
                        id = "ext-seerr-1",
                        integrationType = IntegrationType.SEERR,
                        baseUrl = "http://seerr.local:5055",
                        encryptedSecret = encryptedSeerr,
                        configJson = """{"externalUrl":"https://seerr.example.com"}""",
                        enabled = false,
                        createdAtMs = 1_000L,
                        updatedAtMs = 2_000L,
                    ),
                ).shouldBeRight()
                // Previously-fetched handle must fail closed with Conflict before decrypting the broken secret
                foundSeerr.fetchRequestsPage().shouldBeLeft() shouldBe
                    app.hononeko.miru.domain.error.MiruError.Conflict("Seerr integration is disabled")
                val disabledSeerr = reqRegistry.findSource("seerr", "ext-seerr-1").shouldBeRight().shouldNotBeNull()
                disabledSeerr.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.DISABLED
                reqRegistry.availability().shouldBeRight().enabledSourceCount shouldBe 1

                siloRuntime.provider.capabilities shouldBe
                    MediaServerCapabilities.FULL.copy(
                        supportsMediaChildren = false,
                        serverSideImageScaling = false,
                        hasFastSectionCounts = false,
                        historyExportMode = app.hononeko.miru.adapter.HistoryExportMode.PER_PLAY_LOG,
                        supportedMediaTypes =
                            MediaServerCapabilities.VOD_MEDIA_TYPES +
                                app.hononeko.miru.adapter.MediaType.TRACK +
                                app.hononeko.miru.adapter.MediaType.LIVE_TV,
                        supportsMediaRequests = true,
                        supportsReportedIssues = true,
                    )

                mediaRegistry.stop()
            } finally {
                sharedEngine.close()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("SeerrIntegrationModule omits request or issue contributions when globally disabled") {
            val dir = Files.createTempDirectory("miru-canon-flags-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val sharedEngine = SharedMediaServerHttpEngine()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val extRepo = ExposedExternalIntegrationRepository(db)
                val mediaRegistry = MediaServerRegistry(mediaServerRepository = serverRepo)
                val integrationRuntime =
                    createIntegrationRuntime(
                        appConfig = testAppConfig(seerrEnabled = true, mediaRequestsEnabled = false, reportedIssuesEnabled = false),
                        externalIntegrationRepository = extRepo,
                        mediaServerHttpEngine = sharedEngine,
                    )
                val reqRegistry = CompositeCanonicalRequestSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)
                val issueRegistry = CompositeCanonicalIssueSourceRegistry(mediaRegistry, serverRepo, integrationRuntime)

                val reqDisc = reqRegistry.discover().shouldBeRight()
                reqDisc.providers.shouldBeEmpty()
                reqDisc.availability.hasAnySource shouldBe false

                val issueDisc = issueRegistry.discover().shouldBeRight()
                issueDisc.providers.shouldBeEmpty()
                issueDisc.availability.hasAnySource shouldBe false
            } finally {
                sharedEngine.close()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
