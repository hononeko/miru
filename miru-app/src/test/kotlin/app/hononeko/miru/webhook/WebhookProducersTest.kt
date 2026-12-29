package app.hononeko.miru.webhook

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.toRealtimeConnectionSignal
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.oidc.client.OidcClient
import app.hononeko.miru.auth.oidc.OidcDiscoveryDocument
import app.hononeko.miru.auth.oidc.OidcIdTokenClaims
import app.hononeko.miru.auth.oidc.OidcTokenResponse
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.GuardrailsConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.LoginRequest
import app.hononeko.miru.http.SetupAdminRequest
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.port.ImportChunkReader
import app.hononeko.miru.importer.port.TautulliImportJobStatus
import app.hononeko.miru.importer.port.TautulliImportReport
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.adapter.runtime.MediaUserSyncService
import app.hononeko.miru.service.StreamControlService
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.OperationsRouteDeps

private class ProducerStubAdapter(
    override val serverType: String = "plex",
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability {
    var terminateResult: Either<MiruError, Unit> = Unit.right()
    var sectionsResult: Either<MiruError, List<LibrarySectionInfo>> = emptyList<LibrarySectionInfo>().right()
    val itemsBySection: MutableMap<String, Either<MiruError, LibraryItemsPage>> = linkedMapOf()
    var rosterResult: Either<MiruError, MediaUserRoster> = MediaUserRoster(emptyList(), complete = true).right()

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")

    override suspend fun fetchActiveSessions() = emptyList<app.hononeko.miru.adapter.ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = rosterResult.map { it.users }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> = rosterResult

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> = sectionsResult

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> =
        itemsBySection[sectionKey]?.map { it.totalSize } ?: 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        itemsBySection[sectionKey] ?: LibraryItemsPage(0, start, emptyList()).right()

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = error("unused")

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = terminateResult
}

private fun seedMediaServer(
    serverRepo: ExposedMediaServerRepository,
    id: String = "srv-1",
) {
    kotlinx.coroutines.runBlocking {
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = id,
                    name = "Main Server",
                    serverType = "plex",
                    machineId = "mach-$id",
                    baseUrl = "http://plex.local:32400",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
}

class WebhookProducersTest :
    FunSpec({
        test("StreamControlService emits guardrail.warned in WARN mode and stream.terminate_failed on manual and guardrail failures") {
            val dir = Files.createTempDirectory("miru-wh-prod-sc-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                seedMediaServer(serverRepo)
                val userRepo = ExposedUserRepository(db)
                userRepo
                    .upsert(UserRecord("u-1", "srv-1", "ext-1", "alice", "Alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
                    .shouldBeRight()
                val activeRepo = ExposedActiveSessionRepository(db)
                val session =
                    testActiveSession(
                        serverId = "srv-1",
                        sessionKey = "10",
                        ratingKey = "rk-4k",
                        userId = "u-1",
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        videoResolution = "4k",
                    )
                activeRepo.upsert(session).shouldBeRight()

                val adapter = ProducerStubAdapter()
                val emitter = RecordingWebhookEmitter()
                val warnService =
                    StreamControlService(
                        adapter = adapter,
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        guardrailRuleRepository = ExposedGuardrailRuleRepository(db),
                        auditRepository = ExposedStreamTerminationAuditRepository(db),
                        guardrailsConfig = GuardrailsConfig(transcode4kMode = GuardrailMode.WARN),
                        clock = { 10_000L },
                        webhookEmitter = emitter,
                    )
                warnService.evaluateActiveSessions(listOf(session))
                val warned = emitter.eventsOf<WebhookEvent.GuardrailWarned>()
                warned shouldHaveSize 1
                warned[0].ruleType shouldBe GuardrailRuleType.TRANSCODE_4K
                warned[0].serverId shouldBe "srv-1"

                // Manual termination failure
                adapter.terminateResult = MiruError.UpstreamUnavailable("plex", "502 bad gateway").left()
                val admin = MiruPrincipal("acc-1", "admin", null, MiruRole.ADMIN)
                warnService.terminateStream(admin, "plex-10", "Bandwidth cap").shouldBeLeft()
                val manualFailed = emitter.eventsOf<WebhookEvent.StreamTerminateFailed>()
                manualFailed shouldHaveSize 1
                manualFailed[0].source shouldBe TerminationAuditSource.MANUAL
                manualFailed[0].ruleType.shouldBeNull()
                manualFailed[0].errorMessage shouldBe "502 bad gateway"

                // Guardrail enforcement failure
                val enforceService =
                    StreamControlService(
                        adapter = adapter,
                        activeSessionRepository = activeRepo,
                        userRepository = userRepo,
                        guardrailRuleRepository = ExposedGuardrailRuleRepository(db),
                        auditRepository = ExposedStreamTerminationAuditRepository(db),
                        guardrailsConfig = GuardrailsConfig(transcode4kMode = GuardrailMode.ENFORCE),
                        clock = { 20_000L },
                        webhookEmitter = emitter,
                    )
                enforceService.evaluateActiveSessions(listOf(session))
                val guardrailFailed = emitter.eventsOf<WebhookEvent.StreamTerminateFailed>().filter {
                    it.source == TerminationAuditSource.GUARDRAIL
                }
                guardrailFailed shouldHaveSize 1
                guardrailFailed[0].ruleType shouldBe GuardrailRuleType.TRANSCODE_4K
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("LibraryStatsCollector emits library.sync_completed, library.sync_failed, and grouped library.item_added after baseline") {
            val dir = Files.createTempDirectory("miru-wh-prod-lib-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                seedMediaServer(ExposedMediaServerRepository(db))
                val libraryRepo = ExposedLibraryRepository(db)
                val adapter = ProducerStubAdapter()
                val moviesSection = LibrarySectionInfo("1", "Movies", LibrarySectionType.MOVIE)
                val showsSection = LibrarySectionInfo("2", "TV Shows", LibrarySectionType.SHOW)
                adapter.sectionsResult = listOf(moviesSection, showsSection).right()
                val baseMovie =
                    LibraryItemInfo(
                        ratingKey = "m-1",
                        sectionKey = "1",
                        mediaType = MediaType.MOVIE,
                        title = "Dune",
                        year = 2021,
                        videoResolution = "4k",
                    )
                val baseEpisode =
                    LibraryItemInfo(
                        ratingKey = "e-1",
                        sectionKey = "2",
                        mediaType = MediaType.EPISODE,
                        title = "Good News About Hell",
                        parentTitle = "Season 1",
                        grandparentTitle = "Severance",
                        year = 2022,
                    )
                adapter.itemsBySection["1"] = LibraryItemsPage(1, 0, listOf(baseMovie)).right()
                adapter.itemsBySection["2"] = LibraryItemsPage(1, 0, listOf(baseEpisode)).right()

                val emitter = RecordingWebhookEmitter()
                val collector =
                    LibraryStatsCollector(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        libraryRepository = libraryRepo,
                        scope = scope,
                        clock = { 10_000L },
                        webhookEmitter = emitter,
                    )

                // Initial baseline deep sync -> library.sync_completed, ZERO library.item_added spam
                collector.syncDeep().shouldBeRight()
                emitter.eventsOf<WebhookEvent.LibraryItemAdded>().shouldBeEmpty()
                val firstSync = emitter.eventsOf<WebhookEvent.LibrarySyncCompleted>()
                firstSync shouldHaveSize 1
                firstSync[0].mode shouldBe "DEEP"
                firstSync[0].syncedSections shouldBe 2

                // Add 1 movie + 2 episodes of Severance Season 2 -> 2 grouped library.item_added events
                val newMovie = baseMovie.copy(ratingKey = "m-2", title = "Dune: Part Two", year = 2024)
                val newEp1 = baseEpisode.copy(ratingKey = "e-2", title = "Hello, Ms. Cobel", parentTitle = "Season 2", year = 2025)
                val newEp2 = baseEpisode.copy(ratingKey = "e-3", title = "Goodbye, Mrs. Selvig", parentTitle = "Season 2", year = 2025)
                adapter.itemsBySection["1"] = LibraryItemsPage(2, 0, listOf(baseMovie, newMovie)).right()
                adapter.itemsBySection["2"] = LibraryItemsPage(3, 0, listOf(baseEpisode, newEp1, newEp2)).right()

                emitter.clear()
                collector.syncDeep().shouldBeRight()
                val added = emitter.eventsOf<WebhookEvent.LibraryItemAdded>()
                added shouldHaveSize 2
                val movieEvt = added.single { it.mediaType == "movie" }
                movieEvt.title shouldBe "Dune: Part Two"
                movieEvt.addedCount shouldBe 1
                movieEvt.itemTitles shouldContainExactly listOf("Dune: Part Two")

                val epEvt = added.single { it.mediaType == "episode" }
                epEvt.grandparentTitle shouldBe "Severance"
                epEvt.parentTitle shouldBe "Season 2"
                epEvt.addedCount shouldBe 2
                epEvt.itemTitles shouldContainExactly listOf("Hello, Ms. Cobel", "Goodbye, Mrs. Selvig")

                // Sync failure emits library.sync_failed, while "not configured" is skipped
                emitter.clear()
                adapter.sectionsResult = MiruError.UpstreamUnavailable("plex", "Connection timed out").left()
                collector.syncFastCounts().shouldBeLeft()
                val failed = emitter.eventsOf<WebhookEvent.LibrarySyncFailed>()
                failed shouldHaveSize 1
                failed[0].mode shouldBe "FAST"
                failed[0].reason shouldBe "Connection timed out"

                emitter.clear()
                adapter.sectionsResult =
                    MiruError
                        .UpstreamUnavailable(
                            provider = "plex",
                            message = "Plex server is not configured",
                            reason = UpstreamFailureReason.NOT_CONFIGURED,
                        ).left()
                collector.syncFastCounts().shouldBeLeft()
                emitter.eventsOf<WebhookEvent.LibrarySyncFailed>().shouldBeEmpty()
            } finally {
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("MediaUserSyncService emits user.added after initial baseline and user.access_revoked when access is removed") {
            val dir = Files.createTempDirectory("miru-wh-prod-users-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                seedMediaServer(ExposedMediaServerRepository(db))
                val userRepo = ExposedUserRepository(db)
                val adapter = ProducerStubAdapter()
                val alice = MediaUser("ext-1", "alice", "Alice", isAdmin = true)
                val bob = MediaUser("ext-2", "bob", "Bob", isAdmin = false)
                adapter.rosterResult = MediaUserRoster(listOf(alice, bob), complete = true).right()

                val emitter = RecordingWebhookEmitter()
                val syncService =
                    MediaUserSyncService(
                        adapter = adapter,
                        serverIdProvider = { "srv-1".right() },
                        userRepository = userRepo,
                        scope = scope,
                        clock = { 10_000L },
                        webhookEmitter = emitter,
                    )

                // Initial bootstrap sync -> zero user.added spam
                syncService.syncOnce().shouldBeRight()
                emitter.events.shouldBeEmpty()

                // Next sync: carol added, bob removed -> user.added(carol) + user.access_revoked(bob)
                val carol = MediaUser("ext-3", "carol", "Carol", isAdmin = false)
                adapter.rosterResult = MediaUserRoster(listOf(alice, carol), complete = true).right()
                syncService.syncOnce().shouldBeRight()

                val added = emitter.eventsOf<WebhookEvent.UserAdded>()
                added shouldHaveSize 1
                added[0].username shouldBe "carol"
                added[0].externalUserId shouldBe "ext-3"

                val revoked = emitter.eventsOf<WebhookEvent.UserAccessRevoked>()
                revoked shouldHaveSize 1
                revoked[0].username shouldBe "bob"
                revoked[0].externalUserId shouldBe "ext-2"
            } finally {
                scope.cancel()
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("OidcAuthService emits auth.unlinked_user_login only for non-admin unlinked logins") {
            val dir = Files.createTempDirectory("miru-wh-prod-oidc-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val accountRepo = ExposedAuthAccountRepository(db)
                val userRepo = ExposedUserRepository(db)
                val oidcConfig =
                    OidcConfig(
                        enabled = true,
                        issuerUrl = "https://idp.miru.test",
                        clientId = "miru",
                        clientSecret = "oidc-secret-value-at-least-32-chars",
                        redirectUri = "http://localhost/api/v1/auth/oidc/callback",
                        adminGroups = setOf("admins"),
                        userGroups = setOf("users"),
                    )
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.OIDC,
                        sessionSecret = "super-secret-session-signing-key-32-chars",
                        oidc = oidcConfig,
                    )
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = ExposedAuthSessionRepository(db),
                        apiKeyRepository = ExposedApiKeyRepository(db),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                    )
                val oidcClient = mockk<OidcClient>()
                coEvery { oidcClient.getDiscovery() } returns
                    OidcDiscoveryDocument(
                        issuer = "https://idp.miru.test",
                        authorizationEndpoint = "https://idp.miru.test/auth",
                        tokenEndpoint = "https://idp.miru.test/token",
                        jwksUri = "https://idp.miru.test/jwks",
                    ).right()
                coEvery { oidcClient.exchangeCode(any(), any()) } returns
                    OidcTokenResponse(accessToken = "tok", idToken = "id-tok", tokenType = "Bearer").right()
                coEvery { oidcClient.fetchUserInfo(any()) } returns null.right()

                val emitter = RecordingWebhookEmitter()
                val oidcService =
                    OidcAuthService(
                        oidcClient = oidcClient,
                        authService = authService,
                        accountRepository = accountRepo,
                        emailLinker = EmailMediaUserLinker(accountRepo, userRepo, authConfig),
                        authConfig = authConfig,
                        clock = { 50_000L },
                        webhookEmitter = emitter,
                    )

                // Unlinked USER -> emits auth.unlinked_user_login
                val start1 = oidcService.startAuthorization().shouldBeRight()
                coEvery { oidcClient.verifyIdToken("id-tok", any()) } returns
                    OidcIdTokenClaims(
                        subject = "sub-user",
                        issuer = "https://idp.miru.test",
                        audiences = listOf("miru"),
                        preferredUsername = "dave",
                        email = "dave@example.com",
                        emailVerified = true,
                        groups = setOf("users"),
                        expiresAtEpochSec = 9_999_999_999L,
                    ).right()
                oidcService.handleCallback("code-1", start1.state, start1.txCookieValue, null, null).shouldBeRight()
                val unlinked = emitter.eventsOf<WebhookEvent.AuthUnlinkedUserLogin>()
                unlinked shouldHaveSize 1
                unlinked[0].username shouldBe "dave"
                unlinked[0].email shouldBe "dave@example.com"

                // ADMIN with no linked media users -> does NOT emit auth.unlinked_user_login
                val start2 = oidcService.startAuthorization().shouldBeRight()
                coEvery { oidcClient.verifyIdToken("id-tok", any()) } returns
                    OidcIdTokenClaims(
                        subject = "sub-admin",
                        issuer = "https://idp.miru.test",
                        audiences = listOf("miru"),
                        preferredUsername = "root",
                        groups = setOf("admins"),
                        expiresAtEpochSec = 9_999_999_999L,
                    ).right()
                oidcService.handleCallback("code-2", start2.state, start2.txCookieValue, null, null).shouldBeRight()
                emitter.eventsOf<WebhookEvent.AuthUnlinkedUserLogin>() shouldHaveSize 1
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("AuthRoutes emits auth.rate_limited when /login or /setup hits AuthRateLimiter") {
            val dir = Files.createTempDirectory("miru-wh-prod-rl-")
            val dbPath = dir.resolve("miru.db").toString()
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "super-secret-session-signing-key-32-chars",
                        rateLimit = AuthRateLimitConfig(loginMaxPerIp = 2, loginMaxFailuresPerAccount = 1, setupMaxPerIp = 1),
                    )
                val authService =
                    AuthService(
                        accountRepository = ExposedAuthAccountRepository(db),
                        sessionRepository = ExposedAuthSessionRepository(db),
                        apiKeyRepository = ExposedApiKeyRepository(db),
                        userRepository = ExposedUserRepository(db),
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                    )
                val emitter = RecordingWebhookEmitter()
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth =
                                AuthRouteDeps(
                                authService = authService,
                                authRateLimiter = AuthRateLimiter(authConfig.rateLimit),
                                ),
                            operations = OperationsRouteDeps(webhookEmitter = emitter),
                        )
                    }
                    // 1st setup succeeds, 2nd trips setup IP rate limit
                    client.post("/api/v1/auth/setup") {
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(SetupAdminRequest.serializer(), SetupAdminRequest("admin", "AdminPass1234")))
                    }.status shouldBe HttpStatusCode.Created
                    client.post("/api/v1/auth/setup") {
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(SetupAdminRequest.serializer(), SetupAdminRequest("admin2", "AdminPass1234")))
                    }.status shouldBe HttpStatusCode.TooManyRequests

                    // 1st bad login fails (records account failure), 2nd trips account rate limit, 3rd trips IP rate limit
                    repeat(3) {
                        client.post("/api/v1/auth/login") {
                            contentType(ContentType.Application.Json)
                            setBody(MiruJson.encodeToString(LoginRequest.serializer(), LoginRequest("admin", "WrongPass1234")))
                        }
                    }

                    val events = emitter.eventsOf<WebhookEvent.AuthRateLimited>()
                    events.map { it.endpoint to it.limitType } shouldContainExactly
                        listOf("setup" to "ip", "login" to "account", "login" to "ip")
                    events[1].username shouldBe "admin"
                }
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("TautulliImportJobManager emits import.completed and import.failed and ConnectionState maps realtime signals") {
            val dir = Files.createTempDirectory("miru-wh-prod-imp-")
            val nowMs = AtomicLong(100_000L)
            val importer = mockk<TautulliImporterService>()
            val emitter = RecordingWebhookEmitter()
            val manager =
                TautulliImportJobManager(
                    tautulliImporterService = importer,
                    stagingDir = dir,
                    clock = { nowMs.addAndGet(500L) },
                    webhookEmitter = emitter,
                )
            try {
                // Build minimal valid SQLite bytes for upload
                val sampleSqlite = dir.resolve("src.db")
                DriverManager.getConnection("jdbc:sqlite:${sampleSqlite.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { it.executeUpdate("CREATE TABLE t (id INTEGER)") }
                }
                val bytes = Files.readAllBytes(sampleSqlite)

                coEvery { importer.import(any(), any(), any()) } returns
                    TautulliImportReport(
                        dryRun = false,
                        serverId = "srv-1",
                        usersDiscovered = 3,
                        usersUpserted = 3,
                        historyRowsRead = 25,
                        historyImported = 20,
                        historySkippedDuplicate = 4,
                        malformedRows = 1,
                        warnings = emptyList(),
                    ).right()

                val up1 = manager.createUpload("tautulli.db").shouldBeRight()
                manager.appendChunk(up1.uploadId, 0, ImportChunkReader.fromBytes(bytes), bytes.size.toLong()).shouldBeRight()
                manager.finalizeUpload(up1.uploadId).shouldBeRight()
                val job1 = manager.startJob(up1.uploadId, dryRun = false, serverId = "srv-1").shouldBeRight()
                withTimeout(5_000L) {
                    while (manager.getJob(job1.jobId).shouldBeRight().status == TautulliImportJobStatus.RUNNING) {
                        delay(10.milliseconds)
                    }
                }
                val completed = emitter.eventsOf<WebhookEvent.ImportCompleted>()
                completed shouldHaveSize 1
                completed[0].serverId shouldBe "srv-1"
                completed[0].historyImported shouldBe 20

                // Failed job -> emits import.failed
                coEvery { importer.import(any(), any(), any()) } returns
                    MiruError.ValidationError("Invalid Tautulli schema").left()
                val up2 = manager.createUpload("bad.db").shouldBeRight()
                manager.appendChunk(up2.uploadId, 0, ImportChunkReader.fromBytes(bytes), bytes.size.toLong()).shouldBeRight()
                manager.finalizeUpload(up2.uploadId).shouldBeRight()
                val job2 = manager.startJob(up2.uploadId, dryRun = true, serverId = "srv-1").shouldBeRight()
                withTimeout(5_000L) {
                    while (manager.getJob(job2.jobId).shouldBeRight().status == TautulliImportJobStatus.RUNNING) {
                        delay(10.milliseconds)
                    }
                }
                val failed = emitter.eventsOf<WebhookEvent.ImportFailed>()
                failed shouldHaveSize 1
                failed[0].dryRun shouldBe true
                failed[0].reason shouldBe "Invalid Tautulli schema"

                // ConnectionState -> RealtimeConnectionSignal mapping
                ConnectionState.Connected.toRealtimeConnectionSignal(1_000L, "srv-1").shouldNotBeNull().connected shouldBe true
                ConnectionState.Backoff(2, 5.seconds).toRealtimeConnectionSignal(2_000L, "srv-1").shouldNotBeNull().let {
                    it.connected shouldBe false
                    it.stateLabel shouldBe "BACKOFF"
                    it.reconnectAttempt shouldBe 2
                }
                ConnectionState.Connecting(1).toRealtimeConnectionSignal(3_000L, "srv-1").shouldBeNull()
                ConnectionState.Connecting(2).toRealtimeConnectionSignal(4_000L, "srv-1").shouldNotBeNull().stateLabel shouldBe "CONNECTING"
                ConnectionState.Disconnected.toRealtimeConnectionSignal(5_000L, "srv-1").shouldBeNull()
                ConnectionState.Stopped.toRealtimeConnectionSignal(6_000L, "srv-1").shouldBeNull()
            } finally {
                manager.stop()
                dir.toFile().deleteRecursively()
            }
        }
    })
