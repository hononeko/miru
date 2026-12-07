package app.hononeko.miru

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerAdapter
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.analytics.service.DailyMediaAccumulator
import app.hononeko.miru.analytics.service.HistoryQueryParams
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.ArtworkProxyService
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.CachingAuthAccountLinksRepository
import app.hononeko.miru.persistence.repository.CachingUserPreferencesRepository
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedApiKeyRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.MediaUserIdentityCache
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.SessionEvent
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds

class PerformanceHotPathOptimizationTest :
    FunSpec({
        val adminPrincipal =
            MiruPrincipal(
                accountId = "acc-admin",
                username = "admin",
                email = null,
                role = MiruRole.ADMIN,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.SESSION_COOKIE,
            )

        fun openTempDb(): Pair<java.nio.file.Path, app.hononeko.miru.persistence.DatabaseHandle> {
            val dir = Files.createTempDirectory("miru-perf-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            return dir to handle
        }

        test("Plex and Jellyfin adapters reject oversized artwork payloads before buffering") {
            val oversizedDeclared = 9 * 1024 * 1024
            val plexEngine =
                MockEngine {
                    respond(
                        content = byteArrayOf(1, 2, 3),
                        status = HttpStatusCode.OK,
                        headers =
                            headersOf(
                                HttpHeaders.ContentType to listOf(ContentType.Image.JPEG.toString()),
                                HttpHeaders.ContentLength to listOf(oversizedDeclared.toString()),
                            ),
                    )
                }
            val plexClient = createPlexHttpClient(engine = plexEngine)
            val plexAdapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = "http://plex.local:32400", token = "secret-token"),
                    httpClient = plexClient,
                )
            try {
                val err = plexAdapter.fetchArtwork("/library/metadata/1/thumb/1", width = 320).shouldBeLeft()
                err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldContain "exceeds maximum size"

                val dimErr = plexAdapter.fetchArtwork("/library/metadata/1/thumb/1", width = 2_001).shouldBeLeft()
                dimErr.shouldBeInstanceOf<MiruError.ValidationError>()
            } finally {
                plexClient.close()
            }

            val jfEngine =
                MockEngine {
                    respond(
                        content = ByteArray(oversizedDeclared),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType to listOf(ContentType.Image.PNG.toString())),
                    )
                }
            val jfClient = createJellyfinHttpClient(engine = jfEngine)
            val jfAdapter =
                JellyfinMediaServerAdapter(
                    config = JellyfinConfig(baseUrl = "http://jf.local:8096", apiKey = "secret-key"),
                    httpClient = jfClient,
                )
            try {
                val err = jfAdapter.fetchArtwork("/Items/1/Images/Primary", width = 320).shouldBeLeft()
                err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldContain "exceeds maximum size"

                val dimErr = jfAdapter.fetchArtwork("/Items/1/Images/Primary", height = 2_500).shouldBeLeft()
                dimErr.shouldBeInstanceOf<MiruError.ValidationError>()
            } finally {
                jfClient.close()
            }
        }

        test("ArtworkProxyService coalesces concurrent misses and caches Miru account avatars") {
            val (dir, handle) = openTempDb()
            try {
                val accounts = ExposedAuthAccountRepository(handle)
                val users = ExposedUserRepository(handle)
                val libraries = ExposedLibraryRepository(handle)
                val fetchCalls = AtomicInteger(0)
                val gate = CompletableDeferred<Unit>()
                val entered = CompletableDeferred<Unit>()

                val adapter = mockk<MediaServerAdapter>()
                every { adapter.serverType } returns "plex"
                every { adapter.mediaArtworkPath("rk-1", false) } returns "/library/metadata/rk-1/thumb"
                coEvery { adapter.fetchArtwork("/library/metadata/rk-1/thumb", 320, null) } coAnswers {
                    fetchCalls.incrementAndGet()
                    entered.complete(Unit)
                    gate.await()
                    ArtworkData(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), "image/png").right()
                }

                val resolver = ServerAdapterResolver.single(adapter, serverId = "srv-1")
                val checker = MediaSectionAccessChecker(libraries, resolver)
                val service =
                    ArtworkProxyService(
                        adapterResolver = resolver,
                        userRepository = users,
                        libraryRepository = libraries,
                        sectionAccessChecker = checker,
                        authAccountRepository = accounts,
                        cache = BoundedArtworkCache(),
                    )

                coroutineScope {
                    val req1 = async { service.getMediaArtwork(adminPrincipal, "rk-1", ArtworkKind.THUMB, width = 320, serverId = "srv-1") }
                    entered.await()
                    val req2 = async { service.getMediaArtwork(adminPrincipal, "rk-1", ArtworkKind.THUMB, width = 320, serverId = "srv-1") }
                    delay(25)
                    gate.complete(Unit)
                    val results = awaitAll(req1, req2)
                    results.forEach { it.shouldBeRight().bytes.size shouldBe 4 }
                }
                fetchCalls.get() shouldBe 1

                val avatarReads = AtomicInteger(0)
                val countingAccounts =
                    object : AuthAccountRepository by accounts {
                        override suspend fun findAvatarById(id: String) =
                            accounts.findAvatarById(id).also { avatarReads.incrementAndGet() }
                    }
                accounts
                    .insert(
                        AuthAccountRecord(
                            id = "acc-admin",
                            username = "admin",
                            usernameNormalized = "admin",
                            email = null,
                            passwordHash = "hash",
                            role = "ADMIN",
                            disabled = false,
                            authProvider = "LOCAL",
                            externalSubject = null,
                            avatarBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
                            avatarContentType = "image/png",
                            avatarUpdatedAtMs = 1_700_000_000_000L,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                accounts
                    .updateProfile(
                        id = "acc-admin",
                        displayName = app.hononeko.miru.persistence.model.DisplayNameMutation.Keep,
                        avatar =
                            app.hononeko.miru.persistence.model.AvatarMutation.Set(
                                bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47),
                                contentType = "image/png",
                                sourceServerId = null,
                                avatarUpdatedAtMs = 1_700_000_000_000L,
                            ),
                        updatedAtMs = 1_700_000_000_000L,
                    ).shouldBeRight()

                val avatarService =
                    ArtworkProxyService(
                        adapterResolver = resolver,
                        userRepository = users,
                        libraryRepository = libraries,
                        sectionAccessChecker = checker,
                        authAccountRepository = countingAccounts,
                        cache = BoundedArtworkCache(),
                    )
                val first = avatarService.getUserAvatar(adminPrincipal, "acc-admin").shouldBeRight()
                val second = avatarService.getUserAvatar(adminPrincipal, "acc-admin").shouldBeRight()
                first.etag shouldBe second.etag
                avatarReads.get() shouldBe 1
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("SessionStateEngine fast-paths empty reconciles, throttles progress-only writes, and exposes lock-free snapshots") {
            val (dir, handle) = openTempDb()
            try {
                val servers = ExposedMediaServerRepository(handle)
                val users = ExposedUserRepository(handle)
                val activeSessions = ExposedActiveSessionRepository(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            serverType = "plex",
                            name = "Plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val writeTxCount = AtomicInteger(0)
                val realRunner = ExposedTransactionRunner(handle)
                val countingRunner =
                    object : DatabaseTransactionRunner by realRunner {
                        override suspend fun <T> withTransaction(
                            operation: String,
                            block: suspend arrow.core.raise.Raise<MiruError>.() -> T,
                        ): Either<MiruError, T> {
                            writeTxCount.incrementAndGet()
                            return realRunner.withTransaction(operation, block)
                        }
                    }

                val nowMs = AtomicLong(10_000L)
                val engine =
                    SessionStateEngine(
                        serverIdProvider = { "srv-1".right() },
                        userRepository = users,
                        activeSessionRepository = activeSessions,
                        playbackHistoryRepository = history,
                        clock = { nowMs.get() },
                        transactionRunner = countingRunner,
                        activeSessionPersistThrottleMs = 10_000L,
                    )

                engine.recoverFromPersistence().shouldBeRight()
                // Empty reconcile after recovery should not open a DB write transaction
                engine.reconcile(emptyList(), ReconcileTrigger.PERIODIC).shouldBeRight().shouldHaveSize(0)
                writeTxCount.get() shouldBe 0

                val tech =
                    StreamTechnicalInfo(
                        decision = StreamDecision.DIRECT_PLAY,
                        videoCodec = "hevc",
                        audioCodec = "aac",
                        videoResolution = "1080p",
                        bitrateKbps = 8_500,
                    )
                val snap =
                    ActiveStreamSnapshot(
                        sessionKey = "s-1",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 5_000L,
                        user = StreamUser(externalId = "u-1", username = "alice"),
                        media =
                            StreamMedia(
                                ratingKey = "rk-1",
                                mediaType = MediaType.MOVIE,
                                title = "Spirited Away",
                                durationMs = 7_200_000L,
                            ),
                        player =
                            StreamPlayer(
                                machineIdentifier = "atv-1",
                                title = "Apple TV",
                                platform = "tvOS",
                                product = "Plex for Apple TV",
                                location = StreamLocation.LAN,
                                isLocal = true,
                            ),
                        technical = tech,
                    )

                // Start opens 1 write tx
                val started = engine.reconcile(listOf(snap), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                started.single().liveTechnical shouldBe tech
                writeTxCount.get() shouldBe 1
                engine.currentSessions().shouldHaveSize(1)
                engine.currentLiveTechnical().values.single() shouldBe tech

                // Progress-only update 2s later (< 10s throttle): 0 write tx, still updates snapshot & emits SSE with liveTechnical
                nowMs.set(12_000L)
                val updated =
                    engine.reconcile(listOf(snap.copy(viewOffsetMs = 7_000L)), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                val updatedEvent = updated.single().shouldBeInstanceOf<SessionEvent.SessionUpdated>()
                updatedEvent.session.viewOffsetMs shouldBe 7_000L
                updatedEvent.liveTechnical shouldBe tech
                writeTxCount.get() shouldBe 1
                engine.currentSessions().single().viewOffsetMs shouldBe 7_000L

                // State change to PAUSED immediately persists despite < 10s
                nowMs.set(14_000L)
                engine
                    .reconcile(
                        listOf(snap.copy(state = PlaybackState.PAUSED, viewOffsetMs = 9_000L)),
                        ReconcileTrigger.NOTIFICATION,
                    ).shouldBeRight()
                writeTxCount.get() shouldBe 2
                activeSessions.findByServer("srv-1").shouldBeRight().single().state shouldBe "paused"
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("HistoryQueryService includeTotal=false skips totals and validates invalid values") {
            val (dir, handle) = openTempDb()
            try {
                val servers = ExposedMediaServerRepository(handle)
                val users = ExposedUserRepository(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val libraries = ExposedLibraryRepository(handle, isCacheActive = { true })
                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            serverType = "plex",
                            name = "Plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "ext-1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                libraries
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 1,
                            lastSyncedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                libraries
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-1",
                            serverId = "srv-1",
                            sectionKey = "1",
                            capturedAtMs = 1_000L,
                            itemCount = 1,
                            childCount = 0,
                            leafCount = 1,
                            totalSizeBytes = 1_000L,
                            totalDurationMs = 3_600_000L,
                        ),
                    ).shouldBeRight()

                val records =
                    (1..5).map { idx ->
                        PlaybackHistoryRecord(
                            id = "h-$idx",
                            serverId = "srv-1",
                            userId = "u-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-$idx",
                                    mediaType = "movie",
                                    title = "Movie $idx",
                                    durationMs = 3_600_000L,
                                ),
                            viewOffsetMs = 3_000_000L,
                            watchedDurationSec = 3_000,
                            completionPercent = 83.3,
                            isWatched = false,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Living Room", playerPlatform = "tvOS", playerProduct = "Plex for Apple TV"),
                            startedAtMs = 1_700_000_000_000L + idx * 10_000L,
                            stoppedAtMs = 1_700_000_003_000L + idx * 10_000L,
                        )
                    }
                history.insertBatchIfAbsentByImportKey(records).shouldBeRight() shouldBe 5

                val service =
                    HistoryQueryService(
                        playbackHistoryRepository = history,
                        userRepository = users,
                        mediaServerRepository = servers,
                        libraryRepository = libraries,
                        identityCache = MediaUserIdentityCache(),
                    )
                val peek =
                    service
                        .queryHistory(
                            principal = adminPrincipal,
                            params = HistoryQueryParams(page = 1, pageSize = 2, includeTotalRaw = "false"),
                        ).shouldBeRight()
                peek.items.shouldHaveSize(2)
                peek.totalCount.shouldBeNull()
                peek.totalPages.shouldBeNull()

                val full =
                    service
                        .queryHistory(
                            principal = adminPrincipal,
                            params =
                                HistoryQueryParams(
                                    page = 1,
                                    pageSize = 2,
                                    players = listOf("Plex for Apple TV"),
                                    platforms = listOf("tvOS"),
                                ),
                        ).shouldBeRight()
                full.items.shouldHaveSize(2)
                full.totalCount shouldBe 5L
                full.totalPages shouldBe 3

                // Impossible transcodeCause short-circuits cleanly
                val impossible =
                    history.query(HistoryFilter(transcodeCause = "nonexistent_cause")).shouldBeRight()
                impossible.items.shouldHaveSize(0)
                impossible.totalCount shouldBe 0L

                val badParam =
                    service
                        .queryHistory(
                            principal = adminPrincipal,
                            params = HistoryQueryParams(includeTotalRaw = "maybe"),
                        ).shouldBeLeft()
                badParam.shouldBeInstanceOf<MiruError.ValidationError>()
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("TokenCrypto ThreadLocal, PrincipalCache miss coalescing, and async activity touch work reliably") {
            val (dir, handle) = openTempDb()
            val touchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                // Verify ThreadLocal HMAC handles switching secrets cleanly
                val signedA = TokenCrypto.signSessionToken("tok-1", "secret-alpha-012345678901234567890123456789")
                val signedB = TokenCrypto.signSessionToken("tok-1", "secret-bravo-012345678901234567890123456789")
                TokenCrypto.verifySignedSessionToken(signedA, "secret-alpha-012345678901234567890123456789") shouldBe "tok-1"
                TokenCrypto.verifySignedSessionToken(signedB, "secret-bravo-012345678901234567890123456789") shouldBe "tok-1"
                TokenCrypto.verifySignedSessionToken(signedA, "secret-bravo-012345678901234567890123456789").shouldBeNull()

                val accounts = ExposedAuthAccountRepository(handle)
                val rawSessions = ExposedAuthSessionRepository(handle)
                val apiKeys = ExposedApiKeyRepository(handle)
                val users = ExposedUserRepository(handle)
                val rawPrefs = ExposedUserPreferencesRepository(handle)
                val cachingPrefs = CachingUserPreferencesRepository(rawPrefs)
                val cachingLinks = CachingAuthAccountLinksRepository(accounts)

                val contextReads = AtomicInteger(0)
                val lookupEntered = CompletableDeferred<Unit>()
                val lookupGate = CompletableDeferred<Unit>()
                val gatedSessions =
                    object : app.hononeko.miru.persistence.repository.AuthSessionRepository by rawSessions {
                        override suspend fun findSessionAuthContextByTokenHash(tokenHash: String) =
                            run {
                                if (contextReads.incrementAndGet() == 1) {
                                    lookupEntered.complete(Unit)
                                    lookupGate.await()
                                }
                                rawSessions.findSessionAuthContextByTokenHash(tokenHash)
                            }
                    }

                val nowMs = AtomicLong(1_000_000L)
                val authService =
                    AuthService(
                        accountRepository = cachingLinks,
                        sessionRepository = gatedSessions,
                        apiKeyRepository = apiKeys,
                        userRepository = users,
                        passwordHasher = Argon2idPasswordHasher(),
                        authConfig =
                            AuthConfig(
                                mode = AuthMode.LOCAL,
                                sessionSecret = "unit-test-session-secret-0123456789abcdef",
                            ),
                        clock = { nowMs.get() },
                        preferencesRepository = cachingPrefs,
                        lastSeenTouchThresholdMs = 60_000L,
                        principalCacheTtlMs = 120_000L,
                        activityTouchScope = touchScope,
                    )

                val setup = authService.setupInitialAdmin("admin", "StrongPass123!").shouldBeRight()

                // Two concurrent cold-cache cookie auth calls coalesce into 1 DB lookup
                coroutineScope {
                    val c1 = async { authService.authenticateCookie(setup.signedToken) }
                    lookupEntered.await()
                    val c2 = async { authService.authenticateCookie(setup.signedToken) }
                    delay(25)
                    lookupGate.complete(Unit)
                    awaitAll(c1, c2).forEach { it.shouldBeRight().username shouldBe "admin" }
                }
                contextReads.get() shouldBe 1

                // Async activity touch updates DB in background after threshold elapses
                nowMs.set(1_070_000L)
                authService.authenticateCookie(setup.signedToken).shouldBeRight()
                val rawToken =
                    TokenCrypto
                        .verifySignedSessionToken(
                            setup.signedToken,
                            "unit-test-session-secret-0123456789abcdef",
                        ).shouldNotBeNull()
                val tokenHash = TokenCrypto.sha256Hex(rawToken)
                eventually(3.seconds) {
                    rawSessions.findByTokenHash(tokenHash).shouldBeRight()?.lastSeenAtMs shouldBe 1_070_000L
                }

                // CachingUserPreferencesRepository hit + invalidation on upsert
                val prefRecord =
                    UserPreferencesRecord(
                        accountId = setup.principal.accountId,
                        theme = "dark",
                        timeFormat = "24h",
                        dateFormat = "iso",
                        defaultStatsRange = "30d",
                        relativeTimestamps = true,
                        analyticsMetric = "plays",
                        motionPreference = "system",
                        smoothLiveProgress = true,
                        showDashboardHighlights = true,
                        timeZone = "America/New_York",
                        updatedAtMs = 1_000L,
                    )
                cachingPrefs.findByAccountId(setup.principal.accountId).shouldBeRight().shouldBeNull()
                cachingPrefs.upsert(prefRecord).shouldBeRight()
                cachingPrefs.findByAccountId(setup.principal.accountId).shouldBeRight()?.timeZone shouldBe "America/New_York"
                cachingPrefs.invalidateCache()
                cachingPrefs.findByAccountId(setup.principal.accountId).shouldBeRight()?.timeZone shouldBe "America/New_York"

                // CachingAuthAccountLinksRepository hit + invalidation
                cachingLinks.findAllMediaUserLinks().shouldBeRight() shouldBe emptyMap()
                cachingLinks.invalidateCache()
            } finally {
                touchScope.cancel()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("DailyMediaAccumulator is order-independent across DESC and ASC streams") {
            val rows =
                listOf(
                    DailyMediaPlayRow("u-1", "movie", "rk-1", "Old Title", null, null, 100, 1_700_000_000_000L, "srv-1", id = "a"),
                    DailyMediaPlayRow("u-1", "movie", "rk-1", "New Title", null, "/thumb", 200, 1_700_000_000_000L, "srv-1", id = "b"),
                )
            val ascAcc = DailyMediaAccumulator({ it }, ZoneId.of("UTC"))
            rows.forEach { ascAcc.record(it) }
            val descAcc = DailyMediaAccumulator({ it }, ZoneId.of("UTC"))
            rows.reversed().forEach { descAcc.record(it) }

            val ascStats =
                app.hononeko.miru.analytics.service.buildDailyPlayStatsFromRollup(
                    dailyBuckets = ascAcc.toDailyUserRollupBuckets(includePerDayUsers = true),
                    usersById = emptyMap(),
                    metric = app.hononeko.miru.analytics.service.AnalyticsMetric.PLAYS,
                    dailyMedia = ascAcc,
                )
            val descStats =
                app.hononeko.miru.analytics.service.buildDailyPlayStatsFromRollup(
                    dailyBuckets = descAcc.toDailyUserRollupBuckets(includePerDayUsers = true),
                    usersById = emptyMap(),
                    metric = app.hononeko.miru.analytics.service.AnalyticsMetric.PLAYS,
                    dailyMedia = descAcc,
                )
            descStats shouldContainExactly ascStats
            descStats.single().media.single().title shouldBe "New Title"
        }

        test("MediaSectionAccessChecker caches user library access and invalidates cleanly") {
            val (dir, handle) = openTempDb()
            try {
                val servers = ExposedMediaServerRepository(handle)
                val libraries = ExposedLibraryRepository(handle)
                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            serverType = "plex",
                            name = "Plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                libraries
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 1,
                            lastSyncedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val users = ExposedUserRepository(handle)
                users
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "ext-1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                libraries
                    .replaceUserLibraryAccess(
                        "srv-1",
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-1",
                                externalUserId = "ext-1",
                                allLibraries = false,
                                sectionKeys = setOf("1"),
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    ).shouldBeRight()

                val accessReads = AtomicInteger(0)
                val countingLibs =
                    object : app.hononeko.miru.persistence.repository.LibraryRepository by libraries {
                        override suspend fun findAccessibleLibrariesForMediaUsers(mediaUserIds: Set<String>) =
                            libraries.findAccessibleLibrariesForMediaUsers(mediaUserIds).also { accessReads.incrementAndGet() }
                    }
                val adapter = mockk<MediaServerAdapter>()
                coEvery { adapter.fetchMediaSectionKey("rk-9") } returns "1".right()
                val checker = MediaSectionAccessChecker(countingLibs, ServerAdapterResolver.single(adapter, "srv-1"))
                val userPrincipal =
                    MiruPrincipal(
                        accountId = "acc-u",
                        username = "alice",
                        email = null,
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-1"),
                        authSource = AuthSource.SESSION_COOKIE,
                    )

                checker.requireAccessForRatingKey(userPrincipal, "rk-9", "srv-1").shouldBeRight()
                checker.requireAccessForRatingKey(userPrincipal, "rk-9", "srv-1").shouldBeRight()
                accessReads.get() shouldBe 1

                checker.invalidateCache()
                checker.requireAccessForRatingKey(userPrincipal, "rk-9", "srv-1").shouldBeRight()
                accessReads.get() shouldBe 2
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("SQLite V44 media_items_cache indexes, COUNT(*) covering index, and optimizeQueryPlanner work end-to-end") {
            val dir = Files.createTempDirectory("miru-v44-plans-")
            try {
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
                try {
                    val servers = ExposedMediaServerRepository(handle)
                    val users = ExposedUserRepository(handle)
                    val history = ExposedPlaybackHistoryRepository(handle)
                    val libraries = ExposedLibraryRepository(handle)
                    servers
                        .upsert(
                            MediaServerRecord(
                                id = "srv-1",
                                serverType = "plex",
                                name = "Plex",
                                machineId = "mach-1",
                                baseUrl = "http://plex.local:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    users
                        .upsert(
                            UserRecord(
                                id = "u-1",
                                serverId = "srv-1",
                                externalUserId = "1",
                                username = "alice",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    libraries
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = "srv-1",
                                sectionKey = "1",
                                title = "Shows",
                                sectionType = "show",
                                itemCount = 2,
                                lastSyncedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    libraries
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "srv-1",
                                    ratingKey = "ep-1",
                                    sectionKey = "1",
                                    mediaType = "episode",
                                    title = "Pilot",
                                    grandparentTitle = "Severance",
                                    grandparentRatingKey = "show-1",
                                    thumbPath = "/thumb/show-1",
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                                MediaItemCacheRecord(
                                    serverId = "srv-1",
                                    ratingKey = "mov-1",
                                    sectionKey = "1",
                                    mediaType = "movie",
                                    title = "Arrival",
                                    year = 2016,
                                    thumbPath = "/thumb/mov-1",
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                        ).shouldBeRight()
                    history
                        .insert(
                            PlaybackHistoryRecord(
                                id = "h-plan-1",
                                serverId = "srv-1",
                                userId = "u-1",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "mov-1",
                                        mediaType = "movie",
                                        title = "Arrival",
                                        durationMs = 6_000_000L,
                                    ),
                                viewOffsetMs = 6_000_000L,
                                watchedDurationSec = 600,
                                pausedDurationSec = 0,
                                completionPercent = 100.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome", playerProduct = "Plex Web"),
                                startedAtMs = 1_760_000_000_000L,
                                stoppedAtMs = 1_760_000_600_000L,
                            ),
                        ).shouldBeRight()

                    handle.optimizeQueryPlanner().shouldBeRight()

                    fun explainPlan(sql: String): String =
                        handle.readDataSource.connection.use { conn ->
                            conn.createStatement().use { stmt ->
                                stmt.executeQuery("EXPLAIN QUERY PLAN $sql").use { rs ->
                                    buildList {
                                        while (rs.next()) add(rs.getString(4))
                                    }.joinToString(" | ")
                                }
                            }
                        }

                    explainPlan(
                        "SELECT server_id, grandparent_rating_key, thumb_path FROM media_items_cache " +
                            "WHERE grandparent_rating_key IS NOT NULL AND grandparent_rating_key IN ('show-1')",
                    ).contains("idx_media_items_cache_grandparent_key") shouldBe true

                    explainPlan(
                        "SELECT server_id, grandparent_rating_key, LOWER(TRIM(grandparent_title)) FROM media_items_cache " +
                            "WHERE LOWER(media_type) = 'episode' AND grandparent_rating_key IS NOT NULL " +
                            "AND grandparent_title IS NOT NULL AND LOWER(TRIM(grandparent_title)) IN ('severance')",
                    ).contains("idx_media_items_cache_episode_gp_title") shouldBe true

                    explainPlan(
                        "SELECT server_id, rating_key, title FROM media_items_cache " +
                            "WHERE LOWER(media_type) = 'movie' AND LOWER(TRIM(title)) IN ('arrival')",
                    ).contains("idx_media_items_cache_movie_title") shouldBe true

                    explainPlan(
                        "SELECT (stopped_at_ms / 3600000), COUNT(*), SUM(CAST(watched_duration_sec AS BIGINT)) " +
                            "FROM playback_history WHERE stopped_at_ms >= 1760000000000 GROUP BY 1",
                    ).contains("COVERING INDEX") shouldBe true

                    val stat1Count =
                        handle.readDataSource.connection.use { conn ->
                            conn.createStatement().use { stmt ->
                                stmt.executeQuery("SELECT COUNT(*) FROM sqlite_stat1").use { rs ->
                                    if (rs.next()) rs.getInt(1) else 0
                                }
                            }
                        }
                    (stat1Count > 0) shouldBe true
                } finally {
                    handle.close()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("StatsOverviewService batches live target resolution into one pass per request and runs overview in one read transaction") {
            val dir = Files.createTempDirectory("miru-overview-batch-")
            try {
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
                try {
                    val servers = ExposedMediaServerRepository(handle)
                    val users = ExposedUserRepository(handle)
                    val history = ExposedPlaybackHistoryRepository(handle)
                    val libraries = ExposedLibraryRepository(handle)
                    val nowMs = 1_760_500_000_000L
                    servers
                        .upsert(
                            MediaServerRecord(
                                id = "srv-1",
                                serverType = "plex",
                                name = "Plex",
                                machineId = "mach-1",
                                baseUrl = "http://plex.local:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    users
                        .upsert(
                            UserRecord(
                                id = "u-1",
                                serverId = "srv-1",
                                externalUserId = "1",
                                username = "alice",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    libraries
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = "srv-1",
                                sectionKey = "1",
                                title = "Library",
                                sectionType = "movie",
                                itemCount = 2,
                                lastSyncedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    libraries
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "srv-1",
                                    ratingKey = "ep-live-1",
                                    sectionKey = "1",
                                    mediaType = "episode",
                                    title = "Pilot",
                                    grandparentTitle = "It\u2019s Always Sunny in Philadelphia",
                                    grandparentRatingKey = "show-live-1",
                                    thumbPath = "/thumb/show-live-1",
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                                MediaItemCacheRecord(
                                    serverId = "srv-1",
                                    ratingKey = "mov-live-1",
                                    sectionKey = "1",
                                    mediaType = "movie",
                                    title = "Am\u00e9lie",
                                    year = 2001,
                                    thumbPath = "/thumb/mov-live-1",
                                    addedAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                        ).shouldBeRight()

                    // Non-ASCII titles (curly apostrophe & accent) also exercise the early-exit JDBC metadata fallback
                    history
                        .insert(
                            PlaybackHistoryRecord(
                                id = "h-ep-old",
                                serverId = "srv-1",
                                userId = "u-1",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "ep-old-1",
                                        mediaType = "episode",
                                        title = "Ep 1",
                                        grandparentTitle = "It\u2019s Always Sunny in Philadelphia",
                                        thumbPath = "/thumb/ep-old-1",
                                        durationMs = 1_800_000L,
                                    ),
                                viewOffsetMs = 1_800_000L,
                                watchedDurationSec = 1_500,
                                pausedDurationSec = 0,
                                completionPercent = 95.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome", playerProduct = "Plex Web"),
                                startedAtMs = nowMs - 86_400_000L * 2,
                                stoppedAtMs = nowMs - 86_400_000L * 2 + 1_500_000L,
                            ),
                        ).shouldBeRight()
                    history
                        .insert(
                            PlaybackHistoryRecord(
                                id = "h-ep-new",
                                serverId = "srv-1",
                                userId = "u-1",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "ep-new-2",
                                        mediaType = "episode",
                                        title = "Ep 2",
                                        grandparentTitle = "It\u2019s Always Sunny in Philadelphia",
                                        thumbPath = null,
                                        durationMs = 1_800_000L,
                                    ),
                                viewOffsetMs = 1_800_000L,
                                watchedDurationSec = 1_500,
                                pausedDurationSec = 0,
                                completionPercent = 95.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome", playerProduct = "Plex Web"),
                                startedAtMs = nowMs - 3_600_000L,
                                stoppedAtMs = nowMs - 1_800_000L,
                            ),
                        ).shouldBeRight()
                    history
                        .insert(
                            PlaybackHistoryRecord(
                                id = "h-mov-1",
                                serverId = "srv-1",
                                userId = "u-1",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "mov-old-1",
                                        mediaType = "movie",
                                        title = "Am\u00e9lie",
                                        year = 2001,
                                        thumbPath = "/thumb/mov-old-1",
                                        durationMs = 7_200_000L,
                                    ),
                                viewOffsetMs = 7_200_000L,
                                watchedDurationSec = 7_000,
                                pausedDurationSec = 0,
                                completionPercent = 97.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome", playerProduct = "Plex Web"),
                                startedAtMs = nowMs - 7_200_000L,
                                stoppedAtMs = nowMs - 600_000L,
                            ),
                        ).shouldBeRight()

                    val showTargetCalls = AtomicInteger(0)
                    val movieTargetCalls = AtomicInteger(0)
                    val readTxCalls = AtomicInteger(0)
                    val countingLibs =
                        object : app.hononeko.miru.persistence.repository.LibraryRepository by libraries {
                            override suspend fun resolveLiveShowTargets(
                                lookups: Collection<ShowTargetLookup>,
                                scopeServerId: String?,
                            ) = libraries.resolveLiveShowTargets(lookups, scopeServerId).also { showTargetCalls.incrementAndGet() }

                            override suspend fun resolveLiveMovieTargets(
                                lookups: Collection<MovieTargetLookup>,
                                scopeServerId: String?,
                            ) = libraries.resolveLiveMovieTargets(lookups, scopeServerId).also { movieTargetCalls.incrementAndGet() }
                        }
                    val baseRunner = ExposedTransactionRunner(handle)
                    val countingRunner =
                        object : DatabaseTransactionRunner by baseRunner {
                            override suspend fun <T> withReadTransaction(
                                operation: String,
                                block: suspend arrow.core.raise.Raise<MiruError>.() -> T,
                            ): arrow.core.Either<MiruError, T> {
                                if (operation == "stats_overview") readTxCalls.incrementAndGet()
                                return baseRunner.withReadTransaction(operation, block)
                            }
                        }

                    val service =
                        StatsOverviewService(
                            analyticsQueryRepository = history,
                            userRepository = users,
                            clock = { nowMs },
                            libraryRepository = countingLibs,
                            transactionRunner = countingRunner,
                        )
                    val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

                    val overview = service.getOverviewStats(admin, rangeRaw = "30d", metricRaw = "plays").shouldBeRight()
                    readTxCalls.get() shouldBe 1
                    showTargetCalls.get() shouldBe 1
                    movieTargetCalls.get() shouldBe 1
                    overview.topShows.single().title shouldBe "It\u2019s Always Sunny in Philadelphia"
                    overview.topShows.single().ratingKey shouldBe "show-live-1"
                    overview.topMovies.single().title shouldBe "Am\u00e9lie"
                    overview.topMovies.single().ratingKey shouldBe "mov-live-1"

                    // Verify non-ASCII fallback also fills missing thumb (and uses thumb's ratingKey) from older play
                    val topRaw =
                        history
                            .aggregateTopMediaStats(
                                fromMs = nowMs - 86_400_000L * 30,
                                metric = TopMediaSortMetric.PLAYS,
                            ).shouldBeRight()
                    topRaw.topShows.single().ratingKey shouldBe "ep-old-1"
                    topRaw.topShows.single().thumbPath shouldBe "/thumb/ep-old-1"
                    topRaw.topMovies.single().ratingKey shouldBe "mov-old-1"
                    topRaw.topMovies.single().thumbPath shouldBe "/thumb/mov-old-1"
                } finally {
                    handle.close()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("star-schema analytics and filter queries use SQLite covering and partial dimension indexes") {
            val (dir, handle) = openTempDb()
            try {
                try {
                    val servers = ExposedMediaServerRepository(handle)
                    val users = ExposedUserRepository(handle)
                    val history = ExposedPlaybackHistoryRepository(handle)
                    val nowMs = 1_750_000_000_000L

                    servers
                        .upsert(
                            MediaServerRecord(
                                id = "srv-1",
                                name = "Plex",
                                serverType = "PLEX",
                                machineId = "mach-1",
                                baseUrl = "http://plex.local:32400",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()
                    users
                        .upsert(
                            UserRecord(
                                id = "u-1",
                                serverId = "srv-1",
                                externalUserId = "ext-1",
                                username = "alice",
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()

                    val batch =
                        (1..50).map { i ->
                            PlaybackHistoryRecord(
                                id = "dim-plan-$i",
                                serverId = "srv-1",
                                userId = "u-1",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "rk-$i",
                                        mediaType = "movie",
                                        title = "Movie $i",
                                        durationMs = 3_600_000L,
                                    ),
                                viewOffsetMs = 3_600_000L,
                                watchedDurationSec = 1_800,
                                completionPercent = 100.0,
                                isWatched = true,
                                streamTech =
                                    StreamTechRecord(
                                        streamDecision = if (i % 4 == 0) "transcode" else "direct_play",
                                        videoDecision = if (i % 4 == 0) "transcode" else "direct_play",
                                        hwTranscode = i % 4 == 0,
                                        videoCodec = "hevc",
                                        transcodeVideoCodec = if (i % 4 == 0) "h264" else null,
                                    ),
                                player =
                                    PlayerRecord(
                                        playerName = "Player ${i % 3}",
                                        playerPlatform = if (i % 2 == 0) "tvOS" else "Chrome",
                                        playerProduct = if (i % 2 == 0) "Plex for Apple TV" else "Plex Web",
                                    ),
                                startedAtMs = nowMs - i * 10_000L,
                                stoppedAtMs = nowMs - i * 10_000L + 1_800L,
                            )
                        }
                    history.insertBatchIfAbsentByImportKey(batch).shouldBeRight() shouldBe 50
                    handle.optimizeQueryPlanner().shouldBeRight()

                    fun explain(sql: String): String =
                        handle.dataSource.connection.use { conn ->
                            conn.createStatement().use { stmt ->
                                stmt.executeQuery("EXPLAIN QUERY PLAN $sql").use { rs ->
                                    buildList {
                                        while (rs.next()) add(rs.getString("detail"))
                                    }.joinToString("\n")
                                }
                            }
                        }

                    explain(
                        "SELECT id FROM playback_history WHERE device_dim_id IS NULL OR stream_profile_dim_id IS NULL LIMIT 1",
                    ) shouldContain "idx_playback_history_missing_dims"

                    explain(
                        "SELECT device_dim_id, stream_profile_dim_id, COUNT(*), SUM(CAST(watched_duration_sec AS BIGINT)) " +
                            "FROM playback_history " +
                            "WHERE stopped_at_ms >= 0 AND device_dim_id IS NOT NULL AND stream_profile_dim_id IS NOT NULL " +
                            "GROUP BY device_dim_id, stream_profile_dim_id",
                    ) shouldContain "COVERING INDEX idx_playback_history_stopped_dims"

                    explain(
                        "SELECT id FROM playback_history WHERE device_dim_id IS NOT NULL AND device_dim_id IN (1) " +
                            "ORDER BY stopped_at_ms DESC LIMIT 20",
                    ) shouldContain "idx_playback_history_device_stopped"

                    explain(
                        "SELECT id FROM playback_history WHERE stream_profile_dim_id IS NOT NULL AND stream_profile_dim_id IN (1) " +
                            "ORDER BY stopped_at_ms DESC LIMIT 20",
                    ) shouldContain "idx_playback_history_profile_stopped"

                    explain(
                        "SELECT id FROM playback_history WHERE media_dim_id IS NULL LIMIT 1",
                    ) shouldContain "idx_playback_history_missing_media_dim"

                    explain(
                        "SELECT id FROM playback_history WHERE media_dim_id IS NOT NULL AND media_dim_id IN (1) " +
                            "ORDER BY stopped_at_ms DESC LIMIT 20",
                    ) shouldContain "idx_playback_history_media_stopped"

                    explain(
                        "SELECT id FROM history_media_dim WHERE server_id = 'srv-1' AND rating_key = 'rk-1'",
                    ) shouldContain "idx_history_media_dim_server_rating"

                    explain(
                        "SELECT id FROM history_media_dim " +
                            "WHERE media_type = 'episode' AND grandparent_title IS NOT NULL AND LOWER(grandparent_title) = 'show 1'",
                    ) shouldContain "idx_history_media_dim_type_grandparent"

                    explain(
                        "SELECT id, thumb_path FROM history_media_dim " +
                            "WHERE LOWER(media_type) = 'episode' " +
                            "AND LOWER(COALESCE(NULLIF(TRIM(grandparent_title), ''), TRIM(title))) = 'show 1'",
                    ) shouldContain "idx_history_media_dim_episode_show_key"

                    explain(
                        "SELECT id, thumb_path FROM history_media_dim " +
                            "WHERE LOWER(media_type) = 'movie' AND LOWER(TRIM(title)) = 'movie 1' AND COALESCE(year, 0) = 2020",
                    ) shouldContain "idx_history_media_dim_movie_key"
                } finally {
                    handle.close()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
