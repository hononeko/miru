package app.hononeko.miru.analytics.service

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.analytics.patterns.CURRENT_HIGHLIGHTS_DETECTOR_VERSION
import app.hononeko.miru.analytics.patterns.CalendarHighlightWindow
import app.hononeko.miru.analytics.patterns.snapshotWindowKey
import app.hononeko.miru.analytics.persistence.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRecord
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.repository.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.scheduler.BuiltInScheduledJobs
import app.hononeko.miru.scheduler.ScheduledJobService
import app.hononeko.miru.scheduler.createBuiltInScheduledJobDefinitions
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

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
                    createBuiltInScheduledJobDefinitions(
                        sessionCleanupService = null,
                        mediaServerRegistry = null,
                        refreshPersonalHighlights = { service.refreshCurrentSnapshots() },
                    )
                definitions.map { it.id } shouldBe listOf(BuiltInScheduledJobs.PERSONAL_HIGHLIGHTS_REFRESH)
                definitions.first().defaultCron shouldBe "15 3 * * *"

                val scheduler = ScheduledJobService(repository = jobsRepo, definitions = definitions, scope = scope, clock = { fixedNow })
                val run = scheduler.triggerManualRun(BuiltInScheduledJobs.PERSONAL_HIGHLIGHTS_REFRESH).shouldBeRight()
                run.status.name shouldBe "SUCCEEDED"
                run.summary.shouldNotBeNull() shouldContain "Refreshed 1 personal highlights snapshot"

                val saved = snapshots.find("account:acc-alice", "2026:halloween", "America/New_York").shouldBeRight().shouldNotBeNull()
                saved.computedAtMs shouldBe fixedNow
                saved.detectorVersion shouldBe CURRENT_HIGHLIGHTS_DETECTOR_VERSION
                CURRENT_HIGHLIGHTS_DETECTOR_VERSION shouldBe 6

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
    })
