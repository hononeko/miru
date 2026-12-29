package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliCompatConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.metrics.LiveStreamMetricsBinder
import app.hononeko.miru.metrics.MiruMetricNames
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedGuardrailRuleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedStreamTerminationAuditRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.TrackingIgnoredUsersSnapshot
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.StreamingRouteDeps
import app.hononeko.miru.identity.MediaUserIdentityCache
import app.hononeko.miru.service.StreamControlService
import app.hononeko.miru.service.TautulliCompatService
import app.hononeko.miru.session.LiveActiveSessionRepository
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason
import arrow.core.left
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

private class TrackingRoutesHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) : AutoCloseable {
    val tx = ExposedTransactionRunner(dbHandle)
    val statsCache = StatsResultCache(maxBytes = StatsResultCache.megabytes(1), ttlMs = 60_000L)
    val identityCache = MediaUserIdentityCache()
    val rawUserRepo = ExposedUserRepository(dbHandle)
    val ignoredSnapshot = TrackingIgnoredUsersSnapshot(rawUserRepo)
    val userRepo =
        rawUserRepo.invalidatingStats(
            cache = statsCache,
            onMutated = { identityCache.invalidate() },
            onTrackingIgnoredMutated = {
                identityCache.invalidate()
                ignoredSnapshot.invalidate()
            },
        )
    val serverRepo =
        ExposedMediaServerRepository(dbHandle).invalidatingStats(
            cache = statsCache,
            onServerDeleted = { ignoredSnapshot.invalidate() },
            onMutated = { identityCache.invalidate() },
        )
    val rawSessionRepo = ExposedActiveSessionRepository(dbHandle)
    val liveSessionRepo =
        LiveActiveSessionRepository(
            delegate = rawSessionRepo,
            engines = emptyList(),
            mediaServerRepository = serverRepo,
        )
    val historyRepo = ExposedPlaybackHistoryRepository(dbHandle)
    val libraryRepo = ExposedLibraryRepository(dbHandle)
    val accountRepo = ExposedAuthAccountRepository(dbHandle)
    val sessionRepo = ExposedAuthSessionRepository(dbHandle)
    val apiKeyRepo = ExposedApiKeyRepository(dbHandle)
    val guardrailRepo = ExposedGuardrailRuleRepository(dbHandle)
    val auditRepo = ExposedStreamTerminationAuditRepository(dbHandle)

