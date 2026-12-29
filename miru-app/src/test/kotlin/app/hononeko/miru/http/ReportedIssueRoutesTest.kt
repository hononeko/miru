package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueClientObservations
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssuePlaybackContext
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueSubtitle
import app.hononeko.miru.issues.CanonicalIssueTarget
import app.hononeko.miru.issues.CanonicalIssueVersion
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedReportedIssueRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.IntegrationRouteDeps
import app.hononeko.miru.service.MediaReportedIssueSummary
import app.hononeko.miru.service.MediaReportedIssuesContext
import app.hononeko.miru.service.ReportedIssueQueryService
import app.hononeko.miru.service.ReportedIssueSyncService
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.file.Files

private class RouteTestIssueProvider(
    override val source: CanonicalSourceRef,
    var items: MutableList<CanonicalMediaIssue>,
) : CanonicalIssueProvider {
    override val capabilities = CanonicalIssueCapabilities(supportsDetail = true)

    override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
        CanonicalIssueSourceStatus(
            enabled = true,
            accessMode = CanonicalAccessMode.FULL,
            open = items.count { it.status == CanonicalIssueStatus.OPEN },
            resolved = items.count { it.status == CanonicalIssueStatus.RESOLVED },
            dismissed = items.count { it.status == CanonicalIssueStatus.DISMISSED },
        ).right()

    override suspend fun fetchIssuesPage(
        cursor: String?,
        pageSize: Int,
    ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> = CanonicalPage(items = items.toList()).right()

    override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> {
        val issue = items.firstOrNull { it.externalId == externalIssueId } ?: return MiruError.NotFound("Issue", externalIssueId).left()
        return CanonicalMediaIssueDetail(
            issue = issue.copy(version = CanonicalIssueVersion(fileId = "f1", label = "4K Remux", hdr = true)),
            reports =
                listOf(
                    CanonicalIssueReport(
                        id = "rep-1",
                        reporter = CanonicalActorRef(externalUserId = "ext-alice", displayName = "Alice"),
                        description = "Color banding",
                        positionMs = 42_000L,
                        playbackContext =
                            CanonicalIssuePlaybackContext(
                                playbackSessionId = "sess-rt-1",
                                playMethod = "direct_play",
                                clientName = "Web",
                                subtitle = CanonicalIssueSubtitle(trackId = "st-1", language = "eng", codec = "srt"),
                            ),
                        clientObservations = CanonicalIssueClientObservations(decodeEngine = "mpv", droppedFrames = 4L),
                        createdAtMs = 10_000L,
                    ),
                ),
            activity =
                listOf(
                    CanonicalIssueActivity(
                        id = "act-1",
                        kind = "comment",
                        authorRole = "admin",
                        authorName = "Admin",
                        body = "Investigating",
                        createdAtMs = 11_000L,
                    ),
                ),
            files = listOf(CanonicalIssueFile(fileId = "f1", filePath = "/movies/interstellar.mkv", resolution = "4k", hdr = true)),
            folderPaths = listOf("/movies"),
        ).right()
    }

    override fun buildDeepLinkUrl(externalIssueId: String?): String? {
        val base = source.validatedExternalBaseUrl ?: return null
        return if (externalIssueId == null) "$base/issues" else "$base/issues/$externalIssueId"
    }
}

class ReportedIssueRoutesTest :
    FunSpec({
        test("enforces admin RBAC, validation, follower 503, rate limit 429, and serves list/summary/detail/sync") {
            val tempDir = Files.createTempDirectory("miru-reported-issue-routes-test-")
            val dbPath = tempDir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val accounts = ExposedAuthAccountRepository(handle)
                val sessions = ExposedAuthSessionRepository(handle)
                val apiKeys = ExposedApiKeyRepository(handle)
                val prefs = ExposedUserPreferencesRepository(handle)
                val users = ExposedUserRepository(handle)
                val servers = ExposedMediaServerRepository(handle)
                val library = ExposedLibraryRepository(handle)
                val history = ExposedPlaybackWriteRepository(handle)
                val issueRepo = ExposedReportedIssueRepository(handle)

                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = TestCredentials.sessionSecret(),
                        allowLocalLogin = true,
                    )
                val authService =
                    AuthService(
                        accountRepository = accounts,
                        sessionRepository = sessions,
                        apiKeyRepository = apiKeys,
                        userRepository = users,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        preferencesRepository = prefs,
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                val adminLogin = authService.setupInitialAdmin("admin", TestCredentials.password()).shouldBeRight()
                val adminKey = authService.createApiKey(adminLogin.principal.accountId, "admin-key", MiruRole.ADMIN).shouldBeRight().rawKey
                val userKey = authService.createApiKey(adminLogin.principal.accountId, "viewer-key", MiruRole.USER).shouldBeRight().rawKey

                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo-1",
                            slug = "silo-issues",
                            name = "Home Silo",
                            serverType = "silo",
                            machineId = "mach-silo-1",
                            baseUrl = "http://silo.local",
                            externalUrl = "https://silo.example.com",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-rt-1",
                            serverId = "srv-silo-1",
                            externalUserId = "ext-alice",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                library
                    .upsertSection(LibrarySectionRecord("srv-silo-1", "sec-1", "Movies", "movie", updatedAtMs = 1_000L))
                    .shouldBeRight()
                library
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-silo-1",
                                ratingKey = "rk-interstellar",
                                sectionKey = "sec-1",
                                mediaType = "movie",
                                title = "Interstellar",
                                year = 2014,
                                providerGuid = "tmdb://157336",
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    ).shouldBeRight()
                history
                    .insertBatchIfAbsentByImportKey(
                        listOf(
                            PlaybackHistoryRecord(
                                id = "play-rt-1",
                                serverId = "srv-silo-1",
                                userId = "u-rt-1",
                                externalImportKey = "silo-native:srv-silo-1:sess-rt-1",
                                media = MediaMetadataRecord("rk-interstellar", "movie", "Interstellar", year = 2014, durationMs = 10_000L),
                                viewOffsetMs = 5_000L,
                                watchedDurationSec = 5,
                                completionPercent = 50.0,
                                isWatched = false,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", videoCodec = "hevc"),
                                player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome"),
                                startedAtMs = 9_000L,
                                stoppedAtMs = 10_000L,
                            ),
                        ),
                    ).shouldBeRight()

                val provider =
                    RouteTestIssueProvider(
                        source =
                            CanonicalSourceRef(
                                providerType = "silo",
                                instanceId = "srv-silo-1",
                                displayName = "Home Silo",
                                serverId = "srv-silo-1",
                                externalBaseUrl = "https://silo.example.com",
                            ),
                        items =
                            mutableListOf(
                                CanonicalMediaIssue(
                                    externalId = "iss-ext-1",
                                    revision = "etag-1",
                                    status = CanonicalIssueStatus.OPEN,
                                    category = CanonicalIssueCategory.VIDEO,
                                    target =
                                        CanonicalIssueTarget(
                                            mediaType = CanonicalMediaType.MOVIE,
                                            title = "Interstellar",
                                            year = 2014,
                                            externalIds = CanonicalExternalIds(tmdbId = 157336L),
                                        ),
                                    reporter = CanonicalActorRef(displayName = "Alice"),
                                    summaryText = "Color banding",
                                    createdAtMs = 10_000L,
                                    updatedAtMs = 10_000L,
                                ),
                            ),
                    )
                val registry =
                    object : CanonicalIssueSourceRegistry {
                        override suspend fun listSources() = listOf(provider).right()

                        override suspend fun findSource(
                            providerType: String,
                            instanceId: String,
                        ) = provider.takeIf { it.source.instanceId == instanceId }.right()

                        override suspend fun availability() =
                            CanonicalSourceAvailability(configuredSourceCount = 1, enabledSourceCount = 1).right()
                    }
                val syncService =
                    ReportedIssueSyncService(
                        sourceRegistry = registry,
                        reportedIssueRepository = issueRepo,
                        mediaGraphReadRepository = library,
                        userRepository = users,
                        authAccountRepository = accounts,
                        clock = { 20_000L },
                    )
                val queryService =
                    ReportedIssueQueryService(
                        sourceRegistry = registry,
                        reportedIssueRepository = issueRepo,
                        mediaServerRepository = servers,
                        userRepository = users,
                        authAccountRepository = accounts,
                    )
                val leaderFlow = MutableStateFlow(true)
                val leadershipState =
                    object : LeadershipState {
                        override val isLeader: Boolean get() = leaderFlow.value
                        override val state = leaderFlow.asStateFlow()
                    }
                val rateLimiter = AdminProbeRateLimiter(maxRequestsPerWindow = 1, windowMs = 60_000L)

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            integrations =
                                IntegrationRouteDeps(
                                    reportedIssueQueryService = queryService,
                                    reportedIssueSyncService = syncService,
                                    integrationProbeRateLimiter = rateLimiter,
                                ),
                            serverOptions = HttpServerOptions(leadershipState = leadershipState),
                        )
                    }

                    // 401 unauthenticated
                    client.get("/api/v1/admin/issues").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/admin/issues/summary").status shouldBe HttpStatusCode.Unauthorized

                    // 403 non-admin USER
                    client.get("/api/v1/admin/issues") { header("X-Api-Key", userKey) }.status shouldBe HttpStatusCode.Forbidden

                    // 503 standby follower on POST /sync
                    leaderFlow.value = false
                    client
                        .post("/api/v1/admin/issues/sync") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.ServiceUnavailable
                    leaderFlow.value = true

                    // 200 sync happy path
                    val syncResp = client.post("/api/v1/admin/issues/sync") { header("X-Api-Key", adminKey) }
                    syncResp.status shouldBe HttpStatusCode.OK
                    syncResp.bodyAsText() shouldContain "\"syncedCount\":1"

                    // 429 rate limit exceeded on immediate second POST /sync
                    client
                        .post("/api/v1/admin/issues/sync") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.TooManyRequests

                    // 200 summary
                    val summaryResp = client.get("/api/v1/admin/issues/summary") { header("X-Api-Key", adminKey) }
                    summaryResp.status shouldBe HttpStatusCode.OK
                    val summary = MiruJson.decodeFromString(ReportedIssueSummaryResponse.serializer(), summaryResp.bodyAsText())
                    summary.hasSources shouldBe true
                    summary.openCount shouldBe 1

                    // 200 list
                    val listResp = client.get("/api/v1/admin/issues?status=open&category=video") { header("X-Api-Key", adminKey) }
                    listResp.status shouldBe HttpStatusCode.OK
                    val list = MiruJson.decodeFromString(ReportedIssueListResponse.serializer(), listResp.bodyAsText())
                    list.items shouldHaveSize 1
                    val issueId = list.items.single().id

                    // 400 invalid filter
                    val badResp = client.get("/api/v1/admin/issues?status=nope") { header("X-Api-Key", adminKey) }
                    badResp.status shouldBe HttpStatusCode.BadRequest
                    badResp.headers[HttpHeaders.ContentType] shouldContain ContentType.Application.ProblemJson.contentSubtype

                    // 200 detail with full nested DTOs + correlated play
                    val detailResp = client.get("/api/v1/admin/issues/$issueId") { header("X-Api-Key", adminKey) }
                    detailResp.status shouldBe HttpStatusCode.OK
                    val detail = MiruJson.decodeFromString(ReportedIssueDetailResponse.serializer(), detailResp.bodyAsText())
                    detail.item.title shouldBe "Interstellar"
                    detail.version?.label shouldBe "4K Remux"
                    detail.reports shouldHaveSize 1
                    detail.reports.single().playbackContext?.subtitle?.language shouldBe "eng"
                    detail.reports.single().clientObservations?.droppedFrames shouldBe 4L
                    detail.activity shouldHaveSize 1
                    detail.files shouldHaveSize 1
                    detail.folderPaths shouldBe listOf("/movies")
                    detail.recentPlays shouldHaveSize 1
                    detail.recentPlays.single().matchedBySessionId shouldBe true

                    // MediaReportedIssuesContext DTO mapping
                    val mediaIssuesDto =
                        MediaReportedIssuesContext(
                            openCount = 1,
                            items =
                                listOf(
                                    MediaReportedIssueSummary(
                                        id = issueId,
                                        category = CanonicalIssueCategory.VIDEO,
                                        sourceType = "silo",
                                        sourceDisplayName = "Home Silo",
                                        reporterDisplayName = "Alice",
                                        reportedAtMs = 10_000L,
                                        summaryText = "Color banding",
                                    ),
                                ),
                        ).toDto()
                    mediaIssuesDto.openCount shouldBe 1
                    mediaIssuesDto.items.single().category shouldBe "video"

                    // 404 unknown detail
                    client
                        .get("/api/v1/admin/issues/does-not-exist") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NotFound
                }
            } finally {
                handle.close()
                tempDir.toFile().deleteRecursively()
            }
        }
    })
