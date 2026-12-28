package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.runtime.ServerInstanceRuntime
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.runtime.DiskArtworkCache
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.runtime.TieredArtworkCache
import app.hononeko.miru.artwork.runtime.createAvatarHttpClient
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.MediaSectionAccessChecker
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps

private const val TEST_PLEX_URL = "http://plex.local:32400"
private const val TEST_PLEX_TOKEN = "super-secret-plex-token-mru9"
private const val SESSION_SECRET = "artwork-test-session-signing-secret-32-chars"

private class ArtworkTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val nowMs: AtomicLong,
    val authService: AuthService,
    val serverRepo: ExposedMediaServerRepository,
    val libraryRepo: ExposedLibraryRepository,
    val userRepo: ExposedUserRepository,
    val appConfig: AppConfig,
    val plexRequests: MutableList<HttpRequestData>,
    val externalRequests: MutableList<HttpRequestData>,
    val externalClient: HttpClient,
    val artworkProxyService: ArtworkProxyService,
) : AutoCloseable {
    override fun close() {
        externalClient.close()
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createArtworkHarness(
    plexHandler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = {
        respond(ByteArray(0), HttpStatusCode.NotFound)
    },
    externalHandler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = {
        respond(ByteArray(0), HttpStatusCode.NotFound)
    },
    cache: BoundedArtworkCache = BoundedArtworkCache(),
): ArtworkTestHarness {
    val dir = Files.createTempDirectory("miru-artwork-test-")
    val dbPath = dir.resolve("miru-artwork.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val nowMs = AtomicLong(1_000_000L)
    val userRepo = ExposedUserRepository(handle)
    val serverRepo = ExposedMediaServerRepository(handle)
    val libraryRepo = ExposedLibraryRepository(handle)
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = SESSION_SECRET,
        )
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
            clock = { nowMs.get() },
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )

    val plexRequests = mutableListOf<HttpRequestData>()
    val plexClient =
        createPlexHttpClient(
            engine =
                MockEngine { request ->
                    plexRequests += request
                    plexHandler(request)
                },
        )
    val adapter =
        PlexMediaServerAdapter(
            config = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_PLEX_TOKEN),
            httpClient = plexClient,
        )

    val externalRequests = mutableListOf<HttpRequestData>()
    val externalClient =
        createAvatarHttpClient(
            engine =
                MockEngine { request ->
                    externalRequests += request
                    externalHandler(request)
                },
        )

    val artworkProxyService =
        ArtworkProxyService(
            adapterResolver = ServerAdapterResolver.single(adapter = adapter, baseUrlProvider = { TEST_PLEX_URL }),
            userRepository = userRepo,
            externalAvatarClient = externalClient,
            cache = cache,
            libraryRepository = libraryRepo,
            dnsResolver = DnsResolver { listOf(InetAddress.getByName("93.184.216.34")) },
        )

    return ArtworkTestHarness(
        tempDir = dir,
        dbHandle = handle,
        nowMs = nowMs,
        authService = authService,
        serverRepo = serverRepo,
        libraryRepo = libraryRepo,
        userRepo = userRepo,
        appConfig = appConfig,
        plexRequests = plexRequests,
        externalRequests = externalRequests,
        externalClient = externalClient,
        artworkProxyService = artworkProxyService,
    )
}

