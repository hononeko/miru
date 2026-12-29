package app.hononeko.miru.analytics.service

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.patterns.CURRENT_HIGHLIGHTS_DETECTOR_VERSION
import app.hononeko.miru.analytics.patterns.CalendarHighlightWindow
import app.hononeko.miru.analytics.patterns.snapshotWindowKey
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRecord
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.engine.ScheduledJobService
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

private fun seedHighlightPlay(
    id: String,
    serverId: String,
    userId: String,
    ratingKey: String,
    title: String,
    stoppedAtIso: String,
    year: Int = 2020,
): PlaybackHistoryRecord {
    val stoppedMs = Instant.parse(stoppedAtIso).toEpochMilli()
    return PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = "movie",
                title = title,
                year = year,
                thumbPath = "/thumb/$ratingKey",
                durationMs = 7_200_000L,
            ),
        viewOffsetMs = 7_000_000L,
        watchedDurationSec = 7_000,
        pausedDurationSec = 0,
        completionPercent = 97.0,
        isWatched = true,
        streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = 25_000),
        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Plex"),
        startedAtMs = stoppedMs - 7_000_000L,
        stoppedAtMs = stoppedMs,
    )
}

class PersonalHighlightsServiceTest :
    FunSpec({
        var tempDir: Path? = null
        var handle: DatabaseHandle? = null

        beforeTest {
            val dir = Files.createTempDirectory("miru-personal-highlights-test-")
            tempDir = dir
            handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
        }

        afterTest {
            handle?.close()
            tempDir?.toFile()?.deleteRecursively()
        }

        fun db(): DatabaseHandle = checkNotNull(handle)

        suspend fun seedTopology(h: DatabaseHandle) {
            val servers = ExposedMediaServerRepository(h)
            val users = ExposedUserRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val library = ExposedLibraryRepository(h)

            servers
                .upsert(MediaServerRecord("srv-1", "Plex 1", "PLEX", "mach-1", "http://plex1", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            users
                .upsert(UserRecord("u-1", "srv-1", "ext-1", "alice", createdAtMs = 1L, updatedAtMs = 1L))
                .shouldBeRight()
            accounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()
            accounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-1"), createdAtMs = 1L).shouldBeRight()
            prefs
                .upsert(UserPreferencesRecord(accountId = "acc-alice", timeZone = "America/New_York", updatedAtMs = 1L))
                .shouldBeRight()
            library.upsertSection(LibrarySectionRecord("srv-1", "sec-1", "Movies", "movie", updatedAtMs = 1L)).shouldBeRight()
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-h1",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Halloween",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()
        }

        test("lazy-materializes snapshot with 24h TTL, enriches mediaAvailable, and refreshes on expiry or relink") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val statsCache = StatsResultCache()
            val accounts =
                ExposedAuthAccountRepository(h).invalidatingStats(
                    cache = statsCache,
                    onAccountLinksChanged = { accountId -> snapshots.deleteByViewerScopeKey(accountViewerScopeKey(accountId)) },
                )
            val library = ExposedLibraryRepository(h)

            history.insert(seedHighlightPlay("p1", "srv-1", "u-1", "rk-h1", "Halloween", "2024-10-31T22:00:00Z", 1978)).shouldBeRight()
            history.insert(seedHighlightPlay("p2", "srv-1", "u-1", "rk-h1", "Halloween", "2025-10-31T22:00:00Z", 1978)).shouldBeRight()

            var nowMs = Instant.parse("2026-10-15T15:00:00Z").toEpochMilli()
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    libraryRepository = library,
                    clock = { nowMs },
                )
            val principal =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                    authSource = AuthSource.SESSION_COOKIE,
                )

            val first = service.getCurrentHighlights(principal).shouldBeRight()
            first.window shouldBe "halloween"
            first.title shouldBe "Spooky Season"
            first.theme shouldBe "halloween"
            first.isYearInReviewSeason shouldBe false
            first.yearInReviewYear shouldBe 2025
            first.computedAtMs shouldBe nowMs
            first.patterns.shouldNotBeEmpty()
            first.patterns.first().mediaRef?.mediaAvailable shouldBe true

            val cachedRow = snapshots.find("account:acc-alice", "2026:halloween", "America/New_York").shouldBeRight().shouldNotBeNull()
            cachedRow.detectorVersion shouldBe CURRENT_HIGHLIGHTS_DETECTOR_VERSION

            // Advance 2 hours (within 24h TTL) -> served from cache with original computedAtMs
            val firstComputedAt = nowMs
            nowMs += 2L * 3_600_000L
            val cachedResp = service.getCurrentHighlights(principal).shouldBeRight()
            cachedResp.computedAtMs shouldBe firstComputedAt

            // Advance past 24h TTL -> recomputes with updated computedAtMs
            nowMs += 25L * 3_600_000L
            val refreshedResp = service.getCurrentHighlights(principal).shouldBeRight()
            refreshedResp.computedAtMs shouldBe nowMs

            // Account relink invalidates snapshots
            accounts.replaceLinkedMediaUserIds("acc-alice", setOf("u-1"), createdAtMs = nowMs).shouldBeRight()
            snapshots.find("account:acc-alice", "2026:halloween", "America/New_York").shouldBeRight().shouldBeNull()
        }

        test("strictly personal: unlinked users and AUTH_MODE=NONE receive empty patterns; invalid tz returns ValidationError") {
            val h = db()
            seedTopology(h)
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = ExposedPlaybackHistoryRepository(h),
                    snapshotRepository = ExposedPersonalHighlightsSnapshotRepository(h),
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    clock = { Instant.parse("2026-12-15T12:00:00Z").toEpochMilli() },
                )

            val unlinked =
                MiruPrincipal(
                    accountId = "acc-unlinked",
                    username = "ghost",
                    role = MiruRole.USER,
                    linkedMediaUserIds = emptySet(),
                    authSource = AuthSource.SESSION_COOKIE,
                )
            val unlinkedResp = service.getCurrentHighlights(unlinked).shouldBeRight()
            unlinkedResp.window shouldBe "evergreen"
            unlinkedResp.theme.shouldBeNull()
            unlinkedResp.isYearInReviewSeason shouldBe true
            unlinkedResp.yearInReviewYear shouldBe 2026
            unlinkedResp.patterns.shouldBeEmpty()

            val noAuthUnlinked =
                MiruPrincipal(
                    accountId = SYSTEM_NOAUTH_ADMIN_ID,
                    username = SYSTEM_NOAUTH_ADMIN_USERNAME,
                    role = MiruRole.ADMIN,
                    linkedMediaUserIds = emptySet(),
                    authSource = AuthSource.NO_AUTH,
                )
            val noAuthUnlinkedResp = service.getCurrentHighlights(noAuthUnlinked).shouldBeRight()
            noAuthUnlinkedResp.patterns.shouldBeEmpty()
            noAuthUnlinkedResp.window shouldBe "evergreen"

            val noAuthLinked =
                noAuthUnlinked.copy(linkedMediaUserIds = setOf("u-1"))
            val noAuthLinkedResp = service.getCurrentHighlights(noAuthLinked).shouldBeRight()
            noAuthLinkedResp.window shouldBe "evergreen"
            noAuthLinkedResp.isYearInReviewSeason shouldBe true
            noAuthLinkedResp.yearInReviewYear shouldBe 2026

            val invalidTz = service.getCurrentHighlights(unlinked, tzRaw = "Mars/Olympus_Mons").shouldBeLeft()
            invalidTz.shouldBeInstanceOf<MiruError.ValidationError>()
            invalidTz.fieldErrors.keys shouldBe setOf("tz")
        }

        test("nightly personal_highlights_refresh job runs via ScheduledJobService using user_preferences.time_zone") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val jobsRepo = ExposedScheduledJobRepository(h)

            history.insert(seedHighlightPlay("p1", "srv-1", "u-1", "rk-h1", "Halloween", "2024-10-31T22:00:00Z", 1978)).shouldBeRight()
            history.insert(seedHighlightPlay("p2", "srv-1", "u-1", "rk-h1", "Halloween", "2025-10-31T22:00:00Z", 1978)).shouldBeRight()

            val fixedNow = Instant.parse("2026-10-15T03:15:00Z").toEpochMilli()
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = prefs,
                    libraryRepository = ExposedLibraryRepository(h),
                    clock = { fixedNow },
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val definitions =
                    listOf(
                        ScheduledJobDefinition(
                            id = "personal_highlights_refresh",
                            name = "Personal Highlights Refresh",
                            description = "Refreshes personal highlights snapshots.",
                            category = "analytics",
                            defaultCron = "15 5 * * *",
                            action = { service.refreshCurrentSnapshots() },
                        ),
                    )
                val scheduler = ScheduledJobService(repository = jobsRepo, definitions = definitions, scope = scope, clock = { fixedNow })
                val run = scheduler.triggerManualRun("personal_highlights_refresh").shouldBeRight()
                run.status.name shouldBe "SUCCEEDED"
                run.summary.shouldNotBeNull() shouldContain "Refreshed 1 personal highlights snapshot"

                val saved = snapshots.find("account:acc-alice", "2026:halloween", "America/New_York").shouldBeRight().shouldNotBeNull()
                saved.computedAtMs shouldBe fixedNow
                saved.detectorVersion shouldBe CURRENT_HIGHLIGHTS_DETECTOR_VERSION
                CURRENT_HIGHLIGHTS_DETECTOR_VERSION shouldBe 10

                val alice =
                    MiruPrincipal(
                        accountId = "acc-alice",
                        username = "alice",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-1"),
                    )
                val current = service.getCurrentHighlights(alice).shouldBeRight()
                current.window shouldBe "halloween"
                current.windowKey shouldBe "2026:halloween"
                current.patterns.shouldNotBeEmpty()
                current.patterns.all { !it.eyebrow.isNullOrBlank() } shouldBe true
                current.patterns.first().mediaRef.shouldNotBeNull().thumbPath shouldBe "/thumb/rk-h1"
            } finally {
                scope.cancel()
            }
        }

        test("resolves stale episode ratingKey in cached personal_highlights_snapshots to live show target at read time") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val library = ExposedLibraryRepository(h)

            library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "2",
                        title = "TV Shows",
                        sectionType = "show",
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-live-mentalist",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "The Mentalist",
                            grandparentRatingKey = "show-mentalist",
                            thumbPath = "/library/metadata/show-mentalist/thumb/99",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            val fixedNow = Instant.parse("2026-08-20T12:00:00Z").toEpochMilli()
            val windowKey =
                snapshotWindowKey(java.time.LocalDate.of(2026, 8, 20), CalendarHighlightWindow.EVERGREEN)
            val stalePayload =
                PersonalHighlightsSnapshotPayload(
                    window = "evergreen",
                    title = "Highlights & Patterns",
                    theme = null,
                    patterns =
                        listOf(
                            StoredWrappedPattern(
                                id = "busiest_single_day:2026-08-18",
                                kind = "busiest_single_day",
                                family = "habits",
                                eyebrow = "Busiest Day",
                                surpriseScore = 88.0,
                                headline = "Aug 18 Marathon",
                                subtitle = "6 hours watching The Mentalist",
                                metricLabel = "6 hrs",
                                mediaRef =
                                    StoredWrappedPatternMediaRef(
                                        serverId = "srv-1",
                                        ratingKey = "ep-stale-recycled",
                                        mediaType = "show",
                                        title = "The Mentalist",
                                        thumbPath = "/library/metadata/ep-stale-recycled/thumb/1",
                                    ),
                            ),
                        ),
                )
            snapshots
                .upsert(
                    PersonalHighlightsSnapshotRecord(
                        viewerScopeKey = "account:acc-alice",
                        windowKey = windowKey,
                        timeZoneId = "America/New_York",
                        detectorVersion = CURRENT_HIGHLIGHTS_DETECTOR_VERSION,
                        payloadJson = MiruJson.encodeToString(PersonalHighlightsSnapshotPayload.serializer(), stalePayload),
                        computedAtMs = fixedNow - 1_000L,
                        sourcePlayCount = 10L,
                        sourceMaxStoppedAtMs = fixedNow - 2_000L,
                    ),
                ).shouldBeRight()

            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = prefs,
                    libraryRepository = library,
                    clock = { fixedNow },
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )
            val response = service.getCurrentHighlights(alice).shouldBeRight()
            val mediaRef = response.patterns.single().mediaRef.shouldNotBeNull()
            mediaRef.ratingKey shouldBe "show-mentalist"
            mediaRef.serverId shouldBe "srv-1"
            mediaRef.mediaAvailable shouldBe true
            mediaRef.thumbUrl shouldBe "/api/v1/media/show-mentalist/thumb?serverId=srv-1"
            mediaRef.thumbPath.shouldBeNull()
        }

        test("rotates evergreen highlights deterministically per local day from cached pool without recomputing") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val library = ExposedLibraryRepository(h)

            // Seed rich evergreen history producing > 3 qualifying highlights across 4 families
            val oldAddedMs = Instant.parse("2022-01-01T00:00:00Z").toEpochMilli()
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-e1",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Inception",
                            addedAtMs = oldAddedMs,
                            updatedAtMs = oldAddedMs,
                            genres = listOf("Sci-Fi"),
                            directors = listOf("Christopher Nolan"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-e2",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Interstellar",
                            addedAtMs = oldAddedMs,
                            updatedAtMs = oldAddedMs,
                            genres = listOf("Sci-Fi"),
                            directors = listOf("Christopher Nolan"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-e3",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Tenet",
                            addedAtMs = oldAddedMs,
                            updatedAtMs = oldAddedMs,
                            genres = listOf("Sci-Fi"),
                            directors = listOf("Christopher Nolan"),
                        ),
                    ),
                ).shouldBeRight()

            // Prior play > 2y ago for Long Time No See + 6-day streak + night owl + dust collector + director/genre + data streamed
            history.insert(seedHighlightPlay("p-old", "srv-1", "u-1", "rk-e1", "Inception", "2023-01-10T20:00:00Z", 2010)).shouldBeRight()
            history.insert(seedHighlightPlay("p-1", "srv-1", "u-1", "rk-e1", "Inception", "2026-05-15T14:00:00Z", 2010)).shouldBeRight()
            history.insert(seedHighlightPlay("p-2", "srv-1", "u-1", "rk-e2", "Interstellar", "2026-05-14T14:00:00Z", 2014)).shouldBeRight()
            history.insert(seedHighlightPlay("p-3", "srv-1", "u-1", "rk-e3", "Tenet", "2026-05-13T14:00:00Z", 2020)).shouldBeRight()
            history.insert(seedHighlightPlay("p-4", "srv-1", "u-1", "rk-e4", "Dunkirk", "2026-05-12T14:00:00Z", 2017)).shouldBeRight()
            history.insert(seedHighlightPlay("p-5", "srv-1", "u-1", "rk-e5", "Memento", "2026-05-11T07:30:00Z", 2000)).shouldBeRight()
            history.insert(seedHighlightPlay("p-6", "srv-1", "u-1", "rk-e6", "Prestige", "2026-05-10T14:00:00Z", 2006)).shouldBeRight()

            // 2026-05-15 18:00 America/New_York = 22:00 UTC
            var nowMs = Instant.parse("2026-05-15T22:00:00Z").toEpochMilli()
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = ExposedAuthAccountRepository(h),
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    libraryRepository = library,
                    clock = { nowMs },
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )

            val day1First = service.getCurrentHighlights(alice).shouldBeRight()
            day1First.window shouldBe "evergreen"
            day1First.patterns shouldHaveSize 3
            day1First.patterns.map { it.family }.distinct() shouldHaveSize 3
            val initialComputedAt = day1First.computedAtMs

            // Persisted v7 snapshot holds the full candidate pool
            val savedRow = snapshots.find("account:acc-alice", "2026-05:evergreen", "America/New_York").shouldBeRight().shouldNotBeNull()
            val decoded = MiruJson.decodeFromString<PersonalHighlightsSnapshotPayload>(savedRow.payloadJson)
            decoded.evergreenCandidates.size shouldBeGreaterThan 3

            // Same local day 1 hour later (23:00 UTC = 19:00 EDT) -> exact same selection, cached
            nowMs += 3_600_000L
            val day1Second = service.getCurrentHighlights(alice).shouldBeRight()
            day1Second.computedAtMs shouldBe initialComputedAt
            day1Second.patterns.map { it.id } shouldBe day1First.patterns.map { it.id }

            // Cross local midnight into May 16 while still inside 24h TTL (10:00 UTC = 06:00 EDT, only 12h after initialComputedAt)
            nowMs = Instant.parse("2026-05-16T10:00:00Z").toEpochMilli()
            val day2Cached = service.getCurrentHighlights(alice).shouldBeRight()
            day2Cached.computedAtMs shouldBe initialComputedAt
            day2Cached.patterns shouldHaveSize 3
            day2Cached.patterns.map { it.family }.distinct() shouldHaveSize 3

            // Across 14 local days within the evergreen window, selections rotate across the pool
            val seenSelections = LinkedHashSet<List<String>>()
            seenSelections += day1First.patterns.map { it.id }
            seenSelections += day2Cached.patterns.map { it.id }
            for (day in 17..30) {
                nowMs = Instant.parse("2026-05-${day.toString().padStart(2, '0')}T15:00:00Z").toEpochMilli()
                val resp = service.getCurrentHighlights(alice).shouldBeRight()
                resp.patterns shouldHaveSize 3
                resp.patterns.map { it.family }.distinct() shouldHaveSize 3
                seenSelections += resp.patterns.map { it.id }
            }
            seenSelections.size shouldBeGreaterThan 1
        }

        test("preserves seasonal priority with evergreen backfill and auto-refreshes stale v6 snapshots") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val library = ExposedLibraryRepository(h)

            // Seed a stale v6 snapshot that must be ignored and recomputed as v7
            val fixedNow = Instant.parse("2026-10-15T15:00:00Z").toEpochMilli()
            snapshots
                .upsert(
                    PersonalHighlightsSnapshotRecord(
                        viewerScopeKey = "account:acc-alice",
                        windowKey = "2026:halloween",
                        timeZoneId = "America/New_York",
                        detectorVersion = 6,
                        payloadJson = """{"window":"evergreen","title":"Stale","patterns":[]}""",
                        computedAtMs = fixedNow - 60_000L,
                        sourcePlayCount = 1L,
                        sourceMaxStoppedAtMs = fixedNow - 120_000L,
                    ),
                ).shouldBeRight()

            // Seed 1 seasonal Halloween highlight (last year Oct 31) + rich evergreen pool
            val oldAddedMs = Instant.parse("2022-01-01T00:00:00Z").toEpochMilli()
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-ev1",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Inception",
                            addedAtMs = oldAddedMs,
                            updatedAtMs = oldAddedMs,
                            directors = listOf("Christopher Nolan"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-ev2",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Interstellar",
                            addedAtMs = oldAddedMs,
                            updatedAtMs = oldAddedMs,
                            directors = listOf("Christopher Nolan"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-ev3",
                            sectionKey = "sec-1",
                            mediaType = "movie",
                            title = "Tenet",
                            addedAtMs = oldAddedMs,
                            updatedAtMs = oldAddedMs,
                            directors = listOf("Christopher Nolan"),
                        ),
                    ),
                ).shouldBeRight()
            history.insert(seedHighlightPlay("p-h1", "srv-1", "u-1", "rk-h1", "Halloween", "2025-10-31T21:00:00Z", 1978)).shouldBeRight()
            history.insert(seedHighlightPlay("p-old", "srv-1", "u-1", "rk-ev1", "Inception", "2023-01-10T20:00:00Z", 2010)).shouldBeRight()
            history.insert(seedHighlightPlay("p-1", "srv-1", "u-1", "rk-ev1", "Inception", "2026-10-15T14:00:00Z", 2010)).shouldBeRight()
            history.insert(seedHighlightPlay("p-2", "srv-1", "u-1", "rk-ev2", "Interstellar", "2026-10-14T14:00:00Z", 2014)).shouldBeRight()
            history.insert(seedHighlightPlay("p-3", "srv-1", "u-1", "rk-ev3", "Tenet", "2026-10-13T14:00:00Z", 2020)).shouldBeRight()
            history.insert(seedHighlightPlay("p-4", "srv-1", "u-1", "rk-ev4", "Dunkirk", "2026-10-12T14:00:00Z", 2017)).shouldBeRight()
            history.insert(seedHighlightPlay("p-5", "srv-1", "u-1", "rk-ev5", "Memento", "2026-10-11T07:30:00Z", 2000)).shouldBeRight()

            var nowMs = fixedNow
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = ExposedAuthAccountRepository(h),
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    libraryRepository = library,
                    clock = { nowMs },
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )

            val first = service.getCurrentHighlights(alice).shouldBeRight()
            first.window shouldBe "halloween"
            first.theme shouldBe "halloween"
            first.computedAtMs shouldBe fixedNow
            first.patterns shouldHaveSize 3
            first.patterns.first().kind shouldBe "timely_halloween_last_year"
            first.patterns.first().theme shouldBe "halloween"

            val upgradedRow = snapshots.find("account:acc-alice", "2026:halloween", "America/New_York").shouldBeRight().shouldNotBeNull()
            upgradedRow.detectorVersion shouldBe CURRENT_HIGHLIGHTS_DETECTOR_VERSION
            val decoded = MiruJson.decodeFromString<PersonalHighlightsSnapshotPayload>(upgradedRow.payloadJson)
            decoded.seasonalCandidates shouldHaveSize 1
            decoded.evergreenCandidates.size shouldBeGreaterThan 3

            val backfillSets = LinkedHashSet<List<String>>()
            backfillSets += first.patterns.drop(1).map { it.id }
            for (day in 16..31) {
                nowMs = Instant.parse("2026-10-${day.toString().padStart(2, '0')}T15:00:00Z").toEpochMilli()
                val resp = service.getCurrentHighlights(alice).shouldBeRight()
                resp.window shouldBe "halloween"
                resp.patterns shouldHaveSize 3
                resp.patterns.first().kind shouldBe "timely_halloween_last_year"
                resp.patterns.first().theme shouldBe "halloween"
                val backfilled = resp.patterns.drop(1)
                backfilled.all { it.theme == null } shouldBe true
                backfilled.map { it.family }.distinct() shouldHaveSize backfilled.size
                backfillSets += backfilled.map { it.id }
            }
            backfillSets.size shouldBeGreaterThan 1
        }

        test("deduplicates year-tagged movie across cached seasonal and evergreen snapshot pools") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val library = ExposedLibraryRepository(h)

            // Halloween (1978) triggers Last Halloween (explicit dedupeKey) + Night Owl (mediaRef fallback with year)
            history.insert(seedHighlightPlay("p-h1", "srv-1", "u-1", "rk-h1", "Halloween", "2025-10-31T21:00:00Z", 1978)).shouldBeRight()
            history.insert(seedHighlightPlay("p-no", "srv-1", "u-1", "rk-h1", "Halloween", "2026-10-14T06:30:00Z", 1978)).shouldBeRight()
            history.insert(seedHighlightPlay("p-alt", "srv-1", "u-1", "rk-alt", "Alien", "2026-10-13T18:00:00Z", 1979)).shouldBeRight()

            var nowMs = Instant.parse("2026-10-15T15:00:00Z").toEpochMilli()
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = ExposedAuthAccountRepository(h),
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    libraryRepository = library,
                    clock = { nowMs },
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )

            // Verify across multiple local days from the cached snapshot payload
            for (day in 15..25) {
                nowMs = Instant.parse("2026-10-${day.toString().padStart(2, '0')}T15:00:00Z").toEpochMilli()
                val resp = service.getCurrentHighlights(alice).shouldBeRight()
                resp.patterns.first().kind shouldBe "timely_halloween_last_year"
                resp.patterns.none { it.kind == "night_owl" } shouldBe true
            }
        }

        test("Festive window resolves show-level and media-graph fallback metadata for TV-only and upgraded/imported history") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val library = ExposedLibraryRepository(h)

            // Cache live episodes with show-level genres/studio + one live upgraded movie under a new ratingKey
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-live-1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "Ted Lasso",
                            grandparentRatingKey = "show-1",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            genres = listOf("Comedy"),
                            studio = "Apple TV+",
                            metadataSyncedAtMs = 2_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "ep-live-2",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Pilot",
                            grandparentTitle = "Gravity Falls",
                            grandparentRatingKey = "show-2",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            genres = listOf("Animation", "Family"),
                            studio = "Disney",
                            metadataSyncedAtMs = 2_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "mov-live-new",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Paddington",
                            year = 2014,
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            genres = listOf("Family", "Comedy"),
                            studio = "StudioCanal",
                            metadataSyncedAtMs = 2_000L,
                        ),
                    ),
                ).shouldBeRight()

            // History references:
            // 1. Live cached episode (direct hit via propagated show genres)
            // 2. Imported/replaced episode with old ratingKey (resolved via Canonical Media Graph -> live show -> findShowEnrichedMetadata)
            // 3. Imported/upgraded movie with old ratingKey (resolved via Canonical Media Graph -> live movie -> findEnrichedMetadata)
            val epPlay1 =
                seedHighlightPlay("p-ep1", "srv-1", "u-1", "ep-live-1", "Pilot", "2026-06-10T20:00:00Z", 2020)
                    .let {
                        it.copy(
                            media = it.media.copy(mediaType = "episode", grandparentTitle = "Ted Lasso", parentIndex = 1, mediaIndex = 1),
                        )
                    }
            val epPlay2 =
                seedHighlightPlay("p-ep2", "srv-1", "u-1", "ep-old-imported", "Tourist Trapped", "2026-07-10T20:00:00Z", 2012)
                    .let {
                        it.copy(
                            media =
                                it.media.copy(
                                    mediaType = "episode",
                                    grandparentTitle = "Gravity Falls",
                                    parentIndex = 1,
                                    mediaIndex = 1,
                                ),
                        )
                    }
            val movPlay =
                seedHighlightPlay("p-mov1", "srv-1", "u-1", "mov-old-imported", "Paddington", "2026-08-10T20:00:00Z", 2014)

            history.insert(epPlay1).shouldBeRight()
            history.insert(epPlay2).shouldBeRight()
            history.insert(movPlay).shouldBeRight()

            val fixedNow = Instant.parse("2026-12-08T10:00:00Z").toEpochMilli()
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = ExposedAuthAccountRepository(h),
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    libraryRepository = library,
                    clock = { fixedNow },
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )

            val resp = service.getCurrentHighlights(alice, tzRaw = "Europe/Chisinau").shouldBeRight()
            resp.window shouldBe "festive"
            resp.title shouldBe "Festive Season"
            resp.theme shouldBe "festive"
            resp.patterns.any { it.kind == "timely_festive_cozy_genre" } shouldBe true
        }

        test("refreshCurrentSnapshots clears stale browser-timezone snapshots for Auto-timezone accounts") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val snapshots = ExposedPersonalHighlightsSnapshotRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val library = ExposedLibraryRepository(h)

            // Leave Alice on Auto timezone (timeZone = null)
            prefs
                .upsert(
                    UserPreferencesRecord(
                        accountId = "acc-alice",
                        timeZone = null,
                        updatedAtMs = 2_000L,
                    ),
                ).shouldBeRight()

            history.insert(seedHighlightPlay("p-f1", "srv-1", "u-1", "rk-f1", "Elf", "2025-12-24T20:00:00Z", 2003)).shouldBeRight()

            val fixedNow = Instant.parse("2026-12-08T05:15:00Z").toEpochMilli()
            // Pre-seed a stale evergreen snapshot under browser-supplied ?tz=Europe/Chisinau
            val stalePayload =
                PersonalHighlightsSnapshotPayload(
                    window = "evergreen",
                    title = "Highlights & Patterns",
                    theme = null,
                )
            snapshots
                .upsert(
                    PersonalHighlightsSnapshotRecord(
                        viewerScopeKey = "account:acc-alice",
                        windowKey = "2026:festive",
                        timeZoneId = "Europe/Chisinau",
                        detectorVersion = CURRENT_HIGHLIGHTS_DETECTOR_VERSION,
                        payloadJson = MiruJson.encodeToString(stalePayload),
                        computedAtMs = fixedNow - 60_000L,
                        sourcePlayCount = 1L,
                        sourceMaxStoppedAtMs = null,
                    ),
                ).shouldBeRight()

            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = snapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = prefs,
                    libraryRepository = library,
                    clock = { fixedNow },
                )

            service.refreshCurrentSnapshots().shouldBeRight() shouldContain "Refreshed 1 personal highlights snapshot"

            // Stale browser-timezone snapshot was cleared so next request recomputes Festive Season
            snapshots.find("account:acc-alice", "2026:festive", "Europe/Chisinau").shouldBeRight() shouldBe null
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )
            val fresh = service.getCurrentHighlights(alice, tzRaw = "Europe/Chisinau").shouldBeRight()
            fresh.window shouldBe "festive"
            fresh.title shouldBe "Festive Season"
        }

        test("rejects arbitrary fixed-offset tz values, ignores legacy non-IANA stored prefs, and bounds snapshots per viewer") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)
            val accounts = ExposedAuthAccountRepository(h)
            val prefs = ExposedUserPreferencesRepository(h)
            val boundedSnapshots = ExposedPersonalHighlightsSnapshotRepository(h, maxSnapshotsPerViewer = 3)

            val fixedNow = Instant.parse("2026-10-25T15:00:00Z").toEpochMilli()
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = boundedSnapshots,
                    authAccountRepository = accounts,
                    userPreferencesRepository = prefs,
                    clock = { fixedNow },
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )

            // Reject arbitrary fixed offsets and abbreviations outside ZoneId.getAvailableZoneIds()
            for (badTz in listOf("+00:00:01", "+02:00", "-05:00", "UTC+2", "GMT+03:00", "Z")) {
                service
                    .getCurrentHighlights(alice, tzRaw = badTz)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }

            // Legacy non-IANA stored preference is safely ignored (falls back to UTC)
            prefs.upsert(UserPreferencesRecord(accountId = "acc-alice", timeZone = "+00:00:01", updatedAtMs = 1_000L)).shouldBeRight()
            service.getCurrentHighlights(alice, tzRaw = null).shouldBeRight()
            boundedSnapshots.find("account:acc-alice", "2026:halloween", "+00:00:01").shouldBeRight().shouldBeNull()

            // Bound persistent snapshot rows per viewer_scope_key (evicts oldest beyond maxSnapshotsPerViewer = 3)
            val zones = listOf("UTC", "America/New_York", "Europe/London", "Asia/Tokyo", "Australia/Sydney")
            zones.forEachIndexed { idx, tzId ->
                boundedSnapshots
                    .upsert(
                        PersonalHighlightsSnapshotRecord(
                            viewerScopeKey = "account:acc-bounded",
                            windowKey = "2026:halloween",
                            timeZoneId = tzId,
                            detectorVersion = CURRENT_HIGHLIGHTS_DETECTOR_VERSION,
                            payloadJson = """{"window":"halloween","title":"Spooky Season"}""",
                            computedAtMs = 10_000L + idx * 1_000L,
                            sourcePlayCount = 1L,
                            sourceMaxStoppedAtMs = 9_000L,
                        ),
                    ).shouldBeRight()
            }
            boundedSnapshots.find("account:acc-bounded", "2026:halloween", "UTC").shouldBeRight().shouldBeNull()
            boundedSnapshots.find("account:acc-bounded", "2026:halloween", "America/New_York").shouldBeRight().shouldBeNull()
            boundedSnapshots.find("account:acc-bounded", "2026:halloween", "Europe/London").shouldBeRight().shouldNotBeNull()
            boundedSnapshots.find("account:acc-bounded", "2026:halloween", "Asia/Tokyo").shouldBeRight().shouldNotBeNull()
            boundedSnapshots.find("account:acc-bounded", "2026:halloween", "Australia/Sydney").shouldBeRight().shouldNotBeNull()
        }

        test(
            "bounds raw history loading, preserves LongTimeNoSee via priorSummary, " +
                "coalesces cold bursts, and upserts at BACKGROUND priority",
        ) {
            val h = db()
            seedTopology(h)
            val rawHistory = ExposedPlaybackHistoryRepository(h)
            val rawSnapshots = ExposedPersonalHighlightsSnapshotRepository(h)

            // Seed an ancient play (2022) + 5 recent plays (May 2026, EVERGREEN window)
            val seededPlays =
                listOf(
                    seedHighlightPlay("p-old", "srv-1", "u-1", "rk-h1", "Inception", "2022-01-10T20:00:00Z", 2010),
                    seedHighlightPlay("p-1", "srv-1", "u-1", "rk-h1", "Inception", "2026-05-15T14:00:00Z", 2010),
                    seedHighlightPlay("p-2", "srv-1", "u-1", "rk-2", "Interstellar", "2026-05-14T14:00:00Z", 2014),
                    seedHighlightPlay("p-3", "srv-1", "u-1", "rk-3", "Tenet", "2026-05-13T14:00:00Z", 2020),
                    seedHighlightPlay("p-4", "srv-1", "u-1", "rk-4", "Dunkirk", "2026-05-12T14:00:00Z", 2017),
                    seedHighlightPlay("p-5", "srv-1", "u-1", "rk-5", "Memento", "2026-05-11T14:00:00Z", 2000),
                )
            seededPlays.forEach { rawHistory.insert(it).shouldBeRight() }

            val listCalls = AtomicInteger(0)
            var observedFromMs = -1L
            var observedMaxRows: Int? = null
            var observedLoadedCount = -1
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val instrumentedHistory =
                object : AnalyticsQueryRepository by rawHistory {
                    override suspend fun listPersonalPlaysForPatterns(
                        userIds: Set<String>,
                        fromMs: Long,
                        toMs: Long,
                        maxRows: Int?,
                    ): Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>> {
                        listCalls.incrementAndGet()
                        observedFromMs = fromMs
                        observedMaxRows = maxRows
                        started.complete(Unit)
                        release.await()
                        return rawHistory.listPersonalPlaysForPatterns(userIds, fromMs, toMs, maxRows).also { res ->
                            res.onRight { observedLoadedCount = it.size }
                        }
                    }
                }

            var observedUpsertPriority: WritePriority? = null
            val instrumentedSnapshots =
                object : PersonalHighlightsSnapshotRepository by rawSnapshots {
                    override suspend fun upsert(
                        record: PersonalHighlightsSnapshotRecord,
                    ): Either<MiruError.PersistenceError, PersonalHighlightsSnapshotRecord> {
                        observedUpsertPriority = currentCoroutineContext()[DbWritePriorityContext]?.priority
                        return rawSnapshots.upsert(record)
                    }
                }

            val fixedNow = Instant.parse("2026-05-15T22:00:00Z").toEpochMilli()
            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = instrumentedHistory,
                    snapshotRepository = instrumentedSnapshots,
                    authAccountRepository = ExposedAuthAccountRepository(h),
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    libraryRepository = ExposedLibraryRepository(h),
                    clock = { fixedNow },
                    readBulkhead = AnalyticsReadBulkhead(maxConcurrent = 1, acquireTimeoutMs = 0L),
                    maxPlaysLoaded = 4,
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )

            // 6 concurrent cold requests coalesce into ONE compute + ONE bulkhead permit (maxConcurrent = 1!)
            val results =
                coroutineScope {
                    val deferreds = (1..6).map { async(Dispatchers.Default) { service.getCurrentHighlights(alice) } }
                    withTimeout(5_000L) { started.await() }
                    delay(100L)
                    release.complete(Unit)
                    deferreds.awaitAll()
                }

            listCalls.get() shouldBe 1
            observedFromMs shouldBeGreaterThan 0L
            observedMaxRows shouldBe 4
            observedLoadedCount shouldBe 4
            observedUpsertPriority shouldBe WritePriority.BACKGROUND

            results.forEach { res ->
                val hl = res.shouldBeRight()
                hl.window shouldBe "evergreen"
                // Ancient 2022 Inception watch was NOT loaded as a raw row, yet LongTimeNoSee still fires via SQL priorSummary!
                hl.patterns.any { it.kind == "long_time_no_see" } shouldBe true
            }
        }

        test("preserves exact play count across stopped_at_ms ties when maxPlaysLoaded truncates mid-tie") {
            val h = db()
            seedTopology(h)
            val history = ExposedPlaybackHistoryRepository(h)

            // Seed 100 completed movies total so crossing #100 in the last 30d triggers the 100th-movie all-time milestone:
            // - 95 movies earlier in 2026-03
            // - 4 movies sharing the EXACT same tied stopped_at_ms (2026-04-01T12:00:00Z) with ids p-tie-1..p-tie-4
            // - 1 movie today (2026-05-15T14:00:00Z)
            // With maxPlaysLoaded = 3, boundedPlays loads [p-tie-3, p-tie-4, p-today], splitting right through the tie!
            // Composite (stopped_at_ms, id) cursor must include p-tie-1 and p-tie-2 in priorSummary (97 total prior movies),
            // leaving ZERO dropped and ZERO double-counted plays so 97 + 3 = 100 fires the exact milestone!
            for (i in 1..95) {
                val day = (1 + (i % 25)).toString().padStart(2, '0')
                val hour = (i % 24).toString().padStart(2, '0')
                val idx = i.toString().padStart(3, '0')
                val iso = "2026-03-${day}T$hour:00:00Z"
                val play = seedHighlightPlay("p-early-$idx", "srv-1", "u-1", "rk-e-$i", "Early Movie $i", iso)
                history.insert(play).shouldBeRight()
            }
            val tiedIso = "2026-04-01T12:00:00Z"
            for (i in 1..4) {
                history.insert(seedHighlightPlay("p-tie-$i", "srv-1", "u-1", "rk-t-$i", "Tied Movie $i", tiedIso)).shouldBeRight()
            }
            history
                .insert(seedHighlightPlay("p-today", "srv-1", "u-1", "rk-today", "Milestone Movie", "2026-05-15T14:00:00Z"))
                .shouldBeRight()

            val fixedNow = Instant.parse("2026-05-15T22:00:00Z").toEpochMilli()
            val bounded =
                history
                    .listPersonalPlaysForPatterns(
                        userIds = setOf("u-1"),
                        fromMs = Instant.parse("2025-05-01T00:00:00Z").toEpochMilli(),
                        toMs = fixedNow,
                        maxRows = 3,
                    ).shouldBeRight()
            bounded.map { it.playId } shouldBe listOf("p-tie-3", "p-tie-4", "p-today")

            val priorSummary =
                history
                    .summarizePersonalPriorHistoryForPatterns(
                        userIds = setOf("u-1"),
                        beforeMs = bounded.first().stoppedAtMs,
                        timeZone = java.time.ZoneOffset.UTC,
                        includePriorGenresFromCache = false,
                        beforePlayId = bounded.first().playId,
                    ).shouldBeRight()
                    .shouldNotBeNull()
            priorSummary.completedMovieCount shouldBe 97
            (priorSummary.completedMovieCount + bounded.size) shouldBe 100

            val service =
                PersonalHighlightsService(
                    analyticsQueryRepository = history,
                    snapshotRepository = ExposedPersonalHighlightsSnapshotRepository(h),
                    authAccountRepository = ExposedAuthAccountRepository(h),
                    userPreferencesRepository = ExposedUserPreferencesRepository(h),
                    libraryRepository = ExposedLibraryRepository(h),
                    clock = { fixedNow },
                    maxPlaysLoaded = 3,
                )
            val alice =
                MiruPrincipal(
                    accountId = "acc-alice",
                    username = "alice",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-1"),
                )
            val highlights = service.getCurrentHighlights(alice, tzRaw = "UTC").shouldBeRight()
            highlights.window shouldBe "evergreen"
            val milestone = highlights.patterns.firstOrNull { it.kind == "all_time_milestone" }.shouldNotBeNull()
            milestone.headline shouldContain "100"
        }
    })
