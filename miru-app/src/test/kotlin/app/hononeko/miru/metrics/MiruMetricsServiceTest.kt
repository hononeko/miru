package app.hononeko.miru.metrics

import app.hononeko.miru.MiruJson
import app.hononeko.miru.createMetricsRuntime
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerWebsocketReconnectEvent
import app.hononeko.miru.adapter.runtime.ServerWebsocketStateEvent
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscodeFailureReason
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.event.StopReason
import app.hononeko.miru.webhook.inbound.InboundTriggerOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookRequestOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import kotlin.time.Duration.Companion.seconds
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.yield
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files

class MiruMetricsServiceTest :
    FunSpec({
        fun sessionRecord(
            sessionKey: String = "s-1",
            ratingKey: String = "rk-1",
            title: String = "Secret Movie Title",
            mediaType: String = "movie",
            decision: String = "direct_play",
            hwTranscode: Boolean = false,
            location: String = "lan",
            bandwidthKbps: Int? = 8_000,
            ipAddress: String? = "192.168.1.50",
        ): ActiveSessionRecord =
            ActiveSessionRecord(
                serverId = "srv-1",
                sessionKey = sessionKey,
                sessionId = "plex-$sessionKey",
                userId = "user-1",
                media =
                    MediaMetadataRecord(
                        ratingKey = ratingKey,
                        mediaType = mediaType,
                        title = title,
                        durationMs = 7_200_000L,
                    ),
                viewOffsetMs = 120_000L,
                state = "playing",
                streamTech =
                    StreamTechRecord(
                        streamDecision = decision,
                        hwTranscode = hwTranscode,
                        bandwidthKbps = bandwidthKbps,
                    ),
                player =
                    PlayerRecord(
                        playerName = "Apple TV",
                        ipAddress = ipAddress,
                        location = location,
                    ),
                startedAtMs = 1_000L,
                lastSeenAtMs = 2_000L,
            )

        fun historyFrom(session: ActiveSessionRecord): PlaybackHistoryRecord =
            PlaybackHistoryRecord(
                id = "hist-${session.sessionKey}",
                serverId = session.serverId,
                userId = session.userId,
                media = session.media,
                viewOffsetMs = session.viewOffsetMs,
                watchedDurationSec = 300,
                completionPercent = 90.0,
                isWatched = true,
                streamTech = session.streamTech,
                player = session.player,
                startedAtMs = session.startedAtMs,
                stoppedAtMs = 301_000L,
            )

        suspend fun awaitCondition(
            attempts: Int = 50,
            predicate: () -> Boolean,
        ) {
            repeat(attempts) {
                if (predicate()) return
                kotlinx.coroutines.delay(20L)
            }
            predicate() shouldBe true
        }

        test("updates active streams, bandwidth, completed plays, and avoids high-cardinality labels") {
            val sessionEvents = MutableSharedFlow<SessionEvent>(extraBufferCapacity = 16)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service =
                MiruMetricsService(
                    sessionEvents = sessionEvents,
                    activeSessionsProvider = { emptyList() },
                    serverNameByIdProvider = { id -> if (id == "srv-1") "Home Plex" else null },
                    activeWebsocketServerLabelProvider = { "Home Plex" },
                    scope = scope,
                )

            try {
                service.start()
                awaitCondition { "miru_websocket_connected" in service.scrape() && sessionEvents.subscriptionCount.value > 0 }

                val movie1 = sessionRecord(sessionKey = "s-1", ratingKey = "rk-1", title = "Dune: Part Two", ipAddress = "10.0.0.99")
                val movie2 = sessionRecord(sessionKey = "s-2", ratingKey = "rk-2", title = "Interstellar")
                val episodeTranscode =
                    sessionRecord(
                        sessionKey = "s-3",
                        ratingKey = "rk-3",
                        title = "Episode Secret",
                        mediaType = "episode",
                        decision = "transcode",
                        hwTranscode = true,
                        location = "wan",
                        bandwidthKbps = 12_500,
                    )

                sessionEvents.emit(SessionEvent.SessionStarted("srv-1", movie1.key, 1_000L, movie1))
                sessionEvents.emit(SessionEvent.SessionStarted("srv-1", movie2.key, 1_000L, movie2))
                sessionEvents.emit(SessionEvent.SessionStarted("srv-1", episodeTranscode.key, 1_000L, episodeTranscode))

                awaitCondition {
                    val out = service.scrape()
                    out.contains("""decision="direct_play"""") &&
                        out.contains("""decision="transcode"""") &&
                        out.contains("""miru_active_bandwidth_kbps{location="wan",server="Home Plex"} 12500.0""")
                }

                val activeOutput = service.scrape()
                activeOutput shouldContain
                    """miru_active_streams{decision="direct_play",hw_transcode="false",location="lan",media_type="movie",server="Home Plex"} 2.0"""
                activeOutput shouldContain
                    """miru_active_streams{decision="transcode",hw_transcode="true",location="wan",media_type="episode",server="Home Plex"} 1.0"""
                activeOutput shouldContain """miru_active_bandwidth_kbps{location="lan",server="Home Plex"} 16000.0"""
                activeOutput shouldContain """miru_active_bandwidth_kbps{location="wan",server="Home Plex"} 12500.0"""
                activeOutput shouldNotContain "Dune: Part Two"
                activeOutput shouldNotContain "10.0.0.99"
                activeOutput shouldNotContain "rk-1"
                activeOutput shouldNotContain "s-1"

                // Update transcode episode to direct_stream without HW transcode; old transcode series must disappear
                val episodeUpdated =
                    episodeTranscode.copy(
                        streamTech = StreamTechRecord(streamDecision = "direct_stream", hwTranscode = false, bandwidthKbps = 4_000),
                    )
                sessionEvents.emit(
                    SessionEvent.SessionUpdated(
                        serverId = "srv-1",
                        key = episodeUpdated.key,
                        timestampMs = 2_000L,
                        session = episodeUpdated,
                        previousState = "playing",
                        previousStreamDecision = "transcode",
                        streamDecisionChanged = true,
                    ),
                )

                awaitCondition {
                    val out = service.scrape()
                    out.contains("""decision="direct_stream"""") &&
                        !out.contains("""decision="transcode"""") &&
                        out.contains("""miru_active_bandwidth_kbps{location="wan",server="Home Plex"} 4000.0""")
                }
                val updatedOutput = service.scrape()
                updatedOutput shouldContain
                    """miru_active_streams{decision="direct_stream",hw_transcode="false",location="wan",media_type="episode",server="Home Plex"} 1.0"""
                updatedOutput shouldContain """miru_active_bandwidth_kbps{location="wan",server="Home Plex"} 4000.0"""

                // Stop movie1 too short (historyRecord == null): should NOT increment plays_completed
                sessionEvents.emit(
                    SessionEvent.SessionStopped(
                        serverId = "srv-1",
                        key = movie1.key,
                        timestampMs = 3_000L,
                        session = movie1,
                        historyRecord = null,
                        mergedIntoHistory = false,
                        reason = StopReason.EXPLICIT_STOP,
                    ),
                )
                // Stop movie2 merged into existing history: should NOT double-count
                sessionEvents.emit(
                    SessionEvent.SessionStopped(
                        serverId = "srv-1",
                        key = movie2.key,
                        timestampMs = 4_000L,
                        session = movie2,
                        historyRecord = historyFrom(movie2),
                        mergedIntoHistory = true,
                        reason = StopReason.EXPLICIT_STOP,
                    ),
                )
                // Stop episodeUpdated with fresh persisted play: SHOULD increment plays_completed by 1
                sessionEvents.emit(
                    SessionEvent.SessionStopped(
                        serverId = "srv-1",
                        key = episodeUpdated.key,
                        timestampMs = 5_000L,
                        session = episodeUpdated,
                        historyRecord = historyFrom(episodeUpdated),
                        mergedIntoHistory = false,
                        reason = StopReason.EXPLICIT_STOP,
                    ),
                )

                awaitCondition {
                    val out = service.scrape()
                    !out.contains("miru_active_streams{") && out.contains("miru_plays_completed_total")
                }

                val stoppedOutput = service.scrape()
                stoppedOutput shouldNotContain "miru_active_streams{"
                stoppedOutput shouldNotContain "miru_active_bandwidth_kbps{"
                stoppedOutput shouldContain
                    """miru_plays_completed_total{decision="direct_stream",media_type="episode",server="Home Plex"} 1.0"""
            } finally {
                service.stop()
                service.close()
                scope.cancel()
            }
        }

        test("populates and refreshes library gauges, websocket state, and reconnect counter") {
            val sections =
                mutableListOf(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "1",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 420,
                        totalSizeBytes = 2_000_000_000L,
                        updatedAtMs = 1_000L,
                    ),
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "2",
                        title = "TV Shows",
                        sectionType = "show",
                        itemCount = 65,
                        totalSizeBytes = 5_000_000_000L,
                        updatedAtMs = 1_000L,
                    ),
                )
            val syncEvents = MutableSharedFlow<LibrarySyncSummary>(extraBufferCapacity = 8)
            val wsConnected = MutableStateFlow(false)
            val wsReconnected = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

            val service =
                MiruMetricsService(
                    librarySectionsProvider = { sections.toList().right() },
                    librarySyncEvents = syncEvents,
                    websocketConnected = wsConnected,
                    websocketReconnected = wsReconnected,
                    serverNameByIdProvider = { "Home Plex" },
                    activeWebsocketServerLabelProvider = { "Home Plex" },
                    scope = scope,
                )

            try {
                service.start()
                awaitCondition {
                    val out = service.scrape()
                    out.contains("""library="Movies"""") &&
                        out.contains("""miru_websocket_connected{server="Home Plex"} 0.0""") &&
                        syncEvents.subscriptionCount.value > 0 &&
                        wsReconnected.subscriptionCount.value > 0
                }

                val initial = service.scrape()
                initial shouldContain """miru_library_items{library="Movies",media_type="movie",server="Home Plex"} 420.0"""
                initial shouldContain """miru_library_size_bytes{library="Movies",media_type="movie",server="Home Plex"} 2.0E9"""
                initial shouldContain """miru_library_items{library="TV Shows",media_type="show",server="Home Plex"} 65.0"""

                wsConnected.value = true
                wsReconnected.emit(Unit)
                wsReconnected.emit(Unit)

                sections[0] = sections[0].copy(itemCount = 425, totalSizeBytes = 2_500_000_000L)
                syncEvents.emit(
                    LibrarySyncSummary(
                        mode = LibrarySyncMode.DEEP,
                        syncedSections = 2,
                        totalItemsSynced = 10,
                        snapshotsCreated = 2,
                        prunedItems = 0,
                        syncedAtMs = 2_000L,
                    ),
                )

                awaitCondition {
                    val out = service.scrape()
                    out.contains("425.0") &&
                        out.contains("""miru_websocket_connected{server="Home Plex"} 1.0""") &&
                        out.contains("""miru_websocket_reconnects_total{server="Home Plex"} 2.0""")
                }

                wsConnected.value = false
                awaitCondition {
                    service.scrape().contains("""miru_websocket_connected{server="Home Plex"} 0.0""")
                }
            } finally {
                service.stop()
                service.close()
                scope.cancel()
            }
        }

        test("normalizes unknown labels, deduplicates matching library series, and handles empty or error responses") {
            MetricTagNormalizer.normalizeDecision("DIRECT_STREAM") shouldBe "direct_stream"
            MetricTagNormalizer.normalizeDecision("weird_decision") shouldBe "unknown"
            MetricTagNormalizer.normalizeDecision(null) shouldBe "unknown"

            MetricTagNormalizer.normalizeLocation("WAN") shouldBe "wan"
            MetricTagNormalizer.normalizeLocation("satellite") shouldBe "unknown"

            MetricTagNormalizer.normalizeMediaType("LIVE_TV") shouldBe "live_tv"
            MetricTagNormalizer.normalizeMediaType("audiobook") shouldBe "unknown"

            MetricTagNormalizer.normalizeSectionType("ARTIST") shouldBe "artist"
            MetricTagNormalizer.normalizeSectionType("comics") shouldBe "other"

            MetricTagNormalizer.normalizeLibraryLabel("  Anime  ", "9") shouldBe "Anime"
            MetricTagNormalizer.normalizeLibraryLabel("   ", "9") shouldBe "9"
            MetricTagNormalizer.normalizeLibraryLabel("", "") shouldBe "unknown"

            var shouldFailLibrary = true
            val duplicateSections =
                listOf(
                    LibrarySectionRecord("srv-x", "1", "Movies", "movie", itemCount = 10, totalSizeBytes = 100L, updatedAtMs = 1L),
                    LibrarySectionRecord("srv-x", "2", "Movies", "movie", itemCount = 5, totalSizeBytes = 50L, updatedAtMs = 1L),
                )
            val service =
                MiruMetricsService(
                    activeSessionsProvider = {
                        listOf(
                            ActiveSessionRecord(
                                serverId = "srv-x",
                                sessionKey = "k-1",
                                userId = "u-1",
                                media = MediaMetadataRecord("r-1", "custom_type", "Title", durationMs = 1000L),
                                viewOffsetMs = 0L,
                                state = "playing",
                                streamTech = StreamTechRecord("custom_dec", bandwidthKbps = null),
                                player = PlayerRecord(location = "vpn"),
                                startedAtMs = 1L,
                                lastSeenAtMs = 2L,
                            ),
                        )
                    },
                    librarySectionsProvider = {
                        if (shouldFailLibrary) {
                            MiruError.PersistenceError("read", "db busy").left()
                        } else {
                            duplicateSections.right()
                        }
                    },
                )

            try {
                service.refreshActiveSessions()
                service.refreshLibraryStats() // should not throw on Left
                val out1 = service.scrape()
                out1 shouldContain
                    """miru_active_streams{decision="unknown",hw_transcode="false",location="unknown",media_type="unknown",server="srv-x"} 1.0"""
                out1 shouldContain """miru_active_bandwidth_kbps{location="unknown",server="srv-x"} 0.0"""

                shouldFailLibrary = false
                service.refreshLibraryStats()
                val out2 = service.scrape()
                out2 shouldContain """miru_library_items{library="Movies",media_type="movie",server="srv-x"} 15.0"""
                out2 shouldContain """miru_library_size_bytes{library="Movies",media_type="movie",server="srv-x"} 150.0"""
            } finally {
                service.close()
            }
        }

        test("LibraryStatsCollector sync emits syncEvents that refresh MiruMetricsService from SQLite") {
            val dir = Files.createTempDirectory("miru-metrics-lib-sync-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("lib.db").toString())).shouldBeRight()
            val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val metricsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-db",
                            name = "Plex Box",
                            serverType = "plex",
                            machineId = "m-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val repo = ExposedLibraryRepository(handle)
                val stubAdapter =
                    object : MediaServerAdapter, LibraryCatalogCapability {
                        override val serverType: String = "plex"

                        override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
                            ServerIdentity("m-1", "Plex Box", "1.0").right()

                        override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
                            emptyList<ActiveStreamSnapshot>().right()

                        override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
                            emptyList<MediaUserLibraryAccess>().right()

                        override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
                            listOf(LibrarySectionInfo(sectionKey = "1", title = "Films", type = LibrarySectionType.MOVIE)).right()

                        override suspend fun fetchLibraryCount(
                            sectionKey: String,
                            itemType: LibraryItemType?,
                        ): Either<MiruError, Int> = 77.right()

                        override suspend fun fetchLibraryItems(
                            sectionKey: String,
                            start: Int,
                            size: Int,
                            itemType: LibraryItemType?,
                        ): Either<MiruError, LibraryItemsPage> =
                            LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()

                        override fun mediaArtworkPath(
                            ratingKey: String,
                            isBackdrop: Boolean,
                        ): String? = null

                        override suspend fun fetchArtwork(
                            path: String,
                            width: Int?,
                            height: Int?,
                        ): Either<MiruError, ArtworkData> = ArtworkData(byteArrayOf(), "image/jpeg").right()
                    }
                val collector =
                    LibraryStatsCollector(
                        adapter = stubAdapter,
                        serverIdProvider = { "srv-db".right() },
                        libraryRepository = repo,
                        scope = collectorScope,
                    )
                val service =
                    MiruMetricsService(
                        librarySectionsProvider = { repo.findAllSections() },
                        librarySyncEvents = collector.syncEvents,
                        serverNameByIdProvider = { "Plex Box" },
                        scope = metricsScope,
                    )
                service.start()
                yield()

                collector.syncFastCounts().shouldBeRight()
                awaitCondition {
                    service.scrape().contains("""miru_library_items{library="Films",media_type="movie",server="Plex Box"} 77.0""")
                }
                service.stop()
                service.close()
            } finally {
                collectorScope.cancel()
                metricsScope.cancel()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("does not cache transient null server name lookups and later resolves the real server name") {
            var resolvedName: String? = null
            val service =
                MiruMetricsService(
                    serverNameByIdProvider = { id -> if (id == "srv-uuid-1") resolvedName else null },
                )
            try {
                val firstSession = sessionRecord(sessionKey = "s-1", ratingKey = "rk-1").copy(serverId = "srv-uuid-1")
                service.handleSessionEvent(SessionEvent.SessionStarted("srv-uuid-1", firstSession.key, 1_000L, firstSession))
                service.scrape() shouldContain """server="srv-uuid-1""""

                // Now DB/upsert succeeds and returns the friendly name; next event must resolve instead of sticking on UUID
                resolvedName = "Living Room Plex"
                service.handleSessionEvent(
                    SessionEvent.SessionUpdated(
                        serverId = "srv-uuid-1",
                        key = firstSession.key,
                        timestampMs = 2_000L,
                        session = firstSession,
                        previousState = "playing",
                        previousStreamDecision = "direct_play",
                        streamDecisionChanged = false,
                    ),
                )
                val resolvedOut = service.scrape()
                resolvedOut shouldContain """server="Living Room Plex""""
                resolvedOut shouldNotContain """server="srv-uuid-1""""
            } finally {
                service.close()
            }
        }

        test("counts stats cache hits and misses per endpoint") {
            val service = MiruMetricsService()
            try {
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheLookup("overview", hit = false)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheLookup("overview", hit = true)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheLookup("overview", hit = true)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheLookup("heatmap", hit = false)

                val out = service.scrape()
                out shouldContain """miru_stats_cache_hits_total{endpoint="overview"} 2.0"""
                out shouldContain """miru_stats_cache_misses_total{endpoint="overview"} 1.0"""
                out shouldContain """miru_stats_cache_misses_total{endpoint="heatmap"} 1.0"""
                out shouldNotContain """miru_stats_cache_hits_total{endpoint="heatmap"}"""
            } finally {
                service.close()
            }
        }

        test("counts artwork cache lookups and reports live per-tier bytes and entries gauges") {
            val stats =
                mutableMapOf(
                    ArtworkCacheTier.L1 to ArtworkCacheTierStats(bytes = 4_096L, entries = 3),
                    ArtworkCacheTier.L2 to ArtworkCacheTierStats(bytes = 65_536L, entries = 12),
                )
            val service = MiruMetricsService(artworkCacheStatsProvider = { tier -> stats.getValue(tier) })
            try {
                service.telemetry.cacheAndAnalyticsBinder.recordArtworkCacheLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.HIT)
                service.telemetry.cacheAndAnalyticsBinder.recordArtworkCacheLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.MISS)
                service.telemetry.cacheAndAnalyticsBinder.recordArtworkCacheLookup(
                    ArtworkCacheTier.L1,
                    ArtworkCacheLookupResult.NEGATIVE_HIT,
                )
                service.telemetry.cacheAndAnalyticsBinder.recordArtworkCacheLookup(ArtworkCacheTier.L2, ArtworkCacheLookupResult.HIT)
                service.telemetry.cacheAndAnalyticsBinder.recordArtworkCacheLookup(ArtworkCacheTier.L2, ArtworkCacheLookupResult.ERROR)

                val out = service.scrape()
                out shouldContain """miru_artwork_cache_requests_total{result="hit",tier="l1"} 1.0"""
                out shouldContain """miru_artwork_cache_requests_total{result="miss",tier="l1"} 1.0"""
                out shouldContain """miru_artwork_cache_requests_total{result="negative_hit",tier="l1"} 1.0"""
                out shouldContain """miru_artwork_cache_requests_total{result="hit",tier="l2"} 1.0"""
                out shouldContain """miru_artwork_cache_requests_total{result="error",tier="l2"} 1.0"""
                out shouldContain """miru_artwork_cache_bytes{tier="l1"} 4096.0"""
                out shouldContain """miru_artwork_cache_bytes{tier="l2"} 65536.0"""
                out shouldContain """miru_artwork_cache_entries{tier="l1"} 3.0"""
                out shouldContain """miru_artwork_cache_entries{tier="l2"} 12.0"""
            } finally {
                service.close()
            }
        }

        test("classifies video-copy audio-only transcodes as direct_stream and track audio transcodes without hw_transcode") {
            val service = MiruMetricsService(serverNameByIdProvider = { "Home Plex" })
            try {
                val audioOnlyMovie =
                    sessionRecord(
                        sessionKey = "s-audio-movie",
                        ratingKey = "rk-audio-movie",
                        mediaType = "movie",
                        decision = "transcode",
                        hwTranscode = false,
                    ).let {
                        it.copy(
                            streamTech =
                                it.streamTech.copy(
                                    videoDecision = "direct_stream",
                                    audioDecision = "transcode",
                                ),
                        )
                    }
                val audioTrack =
                    sessionRecord(
                        sessionKey = "s-track",
                        ratingKey = "rk-track",
                        mediaType = "track",
                        decision = "transcode",
                        hwTranscode = false,
                    ).let {
                        it.copy(
                            streamTech =
                                it.streamTech.copy(
                                    videoDecision = null,
                                    audioDecision = "transcode",
                                ),
                        )
                    }

                service.handleSessionEvent(SessionEvent.SessionStarted("srv-1", audioOnlyMovie.key, 1_000L, audioOnlyMovie))
                service.handleSessionEvent(SessionEvent.SessionStarted("srv-1", audioTrack.key, 1_000L, audioTrack))

                val activeOut = service.scrape()
                activeOut shouldContain
                    """miru_active_streams{decision="direct_stream",hw_transcode="false",location="lan",media_type="movie",server="Home Plex"} 1.0"""
                activeOut shouldContain
                    """miru_active_streams{decision="transcode",hw_transcode="false",location="lan",media_type="track",server="Home Plex"} 1.0"""

                service.handleSessionEvent(
                    SessionEvent.SessionStopped(
                        serverId = "srv-1",
                        key = audioOnlyMovie.key,
                        session = audioOnlyMovie,
                        reason = StopReason.EXPLICIT_STOP,
                        historyRecord = historyFrom(audioOnlyMovie),
                        mergedIntoHistory = false,
                        timestampMs = 2_000L,
                    ),
                )
                val stoppedOut = service.scrape()
                stoppedOut shouldContain
                    """miru_plays_completed_total{decision="direct_stream",media_type="movie",server="Home Plex"} 1.0"""
            } finally {
                service.close()
            }
        }

        test("Grafana dashboard matches Helm chart in byte parity and references only exposed Miru metrics") {
            val dashboardFile = File("docs/grafana/miru-dashboard.json")
            val chartDashboardFile = File("charts/miru/files/miru-dashboard.json")
            val rawDashboard = dashboardFile.readText()
            chartDashboardFile.readBytes() shouldBe dashboardFile.readBytes()
            val dashboardJson = MiruJson.parseToJsonElement(rawDashboard).jsonObject
            val chartDashboardJson = MiruJson.parseToJsonElement(chartDashboardFile.readText()).jsonObject
            chartDashboardJson shouldBe dashboardJson

            val templatingList = dashboardJson.getValue("templating").jsonObject.getValue("list").jsonArray
            val varsByName = templatingList.associateBy { it.jsonObject.getValue("name").jsonPrimitive.content }
            varsByName.getValue("server").jsonObject.getValue("allValue").jsonPrimitive.content shouldBe ".*"
            varsByName.getValue("gpu_node").jsonObject.getValue("allValue").jsonPrimitive.content shouldBe ".*"

            val histogramTimerBases =
                listOf(
                    MiruMetricNames.METRIC_CORE_WRITE_DURATION_SECONDS,
                    MiruMetricNames.METRIC_DB_WRITE_WAIT_DURATION_SECONDS,
                    MiruMetricNames.METRIC_SESSION_RECONCILE_DURATION_SECONDS,
                    MiruMetricNames.METRIC_ANALYTICS_QUERY_DURATION_SECONDS,
                    MiruMetricNames.METRIC_ROLLUP_MAINTENANCE_DURATION_SECONDS,
                    MiruMetricNames.METRIC_BACKUP_DURATION_SECONDS,
                    MiruMetricNames.METRIC_BACKUP_S3_UPLOAD_DURATION_SECONDS,
                )
            val histogramSeries =
                histogramTimerBases.flatMap { base ->
                    listOf(base, "${base}_bucket", "${base}_sum", "${base}_count", "${base}_max")
                }

            val exposedMetricNames =
                setOf(
                    MiruMetricNames.METRIC_ACTIVE_STREAMS,
                    MiruMetricNames.METRIC_ACTIVE_BANDWIDTH_KBPS,
                    MiruMetricNames.METRIC_LIBRARY_ITEMS,
                    MiruMetricNames.METRIC_LIBRARY_SIZE_BYTES,
                    MiruMetricNames.METRIC_PLAYS_COMPLETED_TOTAL,
                    MiruMetricNames.METRIC_WEBSOCKET_CONNECTED,
                    MiruMetricNames.METRIC_WEBSOCKET_RECONNECTS_TOTAL,
                    MiruMetricNames.METRIC_STATS_CACHE_HITS_TOTAL,
                    MiruMetricNames.METRIC_STATS_CACHE_MISSES_TOTAL,
                    MiruMetricNames.METRIC_STATS_CACHE_STALE_HITS_TOTAL,
                    MiruMetricNames.METRIC_STATS_CACHE_BYTES,
                    MiruMetricNames.METRIC_STATS_CACHE_ENTRIES,
                    MiruMetricNames.METRIC_STATS_CACHE_EVICTIONS_TOTAL,
                    MiruMetricNames.METRIC_STATS_CACHE_INVALIDATIONS_TOTAL,
                    MiruMetricNames.METRIC_DB_BUSY_RETRIES_TOTAL,
                    MiruMetricNames.METRIC_ROLLUP_DRIFT_PENDING,
                    MiruMetricNames.METRIC_ARTWORK_CACHE_REQUESTS_TOTAL,
                    MiruMetricNames.METRIC_ARTWORK_CACHE_BYTES,
                    MiruMetricNames.METRIC_ARTWORK_CACHE_ENTRIES,
                    MiruMetricNames.METRIC_BACKUPS_TOTAL,
                    MiruMetricNames.METRIC_BACKUP_LAST_SUCCESS_TIMESTAMP_SECONDS,
                    MiruMetricNames.METRIC_BACKUP_LAST_SIZE_BYTES,
                    MiruMetricNames.METRIC_BACKUP_STORED_COUNT,
                    MiruMetricNames.METRIC_BACKUP_STORED_BYTES,
                    MiruMetricNames.METRIC_BACKUP_PRUNED_TOTAL,
                    MiruMetricNames.METRIC_BACKUP_S3_UPLOADS_TOTAL,
                    MiruMetricNames.METRIC_BACKUP_S3_PRUNED_TOTAL,
                ) + histogramSeries

            val referencedMiruMetrics =
                Regex("""\bmiru_[a-z0-9_]+\b""")
                    .findAll(rawDashboard)
                    .map { it.value }
                    .toSet()
            referencedMiruMetrics.isNotEmpty() shouldBe true
            referencedMiruMetrics.forEach { metric ->
                metric shouldBeIn exposedMetricNames
            }

            // Verify every new MRU-242 metric referenced by the dashboard is genuinely scraped by MiruMetricsService
            val probe =
                MiruMetricsService(
                    statsCacheBytesProvider = { 4_096L },
                    statsCacheEntriesProvider = { 3 },
                )
            try {
                probe.telemetry.databaseAndJobBinder.recordCoreWriteDuration("session_finalize", 12_000_000L)
                probe.telemetry.databaseAndJobBinder.recordDbWriteWaitDuration("high", 2_000_000L)
                probe.telemetry.databaseAndJobBinder.recordDbBusyRetry()
                probe.telemetry.databaseAndJobBinder.recordSessionReconcileDuration("periodic", 5_000_000L)
                probe.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("overview", "30d", 8_000_000L)
                probe.telemetry.cacheAndAnalyticsBinder.recordStatsCacheStaleHit("overview")
                probe.telemetry.cacheAndAnalyticsBinder.recordStatsCacheEviction(StatsCacheEvictionReason.CAPACITY)
                probe.telemetry.cacheAndAnalyticsBinder.recordStatsCacheInvalidation(StatsCacheInvalidationScope.PLAYBACK)
                probe.telemetry.databaseAndJobBinder.setRollupDriftPending(false)
                probe.telemetry.databaseAndJobBinder.recordRollupMaintenanceDuration(15_000_000L, rebuilt = false)
                probe.telemetry.systemAndBackupBinder.recordBackupRun(
                    trigger = "manual",
                    success = true,
                    durationNanos = 250_000_000L,
                    compressedSizeBytes = 102_400L,
                    completedAtEpochSeconds = 1_765_700_000L,
                )
                probe.telemetry.systemAndBackupBinder.updateBackupStoredInventory(storedCount = 2, storedBytes = 204_800L)
                probe.telemetry.systemAndBackupBinder.recordBackupsPruned(3)
                probe.telemetry.systemAndBackupBinder.recordBackupS3Upload(
                    trigger = "scheduled",
                    success = true,
                    durationNanos = 180_000_000L,
                )
                probe.telemetry.systemAndBackupBinder.recordBackupS3Pruned(2)

                val scraped = probe.scrape()
                for (expected in listOf(
                    "miru_core_write_duration_seconds_bucket",
                    "miru_session_reconcile_duration_seconds_bucket",
                    "miru_analytics_query_duration_seconds_bucket",
                    "miru_db_write_wait_duration_seconds_bucket",
                    "miru_db_busy_retries_total",
                    "miru_rollup_drift_pending",
                    "miru_rollup_maintenance_duration_seconds_bucket",
                    "miru_stats_cache_bytes",
                    "miru_stats_cache_entries",
                    "miru_stats_cache_stale_hits_total",
                    "miru_stats_cache_evictions_total",
                    "miru_stats_cache_invalidations_total",
                    "miru_backups_total",
                    "miru_backup_duration_seconds_bucket",
                    "miru_backup_last_success_timestamp_seconds",
                    "miru_backup_last_size_bytes",
                    "miru_backup_stored_count",
                    "miru_backup_stored_bytes",
                    "miru_backup_pruned_total",
                    "miru_backup_s3_uploads_total",
                    "miru_backup_s3_upload_duration_seconds_bucket",
                    "miru_backup_s3_pruned_total",
                )) {
                    expected shouldBeIn referencedMiruMetrics
                    scraped shouldContain expected
                }
            } finally {
                probe.close()
            }
        }

        test("records split core write, analytics read, stats cache churn, and rollup metrics with bounded label cardinality") {
            val bytes = java.util.concurrent.atomic.AtomicLong(2_048L)
            val entries = java.util.concurrent.atomic.AtomicInteger(4)
            val service =
                MiruMetricsService(
                    statsCacheBytesProvider = bytes::get,
                    statsCacheEntriesProvider = entries::get,
                )
            try {
                service.telemetry.databaseAndJobBinder.recordCoreWriteDuration("session_finalize", 5_000_000L)
                service.telemetry.databaseAndJobBinder.recordCoreWriteDuration("http://secret-server/api?token=xyz", 5_000_000L)
                service.telemetry.databaseAndJobBinder.recordDbWriteWaitDuration("background", 3_000_000L)
                service.telemetry.databaseAndJobBinder.recordDbWriteWaitDuration("unknown-priority", 1_000_000L)
                service.telemetry.databaseAndJobBinder.recordDbBusyRetry()
                service.telemetry.databaseAndJobBinder.recordDbBusyRetry()
                service.telemetry.databaseAndJobBinder.recordSessionReconcileDuration("notification", 4_000_000L)
                service.telemetry.databaseAndJobBinder.recordSessionReconcileDuration("https://plex.internal:32400", 4_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("overview", "365d", 10_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("wrapped", "2026", 12_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration(
                    "/api/v1/users/u-secret-id",
                    "custom-sql",
                    12_000_000L,
                )
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheStaleHit("wrapped")
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheStaleHit("/secret/endpoint")
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheEviction(StatsCacheEvictionReason.CAPACITY)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheEviction(StatsCacheEvictionReason.EXPIRED)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheInvalidation(StatsCacheInvalidationScope.ALL)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheInvalidation(StatsCacheInvalidationScope.PLAYBACK)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheInvalidation(StatsCacheInvalidationScope.LIBRARY)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheInvalidation(StatsCacheInvalidationScope.USER)
                service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheInvalidation(StatsCacheInvalidationScope.REQUESTS)
                service.telemetry.databaseAndJobBinder.setRollupDriftPending(true)
                service.telemetry.databaseAndJobBinder.recordRollupMaintenanceDuration(20_000_000L, rebuilt = true)

                val out = service.scrape()
                out shouldContain """miru_core_write_duration_seconds_count{operation="session_finalize"} 1"""
                out shouldContain """miru_core_write_duration_seconds_count{operation="other"} 1"""
                out shouldContain """miru_db_write_wait_duration_seconds_count{priority="background"} 1"""
                out shouldContain """miru_db_write_wait_duration_seconds_count{priority="high"} 1"""
                out shouldContain """miru_db_busy_retries_total 2.0"""
                out shouldContain """miru_session_reconcile_duration_seconds_count{trigger="notification"} 1"""
                out shouldContain """miru_session_reconcile_duration_seconds_count{trigger="other"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="overview",range="365d"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="wrapped",range="year"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="other",range="other"} 1"""
                out shouldContain """miru_stats_cache_bytes 2048.0"""
                out shouldContain """miru_stats_cache_entries 4.0"""
                out shouldContain """miru_stats_cache_stale_hits_total{endpoint="wrapped"} 1.0"""
                out shouldContain """miru_stats_cache_stale_hits_total{endpoint="other"} 1.0"""
                out shouldContain """miru_stats_cache_evictions_total{reason="capacity"} 1.0"""
                out shouldContain """miru_stats_cache_evictions_total{reason="expired"} 1.0"""
                out shouldContain """miru_stats_cache_invalidations_total{scope="all"} 1.0"""
                out shouldContain """miru_stats_cache_invalidations_total{scope="playback"} 1.0"""
                out shouldContain """miru_stats_cache_invalidations_total{scope="library"} 1.0"""
                out shouldContain """miru_stats_cache_invalidations_total{scope="user"} 1.0"""
                out shouldContain """miru_stats_cache_invalidations_total{scope="requests"} 1.0"""
                out shouldContain """miru_rollup_drift_pending 1.0"""
                out shouldContain """miru_rollup_maintenance_duration_seconds_count{rebuilt="true"} 1"""

                // High-cardinality / sensitive values must never leak into Prometheus labels
                out shouldNotContain "secret-server"
                out shouldNotContain "plex.internal"
                out shouldNotContain "u-secret-id"
                out shouldNotContain "custom-sql"
                out shouldNotContain "2026"
            } finally {
                service.close()
            }
        }

        test("disambiguateServerLabels keeps unique names unchanged and appends short server ID suffix on duplicates") {
            MetricTagNormalizer.disambiguateServerLabels(
                mapOf("srv-1" to "Home Plex", "srv-2" to "Studio Jellyfin"),
            ) shouldBe mapOf("srv-1" to "Home Plex", "srv-2" to "Studio Jellyfin")

            MetricTagNormalizer.disambiguateServerLabels(
                mapOf(
                    "abcd1234-first" to "Media Server",
                    "efgh5678-second" to "Media Server",
                    "ijkl9999-unique" to "Unique Plex",
                ),
            ) shouldBe
                mapOf(
                    "abcd1234-first" to "Media Server (abcd)",
                    "efgh5678-second" to "Media Server (efgh)",
                    "ijkl9999-unique" to "Unique Plex",
                )
        }

        test("tracks multi-server WebSocket gauges and reconnect counters across Plex and Jellyfin and clears on disconnect") {
            val wsStates = MutableSharedFlow<ServerWebsocketStateEvent>(extraBufferCapacity = 16)
            val wsReconnects = MutableSharedFlow<ServerWebsocketReconnectEvent>(extraBufferCapacity = 16)
            val names =
                mutableMapOf(
                    "aaaa1111" to "Media",
                    "bbbb2222" to "Media",
                    "cccc3333" to "Studio Jellyfin",
                )
            val metricsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val currentStates =
                mutableListOf(
                    ServerWebsocketStateEvent("rt-1", "aaaa1111", "Media", connected = true),
                    ServerWebsocketStateEvent("rt-2", "bbbb2222", "Media", connected = false),
                    ServerWebsocketStateEvent("rt-3", "cccc3333", "Studio Jellyfin", connected = true),
                )
            val service =
                MiruMetricsService(
                    allServerNamesProvider = { names.toMap() },
                    serverNameByIdProvider = { id -> names[id] },
                    websocketStateEvents = wsStates,
                    websocketReconnectEvents = wsReconnects,
                    currentWebsocketStatesProvider = { currentStates.toList() },
                    scope = metricsScope,
                )
            service.start()
            try {
                eventually(2.seconds) {
                    wsStates.subscriptionCount.value shouldBeGreaterThan 0
                    wsReconnects.subscriptionCount.value shouldBeGreaterThan 0
                    val out = service.scrape()
                    out shouldContain """miru_websocket_connected{server="Media (aaaa)"} 1.0"""
                    out shouldContain """miru_websocket_connected{server="Media (bbbb)"} 0.0"""
                    out shouldContain """miru_websocket_connected{server="Studio Jellyfin"} 1.0"""
                }

                wsReconnects.emit(ServerWebsocketReconnectEvent("rt-3", "cccc3333", "Studio Jellyfin"))
                eventually(2.seconds) {
                    service.scrape() shouldContain """miru_websocket_reconnects_total{server="Studio Jellyfin"} 1.0"""
                }

                // Disconnecting cccc3333 removes its websocket gauge cleanly
                currentStates.removeIf { it.serverId == "cccc3333" }
                service.onServerDisconnected("cccc3333")
                val afterDisconnect = service.scrape()
                afterDisconnect shouldNotContain """miru_websocket_connected{server="Studio Jellyfin"}"""
                afterDisconnect shouldContain """miru_websocket_connected{server="Media (aaaa)"} 1.0"""

                // Removal event via flow drops bbbb2222 too
                wsStates.emit(ServerWebsocketStateEvent("rt-2", "bbbb2222", null, connected = false, removed = true))
                eventually(2.seconds) {
                    service.scrape() shouldNotContain """miru_websocket_connected{server="Media (bbbb)"}"""
                }
            } finally {
                service.stop()
                service.close()
                metricsScope.cancel()
            }
        }

        test("subscribes to multi-server websocketStateEvents before initial snapshot so concurrent transitions are not lost") {
            val wsStates = MutableSharedFlow<ServerWebsocketStateEvent>(extraBufferCapacity = 16)
            val metricsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val subscriptionCountDuringSnapshot = java.util.concurrent.atomic.AtomicInteger(0)
            val service =
                MiruMetricsService(
                    allServerNamesProvider = { mapOf("srv-1" to "Main Plex") },
                    serverNameByIdProvider = { "Main Plex" },
                    websocketStateEvents = wsStates,
                    currentWebsocketStatesProvider = {
                        subscriptionCountDuringSnapshot.set(wsStates.subscriptionCount.value)
                        // Emit a state change concurrently while snapshot is still being computed.
                        wsStates.tryEmit(ServerWebsocketStateEvent("rt-1", "srv-1", "Main Plex", connected = true))
                        listOf(ServerWebsocketStateEvent("rt-1", "srv-1", "Main Plex", connected = false))
                    },
                    scope = metricsScope,
                )
            service.start()
            try {
                eventually(2.seconds) {
                    subscriptionCountDuringSnapshot.get() shouldBeGreaterThan 0
                    service.scrape() shouldContain """miru_websocket_connected{server="Main Plex"} 1.0"""
                }
            } finally {
                service.stop()
                service.close()
                metricsScope.cancel()
            }
        }

        test("createMetricsRuntime omits preserved artist sections when ENABLE_MUSIC is false") {
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val plexServer =
                MediaServerRecord(
                    id = "srv-plex",
                    name = "Home Plex",
                    serverType = "plex",
                    machineId = "mach-plex",
                    baseUrl = "http://plex:32400",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            coEvery { serverRepo.findAll() } returns listOf(plexServer).right()
            coEvery { serverRepo.findById("srv-plex") } returns plexServer.right()
            coEvery { libRepo.findAllSections() } returns
                listOf(
                    LibrarySectionRecord("srv-plex", "1", "Movies", "movie", itemCount = 40, updatedAtMs = 1L),
                    LibrarySectionRecord("srv-plex", "3", "Music", "artist", itemCount = 99, updatedAtMs = 1L),
                ).right()

            val registry = MediaServerRegistry(mediaServerRepository = serverRepo, enabledFeatures = emptySet())
            val config =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.NONE, sessionSecret = TestCredentials.sessionSecret()),
                    metrics = MetricsConfig(enabled = true, host = "127.0.0.1", port = 8080),
                )
            val runtime = createMetricsRuntime(config, libRepo, serverRepo, registry).shouldNotBeNull()
            runtime.service.start()
            try {
                eventually(2.seconds) {
                    val out = runtime.service.scrape()
                    out shouldContain """miru_library_items{library="Movies",media_type="movie",server="Home Plex"} 40.0"""
                    out shouldNotContain """library="Music""""
                }
            } finally {
                runtime.service.stop()
                runtime.service.close()
                runtime.scope.cancel()
            }
        }

        test("createLiveTvOwnershipChecker matches active and historical live_tv rows owned by linked users only") {
            val activeRepo = mockk<ActiveSessionRepository>(relaxed = true)
            val historyRepo = mockk<HistoryReadRepository>(relaxed = true)
            val liveSession =
                ActiveSessionRecord(
                    serverId = "srv-plex",
                    sessionKey = "live-1",
                    sessionId = "live-1",
                    userId = "u-alice",
                    media = MediaMetadataRecord("epg-active", "live_tv", "Evening News", durationMs = 3_600_000L),
                    viewOffsetMs = 60_000L,
                    state = "playing",
                    streamTech = StreamTechRecord("direct_play"),
                    player = PlayerRecord("Apple TV"),
                    startedAtMs = 1_000L,
                    lastSeenAtMs = 2_000L,
                )
            val vodSession =
                liveSession.copy(
                    sessionKey = "mov-1",
                    media = MediaMetadataRecord("mov-active", "movie", "Dune", durationMs = 3_600_000L),
                )
            val historyPlay =
                PlaybackHistoryRecord(
                    id = "h-1",
                    serverId = "srv-plex",
                    userId = "u-alice",
                    media = MediaMetadataRecord("epg-past", "live_tv", "Morning News", durationMs = 3_600_000L),
                    viewOffsetMs = 0L,
                    player = PlayerRecord("Apple TV"),
                    streamTech = StreamTechRecord("direct_play"),
                    startedAtMs = 1_000L,
                    stoppedAtMs = 100_000L,
                    watchedDurationSec = 99,
                    completionPercent = 0.0,
                    isWatched = true,
                )
            coEvery { activeRepo.findAll() } returns listOf(liveSession, vodSession).right()
            coEvery { historyRepo.query(any()) } answers {
                val filter = firstArg<app.hononeko.miru.persistence.model.HistoryFilter>()
                val matches =
                    (filter.serverId == null || filter.serverId == "srv-plex") &&
                        filter.userIds?.contains("u-alice") == true &&
                        filter.ratingKeys?.contains("epg-past") == true &&
                        filter.mediaTypes == setOf("live_tv")
                HistoryPage(
                    items = if (matches) listOf(historyPlay) else emptyList(),
                    totalCount = if (matches) 1L else 0L,
                    limit = 1,
                    offset = 0,
                ).right()
            }

            val ownsLiveTv = MediaSectionAccessChecker.createLiveTvOwnershipChecker(activeRepo, historyRepo)
            ownsLiveTv("srv-plex", "epg-active", emptySet()) shouldBe false
            ownsLiveTv("srv-plex", "epg-active", setOf("u-alice")) shouldBe true
            ownsLiveTv(null, "epg-active", setOf("u-alice")) shouldBe true
            ownsLiveTv("srv-other", "epg-active", setOf("u-alice")) shouldBe false
            ownsLiveTv("srv-plex", "epg-active", setOf("u-bob")) shouldBe false
            ownsLiveTv("srv-plex", "mov-active", setOf("u-alice")) shouldBe false
            ownsLiveTv("srv-plex", "epg-past", setOf("u-alice")) shouldBe true
            ownsLiveTv("srv-plex", "epg-past", setOf("u-bob")) shouldBe false
        }

        test("accepts all canonical StatsCacheEndpoint labels and 1d/0d ranges without bucketing to other") {
            val service = MiruMetricsService()
            try {
                for (endpoint in AnalyticsQueryTelemetry.ALL_STATS_CACHE_ENDPOINTS) {
                    MetricTagNormalizer.normalizeStatsEndpoint(endpoint.label) shouldBe endpoint.label
                    service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheLookup(endpoint.label, hit = true)
                    service.telemetry.cacheAndAnalyticsBinder.recordStatsCacheStaleHit(endpoint.label)
                }
                val expandedLabels =
                    listOf("top", "bundle_storage_roi", "request_funnel", "request_funnel_requesters", "personal_request_funnel")
                for (label in expandedLabels) {
                    MetricTagNormalizer.normalizeStatsEndpoint(label) shouldBe label
                }
                MetricTagNormalizer.normalizeStatsEndpoint("/api/v1/users/secret") shouldBe "other"

                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("top", "1d", 5_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("top", "0d", 5_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("bundle_storage_roi", "30d", 5_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("request_funnel", "90d", 5_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("request_funnel_requesters", "365d", 5_000_000L)
                service.telemetry.cacheAndAnalyticsBinder.recordAnalyticsQueryDuration("personal_request_funnel", "all", 5_000_000L)

                val out = service.scrape()
                out shouldContain """miru_stats_cache_hits_total{endpoint="top"} 1.0"""
                out shouldContain """miru_stats_cache_hits_total{endpoint="bundle_storage_roi"} 1.0"""
                out shouldContain """miru_stats_cache_hits_total{endpoint="request_funnel"} 1.0"""
                out shouldContain """miru_stats_cache_hits_total{endpoint="request_funnel_requesters"} 1.0"""
                out shouldContain """miru_stats_cache_hits_total{endpoint="personal_request_funnel"} 1.0"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="top",range="1d"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="top",range="0d"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="storage_roi",range="30d"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="request_funnel",range="90d"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="request_funnel_requesters",range="365d"} 1"""
                out shouldContain """miru_analytics_query_duration_seconds_count{endpoint="personal_request_funnel",range="all"} 1"""
            } finally {
                service.close()
            }
        }

        test("R15: imageTranscodeMetricsListener records bounded artwork transcode counts, failure reasons, and durations") {
            val service = MiruMetricsService()
            try {
                val listener = service.telemetry.imageTranscodeMetricsListener()
                listener.onSuccess(format = ImageOutputFormat.WEBP, durationNanos = 12_000_000L)
                listener.onFailure(
                    format = ImageOutputFormat.JPEG,
                    reason = ImageTranscodeFailureReason.DIMENSIONS_EXCEEDED,
                    durationNanos = 4_000_000L,
                )
                listener.onFailure(
                    format = ImageOutputFormat.WEBP,
                    reason = ImageTranscodeFailureReason.INTERNAL_PANIC,
                    durationNanos = 7_000_000L,
                )
                service.telemetry.cacheAndAnalyticsBinder.recordArtworkTranscodeSuccess(
                    format = ImageOutputFormat.JPEG,
                    durationNanos = 5_000_000L,
                )
                service.telemetry.cacheAndAnalyticsBinder.recordArtworkTranscodeFailure(
                    format = ImageOutputFormat.WEBP,
                    reason = ImageTranscodeFailureReason.DECODE_FAILED,
                    durationNanos = 3_000_000L,
                )

                val out = service.scrape()
                out shouldContain """miru_artwork_transcodes_total{format="webp",outcome="success"} 1.0"""
                out shouldContain """miru_artwork_transcodes_total{format="jpeg",outcome="success"} 1.0"""
                out shouldContain """miru_artwork_transcodes_total{format="jpeg",outcome="failure"} 1.0"""
                out shouldContain """miru_artwork_transcodes_total{format="webp",outcome="failure"} 2.0"""
                out shouldContain """miru_artwork_transcode_failures_total{format="jpeg",reason="dimensions_exceeded"} 1.0"""
                out shouldContain """miru_artwork_transcode_failures_total{format="webp",reason="internal_panic"} 1.0"""
                out shouldContain """miru_artwork_transcode_failures_total{format="webp",reason="decode_failed"} 1.0"""
                out shouldContain """miru_artwork_transcode_duration_seconds_count{format="webp",outcome="success"} 1"""
                out shouldContain """miru_artwork_transcode_duration_seconds_count{format="jpeg",outcome="success"} 1"""
                out shouldContain """miru_artwork_transcode_duration_seconds_count{format="jpeg",outcome="failure"} 1"""
                out shouldContain """miru_artwork_transcode_duration_seconds_count{format="webp",outcome="failure"} 2"""
            } finally {
                service.close()
            }
        }

        test("ADR-006: inboundWebhookMetricsListener records bounded request, trigger outcome, and duration metrics") {
            val service = MiruMetricsService()
            try {
                val listener = service.telemetry.inboundWebhookMetricsListener()
                listener.onRequest("generic", InboundWebhookRequestOutcome.ACCEPTED)
                listener.onRequest("generic", InboundWebhookRequestOutcome.TEST_PING)
                listener.onRequest("bad/classifier with spaces!", InboundWebhookRequestOutcome.UNAUTHORIZED)
                listener.onTriggerOutcome(InboundWebhookTopic.MEDIA_REQUESTS, InboundTriggerOutcome.SUCCEEDED)
                listener.onTriggerOutcome(InboundWebhookTopic.MEDIA_REQUESTS, InboundTriggerOutcome.COALESCED)
                listener.onTriggerOutcome(InboundWebhookTopic.REPORTED_ISSUES, InboundTriggerOutcome.OVERFLOW_FALLBACK)
                listener.onTriggerExecutionDuration(InboundWebhookTopic.MEDIA_REQUESTS, 15_000_000L)

                val out = service.scrape()
                out shouldContain """miru_inbound_webhook_requests_total{classifier="generic",outcome="accepted"} 1.0"""
                out shouldContain """miru_inbound_webhook_requests_total{classifier="generic",outcome="test_ping"} 1.0"""
                out shouldContain """miru_inbound_webhook_requests_total{classifier="unknown",outcome="unauthorized"} 1.0"""
                out shouldContain """miru_inbound_trigger_executions_total{outcome="succeeded",topic="media_requests"} 1.0"""
                out shouldContain """miru_inbound_trigger_executions_total{outcome="coalesced",topic="media_requests"} 1.0"""
                out shouldContain
                    """miru_inbound_trigger_executions_total{outcome="overflow_fallback",topic="reported_issues"} 1.0"""
                out shouldContain """miru_inbound_trigger_duration_seconds_count{topic="media_requests"} 1"""
                out shouldNotContain "bad/classifier"
            } finally {
                service.close()
            }
        }
    })
