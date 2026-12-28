package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.UpdateOwnProfileCommand
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.MediaUserLinkMode
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.analytics.http.HistoryDetailResponse
import app.hononeko.miru.analytics.http.HistoryListResponse
import app.hononeko.miru.analytics.service.HistoryQueryParams
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.service.TautulliCompatService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private const val NOW_MS = 1_800_000_000_000L

private class NameHarness(
    private val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val appConfig: AppConfig,
    val authService: AuthService,
) : AutoCloseable {
    val servers = ExposedMediaServerRepository(dbHandle)
    val users = ExposedUserRepository(dbHandle)
    val accounts = ExposedAuthAccountRepository(dbHandle)
    val sessions = ExposedAuthSessionRepository(dbHandle)
    val apiKeys = ExposedApiKeyRepository(dbHandle)
    val activeSessions = ExposedActiveSessionRepository(dbHandle)
    val history = ExposedPlaybackHistoryRepository(dbHandle)
    val library = ExposedLibraryRepository(dbHandle)
    val streamsAndUsers =
        StreamsAndUsersService(
            activeSessionRepository = activeSessions,
            userRepository = users,
            playbackHistoryRepository = history,
            mediaServerRepository = servers,
            authAccountRepository = accounts,
            clock = { NOW_MS },
            onAccountProfileChanged = authService::invalidateAccount,
        )
    val analytics =
        createAnalyticsServices(
            playbackHistoryRepository = history,
            userRepository = users,
            clock = { NOW_MS },
            mediaServerRepository = servers,
            accountRepository = accounts,
        )

    suspend fun seed() {
        for ((id, name) in listOf("srv-plex" to "Plex", "srv-jf" to "Jellyfin")) {
            servers
                .upsert(
                    MediaServerRecord(
                        id = id,
                        name = name,
                        serverType = if (id == "srv-plex") "PLEX" else "JELLYFIN",
                        machineId = "machine-$id",
                        baseUrl = "http://$id.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
        }
        user("mu-mom", "srv-plex", "100", "mom42", displayName = "Margaret")
        user("mu-mom-jf", "srv-jf", "jf-100", "margaret", displayName = "Margaret T.", createdAtMs = 2_000L)
        user("mu-kid", "srv-plex", "200", "kid99", displayName = null)
        play("hist-mom", "mu-mom", startedAtMs = NOW_MS - 3_600_000L)
    }

    suspend fun user(
        id: String,
        serverId: String,
        externalId: String,
        username: String,
        displayName: String?,
        createdAtMs: Long = 1_000L,
    ) = users
        .upsert(
            UserRecord(
                id = id,
                serverId = serverId,
                externalUserId = externalId,
                username = username,
                displayName = displayName,
                createdAtMs = createdAtMs,
                updatedAtMs = createdAtMs,
            ),
        ).shouldBeRight()

    suspend fun play(
        id: String,
        userId: String,
        startedAtMs: Long,
    ) = history
        .insert(
            PlaybackHistoryRecord(
                id = id,
                serverId = "srv-plex",
                userId = userId,
                media = MediaMetadataRecord(ratingKey = "rk-1", mediaType = "movie", title = "Dune", durationMs = 1_000_000L),
                viewOffsetMs = 900_000L,
                watchedDurationSec = 900,
                completionPercent = 90.0,
                isWatched = true,
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                player = PlayerRecord(playerName = "TV"),
                startedAtMs = startedAtMs,
                stoppedAtMs = startedAtMs + 900_000L,
            ),
        ).shouldBeRight()

    suspend fun streaming(
        userId: String,
        serverId: String = "srv-plex",
    ) = activeSessions
        .upsert(
            ActiveSessionRecord(
                serverId = serverId,
                sessionKey = "s-$userId",
                sessionId = "plex-$userId",
                userId = userId,
                media = MediaMetadataRecord("rk-live", "movie", "Live Movie", durationMs = 2_000_000L),
                viewOffsetMs = 500_000L,
                state = "playing",
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                player = PlayerRecord(playerName = "Apple TV"),
                startedAtMs = NOW_MS - 60_000L,
                lastSeenAtMs = NOW_MS,
            ),
        ).shouldBeRight()

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createNameHarness(authMode: AuthMode = AuthMode.LOCAL): NameHarness {
    val dir = Files.createTempDirectory("miru-display-name-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig = AuthConfig(mode = authMode, sessionSecret = "super-secret-session-signing-key-32-chars")
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = ExposedUserRepository(handle),
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )
    return NameHarness(tempDir = dir, dbHandle = handle, appConfig = appConfig, authService = authService)
}

private fun ApplicationTestBuilder.setupNameApp(harness: NameHarness) {
    application {
        miruModule(
            config = harness.appConfig,
            auth = AuthRouteDeps(authService = harness.authService),
            streaming =
                StreamingRouteDeps(
                streamsAndUsersService = harness.streamsAndUsers,
                analyticsServices = harness.analytics,
                ),
        )
    }
}

private suspend fun HttpClient.patchName(
    userId: String,
    body: String,
    sessionToken: String? = null,
): HttpResponse =
    patch("/api/v1/users/$userId") {
        if (sessionToken != null) cookie(SESSION_COOKIE_NAME, sessionToken)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

private fun nameBody(displayName: String?): String = buildJsonObject { put("displayName", displayName) }.toString()

private suspend fun HttpResponse.detail(): UserDetailResponse {
    shouldHaveStatus(HttpStatusCode.OK)
    return MiruJson.decodeFromString<UserDetailResponse>(bodyAsText())
}

private val ADMIN =
    MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN, authSource = AuthSource.SESSION_COOKIE)

class UserDisplayNameRoutesTest :
    FunSpec({
        test("PATCH /api/v1/users/{id} names a person, on their account if they have one, for admins only") {
            createNameHarness().use { harness ->
                harness.seed()
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val momAccount =
                    harness.authService
                        .createAccount(
                            username = "mom",
                            password = "Mom-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("mu-mom", "mu-mom-jf"),
                        ).shouldBeRight()
                        .account
                val mom = harness.authService.login("mom", "Mom-password-123").shouldBeRight()

                testApplication {
                    setupNameApp(harness)

                    suspend fun momsOwnName(): String? =
                        MiruJson
                            .decodeFromString<PrincipalResponse>(
                                client.get("/api/v1/auth/me") { cookie(SESSION_COOKIE_NAME, mom.signedToken) }.bodyAsText(),
                            ).displayName

                    client.patchName("mu-kid", nameBody("Kiddo")).status shouldBe HttpStatusCode.Unauthorized
                    // Not even for themselves: their own profile is where they rename themselves
                    client.patchName("mu-mom", nameBody("Mom"), mom.signedToken).shouldBeProblem(HttpStatusCode.Forbidden)
                    momsOwnName() shouldBe "Margaret"

                    // Without an account, the name goes on the media user
                    val kid = client.patchName("mu-kid", nameBody("  Kiddo  "), admin.signedToken).detail()
                    kid.user.id shouldBe "mu-kid"
                    kid.user.displayName shouldBe "Kiddo"
                    kid.user.hasCustomDisplayName shouldBe true
                    kid.user.username shouldBe "kid99"
                    harness.users.findById("mu-kid").shouldBeRight()?.alias shouldBe "Kiddo"

                    // With one, it goes on the account, whichever of their ids is used, and their session sees it at once
                    val named = client.patchName("mu-mom-jf", nameBody("Grandma"), admin.signedToken).detail()
                    named.user.id shouldBe momAccount.id
                    named.user.displayName shouldBe "Grandma"
                    named.user.hasCustomDisplayName shouldBe true
                    named.user.linkedProfiles.associate { it.userId to it.displayName } shouldBe
                        mapOf("mu-mom" to "Margaret", "mu-mom-jf" to "Margaret T.")
                    harness.accounts.findById(momAccount.id).shouldBeRight()?.displayName shouldBe "Grandma"
                    harness.users.findByIds(listOf("mu-mom", "mu-mom-jf")).shouldBeRight().map { it.alias } shouldBe listOf(null, null)
                    momsOwnName() shouldBe "Grandma"
                    client.patchName(momAccount.id, nameBody("Mum"), admin.signedToken).detail().user.displayName shouldBe "Mum"

                    val longest = "a".repeat(100)
                    client.patchName("mu-kid", nameBody(" $longest "), admin.signedToken).detail().user.displayName shouldBe longest
                    for (invalid in listOf(longest + "a", "Bad\u0007Name", "Tab\tName")) {
                        client.patchName("mu-kid", nameBody(invalid), admin.signedToken).shouldBeProblem(field = "displayName")
                    }
                    // The name is required, so a request that forgets or misspells it does not clear one
                    for (malformed in listOf("{}", """{"DisplayName":null}""", """{"displayName":42}""", """{"displayName":["Kid"]}""")) {
                        client.patchName("mu-kid", malformed, admin.signedToken).shouldBeProblem(field = "displayName")
                    }
                    client.patchName("mu-kid", "[]", admin.signedToken).shouldBeProblem()
                    harness.users.findById("mu-kid").shouldBeRight()?.alias shouldBe longest

                    // Blank or null clears it, and the names on the servers show again
                    client.patchName("mu-kid", nameBody("   "), admin.signedToken).detail().user.let {
                        it.displayName.shouldBeNull()
                        it.hasCustomDisplayName shouldBe false
                    }
                    client.patchName("mu-mom", nameBody(null), admin.signedToken).detail().user.let {
                        it.displayName shouldBe "Margaret"
                        it.hasCustomDisplayName shouldBe false
                    }
                    momsOwnName() shouldBe "Margaret"

                    client.patchName("mu-nobody", nameBody("Nobody"), admin.signedToken).shouldBeProblem(HttpStatusCode.NotFound)
                }
            }
        }

        test("names a user on an AUTH_MODE=none instance without accounts, and the name shows on every page of them") {
            createNameHarness(authMode = AuthMode.NONE).use { harness ->
                harness.seed()
                harness.streaming("mu-mom")

                testApplication {
                    setupNameApp(harness)

                    client.patchName("mu-mom", nameBody("Grandma")).detail().user.displayName shouldBe "Grandma"

                    val list = MiruJson.decodeFromString<UsersListResponse>(client.get("/api/v1/users").bodyAsText()).users
                    val mom = list.single { it.id == "mu-mom" }
                    mom.displayName shouldBe "Grandma"
                    mom.hasCustomDisplayName shouldBe true
                    mom.username shouldBe "mom42"
                    // The profile keeps the server's name, for the editor to show beside it
                    mom.linkedProfiles.single().displayName shouldBe "Margaret"
                    list.single { it.id == "mu-kid" }.let {
                        it.displayName.shouldBeNull()
                        it.hasCustomDisplayName shouldBe false
                    }

                    val detail = MiruJson.decodeFromString<UserDetailResponse>(client.get("/api/v1/users/mu-mom").bodyAsText())
                    detail.user.displayName shouldBe "Grandma"
                    detail.activeStreams.single().user.displayName shouldBe "Grandma"

                    val streams = MiruJson.decodeFromString<ActiveStreamsResponse>(client.get("/api/v1/streams").bodyAsText())
                    streams.streams.single().user.displayName shouldBe "Grandma"

                    val historyItems = MiruJson.decodeFromString<HistoryListResponse>(client.get("/api/v1/history").bodyAsText()).items
                    historyItems.single().displayName shouldBe "Grandma"
                    val historyDetail =
                        MiruJson.decodeFromString<HistoryDetailResponse>(client.get("/api/v1/history/hist-mom").bodyAsText())
                    historyDetail.displayName shouldBe "Grandma"
                    historyDetail.username shouldBe "mom42"
                }
            }
        }

        test("gives a person one name on every server, which linking carries over and their own profile edits") {
            createNameHarness().use { harness ->
                harness.seed()
                harness.streaming("mu-mom")
                harness.streaming("mu-mom-jf", serverId = "srv-jf")
                // Named while she had no account
                harness.streamsAndUsers.updateUserDisplayName(ADMIN, "mu-mom-jf", "Grandma").shouldBeRight()

                suspend fun streamNames(): List<String?> =
                    harness.streamsAndUsers
                        .listActiveStreams(ADMIN)
                        .shouldBeRight()
                        .streams
                        .map { it.user.displayName }
                streamNames().sortedBy { it } shouldBe listOf("Grandma", "Margaret")

                // Linked, she is one person: her name moves to the account, and both servers' streams show it
                val created =
                    harness.authService
                        .createAccount(
                            username = "mom",
                            password = "Mom-password-123",
                            linkedMediaUserIds = setOf("mu-mom", "mu-mom-jf"),
                        ).shouldBeRight()
                created.account.displayName shouldBe "Grandma"
                harness.users.findById("mu-mom-jf").shouldBeRight()?.alias.shouldBeNull()
                streamNames() shouldBe listOf("Grandma", "Grandma")
                harness.analytics.history
                    .queryHistory(ADMIN, HistoryQueryParams())
                    .shouldBeRight()
                    .items
                    .single()
                    .user
                    ?.shownName shouldBe "Grandma"
                val tautulli =
                    TautulliCompatService(
                        playbackHistoryRepository = harness.history,
                        userRepository = harness.users,
                        libraryRepository = harness.library,
                        mediaServerRepository = harness.servers,
                        authAccountRepository = harness.accounts,
                    )
                tautulli.itemUserStats("srv-plex", "rk-1").shouldBeRight().single().user.shownName shouldBe "Grandma"

                // Renaming herself renames her everywhere
                val mom = harness.authService.login("mom", "Mom-password-123").shouldBeRight()
                harness.authService.accountProfiles
                    .updateOwnProfile(mom.principal, UpdateOwnProfileCommand(displayName = "Mum"))
                    .shouldBeRight()
                streamNames() shouldBe listOf("Mum", "Mum")
                harness.streamsAndUsers
                    .getUserDetail(ADMIN, "mu-mom")
                    .shouldBeRight()
                    .user
                    .let {
                        it.displayName shouldBe "Mum"
                        it.hasCustomDisplayName shouldBe true
                    }

                // merged=false returns raw per-server profiles consistently for both linked and unlinked users
                harness.streamsAndUsers.updateUserDisplayName(ADMIN, "mu-kid", "Junior").shouldBeRight()
                val unmerged = harness.streamsAndUsers.listUsers(ADMIN, merged = false).shouldBeRight().users
                unmerged.first { it.id == "mu-mom" }.let {
                    it.displayName shouldBe "Margaret"
                    it.hasCustomDisplayName shouldBe false
                }
                unmerged.first { it.id == "mu-mom-jf" }.let {
                    it.displayName shouldBe "Margaret T."
                    it.hasCustomDisplayName shouldBe false
                }
                unmerged.first { it.id == "mu-kid" }.let {
                    it.displayName.shouldBeNull()
                    it.hasCustomDisplayName shouldBe false
                }

                // Unlinked, the name stays with the account; her media users go by their names on the servers again
                harness.authService.setLinkedMediaUsers(created.account.id, emptySet()).shouldBeRight()
                streamNames().sortedBy { it } shouldBe listOf("Margaret", "Margaret T.")
            }
        }

        test("linked Miru accounts are never flagged userDeactivated in history, overview, or user stats when one profile lost access") {
            createNameHarness().use { harness ->
                harness.seed()
                val deactivatedPlex =
                    harness.users
                        .findById("mu-mom")
                        .shouldBeRight()!!
                        .copy(deactivatedAtMs = NOW_MS - 1_000L, updatedAtMs = NOW_MS - 1_000L)
                harness.users.upsert(deactivatedPlex).shouldBeRight()
                // Also create an unlinked deactivated user with a play to contrast
                harness.users
                    .upsert(
                        UserRecord(
                            id = "mu-ex",
                            serverId = "srv-plex",
                            externalUserId = "300",
                            username = "exuser",
                            createdAtMs = 1_000L,
                            updatedAtMs = NOW_MS - 1_000L,
                            deactivatedAtMs = NOW_MS - 1_000L,
                        ),
                    ).shouldBeRight()
                harness.play("hist-ex", "mu-ex", startedAtMs = NOW_MS - 3_500_000L)

                val created =
                    harness.authService
                        .createAccount(
                            username = "mom",
                            password = "Mom-password-123",
                            linkedMediaUserIds = setOf("mu-mom", "mu-mom-jf"),
                        ).shouldBeRight()

                val historyItems = harness.analytics.history.queryHistory(ADMIN, HistoryQueryParams()).shouldBeRight().items
                (historyItems.first { it.record.id == "hist-mom" }.user?.isDeactivated == true) shouldBe false
                (historyItems.first { it.record.id == "hist-ex" }.user?.isDeactivated == true) shouldBe true

                (harness.analytics.history.getHistoryDetail(ADMIN, "hist-mom").shouldBeRight().user?.isDeactivated == true) shouldBe false
                (harness.analytics.history.getHistoryDetail(ADMIN, "hist-ex").shouldBeRight().user?.isDeactivated == true) shouldBe true

                val overview = harness.analytics.statsOverview.getOverviewStats(ADMIN, rangeRaw = "7d").shouldBeRight()
                val dailyUsers = overview.playsPerDay.flatMap { it.users }
                dailyUsers.first { it.userId == created.account.id }.deactivated shouldBe false
                dailyUsers.first { it.userId == "mu-ex" }.deactivated shouldBe true

                val serverOverview =
                    harness.analytics.statsOverview.getOverviewStats(ADMIN, rangeRaw = "7d", serverId = "srv-plex").shouldBeRight()
                val serverDailyUsers = serverOverview.playsPerDay.flatMap { it.users }
                serverDailyUsers.first { it.userId == "mu-mom" }.deactivated shouldBe false
                serverDailyUsers.first { it.userId == "mu-ex" }.deactivated shouldBe true

                val userStats = harness.analytics.statsOverview.getUserStats(ADMIN, created.account.id, rangeRaw = "7d").shouldBeRight()
                userStats.playsPerDay.flatMap { it.users }.single().deactivated shouldBe false
            }
        }

        test("setMediaUserLinkMode(AUTO) returns migrated alias and email linker prefers active users over deactivated ones") {
            createNameHarness().use { harness ->
                harness.seed()
                val activeMom =
                    harness.users
                        .findById("mu-mom")
                        .shouldBeRight()!!
                        .copy(email = "mom@example.com", updatedAtMs = NOW_MS)
                harness.users.upsert(activeMom).shouldBeRight()
                harness.users.updateAlias("mu-mom", "Grandma", updatedAtMs = NOW_MS).shouldBeRight()

                // Deactivated historical Plex user sharing the same email must not block linking the active one
                harness.users
                    .upsert(
                        UserRecord(
                            id = "mu-mom-old",
                            serverId = "srv-plex",
                            externalUserId = "101",
                            username = "mom_old",
                            email = "mom@example.com",
                            createdAtMs = 500L,
                            updatedAtMs = NOW_MS,
                            deactivatedAtMs = NOW_MS - 10_000L,
                        ),
                    ).shouldBeRight()
                // Lone deactivated user on Jellyfin must not be auto-linked to a new SSO account
                harness.users
                    .upsert(
                        UserRecord(
                            id = "mu-mom-jf-old",
                            serverId = "srv-jf",
                            externalUserId = "jf-999",
                            username = "mom_jf_old",
                            email = "mom@example.com",
                            createdAtMs = 500L,
                            updatedAtMs = NOW_MS,
                            deactivatedAtMs = NOW_MS - 10_000L,
                        ),
                    ).shouldBeRight()

                val oidcAccount =
                    AuthAccountRecord(
                        id = "acc-oidc-mom",
                        username = "mom-sso",
                        usernameNormalized = "mom-sso",
                        passwordHash = "",
                        role = "USER",
                        authProvider = "OIDC",
                        externalSubject = "sub-mom",
                        email = "mom@example.com",
                        emailVerified = true,
                        mediaUserLinkMode = MediaUserLinkMode.MANUAL.name,
                        createdAtMs = NOW_MS,
                        updatedAtMs = NOW_MS,
                    )
                harness.accounts.insert(oidcAccount).shouldBeRight()

                val oidcAuthConfig =
                    harness.appConfig.auth.copy(
                        mode = AuthMode.OIDC,
                        oidc =
                            OidcConfig(
                                enabled = true,
                                issuerUrl = "https://idp.example.com",
                                clientId = "miru-client",
                                autoLinkByEmail = true,
                            ),
                    )
                val emailLinker =
                    EmailMediaUserLinker(
                        accountRepository = harness.accounts,
                        userRepository = harness.users,
                        authConfig = oidcAuthConfig,
                        clock = { NOW_MS },
                    )
                val authWithLinker =
                    AuthService(
                        accountRepository = harness.accounts,
                        sessionRepository = harness.sessions,
                        apiKeyRepository = harness.apiKeys,
                        userRepository = harness.users,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = oidcAuthConfig,
                        emailLinker = emailLinker,
                        clock = { NOW_MS },
                    )

                val result = authWithLinker.setMediaUserLinkMode("acc-oidc-mom", MediaUserLinkMode.AUTO).shouldBeRight()
                result.linkedMediaUserIds shouldBe setOf("mu-mom")
                result.account.displayName shouldBe "Grandma"
                harness.users.findById("mu-mom").shouldBeRight()?.alias.shouldBeNull()
            }
        }

        test("ExposedUserRepository with authInvalidationChannel updates linked account displayName and notifies on concurrent link") {
            createNameHarness().use { harness ->
                harness.seed()
                val created =
                    harness.authService
                        .createAccount(
                            username = "mom-linked",
                            password = app.hononeko.miru.auth.TestCredentials.password(seed = "mom-linked"),
                            role = MiruRole.USER,
                        ).shouldBeRight()
                harness.accounts
                    .replaceLinkedMediaUserIds(created.account.id, setOf("mu-mom"), createdAtMs = NOW_MS)
                    .shouldBeRight()
                val channelUserRepo =
                    ExposedUserRepository(harness.dbHandle, authInvalidationChannel = "miru_auth_invalidation")
                val updated = channelUserRepo.updateAlias("mu-mom", "Ali", updatedAtMs = NOW_MS + 10L).shouldBeRight()
                updated.shouldNotBeNull().alias.shouldBeNull()
                harness.accounts.findById(created.account.id).shouldBeRight()?.displayName shouldBe "Ali"

                // Simulate a concurrent link where resolveViewer saw no accountId, then updateAlias routed to auth_accounts.
                val notified = mutableListOf<String>()
                val staleLookupAccounts =
                    object : app.hononeko.miru.persistence.repository.AuthAccountRepository by harness.accounts {
                        private val first = java.util.concurrent.atomic.AtomicBoolean(true)

                        override suspend fun findAccountIdByMediaUserId(mediaUserId: String) =
                            if (first.getAndSet(false)) arrow.core.Either.Right(null)
                            else harness.accounts.findAccountIdByMediaUserId(mediaUserId)
                    }
                val service =
                    StreamsAndUsersService(
                        activeSessionRepository = harness.activeSessions,
                        userRepository = channelUserRepo,
                        playbackHistoryRepository = harness.history,
                        mediaServerRepository = harness.servers,
                        authAccountRepository = staleLookupAccounts,
                        clock = { NOW_MS + 20L },
                        onAccountProfileChanged = { notified += it },
                    )
                service.updateUserDisplayName(ADMIN, "mu-mom", "Nana").shouldBeRight()
                notified shouldBe listOf(created.account.id)
                harness.accounts.findById(created.account.id).shouldBeRight()?.displayName shouldBe "Nana"
            }
        }
    })
