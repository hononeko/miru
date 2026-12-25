package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.analytics.service.LibraryQueryService
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

class AnalyticsReadBulkheadTest :
    FunSpec({
        test("bounds concurrent uncached computes, allows re-entrant nested calls, and sheds overflow with ServiceUnavailable") {
            val bulkhead = AnalyticsReadBulkhead(maxConcurrent = 2, acquireTimeoutMs = 50L, retryAfterSeconds = 4L)
            val entered1 = CompletableDeferred<Unit>()
            val entered2 = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            coroutineScope {
                val job1 =
                    async {
                        bulkhead.withPermit("overview") {
                            entered1.complete(Unit)
                            // Re-entrant nested call on the same coroutine must not deadlock or consume a second permit
                            val nested = bulkhead.withPermit("wrapped_patterns") { Either.Right("nested-ok") }.shouldBeRight()
                            nested shouldBe "nested-ok"
                            release.await()
                            Either.Right("first")
                        }
                    }
                val job2 =
                    async {
                        bulkhead.withPermit("wrapped") {
                            entered2.complete(Unit)
                            release.await()
                            Either.Right("second")
                        }
                    }
                entered1.await()
                entered2.await()
                bulkhead.availablePermits shouldBe 0
                bulkhead.inFlightCount shouldBe 2

                val shed = bulkhead.withPermit("clients") { Either.Right("should-not-run") }.shouldBeLeft()
                val unavailable = shed.shouldBeInstanceOf<MiruError.ServiceUnavailable>()
                unavailable.retryAfterSeconds shouldBe 4L

                release.complete(Unit)
                job1.await().shouldBeRight() shouldBe "first"
                job2.await().shouldBeRight() shouldBe "second"
            }

            bulkhead.availablePermits shouldBe 2
            bulkhead.inFlightCount shouldBe 0
        }

        test("StatsResultCache coalesces same-key callers into 1 bulkhead permit and serves cache hits without acquiring permits") {
            val bulkhead = AnalyticsReadBulkhead(maxConcurrent = 1, acquireTimeoutMs = 20L, retryAfterSeconds = 3L)
            val cache = StatsResultCache(maxBytes = 1024 * 1024, ttlMs = 60_000L, readBulkhead = bulkhead)
            val computeCalls = AtomicInteger(0)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()

            val key =
                StatsCacheKey(
                    generation = cache.currentGeneration(),
                    endpoint = StatsCacheEndpoint.Heatmap,
                    serverId = null,
                    scopedUserIds = null,
                    viewerId = null,
                    period = "30d",
                    metric = AnalyticsMetric.PLAYS,
                    utcDay = 20_000L,
                )

            val response =
                app.hononeko.miru.analytics.service.HeatmapStats(
                    range = "30d",
                    totalPlays = 0L,
                    totalWatchDurationSec = 0L,
                    maxCellPlays = 0L,
                    maxCellWatchDurationSec = 0L,
                    cells = emptyList(),
                )

            coroutineScope {
                val callers =
                    (1..5).map {
                        async {
                            cache.getOrCompute(key, nowMs = 1_000L) {
                                computeCalls.incrementAndGet()
                                entered.complete(Unit)
                                release.await()
                                Either.Right(response)
                            }
                        }
                    }
                entered.await()
                delay(30)
                release.complete(Unit)
                callers.awaitAll().forEach { it.shouldBeRight() shouldBe response }
            }
            computeCalls.get() shouldBe 1

            // Now saturate the bulkhead completely; a cache hit MUST still succeed without needing a permit
            val blockerEntered = CompletableDeferred<Unit>()
            val blockerRelease = CompletableDeferred<Unit>()
            coroutineScope {
                val blocker =
                    launch {
                        bulkhead.withPermit("blocker") {
                            blockerEntered.complete(Unit)
                            blockerRelease.await()
                            Either.Right(Unit)
                        }
                    }
                blockerEntered.await()
                bulkhead.availablePermits shouldBe 0

                cache
                    .getOrCompute(key, nowMs = 2_000L) { error("cache hit must not recompute") }
                    .shouldBeRight() shouldBe response

                // Uncached different key sheds with 503 ServiceUnavailable
                val otherKey = key.copy(period = "90d")
                cache
                    .getOrCompute(otherKey, nowMs = 2_000L) { Either.Right(response) }
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ServiceUnavailable>()

                blockerRelease.complete(Unit)
                blocker.join()
            }
        }

        test("HTTP analytics, highlights, and storage-roi routes return 503 with Retry-After when read bulkhead is saturated") {
            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight().use { handle ->
                val servers = ExposedMediaServerRepository(handle)
                val users = ExposedUserRepository(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val library = ExposedLibraryRepository(handle)
                val accounts = ExposedAuthAccountRepository(handle)
                val sessions = ExposedAuthSessionRepository(handle)
                val apiKeys = ExposedApiKeyRepository(handle)

                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-bh",
                            name = "Bulkhead Plex",
                            serverType = "PLEX",
                            machineId = "mach-bh",
                            baseUrl = "http://bh.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-bh",
                            serverId = "srv-bh",
                            externalUserId = "1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                library
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-bh",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val authConfig = AuthConfig(mode = AuthMode.NONE, sessionSecret = "0123456789abcdef0123456789abcdef")
                val authService =
                    AuthService(
                        accountRepository = accounts,
                        sessionRepository = sessions,
                        apiKeyRepository = apiKeys,
                        userRepository = users,
                        passwordHasher = Argon2idPasswordHasher(),
                        authConfig = authConfig,
                    )

                val bulkhead = AnalyticsReadBulkhead(maxConcurrent = 1, acquireTimeoutMs = 0L, retryAfterSeconds = 5L)
                val cache = StatsResultCache(maxBytes = 1024 * 1024, ttlMs = 60_000L, readBulkhead = bulkhead)
                val analyticsServices =
                    createAnalyticsServices(
                        historyReadRepository = history,
                        analyticsQueryRepository = history,
                        userRepository = users,
                        mediaServerRepository = servers,
                        accountRepository = accounts,
                        statsCache = cache,
                        libraryRepository = library,
                        readBulkhead = bulkhead,
                    )
                val libraryQueryService =
                    LibraryQueryService(
                        libraryRepository = library,
                        mediaServerRepository = servers,
                        statsCache = cache,
                        readBulkhead = bulkhead,
                    )

                // Hold the sole bulkhead permit so uncached HTTP analytics endpoints shed with 503 + Retry-After
                val held = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(":memory:"),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            media = MediaRouteDeps(libraryQueryService = libraryQueryService),
                            streaming = StreamingRouteDeps(analyticsServices = analyticsServices),
                        )
                    }
                    val blocker =
                        launch {
                            bulkhead.withPermit("saturation") {
                                held.complete(Unit)
                                release.await()
                                Either.Right(Unit)
                            }
                        }
                    held.await()

                    val overviewResp = client.get("/api/v1/stats/overview?range=30d")
                    overviewResp.status shouldBe HttpStatusCode.ServiceUnavailable
                    overviewResp.headers[HttpHeaders.RetryAfter] shouldBe "5"

                    val roiResp = client.get("/api/v1/libraries/storage-roi")
                    roiResp.status shouldBe HttpStatusCode.ServiceUnavailable
                    roiResp.headers[HttpHeaders.RetryAfter] shouldBe "5"

                    val highlightsService =
                        PersonalHighlightsService(
                            analyticsQueryRepository = history,
                            libraryRepository = library,
                            readBulkhead = bulkhead,
                        )
                    val linkedPrincipal =
                        MiruPrincipal(
                            accountId = "acc-1",
                            username = "alice",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-bh"),
                        )
                    highlightsService
                        .getCurrentHighlights(linkedPrincipal)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ServiceUnavailable>()
                        .retryAfterSeconds shouldBe 5L

                    val directOverview =
                        StatsOverviewService(
                            analyticsQueryRepository = history,
                            userRepository = users,
                            statsCache = null,
                            readBulkhead = bulkhead,
                        )
                    directOverview
                        .getOverviewStats(MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN), "30d")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.ServiceUnavailable>()

                    release.complete(Unit)
                    blocker.join()
                }
            }
        }
    })
