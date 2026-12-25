package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.http.PersonalHighlightsResponse
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.time.Instant
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private val FIXED_HIGHLIGHTS_NOW_MS = Instant.parse("2026-10-15T15:00:00Z").toEpochMilli()

class PersonalHighlightsRoutesTest :
    FunSpec({
        test("GET /api/v1/stats/highlights/current enforces auth, validates tz, and returns timely personal highlights") {
            val dir = Files.createTempDirectory("miru-highlights-routes-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val historyRepo = ExposedPlaybackHistoryRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val prefsRepo = ExposedUserPreferencesRepository(handle)
                val libraryRepo = ExposedLibraryRepository(handle)
                val highlightsSnapshotRepo = ExposedPersonalHighlightsSnapshotRepository(handle)
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "super-secret-session-signing-key-32-chars",
                    )
                val authService =
                    AuthService(
                        accountRepository = accountRepo,
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = userRepo,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        preferencesRepository = prefsRepo,
                        clock = { FIXED_HIGHLIGHTS_NOW_MS },
                    )
                val analyticsServices =
                    createAnalyticsServices(
                        playbackHistoryRepository = historyRepo,
                        userRepository = userRepo,
                        mediaServerRepository = serverRepo,
                        accountRepository = accountRepo,
                        libraryRepository = libraryRepo,
                        userPreferencesRepository = prefsRepo,
                        personalHighlightsSnapshotRepository = highlightsSnapshotRepo,
                        clock = { FIXED_HIGHLIGHTS_NOW_MS },
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                serverRepo
                    .upsert(MediaServerRecord("srv-1", "Plex", "PLEX", "mach-1", "http://plex", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                userRepo
                    .upsert(UserRecord("u-alice", "srv-1", "ext-1", "alice", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                val adminSetup = authService.setupInitialAdmin("admin", "Admin-Pass-123456").shouldBeRight()
                val adminCookie = "$SESSION_COOKIE_NAME=${adminSetup.signedToken}"
                val userAccount =
                    authService
                        .createAccount(
                            username = "alice",
                            password = "Alice-Pass-123456",
                            role = app.hononeko.miru.auth.MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin = authService.login("alice", "Alice-Pass-123456").shouldBeRight()
                val aliceCookie = "$SESSION_COOKIE_NAME=${aliceLogin.signedToken}"

                for ((id, iso) in listOf("p1" to "2024-10-31T22:00:00Z", "p2" to "2025-10-31T22:00:00Z")) {
                    val stoppedMs = Instant.parse(iso).toEpochMilli()
                    historyRepo
                        .insert(
                            PlaybackHistoryRecord(
                                id = id,
                                serverId = "srv-1",
                                userId = "u-alice",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "rk-h1",
                                        mediaType = "movie",
                                        title = "Halloween",
                                        year = 1978,
                                        thumbPath = "/thumb/h1",
                                        durationMs = 7_200_000L,
                                    ),
                                viewOffsetMs = 7_000_000L,
                                watchedDurationSec = 7_000,
                                pausedDurationSec = 0,
                                completionPercent = 97.0,
                                isWatched = true,
                                streamTech = StreamTechRecord("direct_play"),
                                player = PlayerRecord(playerName = "Web"),
                                startedAtMs = stoppedMs - 7_000_000L,
                                stoppedAtMs = stoppedMs,
                            ),
                        ).shouldBeRight()
                }
                userAccount.account.id.isNotBlank() shouldBe true

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            streaming = StreamingRouteDeps(analyticsServices = analyticsServices),
                        )
                    }

                    // 401 when unauthenticated
                    client.get("/api/v1/stats/highlights/current").status shouldBe HttpStatusCode.Unauthorized

                    // 400 Problem Details on invalid tz (unknown or arbitrary fixed offset)
                    for (invalidTz in listOf("Invalid/Zone", "+00:00:01", "UTC+2", "Z")) {
                        val badTz =
                            client.get("/api/v1/stats/highlights/current") {
                                parameter("tz", invalidTz)
                                header(HttpHeaders.Cookie, aliceCookie)
                            }
                        badTz.status shouldBe HttpStatusCode.BadRequest
                        badTz.headers[HttpHeaders.ContentType]?.startsWith("application/problem+json") shouldBe true
                    }

                    // 400 Problem Details on arbitrary fixed-offset timeZone saved in user preferences
                    val badPrefTz =
                        client.put("/api/v1/auth/me/preferences") {
                            header(HttpHeaders.Cookie, aliceCookie)
                            contentType(ContentType.Application.Json)
                            setBody("""{"timeZone":"+00:00:01"}""")
                        }
                    badPrefTz.status shouldBe HttpStatusCode.BadRequest

                    // 200 OK for linked user -> Halloween window with patterns
                    val okResp =
                        client.get("/api/v1/stats/highlights/current?tz=America/New_York") {
                            header(HttpHeaders.Cookie, aliceCookie)
                        }
                    okResp.status shouldBe HttpStatusCode.OK
                    val body = MiruJson.decodeFromString<PersonalHighlightsResponse>(okResp.bodyAsText())
                    body.window shouldBe "halloween"
                    body.title shouldBe "Spooky Season"
                    body.theme shouldBe "halloween"
                    body.isYearInReviewSeason shouldBe false
                    body.yearInReviewYear shouldBe 2025
                    body.computedAtMs shouldBe FIXED_HIGHLIGHTS_NOW_MS
                    body.patterns.shouldNotBeEmpty()

                    // 200 OK with empty patterns for unlinked admin account
                    val unlinkedResp =
                        client.get("/api/v1/stats/highlights/current") {
                            header(HttpHeaders.Cookie, adminCookie)
                        }
                    unlinkedResp.status shouldBe HttpStatusCode.OK
                    val unlinkedBody = MiruJson.decodeFromString<PersonalHighlightsResponse>(unlinkedResp.bodyAsText())
                    unlinkedBody.window shouldBe "evergreen"
                    unlinkedBody.theme.shouldBeNull()
                    unlinkedBody.patterns.shouldBeEmpty()
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
