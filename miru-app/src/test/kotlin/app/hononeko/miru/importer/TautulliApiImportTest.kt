package app.hononeko.miru.importer

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaFeaturePolicy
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
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.shouldBeProblem
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.ImportOperationCoordinator
import app.hononeko.miru.importer.port.StartTautulliApiImportRequest
import app.hononeko.miru.importer.port.TautulliImportJobResponse
import app.hononeko.miru.importer.port.TautulliImportJobStatus
import app.hononeko.miru.importer.port.TautulliImportOptions
import app.hononeko.miru.importer.port.TautulliImportPhase
import app.hononeko.miru.importer.port.TautulliImportProgress
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.datatest.withTests
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps

private val LAN_DNS_RESOLVER = DnsResolver { listOf(InetAddress.getByName("10.0.10.25")) }
private val JSON_HEADERS = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

private class TautulliApiTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val authService: AuthService,
    val appConfig: AppConfig,
) : AutoCloseable {
    fun createImporter(apiFactory: TautulliApiDataSourceFactory): TautulliImporterService =
        TautulliImporterService(
            importPort =
                MiruCanonicalHistoryImportPort(
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                    historyReadRepository = historyRepo,
                    featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                ),
            apiDataSourceFactory = apiFactory,
        )

    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createApiTestHarness(): TautulliApiTestHarness {
    val dir = Files.createTempDirectory("miru-tautulli-api-import-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = "tautulli-api-import-secret-key-32-chars",
        )
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
            tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
        )
    return TautulliApiTestHarness(
        tempDir = dir,
        dbHandle = handle,
        serverRepo = serverRepo,
        userRepo = userRepo,
        historyRepo = historyRepo,
        authService = authService,
        appConfig = appConfig,
    )
}

private data class BlockedUrlCase(
    val label: String,
    val url: String,
)

private data class NormalizedUrlCase(
    val input: String,
    val expected: String,
)

