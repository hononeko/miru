package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopStatRow
import app.hononeko.miru.persistence.model.TopStatsEntity
import app.hononeko.miru.persistence.model.TopStatsPageRecord
import app.hononeko.miru.persistence.model.TopStatsSortBy
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.time.ZoneId
import java.time.ZoneOffset

class TopStatsSupportTest :
    FunSpec({
        val nowMs = 1_700_000_000_000L

        context("validateTopStatsParams") {
            test("accepts valid entities, sort orders, cacheable windows, and custom ISO date bounds") {
                val movies =
                    validateTopStatsParams(
                        TopStatsQueryParams(
                            entityRaw = "MOVIES",
                            sortByRaw = "unique_viewers",
                            daysRaw = "30",
                            limitRaw = "25",
                            offsetRaw = "0",
                        ),
                        nowMs,
                    ).shouldBeRight()
                movies.entity shouldBe TopStatsEntity.MOVIES
                movies.sortBy shouldBe TopStatsSortBy.UNIQUE_VIEWERS
                movies.days shouldBe 30
                movies.isCacheEligible shouldBe true

                val showsAll =
                    validateTopStatsParams(
                        TopStatsQueryParams(entityRaw = "shows", sortByRaw = "duration", daysRaw = "0"),
                        nowMs,
                    ).shouldBeRight()
                showsAll.fromMs.shouldBeNull()
                showsAll.isCacheEligible shouldBe true

                val artistsCustom =
                    validateTopStatsParams(
                        TopStatsQueryParams(
                            entityRaw = "artists",
                            sortByRaw = " ",
                            fromRaw = "2026-01-01T00:00:00Z",
                            toRaw = "2026-01-31T23:59:59Z",
                            libraryId = "  lib-music  ",
                        ),
                        nowMs,
                    ).shouldBeRight()
                artistsCustom.entity shouldBe TopStatsEntity.ARTISTS
                artistsCustom.sortBy shouldBe TopStatsSortBy.PLAYS
                artistsCustom.days.shouldBeNull()
                artistsCustom.librarySectionKey shouldBe "lib-music"
                artistsCustom.isCacheEligible shouldBe false

                val usersDefault =
                    validateTopStatsParams(
                        TopStatsQueryParams(entityRaw = "users", sortByRaw = "plays", daysRaw = "14", limitRaw = "200", offsetRaw = "10"),
                        nowMs,
                    ).shouldBeRight()
                usersDefault.entity shouldBe TopStatsEntity.USERS
                usersDefault.isCacheEligible shouldBe false
            }

            test("restricts cache eligibility to standard limit buckets to prevent key cardinality explosion") {
                listOf(5, 10, 20, 25, 50, 100).forEach { limit ->
                    validateTopStatsParams(
                        TopStatsQueryParams(entityRaw = "movies", daysRaw = "30", limitRaw = limit.toString()),
                        nowMs,
                    ).shouldBeRight().isCacheEligible shouldBe true
                }
                listOf(1, 7, 13, 37, 99, 200).forEach { limit ->
                    validateTopStatsParams(
                        TopStatsQueryParams(entityRaw = "movies", daysRaw = "30", limitRaw = limit.toString()),
                        nowMs,
                    ).shouldBeRight().isCacheEligible shouldBe false
                }
            }

            test("rejects invalid entity, sortBy, conflicting days+from/to, reversed bounds, and bad integers") {
                val err1 =
                    validateTopStatsParams(
                        TopStatsQueryParams(
                            entityRaw = "podcasts",
                            sortByRaw = "rating",
                            daysRaw = "7",
                            fromRaw = "not-a-date",
                            toRaw = "also-bad",
                            limitRaw = "0",
                            offsetRaw = "-1",
                        ),
                        nowMs,
                    ).shouldBeLeft()
                err1.fieldErrors shouldContainKey "entity"
                err1.fieldErrors shouldContainKey "sortBy"
                err1.fieldErrors shouldContainKey "days"
                err1.fieldErrors shouldContainKey "from"
                err1.fieldErrors shouldContainKey "to"
                err1.fieldErrors shouldContainKey "limit"
                err1.fieldErrors shouldContainKey "offset"

                val err2 =
                    validateTopStatsParams(
                        TopStatsQueryParams(
                            entityRaw = "users",
                            sortByRaw = "uniqueViewers",
                            fromRaw = "2026-02-01T00:00:00Z",
                            toRaw = "2026-01-01T00:00:00Z",
                        ),
                        nowMs,
                    ).shouldBeLeft()
                err2.fieldErrors shouldContainKey "sortBy"
                err2.fieldErrors shouldContainKey "to"

                val err3 =
                    validateTopStatsParams(
                        TopStatsQueryParams(entityRaw = "movies", daysRaw = "not-int", limitRaw = "999999"),
                        nowMs,
                    ).shouldBeLeft()
                err3.fieldErrors shouldContainKey "days"
                err3.fieldErrors shouldContainKey "limit"
            }
        }

        context("AnalyticsScopeSupport pure parsers and time zone helpers") {
            test("parses metrics, ranges, granularities, heatmap ranges, and time zones with error paths") {
                normalizeOptionalId(null).shouldBeNull()
                normalizeOptionalId("   ").shouldBeNull()
                normalizeOptionalId(" srv-1 ") shouldBe "srv-1"

                parseMetric(null).shouldBeRight() shouldBe AnalyticsMetric.PLAYS
                parseMetric(" ").shouldBeRight() shouldBe AnalyticsMetric.PLAYS
                parseMetric("duration").shouldBeRight() shouldBe AnalyticsMetric.DURATION
                parseMetric("invalid").shouldBeLeft()

                parseStatsRange(null, nowMs).shouldBeRight().label shouldBe "30d"
                parseStatsRange(" ", nowMs).shouldBeRight().label shouldBe "30d"
                parseStatsRange("1d", nowMs).shouldBeRight().label shouldBe "1d"
                parseStatsRange("7d", nowMs).shouldBeRight().label shouldBe "7d"
                parseStatsRange("90d", nowMs).shouldBeRight().label shouldBe "90d"
                parseStatsRange("365d", nowMs).shouldBeRight().label shouldBe "365d"
                parseStatsRange("all", nowMs).shouldBeRight().fromMs.shouldBeNull()
                parseStatsRange("bad", nowMs).shouldBeLeft()

                val r365 = parseStatsRange("365d", nowMs).shouldBeRight()
                val rAll = parseStatsRange("all", nowMs).shouldBeRight()
                val r30 = parseStatsRange("30d", nowMs).shouldBeRight()
                parseStatsGranularity(null, r365).shouldBeRight() shouldBe StatsGranularity.WEEK
                parseStatsGranularity(" ", rAll).shouldBeRight() shouldBe StatsGranularity.MONTH
                parseStatsGranularity("auto", r30).shouldBeRight() shouldBe StatsGranularity.DAY
                parseStatsGranularity("day", r365).shouldBeRight() shouldBe StatsGranularity.DAY
                parseStatsGranularity("week", r30).shouldBeRight() shouldBe StatsGranularity.WEEK
                parseStatsGranularity("month", r30).shouldBeRight() shouldBe StatsGranularity.MONTH
                parseStatsGranularity("hourly", r30).shouldBeLeft()

                parseHeatmapRange(null).shouldBeRight().first shouldBe "7d"
                parseHeatmapRange(" ").shouldBeRight().first shouldBe "7d"
                parseHeatmapRange("30d").shouldBeRight().second shouldBe 30
                parseHeatmapRange("bad").shouldBeLeft()

                parseTimeZone(null).shouldBeRight().shouldBeNull()
                parseTimeZone("  ").shouldBeRight().shouldBeNull()
                parseTimeZone("America/New_York").shouldBeRight() shouldBe ZoneId.of("America/New_York")
                parseTimeZone("Mars/Olympus_Mons").shouldBeLeft()

                parseStoredIanaTimeZone(null).shouldBeNull()
                parseStoredIanaTimeZone("  ").shouldBeNull()
                parseStoredIanaTimeZone("Not/AZone").shouldBeNull()
                parseStoredIanaTimeZone("Europe/London") shouldBe ZoneId.of("Europe/London")

                normalizedTimeZoneId(ZoneOffset.UTC) shouldBe "UTC"
                normalizedTimeZoneId(ZoneId.of("Etc/UTC")) shouldBe "UTC"
                normalizedTimeZoneId(ZoneId.of("America/Chicago")) shouldBe "America/Chicago"

                localEpochDay(nowMs, ZoneOffset.UTC) shouldBe utcEpochDay(nowMs)
                localEpochDay(nowMs, ZoneId.of("America/New_York")) shouldBe
                    java.time.Instant
                        .ofEpochMilli(nowMs)
                        .atZone(ZoneId.of("America/New_York"))
                        .toLocalDate()
                        .toEpochDay()
            }
        }

        context("TopStatsSupport and AnalyticsScopeSupport target enrichment") {
            test("executeTopStatsQuery enriches SHOWS rows with live targets and availability") {
                val admin =
                    MiruPrincipal(
                        accountId = "acc-1",
                        username = "admin",
                        role = MiruRole.ADMIN,
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                val libRepo = mockk<LibraryRepository>(relaxed = true)
                val analyticsRepo = mockk<AnalyticsQueryRepository>(relaxed = true)
                val userRepo = mockk<UserRepository>(relaxed = true)
                val txRunner = DatabaseTransactionRunner.Noop

                val lookup = ShowTargetLookup(preferredServerId = "srv-1", ratingKey = "rk-stale", title = "Severance")
                coEvery { libRepo.resolveLiveShowTargets(any(), any()) } returns
                    mapOf(lookup to ResolvedMediaTarget("srv-1", "rk-live", hasThumb = true)).right()
                coEvery { libRepo.findMediaAvailability(any()) } returns
                    mapOf<Pair<String?, String>, Boolean>(("srv-1" to "rk-live") to true).right()
                coEvery { analyticsRepo.queryTopStats(any(), any()) } returns
                    TopStatsPageRecord(
                        totalCount = 2L,
                        items =
                            listOf(
                                TopStatRow("k1", "Severance", "rk-stale", 2022, "srv-1", "sec-tv", "/old", null, 5L, 3000L, 2, nowMs),
                                TopStatRow("k2", "Unresolved", null, 2020, "srv-1", "sec-tv", null, null, 1L, 100L, 1, nowMs),
                            ),
                    ).right()

                val scopeSupport = AnalyticsScopeSupport(mediaGraphReadRepository = libRepo, userRepository = userRepo)
                val resp =
                    executeTopStatsEncoded(
                        principal = admin,
                        params = TopStatsQueryParams(entityRaw = "shows", sortByRaw = "duration", daysRaw = "0"),
                        scopeSupport = scopeSupport,
                        analyticsQueryRepository = analyticsRepo,
                        userRepository = userRepo,
                        authAccountRepository = null,
                        libraryRepository = libRepo,
                        transactionRunner = txRunner,
                        clock = { nowMs },
                    ).shouldBeRight() as StatsHttpResponse.Direct<TopStatsResult>
                resp.value.items shouldHaveSize 2
                resp.value.items[0].ratingKey shouldBe "rk-live"
                resp.value.items[0].mediaAvailable shouldBe true
                resp.value.items[1].ratingKey.shouldBeNull()
            }

            test("AnalyticsScopeSupport resolves live movie targets for highlights and rewatched candidates") {
                val libRepo = mockk<LibraryRepository>(relaxed = true)
                val l1 = MovieTargetLookup("srv-1", "rk-1", "Dune", 2021)
                val l2 = MovieTargetLookup("srv-1", "rk-2", "Arrival", 2016)
                val l3 = MovieTargetLookup("srv-1", "rk-3", "Interstellar", 2014)
                val l4 = MovieTargetLookup("srv-1", "rk-4", "Blade Runner", 1982)
                val resolvedTargets =
                    mapOf(
                        l1 to ResolvedMediaTarget("srv-2", "rk-1-live", hasThumb = true),
                        MovieTargetLookup("srv-1", "rk-1", "Dune", null) to ResolvedMediaTarget("srv-2", "rk-1-live", hasThumb = true),
                        l2 to ResolvedMediaTarget("srv-2", "rk-2-live", hasThumb = false),
                        l3 to ResolvedMediaTarget("srv-2", "rk-3-live", hasThumb = true),
                        l4 to ResolvedMediaTarget("srv-2", "rk-4-live", hasThumb = true),
                    )
                coEvery { libRepo.resolveLiveMovieTargets(any(), any()) } returns resolvedTargets.right()

                val scopeSupport =
                    AnalyticsScopeSupport(mediaGraphReadRepository = libRepo, userRepository = mockk(relaxed = true))
                val highlights =
                    WrappedHighlightsResult(
                        standoutPick = StandoutPickResult("srv-1", "rk-1", "Dune", 2021, "/old1", "instant_watch", 7200, 1.0, 0, 1, 100.0),
                        instantWatch = InstantWatchResult("srv-1", "rk-2", "Arrival", 2016, "/old2", 60, 1000, 1060),
                        longestUnbroken = LongestUnbrokenResult("srv-1", "rk-3", "Interstellar", 2014, null, 9000, 9000, 0, 100.0),
                        nightOwl = NightOwlResult("srv-1", "rk-4", "Blade Runner", 1982, "/old4", nowMs, "02:30", "UTC"),
                    )
                val updated = scopeSupport.resolveHighlightsMovieTargets(highlights, scopeServerId = "srv-1")!!
                updated.standoutPick?.ratingKey shouldBe "rk-1-live"
                updated.instantWatch?.ratingKey shouldBe "rk-2-live"
                updated.longestUnbroken?.ratingKey shouldBe "rk-3-live"
                updated.nightOwl?.ratingKey shouldBe "rk-4-live"

                val rewatched =
                    listOf(
                        RewatchedMediaRollupCandidate("rk-1", "movie", "Dune", null, 3L, 21000L, "/old1", serverId = "srv-1"),
                        RewatchedMediaRollupCandidate("rk-miss", "movie", "Other", null, 2L, 10000L, null, serverId = "srv-1"),
                    )
                val mapped = scopeSupport.applyRewatchedMovieTargets(rewatched, resolvedTargets, scopeServerId = "srv-1")
                mapped[0].ratingKey shouldBe "rk-1-live"
                mapped[1].ratingKey shouldBe "rk-miss"
            }

            test("channels entity validates cleanly, returns 409 Conflict when LIVE_TV disabled, and enriches channel items when enabled") {
                val parsed =
                    validateTopStatsParams(
                        TopStatsQueryParams(entityRaw = "channels", sortByRaw = "duration", daysRaw = "30"),
                        nowMs,
                    ).shouldBeRight()
                parsed.entity shouldBe TopStatsEntity.CHANNELS
                parsed.isCacheEligible shouldBe true

                val admin =
                    MiruPrincipal(
                        accountId = "acc-admin",
                        username = "admin",
                        role = MiruRole.ADMIN,
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                val libRepo = mockk<LibraryRepository>(relaxed = true)
                val analyticsRepo = mockk<AnalyticsQueryRepository>(relaxed = true)
                val userRepo = mockk<UserRepository>(relaxed = true)
                val scopeSupport = AnalyticsScopeSupport(mediaGraphReadRepository = libRepo, userRepository = userRepo)

                executeTopStatsEncoded(
                    principal = admin,
                    params = TopStatsQueryParams(entityRaw = "channels", sortByRaw = "plays", daysRaw = "30"),
                    scopeSupport = scopeSupport,
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    authAccountRepository = null,
                    libraryRepository = libRepo,
                    transactionRunner = DatabaseTransactionRunner.Noop,
                    clock = { nowMs },
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                ).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                coEvery { analyticsRepo.queryTopStats(any(), any()) } returns
                    TopStatsPageRecord(
                        totalCount = 1L,
                        items =
                            listOf(
                                TopStatRow(
                                    key = "espn hd",
                                    title = "ESPN HD",
                                    ratingKey = "channel:ch-1",
                                    year = null,
                                    serverId = "srv-disp",
                                    librarySectionKey = null,
                                    thumbPath = "/api/channels/logos/42/cache",
                                    userId = null,
                                    playCount = 12L,
                                    watchDurationSec = 14_400L,
                                    uniqueViewers = 2,
                                    lastWatchedAtMs = nowMs,
                                ),
                            ),
                    ).right()

                val resp =
                    executeTopStatsEncoded(
                        principal = admin,
                        params = TopStatsQueryParams(entityRaw = "channels", sortByRaw = "duration", daysRaw = "30"),
                        scopeSupport = scopeSupport,
                        analyticsQueryRepository = analyticsRepo,
                        userRepository = userRepo,
                        authAccountRepository = null,
                        libraryRepository = libRepo,
                        transactionRunner = DatabaseTransactionRunner.Noop,
                        clock = { nowMs },
                        featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV)),
                    ).shouldBeRight() as StatsHttpResponse.Direct<TopStatsResult>
                resp.value.entity shouldBe "channels"
                resp.value.items shouldHaveSize 1
                resp.value.items.single().let { ch ->
                    ch.entityType shouldBe "channel"
                    ch.title shouldBe "ESPN HD"
                    ch.playCount shouldBe 12L
                    ch.watchDurationSec shouldBe 14_400L
                    ch.mediaAvailable.shouldBeNull()
                }
            }

            test("gates entity=artists behind MiruFeature.MUSIC (409 when disabled, allowed when enabled)") {
                val analyticsRepo = mockk<AnalyticsQueryRepository>(relaxed = true)
                val userRepo = mockk<UserRepository>(relaxed = true)
                val libRepo = mockk<LibraryRepository>(relaxed = true)
                val scopeSupport =
                    AnalyticsScopeSupport(
                        userRepository = userRepo,
                        mediaGraphReadRepository = libRepo,
                        clock = { nowMs },
                    )
                val admin =
                    MiruPrincipal(
                        accountId = "acc-admin",
                        username = "admin",
                        role = MiruRole.ADMIN,
                        authSource = AuthSource.SESSION_COOKIE,
                    )

                executeTopStatsEncoded(
                    principal = admin,
                    params = TopStatsQueryParams(entityRaw = "artists", sortByRaw = "plays", daysRaw = "30"),
                    scopeSupport = scopeSupport,
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    authAccountRepository = null,
                    libraryRepository = libRepo,
                    transactionRunner = DatabaseTransactionRunner.Noop,
                    clock = { nowMs },
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                ).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                coEvery { libRepo.findGrandparentKeysForItems(any()) } returns emptyMap<Pair<String, String>, String>().right()
                coEvery { libRepo.findMediaAvailability(any()) } returns emptyMap<Pair<String?, String>, Boolean>().right()
                coEvery { analyticsRepo.queryTopStats(any(), any()) } returns
                    TopStatsPageRecord(
                        totalCount = 1L,
                        items =
                            listOf(
                                TopStatRow(
                                    key = "nujabes",
                                    title = "Nujabes",
                                    ratingKey = "artist:1",
                                    year = null,
                                    serverId = "srv-plex",
                                    librarySectionKey = "3",
                                    thumbPath = "/art.jpg",
                                    userId = null,
                                    playCount = 24L,
                                    watchDurationSec = 4_800L,
                                    uniqueViewers = 1,
                                    lastWatchedAtMs = nowMs,
                                ),
                            ),
                    ).right()

                val resp =
                    executeTopStatsEncoded(
                        principal = admin,
                        params = TopStatsQueryParams(entityRaw = "artists", sortByRaw = "plays", daysRaw = "30"),
                        scopeSupport = scopeSupport,
                        analyticsQueryRepository = analyticsRepo,
                        userRepository = userRepo,
                        authAccountRepository = null,
                        libraryRepository = libRepo,
                        transactionRunner = DatabaseTransactionRunner.Noop,
                        clock = { nowMs },
                        featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                    ).shouldBeRight() as StatsHttpResponse.Direct<TopStatsResult>
                resp.value.entity shouldBe "artists"
                resp.value.items shouldHaveSize 1
                resp.value.items.single().title shouldBe "Nujabes"
            }

            test("passes anonymousServerIds from capabilitiesForServer into queryTopStats across unscoped, scoped, and fallback paths") {
                val admin =
                    MiruPrincipal(
                        accountId = "acc-admin",
                        username = "admin",
                        role = MiruRole.ADMIN,
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                val analyticsRepo = mockk<AnalyticsQueryRepository>(relaxed = true)
                val userRepo = mockk<UserRepository>(relaxed = true)
                val libRepo = mockk<LibraryRepository>(relaxed = true)
                val serverRepo = mockk<MediaServerRepository>(relaxed = true)
                val plexServer =
                    MediaServerRecord(
                        id = "srv-plex",
                        name = "Plex",
                        serverType = "plex",
                        machineId = "m-plex",
                        baseUrl = "http://plex.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                val dispServer =
                    MediaServerRecord(
                        id = "srv-disp",
                        name = "Dispatcharr",
                        serverType = "dispatcharr",
                        machineId = "m-disp",
                        baseUrl = "http://disp.local",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                coEvery { serverRepo.findAll() } returns listOf(plexServer, dispServer).right()
                coEvery { serverRepo.findById("srv-disp") } returns dispServer.right()
                coEvery { serverRepo.findByIdOrSlug("srv-disp") } returns dispServer.right()
                coEvery { userRepo.findAll() } returns
                    listOf(
                        UserRecord("u-1", "srv-plex", "1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L),
                        UserRecord("u-2", "srv-disp", "client:tivimate", "TiviMate", createdAtMs = 1_000L, updatedAtMs = 1_000L),
                    ).right()
                coEvery { analyticsRepo.queryTopStats(any(), any()) } returns TopStatsPageRecord.EMPTY.right()

                val capsLookup: suspend (String) -> MediaServerCapabilities = { sid ->
                    if (sid == "srv-disp") MediaServerCapabilities(supportsUserIdentity = false) else MediaServerCapabilities.FULL
                }
                val scopeSupport =
                    AnalyticsScopeSupport(
                        userRepository = userRepo,
                        mediaGraphReadRepository = libRepo,
                        mediaServerRepository = serverRepo,
                        clock = { nowMs },
                    )

                // 1. Unscoped with mediaServerRepository resolves anonymous servers from mediaServerRepository.findAll()
                executeTopStatsEncoded(
                    principal = admin,
                    params = TopStatsQueryParams(entityRaw = "users", sortByRaw = "plays", daysRaw = "30"),
                    scopeSupport = scopeSupport,
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    authAccountRepository = null,
                    libraryRepository = libRepo,
                    transactionRunner = DatabaseTransactionRunner.Noop,
                    clock = { nowMs },
                    capabilitiesForServer = capsLookup,
                    mediaServerRepository = serverRepo,
                ).shouldBeRight()
                coVerify(exactly = 1) {
                    analyticsRepo.queryTopStats(match { it.entity == TopStatsEntity.USERS && it.serverId == null }, setOf("srv-disp"))
                }

                // 2. Scoped to srv-disp resolves anonymousServerIds directly without needing mediaServerRepository
                executeTopStatsEncoded(
                    principal = admin,
                    params = TopStatsQueryParams(entityRaw = "channels", sortByRaw = "plays", daysRaw = "30", serverId = "srv-disp"),
                    scopeSupport = scopeSupport,
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    authAccountRepository = null,
                    libraryRepository = libRepo,
                    transactionRunner = DatabaseTransactionRunner.Noop,
                    clock = { nowMs },
                    capabilitiesForServer = capsLookup,
                    mediaServerRepository = null,
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.LIVE_TV)),
                ).shouldBeRight()
                coVerify(exactly = 1) {
                    analyticsRepo.queryTopStats(
                        match { it.entity == TopStatsEntity.CHANNELS && it.serverId == "srv-disp" },
                        setOf("srv-disp"),
                    )
                }

                // 3. Unscoped without mediaServerRepository falls back to userRepository.findAll() server IDs
                executeTopStatsEncoded(
                    principal = admin,
                    params = TopStatsQueryParams(entityRaw = "movies", sortByRaw = "uniqueViewers", daysRaw = "30"),
                    scopeSupport = scopeSupport,
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    authAccountRepository = null,
                    libraryRepository = libRepo,
                    transactionRunner = DatabaseTransactionRunner.Noop,
                    clock = { nowMs },
                    capabilitiesForServer = capsLookup,
                    mediaServerRepository = null,
                ).shouldBeRight()
                coVerify(exactly = 1) {
                    analyticsRepo.queryTopStats(match { it.entity == TopStatsEntity.MOVIES }, setOf("srv-disp"))
                }
            }

            test("StatsOverviewService deduplicates UserStats cache entries by canonical viewerId across linked aliases") {
                val admin =
                    MiruPrincipal(
                        accountId = "acc-admin",
                        username = "admin",
                        role = MiruRole.ADMIN,
                        authSource = AuthSource.SESSION_COOKIE,
                    )
                val analyticsRepo = mockk<AnalyticsQueryRepository>(relaxed = true)
                val userRepo = mockk<UserRepository>(relaxed = true)
                val authRepo = mockk<AuthAccountRepository>(relaxed = true)
                val cache = StatsResultCache()

                val plexAlice = UserRecord("u-plex-alice", "srv-plex", "10", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)
                val jfAlice = UserRecord("u-jf-alice", "srv-jf", "20", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)
                val aliceAccount =
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                coEvery { userRepo.findById("u-plex-alice") } returns plexAlice.right()
                coEvery { userRepo.findById("u-jf-alice") } returns jfAlice.right()
                coEvery { userRepo.findById("acc-alice") } returns (null as UserRecord?).right()
                coEvery { userRepo.findByIds(any()) } returns listOf(plexAlice, jfAlice).right()
                coEvery { authRepo.findById("acc-alice") } returns aliceAccount.right()
                coEvery { authRepo.findProfilesByIds(any()) } returns emptyMap<String, AuthAccountProfileRecord>().right()
                coEvery { authRepo.findAccountIdByMediaUserId("u-plex-alice") } returns "acc-alice".right()
                coEvery { authRepo.findAccountIdByMediaUserId("u-jf-alice") } returns "acc-alice".right()
                coEvery { authRepo.findLinkedMediaUserIds("acc-alice") } returns setOf("u-plex-alice", "u-jf-alice").right()
                coEvery { analyticsRepo.aggregateDailyPlaybackStats(any(), any(), any(), any(), any(), any()) } returns
                    DailyPlaybackStatsRollup(decisions = emptyList(), dailyBuckets = emptyList()).right()
                coEvery { analyticsRepo.aggregateDailyDimensionStats(any(), any(), any(), any(), any(), any(), any()) } returns
                    DailyDimensionStatsRollup(platforms = emptyMap(), clients = emptyMap(), libraries = emptyMap()).right()
                coEvery {
                    analyticsRepo.aggregateTopMediaStats(any(), any(), any(), any(), any(), any(), any(), any(), any())
                } returns TopMediaStatsRollup(0, 0, emptyList(), emptyList()).right()
                coEvery { analyticsRepo.aggregateMostRewatched(any(), any(), any(), any(), any(), any()) } returns
                    emptyList<RewatchedMediaRollupCandidate>().right()

                val svc =
                    StatsOverviewService(
                        analyticsQueryRepository = analyticsRepo,
                        userRepository = userRepo,
                        clock = { nowMs },
                        authAccountRepository = authRepo,
                        statsCache = cache,
                    )

                svc.getUserStats(admin, userId = "acc-alice", rangeRaw = "all").shouldBeRight().userId shouldBe "acc-alice"
                svc.getUserStats(admin, userId = "u-plex-alice", rangeRaw = "all").shouldBeRight().userId shouldBe "acc-alice"
                svc.getUserStats(admin, userId = "u-jf-alice", rangeRaw = "all").shouldBeRight().userId shouldBe "acc-alice"
                cache.entryCount() shouldBe 1
                coVerify(exactly = 1) { analyticsRepo.aggregateDailyPlaybackStats(any(), any(), any(), any(), any(), any()) }
            }
        }
    })