    val clearedSuppressedServerIds = mutableListOf<String>()
    val capabilitiesByServer = mutableMapOf<String, MediaServerCapabilities>()

    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = sessionRepo,
            apiKeyRepository = apiKeyRepo,
            userRepository = userRepo,
            authConfig =
                AuthConfig(
                    mode = AuthMode.LOCAL,
                    sessionSecret = TestCredentials.sessionSecret(seed = "tracking-routes"),
                ),
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
        )

    val appConfig =
        AppConfig(
            server = ServerConfig(port = 8080, host = "127.0.0.1"),
            database = DatabaseConfig.Sqlite(path = tempDir.resolve("tracking.db").toString()),
            session = SessionConfig(),
            auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret(seed = "tracking-routes")),
            tautulliCompat = TautulliCompatConfig(enabled = true),
        )

    val adapterResolver =
        ServerAdapterResolver.of(
            adapterForServer = { null },
            capabilitiesForServer = { sid ->
                capabilitiesByServer[sid] ?: MediaServerCapabilities.FULL
            },
        )

    val streamsAndUsersService =
        StreamsAndUsersService(
            activeSessionRepository = liveSessionRepo,
            userRepository = userRepo,
            playbackHistoryRepository = historyRepo,
            mediaServerRepository = serverRepo,
            authAccountRepository = accountRepo,
            libraryRepository = libraryRepo,
            transactionRunner = tx,
            identityCache = identityCache,
            capabilitiesForServer = { sid -> capabilitiesByServer[sid] ?: MediaServerCapabilities.FULL },
            onDiscardIgnoredUserSessions = { serverId, userId ->
                rawSessionRepo.deleteByServerAndUsers(serverId, setOf(userId)).also {
                    liveSessionRepo.invalidateCache()
                }
            },
            onClearSuppressedIgnoredSessions = { serverId ->
                clearedSuppressedServerIds += serverId
            },
        )

    val streamControlService =
        StreamControlService(
            adapterResolver = adapterResolver,
            activeSessionRepository = liveSessionRepo,
            userRepository = userRepo,
            guardrailRuleRepository = guardrailRepo,
            auditRepository = auditRepo,
            authAccountRepository = accountRepo,
            trackingIgnoredUsersProvider = ignoredSnapshot::allIgnoredUsers,
        )

    val tautulliCompatService =
        TautulliCompatService(
            playbackHistoryRepository = historyRepo,
            userRepository = userRepo,
            libraryRepository = libraryRepo,
            mediaServerRepository = serverRepo,
            adapterResolver = adapterResolver,
            authAccountRepository = accountRepo,
            activeSessionRepository = liveSessionRepo,
        )

    suspend fun createAdminAndUserCookies(): Pair<String, Pair<String, String>> {
        val adminPassword = TestCredentials.password(seed = "tracking-admin")
        val userPassword = TestCredentials.password(seed = "tracking-user")
        authService.setupInitialAdmin("admin", adminPassword, "admin@example.com").shouldBeRight()
        val adminLogin = authService.login("admin", adminPassword).shouldBeRight()
        val userAccount =
            authService.createAccount("viewer", userPassword, "viewer@example.com", MiruRole.USER).shouldBeRight()
        val userLogin = authService.login("viewer", userPassword).shouldBeRight()
        return adminLogin.signedToken to (userLogin.signedToken to userAccount.account.id)
    }

    suspend fun createAdminApiKey(): String {
        val adminAccount = accountRepo.findByNormalizedUsername("admin").shouldBeRight()!!
        return authService.createApiKey(adminAccount.id, "tautulli-key", MiruRole.ADMIN).shouldBeRight().rawKey
    }

    suspend fun seedServer(
        id: String,
        serverType: String,
        name: String,
    ): MediaServerRecord =
        serverRepo
            .upsert(
                MediaServerRecord(
                    id = id,
                    slug = id,
                    name = name,
                    serverType = serverType,
                    machineId = "mach-$id",
                    baseUrl = "http://$id.local:32400",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()

    suspend fun seedUser(
        id: String,
        serverId: String,
        externalUserId: String,
        username: String,
    ): UserRecord =
        userRepo
            .upsert(
                UserRecord(
                    id = id,
                    serverId = serverId,
                    externalUserId = externalUserId,
                    username = username,
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun withTrackingHarness(
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    block: suspend (TrackingRoutesHarness) -> Unit,
) {
    val tempDir = Files.createTempDirectory("miru-tracking-routes-")
    val dbPath = tempDir.resolve("tracking.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(path = dbPath)).shouldBeRight()
    TrackingRoutesHarness(tempDir, handle, leadershipState).use { harness ->
        kotlinx.coroutines.runBlocking {
            block(harness)
        }
    }
}

class UserTrackingIgnoreRoutesTest :
    FunSpec({
        test("PUT /api/v1/users/{id}/tracking toggles flag, evicts active sessions, preserves statsCache, and updates DTOs") {
            withTrackingHarness { harness ->
                val (adminCookie, userInfo) = harness.createAdminAndUserCookies()
                val (userCookie, viewerAccountId) = userInfo

                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "home-plex",
                            name = "Home Plex",
                            serverType = MediaServerProviderCatalog.PLEX,
                            machineId = "mach-plex",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            slug = "studio-jf",
                            name = "Studio Jellyfin",
                            serverType = MediaServerProviderCatalog.JELLYFIN,
                            machineId = "mach-jf",
                            baseUrl = "http://jf.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val probe =
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-probe",
                                serverId = "srv-plex",
                                externalUserId = "101",
                                username = "probe_bot",
                                displayName = "Probe Bot",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val viewerPlex =
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-viewer-plex",
                                serverId = "srv-plex",
                                externalUserId = "102",
                                username = "viewer_plex",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val viewerJf =
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-viewer-jf",
                                serverId = "srv-jf",
                                externalUserId = "jf-102",
                                username = "viewer_jf",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val anonUser =
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-anon",
                                serverId = "srv-plex",
                                externalUserId = ViewerIdentity.AnonymousClient("tivimate", "TiviMate").storageExternalId,
                                username = "TiviMate",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val deactivatedUnlinked =
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-revoked-unlinked",
                                serverId = "srv-plex",
                                externalUserId = "103",
                                username = "former",
                                deactivatedAtMs = 2_000L,
                                createdAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ).shouldBeRight()
                val deactivatedLinked =
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "u-revoked-linked",
                                serverId = "srv-plex",
                                externalUserId = "104",
                                username = "linked_former",
                                deactivatedAtMs = 2_000L,
                                createdAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ).shouldBeRight()

                // Link viewer account across both servers + a second account to the deactivated user
                harness.accountRepo
                    .replaceLinkedMediaUserIds(viewerAccountId, setOf(viewerPlex.id, viewerJf.id), createdAtMs = 2_000L)
                    .shouldBeRight()
                val adminAccount = harness.accountRepo.findByNormalizedUsername("admin").shouldBeRight()!!
                harness.accountRepo
                    .replaceLinkedMediaUserIds(adminAccount.id, setOf(deactivatedLinked.id), createdAtMs = 2_000L)
                    .shouldBeRight()

                // Seed 2 live streams for probe (disconnected-server fallback via liveSessionRepo)
                harness.rawSessionRepo
                    .upsertBatch(
                        listOf(
                            ActiveSessionRecord(
                                serverId = "srv-plex",
                                sessionKey = "sk-1",
                                userId = probe.id,
                                media = MediaMetadataRecord("rk-1", "movie", "Stream 1", durationMs = 600_000L),
                                viewOffsetMs = 10_000L,
                                state = "playing",
                                streamTech = StreamTechRecord("direct_play"),
                                player = PlayerRecord("ffprobe"),
                                startedAtMs = 1_000L,
                                lastSeenAtMs = 2_000L,
                            ),
                            ActiveSessionRecord(
                                serverId = "srv-plex",
                                sessionKey = "sk-2",
                                userId = probe.id,
                                media = MediaMetadataRecord("rk-2", "movie", "Stream 2", durationMs = 600_000L),
                                viewOffsetMs = 10_000L,
                                state = "playing",
                                streamTech = StreamTechRecord("direct_play"),
                                player = PlayerRecord("ffprobe"),
                                startedAtMs = 1_000L,
                                lastSeenAtMs = 2_000L,
                            ),
                        ),
                    ).shouldBeRight()
                // Prime unloaded cache + watch StatsResultCache invalidations
                harness.liveSessionRepo.findAll().shouldBeRight().shouldHaveSize(2)
                var statsInvalidationCount = 0
                harness.statsCache.listener =
                    object : StatsCacheListener {
                        override fun onLookup(
                            endpoint: StatsCacheEndpoint<*>,
                            hit: Boolean,
                        ) {
                            // No-op: test only verifies invalidation counts.
                        }

                        override fun onInvalidation(scope: StatsCacheInvalidationScope) {
                            statsInvalidationCount++
                        }
                    }

                val adminApiKey = harness.createAdminApiKey()

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            streaming =
                                StreamingRouteDeps(
                                    streamsAndUsersService = harness.streamsAndUsersService,
                                    streamControlService = harness.streamControlService,
                                    tautulliCompatService = harness.tautulliCompatService,
                                ),
                        )
                    }

                    // 401 unauthenticated
                    client
                        .put("/api/v1/users/${probe.id}/tracking") {
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }.status shouldBe HttpStatusCode.Unauthorized

                    // 403 non-admin USER (even for own linked media user!)
                    client
                        .put("/api/v1/users/${viewerPlex.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, userCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 400 validation errors: missing field, string, null, number
                    val invalidBodies =
                        listOf("{}", """{"trackingIgnored":"true"}""", """{"trackingIgnored":null}""", """{"trackingIgnored":1}""")
                    for (badBody in invalidBodies) {
                        val badResp =
                            client.put("/api/v1/users/${probe.id}/tracking") {
                                cookie(SESSION_COOKIE_NAME, adminCookie)
                                contentType(ContentType.Application.Json)
                                setBody(badBody)
                            }
                        badResp.status shouldBe HttpStatusCode.BadRequest
                        val problem = MiruJson.decodeFromString<ProblemDetails>(badResp.bodyAsText())
                        problem.errors?.containsKey("trackingIgnored") shouldBe true
                    }

                    // 404 unknown id, Miru accountId, and unlinked upstream-deactivated user
                    for (notFoundId in listOf("missing-id", viewerAccountId, deactivatedUnlinked.id)) {
                        client
                            .put("/api/v1/users/$notFoundId/tracking") {
                                cookie(SESSION_COOKIE_NAME, adminCookie)
                                contentType(ContentType.Application.Json)
                                setBody("""{"trackingIgnored":true}""")
                            }.status shouldBe HttpStatusCode.NotFound
                    }

                    // 409 anonymous client profile rejected
                    val anonResp =
                        client.put("/api/v1/users/${anonUser.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }
                    anonResp.status shouldBe HttpStatusCode.Conflict
                    anonResp.bodyAsText() shouldContain "anonymous"

                    // 200 turn tracking OFF for probe -> evicts 2 active streams, keeps StatsResultCache warm
                    val ignoreResp =
                        client.put("/api/v1/users/${probe.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }
                    ignoreResp.status shouldBe HttpStatusCode.OK
                    val ignoreDto = MiruJson.decodeFromString<UpdateUserTrackingResponse>(ignoreResp.bodyAsText())
                    ignoreDto shouldBe
                        UpdateUserTrackingResponse(
                            userId = probe.id,
                            serverId = "srv-plex",
                            trackingIgnored = true,
                            discardedStreamCount = 2,
                        )
                    harness.liveSessionRepo.findAll().shouldBeRight().shouldBeEmpty()
                    // StatsResultCache was NOT invalidated
                    statsInvalidationCount shouldBe 0

                    // 200 idempotent repeat returns 0 discarded
                    val repeatResp =
                        client.put("/api/v1/users/${probe.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }
                    repeatResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UpdateUserTrackingResponse>(repeatResp.bodyAsText()).discardedStreamCount shouldBe 0

                    // 200 linked upstream-deactivated user IS toggleable
                    client
                        .put("/api/v1/users/${deactivatedLinked.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }.status shouldBe HttpStatusCode.OK

                    // 200 partial ignore on multi-server linked account (only Plex ignored, Jellyfin tracked)
                    client
                        .put("/api/v1/users/${viewerPlex.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }.status shouldBe HttpStatusCode.OK

                    // GET /api/v1/users shows probe (trackingIgnored=true) and merged viewer (summary=false, linkedProfiles=[true,false])
                    val listResp =
                        client.get("/api/v1/users") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                        }
                    listResp.status shouldBe HttpStatusCode.OK
                    val usersList = MiruJson.decodeFromString<UsersListResponse>(listResp.bodyAsText()).users
                    val probeSummary = usersList.single { it.id == probe.id }
                    probeSummary.trackingIgnored.shouldBeTrue()
                    probeSummary.linkedProfiles.single().trackingIgnored.shouldBeTrue()

                    val viewerSummary = usersList.single { it.id == viewerAccountId }
                    viewerSummary.trackingIgnored.shouldBeFalse()
                    viewerSummary.linkedProfiles.associate { it.userId to it.trackingIgnored } shouldBe
                        mapOf(viewerPlex.id to true, viewerJf.id to false)

                    // Scoped GET /api/v1/users?serverId=srv-plex shows viewerPlex as trackingIgnored=true
                    val plexListResp =
                        client.get("/api/v1/users?serverId=srv-plex") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                        }
                    val plexUsers = MiruJson.decodeFromString<UsersListResponse>(plexListResp.bodyAsText()).users
                    plexUsers.single { it.id == viewerPlex.id }.trackingIgnored.shouldBeTrue()

                    // GET /api/v1/admin/guardrails reflects visible ignored count (probe + deactivatedLinked + viewerPlex = 3)
                    val guardrailsResp1 =
                        client.get("/api/v1/admin/guardrails") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                        }
                    guardrailsResp1.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<GuardrailRulesResponse>(guardrailsResp1.bodyAsText()).trackingIgnoredUserCount shouldBe 3

                    // If srv-plex stops supporting user identity, unlinked probe is excluded while linked profiles stay counted
                    harness.capabilitiesByServer["srv-plex"] = MediaServerCapabilities.FULL.copy(supportsUserIdentity = false)
                    val guardrailsRespDisabled =
                        client.get("/api/v1/admin/guardrails") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                        }
                    val disabledCount =
                        MiruJson.decodeFromString<GuardrailRulesResponse>(guardrailsRespDisabled.bodyAsText()).trackingIgnoredUserCount
                    disabledCount shouldBe 2
                    harness.capabilitiesByServer.remove("srv-plex")

                    // Tautulli /api/v2 get_users maps trackingIgnored=true -> keep_history=0 & do_notify=0
                    val tautulliResp =
                        client.get("/tautulli/home-plex/api/v2?cmd=get_users") {
                            header("X-Api-Key", adminApiKey)
                        }
                    tautulliResp.status shouldBe HttpStatusCode.OK
                    val tautulliUsers =
                        MiruJson
                            .parseToJsonElement(tautulliResp.bodyAsText())
                            .jsonObject["response"]!!
                            .jsonObject["data"]!!
                            .jsonArray
                            .associateBy { it.jsonObject["username"]!!.jsonPrimitive.content }
                    val tautulliProbe = tautulliUsers.getValue("probe_bot").jsonObject
                    tautulliProbe["keep_history"]!!.jsonPrimitive.int shouldBe 0
                    tautulliProbe["do_notify"]!!.jsonPrimitive.int shouldBe 0

                    // Resume tracking for probe -> clears suppressed keys and decrements guardrails count
                    val resumeResp =
                        client.put("/api/v1/users/${probe.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":false}""")
                        }
                    resumeResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UpdateUserTrackingResponse>(resumeResp.bodyAsText()).trackingIgnored.shouldBeFalse()
                    harness.clearedSuppressedServerIds shouldBe listOf("srv-plex")

                    val tautulliResumed =
                        MiruJson
                            .parseToJsonElement(
                                client
                                    .get("/tautulli/home-plex/api/v2?cmd=get_users") {
                                        header("X-Api-Key", adminApiKey)
                                    }.bodyAsText(),
                            ).jsonObject["response"]!!
                            .jsonObject["data"]!!
                            .jsonArray
                            .associateBy { it.jsonObject["username"]!!.jsonPrimitive.content }
                            .getValue("probe_bot")
                            .jsonObject
                    tautulliResumed["keep_history"]!!.jsonPrimitive.int shouldBe 1
                    tautulliResumed["do_notify"]!!.jsonPrimitive.int shouldBe 1

                    // Also ignore viewerJf -> merged summary becomes trackingIgnored=true
                    client
                        .put("/api/v1/users/${viewerJf.id}/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }.status shouldBe HttpStatusCode.OK
                    val detailResp =
                        client.get("/api/v1/users/$viewerAccountId") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                        }
                    MiruJson.decodeFromString<UserDetailResponse>(detailResp.bodyAsText()).user.trackingIgnored.shouldBeTrue()

                    // Deleting srv-jf cascades viewerJf and invalidates ignoredSnapshot so guardrails count drops by 1
                    harness.serverRepo.delete("srv-jf").shouldBeRight() shouldBe true
                    val guardrailsAfterDelete =
                        client.get("/api/v1/admin/guardrails") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                        }
                    val afterDeleteCount =
                        MiruJson.decodeFromString<GuardrailRulesResponse>(guardrailsAfterDelete.bodyAsText()).trackingIgnoredUserCount
                    afterDeleteCount shouldBe 2
                }
            }
        }

        test("PUT /api/v1/users/{id}/tracking returns 503 Service Unavailable on a standby HA follower") {
            val follower = MutableLeadershipState(initialLeader = false)
            withTrackingHarness(leadershipState = follower) { harness ->
                val (adminCookie, _) = harness.createAdminAndUserCookies()
                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            streaming =
                                StreamingRouteDeps(
                                    streamsAndUsersService = harness.streamsAndUsersService,
                                    streamControlService = harness.streamControlService,
                                ),
                        )
                    }

                    val resp =
                        client.put("/api/v1/users/u-any/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }
                    resp.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }
        }

        test("PUT /api/v1/users/{id}/tracking rejects blank IDs and propagates runtime discard errors") {
            withTrackingHarness { harness ->
                val (adminCookie, _) = harness.createAdminAndUserCookies()
                harness.seedServer(id = "srv-plex", serverType = "plex", name = "Home Plex")
                val probe =
                    harness.seedUser(
                        id = "u-probe",
                        serverId = "srv-plex",
                        externalUserId = "900",
                        username = "probe_bot",
                    )

                val adminPrincipal =
                    MiruPrincipal(
                        accountId = "acc-admin",
                        username = "admin",
                        role = MiruRole.ADMIN,
                    )

                // Direct service validation check for blank/whitespace ID
                harness.streamsAndUsersService.updateUserTrackingIgnored(adminPrincipal, "   ", true).shouldBeLeft()

                // Direct service check when onDiscardIgnoredUserSessions returns Left -> degrades gracefully with 0 discarded
                val failingService =
                    StreamsAndUsersService(
                        activeSessionRepository = harness.liveSessionRepo,
                        playbackHistoryRepository = harness.historyRepo,
                        userRepository = harness.userRepo,
                        mediaServerRepository = harness.serverRepo,
                        authAccountRepository = harness.accountRepo,
                        identityCache = harness.identityCache,
                        onDiscardIgnoredUserSessions = { _, _ ->
                            MiruError.PersistenceError("discard", "simulated failure").left()
                        },
                    )
                val degraded = failingService.updateUserTrackingIgnored(adminPrincipal, probe.id, true).shouldBeRight()
                degraded.trackingIgnored.shouldBeTrue()
                degraded.discardedStreamCount shouldBe 0

                // HTTP blank ID (%20%20) -> 400 Bad Request
                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            streaming =
                                StreamingRouteDeps(
                                    streamsAndUsersService = harness.streamsAndUsersService,
                                    streamControlService = harness.streamControlService,
                                ),
                        )
                    }

                    client
                        .put("/api/v1/users/%20%20/tracking") {
                            cookie(SESSION_COOKIE_NAME, adminCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"trackingIgnored":true}""")
                        }.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("LiveStreamMetricsBinder updates active stream gauges without counting discarded plays as completed") {
            withTrackingHarness { harness ->
                harness.seedServer(id = "srv-plex", serverType = "plex", name = "Home Plex")
                val probe =
                    harness.seedUser(
                        id = "u-probe",
                        serverId = "srv-plex",
                        externalUserId = "900",
                        username = "probe_bot",
                    )
                val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
                val binder =
                    LiveStreamMetricsBinder(
                        registry = registry,
                        serverNameByIdProvider = { "Home Plex" },
                    )
                val session =
                    ActiveSessionRecord(
                        serverId = "srv-plex",
                        sessionKey = "sk-metrics",
                        userId = probe.id,
                        media = MediaMetadataRecord("rk-m", "movie", "Test Movie", durationMs = 600_000L),
                        viewOffsetMs = 10_000L,
                        state = "playing",
                        streamTech = StreamTechRecord("direct_play", bandwidthKbps = 8_000),
                        player = PlayerRecord("ffprobe", location = "lan"),
                        startedAtMs = 1_000L,
                        lastSeenAtMs = 2_000L,
                    )

                binder.onSessionEvent(
                    SessionEvent.SessionStarted(
                        serverId = "srv-plex",
                        key = session.key,
                        timestampMs = 1_000L,
                        session = session,
                    ),
                )
                registry
                    .find(MiruMetricNames.METRIC_ACTIVE_STREAMS)
                    .gauges()
                    .sumOf { it.value() } shouldBe 1.0

                // Mid-stream tracking-ignore discard emits SessionStopped(historyRecord = null, suppressStopWebhook = true)
                binder.onSessionEvent(
                    SessionEvent.SessionStopped(
                        serverId = "srv-plex",
                        key = session.key,
                        timestampMs = 5_000L,
                        session = session,
                        historyRecord = null,
                        mergedIntoHistory = false,
                        reason = StopReason.EXPLICIT_STOP,
                        suppressStopWebhook = true,
                    ),
                )
                registry
                    .find(MiruMetricNames.METRIC_ACTIVE_STREAMS)
                    .gauges()
                    .sumOf { it.value() } shouldBe 0.0
                registry.find(MiruMetricNames.METRIC_PLAYS_COMPLETED_TOTAL).counter().shouldBeNull()
            }
        }
    })