class TautulliApiImportTest :
    FunSpec({
        context("SSRF URL and credential validation") {
            withTests(
                nameFn = { "blocks ${it.label} (${it.url})" },
                listOf(
                    BlockedUrlCase("IPv4 loopback", "http://127.0.0.1:8181"),
                    BlockedUrlCase("localhost", "http://localhost:8181"),
                    BlockedUrlCase("subdomain localhost", "http://tautulli.localhost:8181"),
                    BlockedUrlCase("IPv6 loopback", "http://[::1]:8181"),
                    BlockedUrlCase("AWS/GCP IMDS IPv4", "http://169.254.169.254/latest/meta-data"),
                    BlockedUrlCase("AWS IPv6 IMDS", "http://[fd00:ec2::254]"),
                    BlockedUrlCase("Alibaba IMDS", "http://100.100.100.200"),
                    BlockedUrlCase("metadata hostname", "http://metadata.google.internal"),
                    BlockedUrlCase("embedded userinfo", "http://admin:pass@10.0.0.5:8181"),
                    BlockedUrlCase("query string with key", "http://10.0.0.5:8181/?apikey=secret"),
                    BlockedUrlCase("fragment", "http://10.0.0.5:8181/#frag"),
                    BlockedUrlCase("non-http scheme", "file:///etc/passwd"),
                ),
            ) { case ->
                val error =
                    TautulliApiClient
                        .validateBaseUrlSyntax(case.url)
                        .shouldBeLeft()
                error.fieldErrors.keys shouldContain "baseUrl"
            }

            withTests(
                nameFn = { "normalizes '${it.input}' to '${it.expected}'" },
                listOf(
                    NormalizedUrlCase("http://10.0.0.5:8181", "http://10.0.0.5:8181"),
                    NormalizedUrlCase("http://192.168.1.20:8181/", "http://192.168.1.20:8181"),
                    NormalizedUrlCase(
                        "http://tautulli.media.svc.cluster.local:8181/api/v2/",
                        "http://tautulli.media.svc.cluster.local:8181",
                    ),
                    NormalizedUrlCase("https://media.example.com/tautulli/api/v2", "https://media.example.com/tautulli"),
                ),
            ) { case ->
                TautulliApiClient.validateBaseUrlSyntax(case.input).shouldBeRight() shouldBe case.expected
            }

            test("blocks DNS resolution to loopback or cloud metadata while allowing LAN/cluster IPs") {
                val loopbackDns = DnsResolver { listOf(InetAddress.getByName("127.0.0.1")) }
                val metadataDns = DnsResolver { listOf(InetAddress.getByName("169.254.169.254")) }

                TautulliApiClient
                    .validateCredentials("http://rebind.internal:8181", "valid-key-123", dnsResolver = loopbackDns)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .fieldErrors.keys shouldContain "baseUrl"

                TautulliApiClient
                    .validateCredentials("http://imds.internal:8181", "valid-key-123", dnsResolver = metadataDns)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                val (url, key) =
                    TautulliApiClient
                        .validateCredentials("http://tautulli.media.svc:8181/", "  valid-key-123  ", dnsResolver = LAN_DNS_RESOLVER)
                        .shouldBeRight()
                url shouldBe "http://tautulli.media.svc:8181"
                key shouldBe "valid-key-123"
            }

            test("rejects blank or control-char API keys and redacts secrets in request toString()") {
                TautulliApiClient.validateApiKey("   ").shouldBeLeft().fieldErrors.keys shouldContain "apiKey"
                TautulliApiClient.validateApiKey("key\nwith-newline").shouldBeLeft().fieldErrors.keys shouldContain "apiKey"

                val req =
                    StartTautulliApiImportRequest(
                        baseUrl = "http://10.0.0.5:8181?apikey=leaked-url-secret",
                        apiKey = "super-secret-tautulli-key",
                    )
                req.toString() shouldNotContain "super-secret-tautulli-key"
                req.toString() shouldNotContain "leaked-url-secret"
                req.toString() shouldContain "apiKey=***"
            }
        }

        test("TautulliApiClient fetches users & history, parses mixed JSON types, retries 429/503, and scrubs API keys") {
            val attempts = AtomicInteger(0)
            val delays = mutableListOf<Long>()
            val capturedQueries = mutableListOf<Map<String, String>>()
            val secretKey = "my-ultra-secret-tautulli-key"

            val mockEngine =
                MockEngine { request ->
                    capturedQueries += request.url.parameters.entries().associate { (k, v) -> k to v.firstOrNull().orEmpty() }
                    val cmd = request.url.parameters["cmd"]
                    val attempt = attempts.incrementAndGet()
                    when {
                        cmd == "get_users" && attempt == 1 ->
                            respond(
                                content = "rate limited",
                                status = HttpStatusCode.TooManyRequests,
                                headers = headersOf(HttpHeaders.RetryAfter, "2"),
                            )

                        cmd == "get_users" && attempt == 2 ->
                            respond(
                                content = "gateway down",
                                status = HttpStatusCode.ServiceUnavailable,
                            )

                        cmd == "get_users" ->
                            respond(
                                content =
                                    """
                                    {
                                      "response": {
                                        "result": "success",
                                        "message": null,
                                        "data": [
                                          {
                                            "user_id": 101,
                                            "username": "alice",
                                            "friendly_name": "Alice",
                                            "email": "alice@example.com",
                                            "thumb": "https://plex.tv/users/alice/avatar",
                                            "is_admin": 1
                                          },
                                          {
                                            "user_id": "202",
                                            "username": "bob",
                                            "friendly_name": "",
                                            "email": "",
                                            "thumb": "",
                                            "is_admin": "0"
                                          }
                                        ]
                                      }
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = JSON_HEADERS,
                            )

                        cmd == "get_history" ->
                            respond(
                                content =
                                    """
                                    {
                                      "response": {
                                        "result": "success",
                                        "message": null,
                                        "data": {
                                          "recordsFiltered": 1,
                                          "recordsTotal": 1,
                                          "data": [
                                            {
                                              "reference_id": 9001,
                                              "row_id": 9001,
                                              "id": 9001,
                                              "date": 1700000000,
                                              "started": 1700000000,
                                              "stopped": 1700003600,
                                              "play_duration": 3500,
                                              "duration": 3500,
                                              "paused_counter": 100,
                                              "percent_complete": 97,
                                              "watched_status": 1,
                                              "user_id": 101,
                                              "user": "alice",
                                              "friendly_name": "Alice",
                                              "rating_key": 555,
                                              "media_type": "movie",
                                              "section_id": "",
                                              "title": "Dune",
                                              "parent_title": "",
                                              "grandparent_title": "",
                                              "year": 2021,
                                              "media_index": "",
                                              "parent_media_index": "",
                                              "thumb": "/library/metadata/555/thumb",
                                              "guid": "tmdb://438631",
                                              "live": 0,
                                              "player": "Living Room TV",
                                              "product": "Plex for Apple TV",
                                              "platform": "tvOS",
                                              "machine_id": "atv-1",
                                              "ip_address": "10.0.0.42",
                                              "location": "lan",
                                              "transcode_decision": "copy",
                                              "state": null
                                            }
                                          ]
                                        }
                                      }
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = JSON_HEADERS,
                            )

                        else -> respond(content = "not found", status = HttpStatusCode.NotFound)
                    }
                }

            val client =
                TautulliApiClient
                    .create(
                        rawBaseUrl = "http://tautulli.internal:8181/tautulli/api/v2/",
                        rawApiKey = secretKey,
                        engine = mockEngine,
                        dnsResolver = LAN_DNS_RESOLVER,
                        delayFn = { delays += it },
                    ).shouldBeRight()

            client.use { api ->
                val users = api.fetchUsers().shouldBeRight()
                users shouldHaveSize 2
                users[0].userId shouldBe "101"
                users[0].isAdmin shouldBe true
                users[1].userId shouldBe "202"
                users[1].isAdmin shouldBe false

                val page = api.fetchHistoryPage(start = 0, length = 1000).shouldBeRight()
                page.recordsFiltered shouldBe 1
                page.rows shouldHaveSize 1
                val row = page.rows.single()
                row.referenceId shouldBe 9001L
                row.playDurationSec shouldBe 3500L
                row.pausedCounterSec shouldBe 100L
                row.percentComplete shouldBe 97.0
                row.year shouldBe 2021
                row.mediaIndex.shouldBeNull()
                row.transcodeDecision shouldBe "copy"
            }

            delays shouldBe listOf(2_000L, 1_000L)
            val historyParams = capturedQueries.last()
            historyParams["cmd"] shouldBe "get_history"
            historyParams["grouping"] shouldBe "1"
            historyParams["include_activity"] shouldBe "0"
            historyParams["order_column"] shouldBe "date"
            historyParams["order_dir"] shouldBe "asc"
            historyParams["start"] shouldBe "0"
            historyParams["length"] shouldBe "1000"
        }

        test("TautulliApiClient maps auth errors, redirects, 404, and invalid envelopes without leaking API keys") {
            val secretKey = "top-secret-key-999"

            suspend fun callWithResponse(
                status: HttpStatusCode,
                body: String,
                extraHeaders: io.ktor.http.Headers = JSON_HEADERS,
            ): MiruError {
                val engine = MockEngine { respond(content = body, status = status, headers = extraHeaders) }
                val api =
                    TautulliApiClient
                        .create(
                            rawBaseUrl = "http://tautulli.internal:8181",
                            rawApiKey = secretKey,
                            engine = engine,
                            dnsResolver = LAN_DNS_RESOLVER,
                            delayFn = {},
                        ).shouldBeRight()
                return api.use { it.fetchUsers().shouldBeLeft() }
            }

            // Tautulli HTTP 200 with result="error" and Invalid apikey
            val authJsonErr =
                callWithResponse(
                    HttpStatusCode.OK,
                    """{"response":{"result":"error","message":"Invalid apikey $secretKey","data":{}}}""",
                ).shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            authJsonErr.message shouldNotContain secretKey

            // HTTP 401
            callWithResponse(HttpStatusCode.Unauthorized, "Unauthorized")
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            // HTTP 302 Redirect blocked
            callWithResponse(
                HttpStatusCode.Found,
                "",
                headersOf(HttpHeaders.Location, "https://other.example.com/steal"),
            ).shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .message shouldContain "redirect"

            // HTTP 404
            callWithResponse(HttpStatusCode.NotFound, "Not Found")
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // Non-Tautulli JSON object
            callWithResponse(HttpStatusCode.OK, """{"hello":"world"}""")
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .message shouldContain "response"

            // Malformed JSON
            callWithResponse(HttpStatusCode.OK, "<html>not json</html>")
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            // Non-auth Tautulli API error & HTTP 500
            callWithResponse(
                HttpStatusCode.OK,
                """{"response":{"result":"error","message":"Database locked","data":{}}}""",
            ).shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .message shouldContain "Database locked"

            callWithResponse(HttpStatusCode.InternalServerError, "boom")
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            // Invalid get_users data type (object instead of array) & invalid get_history data type
            callWithResponse(HttpStatusCode.OK, """{"response":{"result":"success","data":{"not":"array"}}}""")
                .shouldBeInstanceOf<MiruError.ValidationError>()

            val badHistoryEngine =
                MockEngine {
                    respond(
                        content = """{"response":{"result":"success","data":{"recordsFiltered":0}}}""",
                        status = HttpStatusCode.OK,
                        headers = JSON_HEADERS,
                    )
                }
            TautulliApiClient
                .create("http://tautulli.internal:8181", secretKey, engine = badHistoryEngine, dnsResolver = LAN_DNS_RESOLVER, delayFn = {})
                .shouldBeRight()
                .use { it.fetchHistoryPage(0, 100).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>() }

            // DNS UnknownHostException maps to UpstreamUnavailable
            val unresolvableDns = DnsResolver { throw java.net.UnknownHostException("no such host") }
            TautulliApiClient
                .validateCredentials("http://missing.internal:8181", secretKey, dnsResolver = unresolvableDns)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            // Retry-After parsing (numeric, clamped overflow, RFC 1123 date, invalid fallback)
            TautulliApiClient.parseRetryAfterMs("3", 1_000L) shouldBe 3_000L
            TautulliApiClient.parseRetryAfterMs("999999999999", 1_000L) shouldBe 60_000L
            TautulliApiClient.parseRetryAfterMs("Wed, 21 Oct 2015 07:28:10 GMT", 1_445_412_480_000L) shouldBe 10_000L
            TautulliApiClient.parseRetryAfterMs("not-a-date", 1_000L) shouldBe 5_000L
            TautulliApiClient.parseRetryAfterMs(null, 1_000L) shouldBe 5_000L
        }

        test("importFromApi paginates history, skips active/idle users, upgrades sparse plays, and is idempotent") {
            createApiTestHarness().use { harness ->
                val server =
                    harness.serverRepo
                        .upsert(
                            MediaServerRecord(
                                id = "srv-plex-1",
                                name = "Home Plex",
                                serverType = "plex",
                                machineId = "mach-plex-1",
                                baseUrl = "http://10.0.0.10:32400",
                                encryptedToken = null,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                val existingAlice =
                    harness.userRepo
                        .upsert(
                            UserRecord(
                                id = "user-alice",
                                serverId = server.id,
                                externalUserId = "101",
                                username = "alice",
                                displayName = "Alice",
                                email = "alice@example.com",
                                thumbUrl = null,
                                isAdmin = true,
                                lastSeenAtMs = 1_700_000_000_000L,
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()

                // Pre-seed a sparse plex-native play matching reference_id=5001 (same server, user, media, timestamp)
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "sparse-play-1",
                            serverId = server.id,
                            userId = existingAlice.id,
                            externalImportKey = "plex-native:${server.id}:101:555:1700000000000",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "555",
                                    mediaType = "movie",
                                    title = "Dune",
                                    year = 2021,
                                    durationMs = 0L,
                                ),
                            viewOffsetMs = 0L,
                            watchedDurationSec = 0,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(),
                            startedAtMs = 1_700_000_000_000L,
                            stoppedAtMs = 1_700_000_000_000L,
                        ),
                    ).shouldBeRight()

                val allRows =
                    listOf(
                        // Matches sparse native play -> should upgrade in place!
                        apiRow(
                            refId = 5001L,
                            userId = "101",
                            user = "alice",
                            ratingKey = "555",
                            title = "Dune",
                            started = 1_700_000_000L,
                            stopped = 1_700_003_600L,
                            playDurationSec = 3500L,
                            percentComplete = 96.0,
                            transcodeDecision = "transcode",
                            player = "Apple TV",
                        ),
                        // New movie play for Alice
                        apiRow(
                            refId = 5002L,
                            userId = "101",
                            user = "alice",
                            ratingKey = "556",
                            title = "Arrival",
                            started = 1_700_010_000L,
                            stopped = 1_700_017_000L,
                            playDurationSec = 7000L,
                            percentComplete = 98.0,
                            transcodeDecision = "direct play",
                            player = "Shield",
                        ),
                        // Active play (non-null state) -> should be skipped silently
                        apiRow(
                            refId = 5003L,
                            userId = "101",
                            user = "alice",
                            ratingKey = "557",
                            title = "In Progress",
                            started = 1_700_020_000L,
                            stopped = 1_700_020_500L,
                            playDurationSec = 500L,
                            percentComplete = 10.0,
                            state = "playing",
                        ),
                        // History-only user (not in get_users) with missing percent_complete -> uses watched_status=1
                        apiRow(
                            refId = 5004L,
                            userId = "303",
                            user = "charlie",
                            ratingKey = "558",
                            title = "Pilot",
                            mediaType = "episode",
                            started = 1_700_030_000L,
                            stopped = 1_700_032_400L,
                            playDurationSec = 2400L,
                            percentComplete = null,
                            watchedStatus = 1.0,
                            transcodeDecision = "copy",
                        ),
                        // Malformed row (missing ratingKey)
                        apiRow(
                            refId = 5005L,
                            userId = "101",
                            user = "alice",
                            ratingKey = null,
                            title = "Broken",
                            started = 1_700_040_000L,
                            stopped = 1_700_041_000L,
                        ),
                    )

                val fakeFactory =
                    TautulliApiDataSourceFactory { _, _ ->
                        Either.Right(
                            object : TautulliApiDataSource {
                                override suspend fun fetchUsers(): Either<MiruError, List<TautulliUserRow>> =
                                    Either.Right(
                                        listOf(
                                            TautulliUserRow("101", "alice", "Alice", "alice@example.com", null, true),
                                            // User with zero plays -> should not be created
                                            TautulliUserRow("999", "ghost", "Ghost", null, null, false),
                                        ),
                                    )

                                override suspend fun fetchHistoryPage(
                                    start: Int,
                                    length: Int,
                                ): Either<MiruError, TautulliApiHistoryPage> {
                                    val slice = allRows.drop(start).take(length)
                                    return Either.Right(
                                        TautulliApiHistoryPage(
                                            recordsFiltered = allRows.size,
                                            recordsTotal = allRows.size,
                                            rows = slice,
                                        ),
                                    )
                                }

                                override fun close() = Unit
                            },
                        )
                    }

                val importer = harness.createImporter(fakeFactory)
                val progressEvents = mutableListOf<TautulliImportProgress>()

                // 1. Dry-run preview
                val dryReport =
                    importer
                        .importFromApi(
                            baseUrl = "http://10.0.0.5:8181",
                            apiKey = "key-1",
                            options = TautulliImportOptions(dryRun = true, serverId = server.id),
                            pageSize = 2,
                            onProgress = { progressEvents += it },
                        ).shouldBeRight()

                dryReport.dryRun shouldBe true
                dryReport.usersDiscovered shouldBe 2
                dryReport.usersUpserted shouldBe 0
                dryReport.historyRowsRead shouldBe 4 // 5 rows minus 1 active session
                dryReport.historyImported shouldBe 2
                dryReport.historyUpgraded shouldBe 1
                dryReport.malformedRows shouldBe 1
                progressEvents.any { it.phase == TautulliImportPhase.CONNECTING } shouldBe true
                progressEvents.any { it.totalRows == 5 } shouldBe true
                progressEvents.last().phase shouldBe TautulliImportPhase.DONE

                // 2. Real commit
                val commitReport =
                    importer
                        .importFromApi(
                            baseUrl = "http://10.0.0.5:8181",
                            apiKey = "key-1",
                            options = TautulliImportOptions(dryRun = false, serverId = server.id),
                            pageSize = 2,
                        ).shouldBeRight()

                commitReport.historyImported shouldBe 2
                commitReport.historyUpgraded shouldBe 1
                commitReport.historySkippedDuplicate shouldBe 0
                commitReport.malformedRows shouldBe 1
                commitReport.warnings.any { it.contains("Skipped 1 Tautulli user(s) with no playback history") } shouldBe true

                val storedPlays = harness.historyRepo.query(HistoryFilter(limit = 20)).shouldBeRight().items
                storedPlays shouldHaveSize 3
                val upgraded = storedPlays.single { it.media.ratingKey == "555" }
                upgraded.externalImportKey shouldBe "tautulli:${server.id}:5001"
                upgraded.streamTech.streamDecision shouldBe "transcode"
                upgraded.player.playerName shouldBe "Apple TV"
                upgraded.watchedDurationSec shouldBe 3500

                val charliePlay = storedPlays.single { it.media.ratingKey == "558" }
                charliePlay.externalImportKey shouldBe "tautulli:${server.id}:5004"
                charliePlay.isWatched shouldBe true
                charliePlay.streamTech.streamDecision shouldBe "direct_stream"

                // Idle user 'ghost' was not created
                harness.userRepo.findByServer(server.id).shouldBeRight().map { it.externalUserId }.toSet() shouldBe setOf("101", "303")

                // 3. Re-running live API import is 100% idempotent
                val rerunReport =
                    importer
                        .importFromApi(
                            baseUrl = "http://10.0.0.5:8181",
                            apiKey = "key-1",
                            options = TautulliImportOptions(dryRun = false, serverId = server.id),
                            pageSize = 2,
                        ).shouldBeRight()
                rerunReport.historyImported shouldBe 0
                rerunReport.historyUpgraded shouldBe 0
                rerunReport.historySkippedDuplicate shouldBe 3
            }
        }

        test("importFromApi aborts when upstream repeats the same pagination page") {
            createApiTestHarness().use { harness ->
                val stuckPage =
                    TautulliApiHistoryPage(
                        recordsFiltered = 50,
                        recordsTotal = 50,
                        rows =
                            listOf(
                                apiRow(
                                    refId = 1L,
                                    userId = "101",
                                    user = "alice",
                                    ratingKey = "10",
                                    title = "Loop Movie",
                                    started = 1_700_000_000L,
                                    stopped = 1_700_001_000L,
                                ),
                            ),
                    )
                val fakeFactory =
                    TautulliApiDataSourceFactory { _, _ ->
                        Either.Right(
                            object : TautulliApiDataSource {
                                override suspend fun fetchUsers(): Either<MiruError, List<TautulliUserRow>> =
                                    Either.Right(listOf(TautulliUserRow("101", "alice", "Alice", null, null, false)))

                                override suspend fun fetchHistoryPage(
                                    start: Int,
                                    length: Int,
                                ): Either<MiruError, TautulliApiHistoryPage> = Either.Right(stuckPage)

                                override fun close() = Unit
                            },
                        )
                    }
                val importer = harness.createImporter(fakeFactory)
                val err =
                    importer
                        .importFromApi("http://10.0.0.5:8181", "key", TautulliImportOptions(dryRun = true), pageSize = 1)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldContain "repeated the same page"
            }
        }

        test("Admin routes enforce RBAC, SSRF, leaderOnly, rate-limit, async polling, webhook emission, and DELETE cancel") {
            createApiTestHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.authService.createAccount("viewer", "Viewer-password-123", role = MiruRole.USER).shouldBeRight()
                val viewer = harness.authService.login("viewer", "Viewer-password-123").shouldBeRight()

                val gate = CompletableDeferred<Unit>()
                val slowMode = AtomicInteger(0)
                val emittedEvents = CopyOnWriteArrayList<WebhookEvent>()
                val fakeFactory =
                    TautulliApiDataSourceFactory { _, _ ->
                        Either.Right(
                            object : TautulliApiDataSource {
                                override suspend fun fetchUsers(): Either<MiruError, List<TautulliUserRow>> {
                                    if (slowMode.get() == 1) gate.await()
                                    return Either.Right(listOf(TautulliUserRow("1", "alice", "Alice", null, null, true)))
                                }

                                override suspend fun fetchHistoryPage(
                                    start: Int,
                                    length: Int,
                                ): Either<MiruError, TautulliApiHistoryPage> {
                                    val rows =
                                        if (start == 0) {
                                            listOf(
                                                apiRow(
                                                    refId = 7001L,
                                                    userId = "1",
                                                    user = "alice",
                                                    ratingKey = "rk-7001",
                                                    title = "Blade Runner",
                                                    started = 1_700_000_000L,
                                                    stopped = 1_700_004_000L,
                                                    playDurationSec = 4000L,
                                                    percentComplete = 95.0,
                                                ),
                                            )
                                        } else {
                                            emptyList()
                                        }
                                    return Either.Right(TautulliApiHistoryPage(recordsFiltered = 1, recordsTotal = 1, rows = rows))
                                }

                                override fun close() = Unit
                            },
                        )
                    }

                val importer = harness.createImporter(fakeFactory)
                val coordinator = ImportOperationCoordinator()
                val jobManager =
                    TautulliImportJobManager(
                        tautulliImporterService = importer,
                        stagingDir = harness.tempDir.resolve("staging"),
                        webhookEmitter = WebhookEmitter {
                            emittedEvents += it
                            true
                        },
                        importCoordinator = coordinator,
                    )

                try {
                    testApplication {
                        application {
                            miruModule(
                                config = harness.appConfig,
                                auth = AuthRouteDeps(authService = harness.authService),
                                operations =
                                    OperationsRouteDeps(
                                    tautulliImporterService = importer,
                                    tautulliImportJobManager = jobManager,
                                    ),
                            )
                        }

                        // 401 unauthenticated
                        client.post("/api/v1/admin/imports/tautulli/api/jobs").status shouldBe HttpStatusCode.Unauthorized
                        client.delete("/api/v1/admin/imports/tautulli/jobs/j1").status shouldBe HttpStatusCode.Unauthorized

                        // 403 USER role
                        client
                            .post("/api/v1/admin/imports/tautulli/api/jobs") {
                                cookie(SESSION_COOKIE_NAME, viewer.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"baseUrl":"http://10.0.0.5:8181","apiKey":"secret"}""")
                            }.status shouldBe HttpStatusCode.Forbidden
                        client
                            .delete("/api/v1/admin/imports/tautulli/jobs/j1") {
                                cookie(SESSION_COOKIE_NAME, viewer.signedToken)
                            }.status shouldBe HttpStatusCode.Forbidden

                        // 400 SSRF blocked synchronously before launching job
                        client
                            .post("/api/v1/admin/imports/tautulli/api/jobs") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"baseUrl":"http://127.0.0.1:8181","apiKey":"secret"}""")
                            }.shouldBeProblem(status = HttpStatusCode.BadRequest, field = "baseUrl")

                        client
                            .post("/api/v1/admin/imports/tautulli/api/jobs") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"baseUrl":"http://169.254.169.254","apiKey":"secret"}""")
                            }.shouldBeProblem(status = HttpStatusCode.BadRequest, field = "baseUrl")

                        // 202 Accepted + poll to COMPLETED + API key never returned
                        val secretKey = "do-not-expose-this-key"
                        val startResp =
                            client.post("/api/v1/admin/imports/tautulli/api/jobs") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody(
                                    MiruJson.encodeToString(
                                        StartTautulliApiImportRequest(
                                            baseUrl = "http://10.0.0.5:8181",
                                            apiKey = secretKey,
                                            dryRun = false,
                                        ),
                                    ),
                                )
                            }
                        startResp.status shouldBe HttpStatusCode.Accepted
                        val startBody = startResp.bodyAsText()
                        startBody shouldNotContain secretKey
                        val accepted = MiruJson.decodeFromString<TautulliImportJobResponse>(startBody)
                        accepted.uploadId.shouldBeNull()

                        val finished =
                            withTimeout(10.seconds) {
                                var terminal: TautulliImportJobResponse? = null
                                while (terminal == null) {
                                    val pollResp =
                                        client.get("/api/v1/admin/imports/tautulli/jobs/${accepted.jobId}") {
                                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                        }
                                    pollResp.status shouldBe HttpStatusCode.OK
                                    val body = pollResp.bodyAsText()
                                    body shouldNotContain secretKey
                                    val snap = MiruJson.decodeFromString<TautulliImportJobResponse>(body)
                                    if (snap.status != TautulliImportJobStatus.RUNNING) {
                                        terminal = snap
                                    } else {
                                        delay(15)
                                    }
                                }
                                terminal
                            }

                        finished.status shouldBe TautulliImportJobStatus.COMPLETED
                        finished.report.shouldNotBeNull().historyImported shouldBe 1
                        emittedEvents.any { it is WebhookEvent.ImportCompleted && it.jobId == accepted.jobId } shouldBe true

                        // Running job conflict (409) & DELETE cancel (204)
                        slowMode.set(1)
                        val slowStart =
                            client.post("/api/v1/admin/imports/tautulli/api/jobs") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"baseUrl":"http://10.0.0.5:8181","apiKey":"k1","dryRun":true}""")
                            }
                        slowStart.status shouldBe HttpStatusCode.Accepted
                        val slowJob = MiruJson.decodeFromString<TautulliImportJobResponse>(slowStart.bodyAsText())

                        client
                            .post("/api/v1/admin/imports/tautulli/api/jobs") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"baseUrl":"http://10.0.0.5:8181","apiKey":"k2","dryRun":true}""")
                            }.status shouldBe HttpStatusCode.Conflict

                        client
                            .delete("/api/v1/admin/imports/tautulli/jobs/${slowJob.jobId}") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }.status shouldBe HttpStatusCode.NoContent

                        client
                            .get("/api/v1/admin/imports/tautulli/jobs/${slowJob.jobId}") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }.status shouldBe HttpStatusCode.NotFound
                    }

                    // 503 on standby follower
                    testApplication {
                        application {
                            miruModule(
                                config = harness.appConfig,
                                serverOptions =
                                    HttpServerOptions(
                                    leadershipState =
                                    object : LeadershipState {
                                        override val isLeader: Boolean = false
                                        override val state = MutableStateFlow(false).asStateFlow()
                                    },
                                    ),
                                auth = AuthRouteDeps(authService = harness.authService),
                                operations =
                                    OperationsRouteDeps(
                                    tautulliImporterService = importer,
                                    tautulliImportJobManager = jobManager,
                                    ),
                            )
                        }
                        client
                            .post("/api/v1/admin/imports/tautulli/api/jobs") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                contentType(ContentType.Application.Json)
                                setBody("""{"baseUrl":"http://10.0.0.5:8181","apiKey":"k1"}""")
                            }.status shouldBe HttpStatusCode.ServiceUnavailable
                    }
                } finally {
                    gate.complete(Unit)
                    jobManager.stop()
                }
            }
        }

        test("TautulliImporterService creates offline Plex placeholder when only non-Plex servers exist") {
            createApiTestHarness().use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            slug = "jellyfin-1",
                            name = "Jellyfin",
                            serverType = "jellyfin",
                            machineId = "jf-mach-1",
                            baseUrl = "http://jellyfin.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "silo-1",
                            name = "Silo",
                            serverType = "silo",
                            machineId = "silo-mach-1",
                            baseUrl = "http://silo.local:8080",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val fakeSource =
                    object : TautulliApiDataSource {
                        override suspend fun fetchUsers(): Either<MiruError, List<TautulliUserRow>> =
                            Either.Right(
                                listOf(
                                    TautulliUserRow(
                                        userId = "7",
                                        username = "alice",
                                        friendlyName = "Alice",
                                        email = null,
                                        thumb = null,
                                        isAdmin = false,
                                    ),
                                ),
                            )

                        override suspend fun fetchHistoryPage(
                            start: Int,
                            length: Int,
                        ): Either<MiruError, TautulliApiHistoryPage> =
                            if (start == 0) {
                                Either.Right(
                                    TautulliApiHistoryPage(
                                        recordsFiltered = 1,
                                        recordsTotal = 1,
                                        rows = listOf(apiRow(101L, "7", "alice", "500", "Dune", 1_700_000_000L, 1_700_007_200L)),
                                    ),
                                )
                            } else {
                                Either.Right(TautulliApiHistoryPage(recordsFiltered = 1, recordsTotal = 1, rows = emptyList()))
                            }

                        override fun close() = Unit
                    }

                val importer = harness.createImporter { _, _ -> Either.Right(fakeSource) }
                val report =
                    importer
                        .importFromApi(
                            baseUrl = "http://10.0.10.25:8181",
                            apiKey = "k1",
                            options = TautulliImportOptions(dryRun = false, serverId = null),
                        ).shouldBeRight()

                report.serverId shouldBe harness.serverRepo.findAll().shouldBeRight().first { it.serverType == "plex" }.id
                report.serverId shouldNotContain "srv-jf"
                report.serverId shouldNotContain "srv-silo"
                report.historyImported shouldBe 1
            }
        }

        test("TautulliImporterService does not skip history rows when active rows are prepended and handles started=0") {
            createApiTestHarness().use { harness ->
                val seenStarts = mutableListOf<Int>()
                val fakeSource =
                    object : TautulliApiDataSource {
                        override suspend fun fetchUsers(): Either<MiruError, List<TautulliUserRow>> =
                            Either.Right(
                                listOf(
                                    TautulliUserRow(
                                        userId = "7",
                                        username = "alice",
                                        friendlyName = "Alice",
                                        email = null,
                                        thumb = null,
                                        isAdmin = false,
                                    ),
                                ),
                            )

                        override suspend fun fetchHistoryPage(
                            start: Int,
                            length: Int,
                        ): Either<MiruError, TautulliApiHistoryPage> {
                            seenStarts += start
                            return when (start) {
                                0 ->
                                    Either.Right(
                                        TautulliApiHistoryPage(
                                            recordsFiltered = 2,
                                            recordsTotal = 2,
                                            rows =
                                                listOf(
                                                    // Prepended active session (must not advance SQL offset)
                                                    apiRow(
                                                        refId = 999L,
                                                        userId = "7",
                                                        user = "alice",
                                                        ratingKey = "999",
                                                        title = "Live Movie",
                                                        started = 1_700_010_000L,
                                                        stopped = 1_700_010_100L,
                                                        state = "playing",
                                                    ),
                                                    // Row with started=0, valid date
                                                    apiRow(
                                                        refId = 101L,
                                                        userId = "7",
                                                        user = "alice",
                                                        ratingKey = "501",
                                                        title = "Movie 1",
                                                        started = 0L,
                                                        stopped = 1_700_003_600L,
                                                    ).copy(date = 1_700_000_000L),
                                                ),
                                        ),
                                    )
                                1 ->
                                    Either.Right(
                                        TautulliApiHistoryPage(
                                            recordsFiltered = 2,
                                            recordsTotal = 2,
                                            rows = listOf(apiRow(102L, "7", "alice", "502", "Movie 2", 1_700_005_000L, 1_700_008_600L)),
                                        ),
                                    )
                                else -> Either.Right(TautulliApiHistoryPage(recordsFiltered = 2, recordsTotal = 2, rows = emptyList()))
                            }
                        }

                        override fun close() = Unit
                    }

                val importer = harness.createImporter { _, _ -> Either.Right(fakeSource) }
                val report =
                    importer
                        .importFromApi(
                            baseUrl = "http://10.0.10.25:8181",
                            apiKey = "k1",
                            options = TautulliImportOptions(dryRun = false),
                            pageSize = 1,
                        ).shouldBeRight()

                seenStarts shouldBe listOf(0, 1)
                report.historyImported shouldBe 2
                report.malformedRows shouldBe 0
            }
        }

        test("TautulliApiClient caps response body size, re-validates DNS per request, scrubs cause/encoded key, and ignores NaN") {
            // 1. Oversized response rejected
            val oversizedEngine =
                MockEngine {
                    respond(
                        content = """{"response":{"result":"success","data":[${"x".repeat(512)}]}}""",
                        status = HttpStatusCode.OK,
                        headers = JSON_HEADERS,
                    )
                }
            TautulliApiClient
                .create(
                    rawBaseUrl = "http://tautulli.local:8181",
                    rawApiKey = "secret+key/1=",
                    engine = oversizedEngine,
                    dnsResolver = LAN_DNS_RESOLVER,
                    maxResponseBytes = 128,
                    delayFn = {},
                ).shouldBeRight()
                .use { client ->
                    val err = client.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldContain "exceeded maximum supported size"
                    err.cause.shouldBeNull()
                }

            // 2. Mid-import DNS rebinding blocked on subsequent request
            val calls = AtomicInteger(0)
            val rebindingDns =
                DnsResolver {
                    if (calls.incrementAndGet() <= 2) {
                        listOf(InetAddress.getByName("10.0.10.25"))
                    } else {
                        listOf(InetAddress.getByName("127.0.0.1"))
                    }
                }
            val okEngine =
                MockEngine {
                    respond(
                        content = """{"response":{"result":"success","data":[]}}""",
                        status = HttpStatusCode.OK,
                        headers = JSON_HEADERS,
                    )
                }
            TautulliApiClient
                .create(
                    rawBaseUrl = "http://rebind.local:8181",
                    rawApiKey = "secret+key/1=",
                    engine = okEngine,
                    dnsResolver = rebindingDns,
                    delayFn = {},
                ).shouldBeRight()
                .use { client ->
                    client.fetchUsers().shouldBeRight()
                    client.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                }

            // 3. Transport failure drops raw cause and scrubs URL-encoded key
            val secretWithSpecials = "my+secret/key=42"
            val encodedSecret = "my%2Bsecret%2Fkey%3D42"
            val failingEngine =
                MockEngine {
                    throw java.io.IOException("Failed requesting /api/v2?apikey=$encodedSecret&cmd=get_users")
                }
            TautulliApiClient
                .create(
                    rawBaseUrl = "http://tautulli.local:8181",
                    rawApiKey = secretWithSpecials,
                    engine = failingEngine,
                    dnsResolver = LAN_DNS_RESOLVER,
                    delayFn = {},
                ).shouldBeRight()
                .use { client ->
                    val err = client.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldNotContain secretWithSpecials
                    err.message shouldNotContain encodedSecret
                    err.cause.shouldBeNull()
                }

            // 4. URL host/path edge case http://api/v2 preserved and NaN percent_complete ignored
            TautulliApiClient.validateBaseUrlSyntax("http://api/v2").shouldBeRight() shouldBe "http://api/v2"
            val nanEngine =
                MockEngine {
                    respond(
                        content =
                            """{"response":{"result":"success","data":{"recordsFiltered":1,"recordsTotal":1,"data":[""" +
                                """{"reference_id":1,"rating_key":"10","title":"Test",""" +
                                """"started":1700000000,"stopped":1700001000,"percent_complete":"NaN"}]}}}""",
                        status = HttpStatusCode.OK,
                        headers = JSON_HEADERS,
                    )
                }
            TautulliApiClient
                .create(
                    rawBaseUrl = "http://tautulli.local:8181",
                    rawApiKey = "k1",
                    engine = nanEngine,
                    dnsResolver = LAN_DNS_RESOLVER,
                    delayFn = {},
                ).shouldBeRight()
                .use { client ->
                    val page = client.fetchHistoryPage(0, 10).shouldBeRight()
                    page.rows shouldHaveSize 1
                    page.rows.single().percentComplete.shouldBeNull()
                }
        }

        test("importFromApi classifies Plex Live TV rows with live=1 and media_type=episode as live_tv with zero completionPercent") {
            createApiTestHarness().use { harness ->
                val historyRowsJson =
                    listOf(
                        """{"reference_id":6101,"started":1700000000,"stopped":1700000600,"play_duration":600,""" +
                            """"duration":1800,"paused_counter":0,"percent_complete":100,"watched_status":1,""" +
                            """"user_id":101,"user":"alice","rating_key":"live-ep-long","media_type":"episode",""" +
                            """"title":"Evening News","grandparent_title":"NBC","live":1,"player":"Apple TV",""" +
                            """"platform":"tvOS","transcode_decision":"direct play"}""",
                        """{"reference_id":6102,"started":1700001000,"stopped":1700001010,"play_duration":10,""" +
                            """"duration":1800,"paused_counter":0,"percent_complete":100,"watched_status":1,""" +
                            """"user_id":101,"user":"alice","rating_key":"live-ep-short","media_type":"episode",""" +
                            """"title":"Channel Surf","grandparent_title":"CBS","live":1,"player":"Apple TV",""" +
                            """"platform":"tvOS","transcode_decision":"direct play"}""",
                        """{"reference_id":6103,"started":1700002000,"stopped":1700003800,"play_duration":1800,""" +
                            """"duration":1800,"paused_counter":0,"percent_complete":95,"watched_status":1,""" +
                            """"user_id":101,"user":"alice","rating_key":"vod-ep-1","media_type":"episode",""" +
                            """"title":"Pilot","grandparent_title":"Show","live":0,"player":"Apple TV",""" +
                            """"platform":"tvOS","transcode_decision":"direct play"}""",
                    ).joinToString(",")
                val mockEngine =
                    MockEngine { request ->
                        when (request.url.parameters["cmd"]) {
                            "get_users" ->
                                respond(
                                    content =
                                        """{"response":{"result":"success","data":[""" +
                                            """{"user_id":101,"username":"alice","friendly_name":"Alice","is_admin":1}]}}""",
                                    status = HttpStatusCode.OK,
                                    headers = JSON_HEADERS,
                                )

                            "get_history" ->
                                respond(
                                    content =
                                        """{"response":{"result":"success","data":{"recordsFiltered":3,""" +
                                            """"recordsTotal":3,"data":[$historyRowsJson]}}}""",
                                    status = HttpStatusCode.OK,
                                    headers = JSON_HEADERS,
                                )

                            else -> respond(content = "not found", status = HttpStatusCode.NotFound)
                        }
                    }

                val importer =
                    harness.createImporter(
                        TautulliApiClient.factory(
                            engine = mockEngine,
                            dnsResolver = LAN_DNS_RESOLVER,
                            delayFn = {},
                        ),
                    )
                val report =
                    importer
                        .importFromApi(
                            baseUrl = "http://tautulli.internal:8181",
                            apiKey = "k1",
                            options = TautulliImportOptions(dryRun = false),
                        ).shouldBeRight()
                report.historyImported shouldBe 3

                val items =
                    harness.historyRepo
                        .query(HistoryFilter(limit = 10))
                        .shouldBeRight()
                        .items
                        .associateBy { it.media.ratingKey }

                items.getValue("live-ep-long").let { item ->
                    item.media.mediaType shouldBe "live_tv"
                    item.completionPercent shouldBe 0.0
                    item.isWatched shouldBe true
                }
                items.getValue("live-ep-short").let { item ->
                    item.media.mediaType shouldBe "live_tv"
                    item.completionPercent shouldBe 0.0
                    item.isWatched shouldBe false
                }
                items.getValue("vod-ep-1").let { item ->
                    item.media.mediaType shouldBe "episode"
                    item.completionPercent shouldBe 95.0
                    item.isWatched shouldBe true
                }
            }
        }
    })

@Suppress("LongParameterList")
private fun apiRow(
    refId: Long?,
    userId: String?,
    user: String?,
    ratingKey: String?,
    title: String?,
    started: Long?,
    stopped: Long?,
    mediaType: String? = "movie",
    playDurationSec: Long? = null,
    percentComplete: Double? = 90.0,
    watchedStatus: Double? = 1.0,
    transcodeDecision: String? = "direct play",
    player: String? = "Plex Web",
    state: String? = null,
    live: Boolean = false,
): TautulliApiHistoryRow =
    TautulliApiHistoryRow(
        referenceId = refId,
        rowId = refId,
        id = refId,
        date = started,
        started = started,
        stopped = stopped,
        playDurationSec = playDurationSec,
        durationSec = playDurationSec,
        pausedCounterSec = 0L,
        percentComplete = percentComplete,
        watchedStatus = watchedStatus,
        userId = userId,
        user = user,
        friendlyName = user,
        ratingKey = ratingKey,
        mediaType = mediaType,
        sectionId = "1",
        title = title,
        parentTitle = null,
        grandparentTitle = null,
        fullTitle = title,
        parentMediaIndex = null,
        mediaIndex = null,
        year = 2021,
        thumb = null,
        guid = null,
        live = live,
        player = player,
        product = "Plex",
        platform = "Web",
        machineId = "mach-1",
        ipAddress = "10.0.0.50",
        location = "lan",
        transcodeDecision = transcodeDecision,
        state = state,
    )