private suspend fun seedAuthAndUsers(harness: ArtworkTestHarness): Pair<String, String> {
    val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-1234").shouldBeRight()
    val adminKey =
        harness.authService
            .createApiKey(
                accountId = admin.principal.accountId,
                name = "admin-key",
                role = MiruRole.ADMIN,
            ).shouldBeRight()
            .rawKey

    harness.serverRepo
        .upsert(
            MediaServerRecord(
                id = "srv-1",
                name = "Main Plex",
                serverType = "PLEX",
                machineId = "mach-1",
                baseUrl = TEST_PLEX_URL,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()

    harness.userRepo
        .upsert(
            UserRecord(
                id = "user-plex-tv",
                serverId = "srv-1",
                externalUserId = "101",
                username = "alice",
                displayName = "Alice",
                thumbUrl = "https://plex.tv/users/abc123/avatar?c=100",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()

    harness.userRepo
        .upsert(
            UserRecord(
                id = "user-gravatar",
                serverId = "srv-1",
                externalUserId = "102",
                username = "bob",
                displayName = "Bob",
                thumbUrl = "https://secure.gravatar.com/avatar/deadbeef?s=200",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()

    val userAccount =
        harness.authService
            .createAccount(
                username = "alice-miru",
                password = "Alice-password-1234",
                role = MiruRole.USER,
                linkedMediaUserIds = setOf("user-plex-tv"),
            ).shouldBeRight()
    val userKey =
        harness.authService
            .createApiKey(
                accountId = userAccount.account.id,
                name = "user-key",
                role = MiruRole.USER,
            ).shouldBeRight()
            .rawKey

    return adminKey to userKey
}

private fun ApplicationTestBuilder.setupArtworkApp(harness: ArtworkTestHarness) {
    application {
        miruModule(
            config = harness.appConfig,
            auth = AuthRouteDeps(authService = harness.authService),
            media = MediaRouteDeps(artworkProxyService = harness.artworkProxyService),
        )
    }
}

class ArtworkRoutesTest :
    FunSpec({
        test("proxies thumb and art with dimensions, caches hits, and serves 304 Not Modified") {
            val thumbBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            val artBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)

            createArtworkHarness(
                plexHandler = { request ->
                    when (request.url.encodedPath) {
                        "/photo/:/transcode" -> {
                            request.url.parameters["url"] shouldBe "/library/metadata/42/thumb"
                            request.url.parameters["width"] shouldBe "320"
                            request.url.parameters["height"] shouldBe "640"
                            respond(
                                content = thumbBytes,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/jpeg"),
                            )
                        }

                        "/library/metadata/42/art" ->
                            respond(
                                content = artBytes,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )

                        else -> error("Unexpected Plex path: ${request.url}")
                    }
                },
            ).use { harness ->
                val (_, userKey) = seedAuthAndUsers(harness)
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "101",
                                    allLibraries = false,
                                    sectionKeys = setOf("1"),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "42",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Test Movie 42",
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    ).shouldBeRight()
                testApplication {
                    setupArtworkApp(harness)

                    // Unauthenticated request fails with 401
                    client.get("/api/v1/media/42/thumb").status shouldBe HttpStatusCode.Unauthorized

                    // First thumb request hits Plex
                    val firstThumb =
                        client.get("/api/v1/media/42/thumb?w=300&h=450") {
                            header("X-Api-Key", userKey)
                        }
                    firstThumb.status shouldBe HttpStatusCode.OK
                    firstThumb.bodyAsBytes() shouldBe thumbBytes
                    firstThumb.headers[HttpHeaders.ContentType] shouldBe "image/jpeg"
                    firstThumb.headers[HttpHeaders.CacheControl] shouldBe "private, max-age=86400, stale-while-revalidate=604800"
                    firstThumb.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                    firstThumb.headers["X-Content-Type-Options"] shouldBe "nosniff"
                    val etag = firstThumb.headers[HttpHeaders.ETag].shouldNotBeNull()
                    harness.plexRequests shouldHaveSize 1

                    // Versioned request emits long-lived immutable Cache-Control and Vary: Accept
                    val versionedThumb =
                        client.get("/api/v1/media/42/thumb?w=300&h=450&v=abcdef012345") {
                            header("X-Api-Key", userKey)
                        }
                    versionedThumb.status shouldBe HttpStatusCode.OK
                    versionedThumb.headers[HttpHeaders.CacheControl] shouldBe "private, max-age=2592000, immutable"
                    versionedThumb.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                    harness.plexRequests shouldHaveSize 2

                    // Invalid version parameter fails validation with 400
                    client
                        .get("/api/v1/media/42/thumb?v=../bad") {
                            header("X-Api-Key", userKey)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // Second unversioned thumb request is served from cache
                    val cachedThumb =
                        client.get("/api/v1/media/42/thumb?w=300&h=450") {
                            header("X-Api-Key", userKey)
                        }
                    cachedThumb.status shouldBe HttpStatusCode.OK
                    cachedThumb.bodyAsBytes() shouldBe thumbBytes
                    cachedThumb.headers[HttpHeaders.ETag] shouldBe etag
                    harness.plexRequests shouldHaveSize 2

                    // Conditional request returns 304 Not Modified with empty body
                    val notModified =
                        client.get("/api/v1/media/42/thumb?w=300&h=450") {
                            header("X-Api-Key", userKey)
                            header(HttpHeaders.IfNoneMatch, "W/$etag")
                        }
                    notModified.status shouldBe HttpStatusCode.NotModified
                    notModified.headers[HttpHeaders.ETag] shouldBe etag
                    notModified.headers[HttpHeaders.CacheControl] shouldBe "private, max-age=86400, stale-while-revalidate=604800"
                    notModified.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                    notModified.bodyAsBytes().size shouldBe 0
                    harness.plexRequests shouldHaveSize 2

                    // Non-matching If-None-Match returns 200 OK
                    val mismatched =
                        client.get("/api/v1/media/42/thumb?w=300&h=450") {
                            header("X-Api-Key", userKey)
                            header(HttpHeaders.IfNoneMatch, "\"0000\"")
                        }
                    mismatched.status shouldBe HttpStatusCode.OK
                    mismatched.bodyAsBytes() shouldBe thumbBytes

                    // Art endpoint works without dimensions
                    val artResp =
                        client.get("/api/v1/media/42/art") {
                            header("X-Api-Key", userKey)
                        }
                    artResp.status shouldBe HttpStatusCode.OK
                    artResp.bodyAsBytes() shouldBe artBytes
                    artResp.headers[HttpHeaders.ContentType] shouldBe "image/png"
                    harness.plexRequests shouldHaveSize 3
                }
            }
        }

        test("maps 404 and 502 from Plex without leaking X-Plex-Token or internal URLs and sanitizes non-image types") {
            createArtworkHarness(
                plexHandler = { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/missing/thumb" -> respond("not found", HttpStatusCode.NotFound)
                        "/library/metadata/broken/thumb" ->
                            respond(
                                content = "upstream error at $TEST_PLEX_URL with token $TEST_PLEX_TOKEN",
                                status = HttpStatusCode.InternalServerError,
                            )
                        "/library/metadata/weird-mime/thumb" ->
                            respond(
                                content = byteArrayOf(1, 2, 3, 4),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "text/html; charset=utf-8"),
                            )
                        "/library/metadata/svg-mime/thumb" ->
                            respond(
                                content = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".toByteArray(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/svg+xml; charset=utf-8"),
                            )
                        else -> respond(ByteArray(0), HttpStatusCode.OK)
                    }
                },
            ).use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)
                testApplication {
                    setupArtworkApp(harness)

                    val notFound =
                        client.get("/api/v1/media/missing/thumb") {
                            header("X-Api-Key", adminKey)
                        }
                    notFound.status shouldBe HttpStatusCode.NotFound
                    notFound.bodyAsText() shouldNotContain TEST_PLEX_TOKEN
                    notFound.bodyAsText() shouldNotContain TEST_PLEX_URL

                    val upstreamErr =
                        client.get("/api/v1/media/broken/thumb") {
                            header("X-Api-Key", adminKey)
                        }
                    upstreamErr.status shouldBe HttpStatusCode.BadGateway
                    val errBody = upstreamErr.bodyAsText()
                    errBody shouldNotContain TEST_PLEX_TOKEN
                    errBody shouldNotContain TEST_PLEX_URL
                    upstreamErr.headers.entries().flatMap { it.value }.forEach { v ->
                        v shouldNotContain TEST_PLEX_TOKEN
                        v shouldNotContain TEST_PLEX_URL
                    }

                    val sanitizedMime =
                        client.get("/api/v1/media/weird-mime/thumb") {
                            header("X-Api-Key", adminKey)
                        }
                    sanitizedMime.status shouldBe HttpStatusCode.OK
                    sanitizedMime.headers[HttpHeaders.ContentType] shouldBe ContentType.Application.OctetStream.toString()
                    sanitizedMime.headers[HttpHeaders.ContentDisposition] shouldBe "attachment"

                    val svgMime =
                        client.get("/api/v1/media/svg-mime/thumb") {
                            header("X-Api-Key", adminKey)
                        }
                    svgMime.status shouldBe HttpStatusCode.OK
                    svgMime.headers[HttpHeaders.ContentType] shouldBe ContentType.Application.OctetStream.toString()
                    svgMime.headers[HttpHeaders.ContentDisposition] shouldBe "attachment"
                    svgMime.headers["X-Content-Type-Options"] shouldBe "nosniff"
                }
            }
        }

        test("snaps artwork dimensions at 1 and 2000 pixels to canonical buckets, and rejects sizes past them before asking Plex") {
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            createArtworkHarness(
                plexHandler = {
                    respond(content = jpeg, status = HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
                },
            ).use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)
                testApplication {
                    setupArtworkApp(harness)

                    val expectedBuckets =
                        listOf(
                            (1 to 1) to ("160" to "160"),
                            (2000 to 2000) to ("1280" to "1280"),
                            (1 to 2000) to ("160" to "1280"),
                        )
                    for ((requested, expected) in expectedBuckets) {
                        val (w, h) = requested
                        val (expectedW, expectedH) = expected
                        client.get("/api/v1/media/42/thumb?w=$w&h=$h") { header("X-Api-Key", adminKey) }.shouldHaveStatus()
                        val sent = harness.plexRequests.last().url.parameters
                        sent["width"] shouldBe expectedW
                        sent["height"] shouldBe expectedH
                    }
                    val requestsBefore = harness.plexRequests.size

                    val rejected =
                        listOf(
                            "w=2001" to "w",
                            "h=2001" to "h",
                            "w=0" to "w",
                            "h=-0" to "h",
                            "w=-2147483648" to "w",
                            "w=2147483648" to "w",
                            "h=1.5" to "h",
                        )
                    for ((query, field) in rejected) {
                        client.get("/api/v1/media/42/thumb?$query") { header("X-Api-Key", adminKey) }.shouldBeProblem(field = field)
                        client.get("/api/v1/media/42/art?$query") { header("X-Api-Key", adminKey) }.shouldBeProblem(field = field)
                    }
                    harness.plexRequests shouldHaveSize requestsBefore
                }
            }
        }

        test("buckets arbitrary dimensions onto canonical ladder and shares cache and ETag across snapped requests") {
            val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            createArtworkHarness(
                plexHandler = {
                    respond(content = jpeg, status = HttpStatusCode.OK, headers = headersOf(HttpHeaders.ContentType, "image/jpeg"))
                },
            ).use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)
                testApplication {
                    setupArtworkApp(harness)

                    // Arbitrary widths in (160, 320] snap to 320 and share one upstream fetch and ETag
                    val first = client.get("/api/v1/media/42/thumb?w=161") { header("X-Api-Key", adminKey) }
                    first.status shouldBe HttpStatusCode.OK
                    val etag320 = first.headers[HttpHeaders.ETag].shouldNotBeNull()
                    harness.plexRequests shouldHaveSize 1
                    harness.plexRequests.last().url.parameters["width"] shouldBe "320"
                    harness.plexRequests.last().url.parameters["height"] shouldBe "2000"

                    val second = client.get("/api/v1/media/42/thumb?w=300") { header("X-Api-Key", adminKey) }
                    second.status shouldBe HttpStatusCode.OK
                    second.headers[HttpHeaders.ETag] shouldBe etag320

                    val exact320 = client.get("/api/v1/media/42/thumb?w=320") { header("X-Api-Key", adminKey) }
                    exact320.status shouldBe HttpStatusCode.OK
                    exact320.headers[HttpHeaders.ETag] shouldBe etag320
                    harness.plexRequests shouldHaveSize 1

                    // Exact frontend widths (160, 960) map 1:1; > 1280 clamps to 1280
                    client.get("/api/v1/media/42/thumb?w=160") { header("X-Api-Key", adminKey) }.status shouldBe HttpStatusCode.OK
                    harness.plexRequests shouldHaveSize 2
                    harness.plexRequests.last().url.parameters["width"] shouldBe "160"

                    client.get("/api/v1/media/42/art?w=960") { header("X-Api-Key", adminKey) }.status shouldBe HttpStatusCode.OK
                    harness.plexRequests shouldHaveSize 3
                    harness.plexRequests.last().url.parameters["width"] shouldBe "960"

                    val clamped1500 = client.get("/api/v1/media/42/art?w=1500") { header("X-Api-Key", adminKey) }
                    clamped1500.status shouldBe HttpStatusCode.OK
                    harness.plexRequests shouldHaveSize 4
                    harness.plexRequests.last().url.parameters["width"] shouldBe "1280"

                    val exact1280 = client.get("/api/v1/media/42/art?w=1280") { header("X-Api-Key", adminKey) }
                    exact1280.status shouldBe HttpStatusCode.OK
                    exact1280.headers[HttpHeaders.ETag] shouldBe clamped1500.headers[HttpHeaders.ETag]
                    harness.plexRequests shouldHaveSize 4
                }
            }
        }

        test("validates dimensions and ratingKey with 400 ProblemDetails") {
            createArtworkHarness().use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)
                testApplication {
                    setupArtworkApp(harness)

                    val badDimensions =
                        listOf(
                            "/api/v1/media/123/thumb?w=0",
                            "/api/v1/media/123/thumb?w=5000",
                            "/api/v1/media/123/thumb?h=-1",
                            "/api/v1/media/123/thumb?h=2001",
                            "/api/v1/media/123/thumb?w=abc",
                            "/api/v1/media/123/art?h=xyz",
                        )
                    badDimensions.forEach { path ->
                        val resp =
                            client.get(path) {
                                header("X-Api-Key", adminKey)
                            }
                        resp.status shouldBe HttpStatusCode.BadRequest
                        val problem = MiruJson.decodeFromString<ProblemDetails>(resp.bodyAsText())
                        problem.status shouldBe 400
                    }

                    val badRatingKeys = listOf("bad..key", "bad!key", "a%2Fb")
                    badRatingKeys.forEach { key ->
                        val resp =
                            client.get("/api/v1/media/$key/thumb") {
                                header("X-Api-Key", adminKey)
                            }
                        resp.status shouldBe HttpStatusCode.BadRequest
                        val problem = MiruJson.decodeFromString<ProblemDetails>(resp.bodyAsText())
                        problem.errors.shouldNotBeNull().shouldContainKey("ratingKey")
                    }

                    // Also verify direct service rejection of ".."
                    val adminPrincipal =
                        MiruPrincipal(
                            accountId = "acc-admin",
                            username = "admin",
                            role = MiruRole.ADMIN,
                            authSource = AuthSource.SESSION_COOKIE,
                        )
                    harness.artworkProxyService
                        .getMediaArtwork(adminPrincipal, "..", ArtworkKind.THUMB)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()

                    harness.plexRequests shouldHaveSize 0
                }
            }
        }

        test("proxies allowlisted external and Plex user avatars, caches with 304, and enforces RBAC") {
            val plexTvAvatar = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x01)
            val gravatarBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x02)
            val plexLocalAvatar = byteArrayOf(0x47, 0x49, 0x46, 0x38)

            createArtworkHarness(
                plexHandler = { request ->
                    when (request.url.encodedPath) {
                        "/users/301/avatar" ->
                            respond(
                                content = plexLocalAvatar,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/gif"),
                            )
                        else -> respond(ByteArray(0), HttpStatusCode.NotFound)
                    }
                },
                externalHandler = { request ->
                    // Ensure X-Plex-Token is NEVER sent to external avatar hosts
                    request.headers["X-Plex-Token"] shouldBe null
                    when (request.url.host) {
                        "plex.tv" ->
                            respond(
                                content = plexTvAvatar,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )
                        "secure.gravatar.com" ->
                            respond(
                                content = gravatarBytes,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/jpeg"),
                            )
                        else -> error("Unexpected external host: ${request.url}")
                    }
                },
            ).use { harness ->
                val (adminKey, userKey) = seedAuthAndUsers(harness)
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "user-plex-relative",
                            serverId = "srv-1",
                            externalUserId = "103",
                            username = "carol",
                            thumbUrl = "/users/301/avatar",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "user-plex-origin",
                            serverId = "srv-1",
                            externalUserId = "104",
                            username = "dave",
                            thumbUrl = "$TEST_PLEX_URL/users/301/avatar",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "user-no-avatar",
                            serverId = "srv-1",
                            externalUserId = "105",
                            username = "eve",
                            thumbUrl = null,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupArtworkApp(harness)

                    // Linked user can fetch own avatar (plex.tv)
                    val ownAvatar =
                        client.get("/api/v1/users/user-plex-tv/avatar") {
                            header("X-Api-Key", userKey)
                        }
                    ownAvatar.status shouldBe HttpStatusCode.OK
                    ownAvatar.bodyAsBytes() shouldBe plexTvAvatar
                    ownAvatar.headers[HttpHeaders.ContentType] shouldBe "image/png"
                    val etag = ownAvatar.headers[HttpHeaders.ETag].shouldNotBeNull()
                    harness.externalRequests shouldHaveSize 1

                    // 304 Not Modified on second call (served from cache)
                    val own304 =
                        client.get("/api/v1/users/user-plex-tv/avatar") {
                            header("X-Api-Key", userKey)
                            header(HttpHeaders.IfNoneMatch, etag)
                        }
                    own304.status shouldBe HttpStatusCode.NotModified
                    harness.externalRequests shouldHaveSize 1

                    // Non-admin user cannot fetch another user's avatar -> 403 Forbidden
                    val forbidden =
                        client.get("/api/v1/users/user-gravatar/avatar") {
                            header("X-Api-Key", userKey)
                        }
                    forbidden.status shouldBe HttpStatusCode.Forbidden

                    // Admin can fetch gravatar avatar
                    val gravatar =
                        client.get("/api/v1/users/user-gravatar/avatar") {
                            header("X-Api-Key", adminKey)
                        }
                    gravatar.status shouldBe HttpStatusCode.OK
                    gravatar.bodyAsBytes() shouldBe gravatarBytes
                    gravatar.headers[HttpHeaders.ContentType] shouldBe "image/jpeg"
                    harness.externalRequests shouldHaveSize 2

                    // Relative Plex path delegates to adapter (not externalAvatarClient)
                    val relativeResp =
                        client.get("/api/v1/users/user-plex-relative/avatar") {
                            header("X-Api-Key", adminKey)
                        }
                    relativeResp.status shouldBe HttpStatusCode.OK
                    relativeResp.bodyAsBytes() shouldBe plexLocalAvatar
                    harness.plexRequests shouldHaveSize 1
                    harness.externalRequests shouldHaveSize 2

                    // Absolute URL matching plexBaseUrl delegates to adapter
                    val originResp =
                        client.get("/api/v1/users/user-plex-origin/avatar") {
                            header("X-Api-Key", adminKey)
                        }
                    originResp.status shouldBe HttpStatusCode.OK
                    originResp.bodyAsBytes() shouldBe plexLocalAvatar
                    harness.plexRequests shouldHaveSize 2
                    harness.externalRequests shouldHaveSize 2

                    val unlinkedAccount =
                        harness.authService
                            .createAccount(
                                username = "unlinked-miru",
                                password = "Unlinked-password-1234",
                                role = MiruRole.USER,
                                linkedMediaUserIds = emptySet(),
                            ).shouldBeRight()
                    val unlinkedKey =
                        harness.authService
                            .createApiKey(
                                accountId = unlinkedAccount.account.id,
                                name = "unlinked-key",
                                role = MiruRole.USER,
                            ).shouldBeRight()
                            .rawKey

                    // Missing user / missing thumbUrl -> 404 for ADMIN
                    client
                        .get("/api/v1/users/unknown-user/avatar") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NotFound
                    client
                        .get("/api/v1/users/user-no-avatar/avatar") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NotFound

                    // Unlinked USER gets 403 Forbidden for any user avatar
                    client
                        .get("/api/v1/users/user-plex-tv/avatar") { header("X-Api-Key", unlinkedKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/users/user-gravatar/avatar") { header("X-Api-Key", unlinkedKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("rejects SSRF payloads without making outbound requests and blocks 302 redirects to internal IPs") {
            val ssrfUrls =
                listOf(
                    "http://169.254.169.254/latest/meta-data",
                    "http://127.0.0.1/admin",
                    "http://[::1]/admin",
                    "http://localhost/admin",
                    "http://evil.example/avatar.png",
                    "http://plex.tv/avatar.png",
                    "https://evilplex.tv/avatar.png",
                    "https://plex.tv.evil.com/avatar.png",
                    "https://plex.tv@evil.com/avatar.png",
                    "file:///etc/passwd",
                    "/library/../etc/passwd",
                    "/library/%2e%2e/etc/passwd",
                    "//evil.com/avatar.png",
                    "https://plex.tv/avatar#frag",
                    "https://plex.tv/avatar\\test",
                )

            createArtworkHarness(
                externalHandler = { request ->
                    if (request.url.host == "plex.tv" && request.url.encodedPath == "/redirect-internal") {
                        respond(
                            content = "",
                            status = HttpStatusCode.Found,
                            headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data"),
                        )
                    } else {
                        respond(ByteArray(0), HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)

                testApplication {
                    setupArtworkApp(harness)

                    ssrfUrls.forEachIndexed { idx, badUrl ->
                        val userId = "ssrf-user-$idx"
                        harness.userRepo
                            .upsert(
                                UserRecord(
                                    id = userId,
                                    serverId = "srv-1",
                                    externalUserId = "ssrf-$idx",
                                    username = userId,
                                    thumbUrl = badUrl,
                                    createdAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ).shouldBeRight()

                        val resp =
                            client.get("/api/v1/users/$userId/avatar") {
                                header("X-Api-Key", adminKey)
                            }
                        resp.status shouldBe HttpStatusCode.BadRequest
                    }

                    // None of the SSRF attempts may hit either Plex or external HTTP clients
                    harness.plexRequests shouldHaveSize 0
                    harness.externalRequests shouldHaveSize 0

                    // Allowlisted URL returning a 302 redirect to internal IP is NOT followed and returns 502
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "redirect-user",
                                serverId = "srv-1",
                                externalUserId = "redir-1",
                                username = "redir",
                                thumbUrl = "https://plex.tv/redirect-internal",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                    val redirectResp =
                        client.get("/api/v1/users/redirect-user/avatar") {
                            header("X-Api-Key", adminKey)
                        }
                    redirectResp.status shouldBe HttpStatusCode.BadGateway
                    harness.externalRequests shouldHaveSize 1
                }
            }
        }

        test("handles external 404, 500, oversized avatars, subdomains, and wildcard If-None-Match") {
            val subdomainBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0A)
            createArtworkHarness(
                externalHandler = { request ->
                    when (request.url.encodedPath) {
                        "/missing.png" -> respond("not found", HttpStatusCode.NotFound)
                        "/error.png" -> respond("server error", HttpStatusCode.InternalServerError)
                        "/huge-header.png" ->
                            respond(
                                content = byteArrayOf(1, 2),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentLength, (9 * 1024 * 1024).toString()),
                            )
                        "/huge-body.png" ->
                            respond(
                                content = ByteArray(8 * 1024 * 1024 + 1),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )
                        "/sub-avatar.png" ->
                            respond(
                                content = subdomainBytes,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                            )
                        else -> respond(ByteArray(0), HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)
                val cases =
                    mapOf(
                        "ext-missing" to "https://plex.tv/missing.png",
                        "ext-error" to "https://plex.tv/error.png",
                        "ext-huge-header" to "https://plex.tv/huge-header.png",
                        "ext-huge-body" to "https://plex.tv/huge-body.png",
                        "ext-subdomain" to "https://images.plex.tv/sub-avatar.png",
                    )
                cases.forEach { (id, url) ->
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = id,
                                serverId = "srv-1",
                                externalUserId = id,
                                username = id,
                                thumbUrl = url,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                }

                testApplication {
                    setupArtworkApp(harness)

                    client
                        .get("/api/v1/users/ext-missing/avatar") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NotFound
                    client
                        .get("/api/v1/users/ext-error/avatar") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.BadGateway
                    client
                        .get("/api/v1/users/ext-huge-header/avatar") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.BadGateway
                    client
                        .get("/api/v1/users/ext-huge-body/avatar") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.BadGateway

                    val subResp =
                        client.get("/api/v1/users/ext-subdomain/avatar") {
                            header("X-Api-Key", adminKey)
                        }
                    subResp.status shouldBe HttpStatusCode.OK
                    subResp.bodyAsBytes() shouldBe subdomainBytes
                    subResp.headers[HttpHeaders.ContentType] shouldBe "image/webp"

                    val wildcard304 =
                        client.get("/api/v1/users/ext-subdomain/avatar") {
                            header("X-Api-Key", adminKey)
                            header(HttpHeaders.IfNoneMatch, "*")
                        }
                    wildcard304.status shouldBe HttpStatusCode.NotModified
                }
            }
        }

        test("enforces library-section access control on media artwork, including against admin-warmed cache and unlinked users") {
            val movieThumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x01)
            val episodeThumb = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x02)

            createArtworkHarness(
                plexHandler = { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/12345" ->
                            respond(
                                content =
                                    """{"MediaContainer":{"size":1,""" +
                                        """"Metadata":[{"ratingKey":"12345","type":"movie","librarySectionID":1}]}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        "/library/metadata/54321" ->
                            respond(
                                content =
                                    """{"MediaContainer":{"size":1,""" +
                                        """"Metadata":[{"ratingKey":"54321","type":"episode","librarySectionID":"2"}]}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        "/library/metadata/12345/thumb" ->
                            respond(movieThumb, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                        "/library/metadata/54321/thumb" ->
                            respond(episodeThumb, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                        else -> respond(ByteArray(0), HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)
                // Bob (externalUserId 102) has access only to section "2", NOT section "1".
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "102",
                                    allLibraries = false,
                                    sectionKeys = setOf("2"),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()

                val bobAccount =
                    harness.authService
                        .createAccount(
                            username = "bob-user",
                            password = "Bob-password-1234",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("user-gravatar"),
                        ).shouldBeRight()
                val bobKey =
                    harness.authService
                        .createApiKey(bobAccount.account.id, "bob-key", MiruRole.USER)
                        .shouldBeRight()
                        .rawKey

                val unlinkedAccount =
                    harness.authService
                        .createAccount(
                            username = "unlinked-art-user",
                            password = "Unlinked-password-1234",
                            role = MiruRole.USER,
                            linkedMediaUserIds = emptySet(),
                        ).shouldBeRight()
                val unlinkedKey =
                    harness.authService
                        .createApiKey(unlinkedAccount.account.id, "unlinked-key", MiruRole.USER)
                        .shouldBeRight()
                        .rawKey

                testApplication {
                    setupArtworkApp(harness)

                    // 1. ADMIN warms cache for section "1" movie 12345
                    val adminMovie =
                        client.get("/api/v1/media/12345/thumb") {
                            header("X-Api-Key", adminKey)
                        }
                    adminMovie.status shouldBe HttpStatusCode.OK
                    adminMovie.bodyAsBytes() shouldBe movieThumb
                    harness.plexRequests shouldHaveSize 1

                    // 2. Unlinked USER gets 403 Forbidden with zero Plex requests
                    client
                        .get("/api/v1/media/12345/thumb") { header("X-Api-Key", unlinkedKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/media/54321/thumb") { header("X-Api-Key", unlinkedKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    harness.plexRequests shouldHaveSize 1

                    // 3. Bob gets 403 Forbidden for cached section "1" item 12345
                    client
                        .get("/api/v1/media/12345/thumb") { header("X-Api-Key", bobKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    harness.plexRequests shouldHaveSize 2

                    // 4. Bob succeeds for section "2" episode 54321; second call hits both section + artwork caches
                    val bobEp1 =
                        client.get("/api/v1/media/54321/thumb") {
                            header("X-Api-Key", bobKey)
                        }
                    bobEp1.status shouldBe HttpStatusCode.OK
                    bobEp1.bodyAsBytes() shouldBe episodeThumb
                    harness.plexRequests shouldHaveSize 4

                    val bobEp2 =
                        client.get("/api/v1/media/54321/thumb") {
                            header("X-Api-Key", bobKey)
                        }
                    bobEp2.status shouldBe HttpStatusCode.OK
                    harness.plexRequests shouldHaveSize 4
                }
            }
        }

        test("covers MediaSectionAccessChecker edge cases, DelegatingMediaServerAdapter, and ArtworkProxyService validation") {
            val sectionJson = """{"MediaContainer":{"Metadata":[{"ratingKey":"777","type":"movie","librarySectionID":"1"}]}}"""
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            createArtworkHarness(
                plexHandler = { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/777" -> respond(sectionJson, HttpStatusCode.OK, jsonHeaders)
                        else -> respond(ByteArray(0), HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                seedAuthAndUsers(harness)
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "102",
                                    allLibraries = false,
                                    sectionKeys = setOf("2"),
                                    updatedAtMs = 1_000L,
                                ),
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "all-ext",
                                    allLibraries = true,
                                    sectionKeys = emptySet(),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "user-zero-shares",
                            serverId = "srv-1",
                            externalUserId = "zero-ext",
                            username = "zerouser",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "user-all-libs",
                            serverId = "srv-1",
                            externalUserId = "all-ext",
                            username = "alluser",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val plexConfig = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_PLEX_TOKEN)
                val plexAdapter =
                    PlexMediaServerAdapter(
                        config = plexConfig,
                        httpClient =
                            createPlexHttpClient(
                                engine =
                                    MockEngine { request ->
                                        when (request.url.encodedPath) {
                                            "/library/metadata/777" -> respond(sectionJson, HttpStatusCode.OK, jsonHeaders)
                                            else -> respond(ByteArray(0), HttpStatusCode.NotFound)
                                        }
                                    },
                            ),
                    )
                val delegating = DelegatingMediaServerAdapter(plexAdapter)
                delegating.mediaDetails.shouldNotBeNull().fetchMediaSectionKey("777").shouldBeRight() shouldBe "1"

                val checker = MediaSectionAccessChecker(libraryRepository = harness.libraryRepo, adapter = delegating)
                val restrictedPrincipal =
                    MiruPrincipal(
                        accountId = "acc-bob",
                        username = "bob",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("user-gravatar"),
                    )
                val zeroSharePrincipal =
                    MiruPrincipal(
                        accountId = "acc-zero",
                        username = "zero",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("user-zero-shares"),
                    )
                val allLibsPrincipal =
                    MiruPrincipal(
                        accountId = "acc-all",
                        username = "alluser",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("user-all-libs"),
                    )

                checker
                    .requireAccessForKnownSection(zeroSharePrincipal, "777", "1")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
                checker
                    .requireAccessForKnownSection(restrictedPrincipal, "777", null)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
                checker
                    .requireAccessForKnownSection(restrictedPrincipal, "777", "1")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
                checker.requireAccessForKnownSection(allLibsPrincipal, "777", null).shouldBeRight()
                checker.requireAccessForKnownSection(allLibsPrincipal, "777", "1").shouldBeRight()

                val runtimeManager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = plexConfig.toRuntimeOptions(),
                        databaseHandle = harness.dbHandle,
                        mediaServerRepository = harness.serverRepo,
                    )
                val registry = MediaServerRegistry(listOf(runtimeManager), harness.serverRepo)
                try {
                    val created =
                        ArtworkProxyService(
                            adapterResolver = registry,
                            userRepository = harness.userRepo,
                            libraryRepository = harness.libraryRepo,
                            sectionAccessChecker = checker,
                        )
                    created
                        .getMediaArtwork(allLibsPrincipal, "bad!key", ArtworkKind.THUMB)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ValidationError>()
                } finally {
                    kotlinx.coroutines.runBlocking { runtimeManager.stop() }
                }
            }
        }

        test("negative-caches 404 misses, serves L2 disk hits after L1 wipe behind RBAC, and negotiates upstream WebP") {
            val webpBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x01, 0x02)
            val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            val diskDir = Files.createTempDirectory("miru-art-route-l2-")
            try {
                createArtworkHarness(
                    plexHandler = { request ->
                        when (request.url.encodedPath) {
                            "/library/metadata/missing404/thumb" -> respond("not found", HttpStatusCode.NotFound)
                            "/library/metadata/42/thumb" -> {
                                val wantsWebp = request.headers[HttpHeaders.Accept]?.contains("image/webp") == true
                                if (wantsWebp) {
                                    respond(webpBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp"))
                                } else {
                                    respond(jpegBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                                }
                            }
                            else -> respond("", HttpStatusCode.NotFound)
                        }
                    },
                ).use { harness ->
                    val (adminKey, _) = seedAuthAndUsers(harness)
                    val l1 = BoundedArtworkCache(maxBytes = 1024 * 1024L, ttlMs = 60_000L, negativeTtlMs = 60_000L)
                    val l2 = DiskArtworkCache.open(rootDir = diskDir, maxBytes = 1024 * 1024L, ttlMs = 600_000L).shouldNotBeNull()
                    val tiered = TieredArtworkCache(l1 = l1, l2 = l2)
                    val plexAdapter =
                        PlexMediaServerAdapter(
                            config = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_PLEX_TOKEN),
                            httpClient =
                                createPlexHttpClient(
                                    engine =
                                        MockEngine { request ->
                                            harness.plexRequests += request
                                            when (request.url.encodedPath) {
                                                "/library/metadata/missing404/thumb" -> respond("not found", HttpStatusCode.NotFound)
                                                "/library/metadata/42/thumb" -> {
                                                    val wantsWebp = request.headers[HttpHeaders.Accept]?.contains("image/webp") == true
                                                    val (body, ct) =
                                                        if (wantsWebp) webpBytes to "image/webp" else jpegBytes to "image/jpeg"
                                                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ct))
                                                }
                                                else -> respond("", HttpStatusCode.NotFound)
                                            }
                                        },
                                ),
                        )
                    val service =
                        ArtworkProxyService(
                            adapterResolver = ServerAdapterResolver.single(adapter = plexAdapter),
                            userRepository = harness.userRepo,
                            libraryRepository = harness.libraryRepo,
                            tieredCache = tiered,
                        )
                    try {
                        testApplication {
                            application {
                                miruModule(
                                    config = harness.appConfig,
                                    auth = AuthRouteDeps(authService = harness.authService),
                                    media = MediaRouteDeps(artworkProxyService = service),
                                )
                            }

                            // 1. Upstream 404 is negative-cached: second request must not hit Plex again
                            client
                                .get("/api/v1/media/missing404/thumb") {
                                    header("X-Api-Key", adminKey)
                                }.status shouldBe HttpStatusCode.NotFound
                            harness.plexRequests shouldHaveSize 1

                            client
                                .get("/api/v1/media/missing404/thumb") {
                                    header("X-Api-Key", adminKey)
                                }.status shouldBe HttpStatusCode.NotFound
                            harness.plexRequests shouldHaveSize 1

                            // 2. WebP negotiation hits upstream with WebP Accept header; JPEG hits separately
                            val webpResp =
                                client.get("/api/v1/media/42/thumb?v=rev123") {
                                    header("X-Api-Key", adminKey)
                                    header(HttpHeaders.Accept, "image/webp,image/*;q=0.8")
                                }
                            webpResp.status shouldBe HttpStatusCode.OK
                            webpResp.bodyAsBytes() shouldBe webpBytes
                            webpResp.headers[HttpHeaders.ContentType] shouldBe "image/webp"
                            webpResp.headers[HttpHeaders.CacheControl] shouldBe "private, max-age=2592000, immutable"
                            webpResp.headers[HttpHeaders.Vary] shouldBe HttpHeaders.Accept
                            harness.plexRequests shouldHaveSize 2

                            val jpegResp =
                                client.get("/api/v1/media/42/thumb?v=rev123") {
                                    header("X-Api-Key", adminKey)
                                    header(HttpHeaders.Accept, "image/jpeg")
                                }
                            jpegResp.status shouldBe HttpStatusCode.OK
                            jpegResp.bodyAsBytes() shouldBe jpegBytes
                            jpegResp.headers[HttpHeaders.ContentType] shouldBe "image/jpeg"
                            harness.plexRequests shouldHaveSize 3

                            // 3. Wipe L1 RAM -> next WebP request serves from L2 disk without hitting Plex
                            l1.clear()
                            val fromL2 =
                                client.get("/api/v1/media/42/thumb?v=rev123") {
                                    header("X-Api-Key", adminKey)
                                    header(HttpHeaders.Accept, "image/webp")
                                }
                            fromL2.status shouldBe HttpStatusCode.OK
                            fromL2.bodyAsBytes() shouldBe webpBytes
                            harness.plexRequests shouldHaveSize 3

                            // 4. Invalid ?v= on avatar endpoint returns 400
                            client
                                .get("/api/v1/users/u-1/avatar?v=bad/val") {
                                    header("X-Api-Key", adminKey)
                                }.status shouldBe HttpStatusCode.BadRequest
                        }
                    } finally {
                        tiered.close()
                    }
                }
            } finally {
                diskDir.toFile().deleteRecursively()
            }
        }

        test("multi-server artwork route enforces per-server RBAC and duplicate ratingKey disambiguation on warm L1 hits") {
            val srv1Jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x11)
            val srv2Jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x22)
            createArtworkHarness().use { harness ->
                val (adminKey, _) = seedAuthAndUsers(harness)
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            name = "Second Plex",
                            serverType = "plex",
                            machineId = "mach-2",
                            baseUrl = "http://plex-2.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "user-srv1-only",
                            serverId = "srv-1",
                            externalUserId = "ext-srv1",
                            username = "srv1user",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "user-srv2-only",
                            serverId = "srv-2",
                            externalUserId = "ext-srv2",
                            username = "srv2user",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-1", "1", "Movies 1", "movie", 1, updatedAtMs = 1_000L))
                    .shouldBeRight()
                harness.libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-2", "2", "Movies 2", "movie", 1, updatedAtMs = 1_000L))
                    .shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-1",
                        listOf(UserLibraryAccessRecord("srv-1", "ext-srv1", false, setOf("1"), 1_000L)),
                    ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-2",
                        listOf(UserLibraryAccessRecord("srv-2", "ext-srv2", false, setOf("2"), 1_000L)),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "12345",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Server 1 Movie",
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-2",
                                ratingKey = "12345",
                                sectionKey = "2",
                                mediaType = "movie",
                                title = "Server 2 Movie",
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    ).shouldBeRight()

                val srv1User =
                    harness.authService.createAccount("srv1only", TestCredentials.password(), role = MiruRole.USER).shouldBeRight()
                harness.authService.setLinkedMediaUsers(srv1User.account.id, setOf("user-srv1-only")).shouldBeRight()
                val srv1Key =
                    harness.authService
                        .createApiKey(accountId = srv1User.account.id, name = "srv1-key", role = MiruRole.USER)
                        .shouldBeRight()
                        .rawKey

                val srv2User =
                    harness.authService.createAccount("srv2only", TestCredentials.password(), role = MiruRole.USER).shouldBeRight()
                harness.authService.setLinkedMediaUsers(srv2User.account.id, setOf("user-srv2-only")).shouldBeRight()
                val srv2Key =
                    harness.authService
                        .createApiKey(accountId = srv2User.account.id, name = "srv2-key", role = MiruRole.USER)
                        .shouldBeRight()
                        .rawKey

                val srv1Reqs = mutableListOf<String>()
                val srv2Reqs = mutableListOf<String>()
                val adapter1 =
                    PlexMediaServerAdapter(
                        config = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_PLEX_TOKEN),
                        httpClient =
                            createPlexHttpClient(
                                engine =
                                    MockEngine { req ->
                                        srv1Reqs += req.url.encodedPath
                                        respond(srv1Jpeg, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                                    },
                            ),
                    )
                val adapter2 =
                    PlexMediaServerAdapter(
                        config = PlexConfig(baseUrl = "http://plex-2.local:32400", token = TEST_PLEX_TOKEN),
                        httpClient =
                            createPlexHttpClient(
                                engine =
                                    MockEngine { req ->
                                        srv2Reqs += req.url.encodedPath
                                        respond(srv2Jpeg, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                                    },
                            ),
                    )
                val resolver =
                    ServerAdapterResolver.of(
                        adapterForServer = { sid -> if (sid == "srv-2") adapter2 else adapter1 },
                        activeServerAdapters = { listOf("srv-1" to adapter1, "srv-2" to adapter2) },
                    )
                val checker = MediaSectionAccessChecker(libraryRepository = harness.libraryRepo, adapterResolver = resolver)
                val service =
                    ArtworkProxyService(
                        adapterResolver = resolver,
                        userRepository = harness.userRepo,
                        libraryRepository = harness.libraryRepo,
                        sectionAccessChecker = checker,
                        mediaServerRepository = harness.serverRepo,
                    )
                try {
                    testApplication {
                        application {
                            miruModule(
                                config = harness.appConfig,
                                auth = AuthRouteDeps(authService = harness.authService),
                                media = MediaRouteDeps(artworkProxyService = service),
                            )
                        }

                        // Admin warms srv-2's "12345" in L1
                        val adminWarm =
                            client.get("/api/v1/media/12345/thumb?serverId=srv-2") {
                                header("X-Api-Key", adminKey)
                            }
                        adminWarm.status shouldBe HttpStatusCode.OK
                        adminWarm.bodyAsBytes() shouldBe srv2Jpeg
                        srv2Reqs shouldHaveSize 1

                        // srv-2 user omits serverId -> gets srv-2's warm L1 hit with zero extra upstream calls
                        val srv2Hit =
                            client.get("/api/v1/media/12345/thumb") {
                                header("X-Api-Key", srv2Key)
                            }
                        srv2Hit.status shouldBe HttpStatusCode.OK
                        srv2Hit.bodyAsBytes() shouldBe srv2Jpeg
                        srv2Reqs shouldHaveSize 1
                        srv1Reqs shouldHaveSize 0

                        // srv-1 user omits serverId -> MUST NOT receive srv-2's cached artwork; fetches srv-1
                        val srv1Resp =
                            client.get("/api/v1/media/12345/thumb") {
                                header("X-Api-Key", srv1Key)
                            }
                        srv1Resp.status shouldBe HttpStatusCode.OK
                        srv1Resp.bodyAsBytes() shouldBe srv1Jpeg
                        srv1Reqs shouldHaveSize 1
                    }
                } finally {
                    service.close()
                }
            }
        }
    })
