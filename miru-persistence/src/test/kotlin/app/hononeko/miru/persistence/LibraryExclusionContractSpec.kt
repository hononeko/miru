package app.hononeko.miru.persistence

import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.CachingLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * Dual-DB contract suite for MRU-246 per-server excluded libraries across SQLite and PostgreSQL:
 * repository CRUD, snapshot caching, stats cache invalidation, and `ExposedLibraryRepository`
 * query-level filtering (sections, Storage ROI, Stale Media, metadata enrichment, and reversibility).
 */
@Suppress("LongMethod")
internal fun libraryExclusionContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        test("LibraryExclusionRepository supports CRUD, snapshot caching, stats cache invalidation, and cascade delete") {
            val db = handleProvider()
            val servers = ExposedMediaServerRepository(db)
            val baseRepo = ExposedLibraryExclusionRepository(db)
            val statsCache = StatsResultCache(maxEntries = 16, ttlMs = 60_000L)
            val cachedRepo = CachingLibraryExclusionRepository(baseRepo).invalidatingStats(statsCache)

            val srv1 = "srv-excl-crud-1"
            val srv2 = "srv-excl-crud-2"
            servers
                .upsert(
                    MediaServerRecord(
                        id = srv1,
                        slug = "excl-crud-1",
                        name = "Exclusion Plex 1",
                        serverType = "PLEX",
                        machineId = "mach-excl-crud-1",
                        baseUrl = "http://plex1.local:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            servers
                .upsert(
                    MediaServerRecord(
                        id = srv2,
                        slug = "excl-crud-2",
                        name = "Exclusion Jellyfin 2",
                        serverType = "JELLYFIN",
                        machineId = "mach-excl-crud-2",
                        baseUrl = "http://jf2.local:8096",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val genBefore = statsCache.currentGeneration()

            // Replace trims blanks, persists both servers independently, and invalidates stats cache.
            cachedRepo.replaceForServer(srv1, setOf(" 1 ", "3", "   "), 2_000L).shouldBeRight() shouldContainExactlyInAnyOrder
                listOf("1", "3")
            val genAfterFirst = statsCache.currentGeneration()
            (genAfterFirst > genBefore) shouldBe true

            cachedRepo.replaceForServer(srv2, setOf("sec-home"), 2_500L).shouldBeRight() shouldContainExactlyInAnyOrder
                listOf("sec-home")
            val genAfterSecond = statsCache.currentGeneration()
            (genAfterSecond > genAfterFirst) shouldBe true

            cachedRepo.findByServer(srv1).shouldBeRight() shouldContainExactlyInAnyOrder listOf("1", "3")
            cachedRepo.findByServer(srv2).shouldBeRight() shouldContainExactlyInAnyOrder listOf("sec-home")
            cachedRepo.countByServer().shouldBeRight().let { counts ->
                counts[srv1] shouldBe 2
                counts[srv2] shouldBe 1
            }
            cachedRepo.findAll().shouldBeRight().filter { it.serverId == srv1 || it.serverId == srv2 }.map {
                it.serverId to it.sectionKey
            } shouldContainExactlyInAnyOrder listOf(srv1 to "1", srv1 to "3", srv2 to "sec-home")

            // Replacing with a new set updates snapshot and invalidates stats cache.
            cachedRepo.replaceForServer(srv1, setOf("2"), 3_000L).shouldBeRight() shouldContainExactlyInAnyOrder listOf("2")
            cachedRepo.findByServer(srv1).shouldBeRight() shouldContainExactlyInAnyOrder listOf("2")
            (statsCache.currentGeneration() > genAfterSecond) shouldBe true

            // Clearing via empty set removes all rows for that server only.
            cachedRepo.replaceForServer(srv1, emptySet(), 4_000L).shouldBeRight().shouldBeEmpty()
            cachedRepo.findByServer(srv1).shouldBeRight().shouldBeEmpty()
            cachedRepo.findByServer(srv2).shouldBeRight() shouldContainExactlyInAnyOrder listOf("sec-home")

            // Re-seed and verify ON DELETE CASCADE when server is deleted.
            baseRepo.replaceForServer(srv1, setOf("1"), 5_000L).shouldBeRight()
            servers.delete(srv1).shouldBeRight()
            servers.delete(srv2).shouldBeRight()
            baseRepo.findByServer(srv1).shouldBeRight().shouldBeEmpty()
        }

        test("ExposedLibraryRepository filters excluded sections across sections, ROI, stale media, and metadata enrichment reversibly") {
            val db = handleProvider()
            val servers = ExposedMediaServerRepository(db)
            val users = ExposedUserRepository(db)
            val library = ExposedLibraryRepository(db)
            val history = ExposedPlaybackHistoryRepository(db)
            val exclusions = ExposedLibraryExclusionRepository(db)

            val serverId = "srv-excl-filter"
            servers
                .upsert(
                    MediaServerRecord(
                        id = serverId,
                        slug = "excl-filter",
                        name = "Filter Plex",
                        serverType = "PLEX",
                        machineId = "mach-excl-filter",
                        baseUrl = "http://filter.local:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            users
                .upsert(
                    UserRecord(
                        id = "u-excl-filter",
                        serverId = serverId,
                        externalUserId = "ext-excl-1",
                        username = "alice",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = serverId,
                        sectionKey = "sec-movies",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 1,
                        leafCount = 1,
                        totalSizeBytes = 10_000_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = serverId,
                        sectionKey = "sec-home",
                        title = "Home Videos",
                        sectionType = "movie",
                        itemCount = 1,
                        leafCount = 1,
                        totalSizeBytes = 25_000_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = serverId,
                            ratingKey = "rk-keep",
                            sectionKey = "sec-movies",
                            mediaType = "movie",
                            title = "Kept Movie",
                            tech = MediaItemTechRecord(fileSizeBytes = 10_000_000L, videoResolution = "4k"),
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            metadataSyncedAtMs = null,
                        ),
                        MediaItemCacheRecord(
                            serverId = serverId,
                            ratingKey = "rk-hide",
                            sectionKey = "sec-home",
                            mediaType = "movie",
                            title = "Excluded Home Video",
                            tech = MediaItemTechRecord(fileSizeBytes = 25_000_000L, videoResolution = "1080"),
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            metadataSyncedAtMs = null,
                        ),
                    ),
                ).shouldBeRight()

            // Existing playback history for the soon-to-be-excluded section must survive untouched.
            history
                .insert(
                    PlaybackHistoryRecord(
                        id = "hist-excl-home-1",
                        serverId = serverId,
                        userId = "u-excl-filter",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-hide",
                                mediaType = "movie",
                                title = "Excluded Home Video",
                                librarySectionKey = "sec-home",
                                durationMs = 600_000L,
                            ),
                        viewOffsetMs = 600_000L,
                        watchedDurationSec = 600,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 1_000L,
                        stoppedAtMs = 601_000L,
                    ),
                ).shouldBeRight()

            // Exclude "sec-home"
            exclusions.replaceForServer(serverId, setOf("sec-home"), 5_000L).shouldBeRight()

            // Section queries hide "sec-home", while findSectionsByServerIncludingExcluded retains both.
            library.findSectionsByServer(serverId).shouldBeRight().map { it.sectionKey } shouldContainExactly listOf("sec-movies")
            library.findAllSections().shouldBeRight().filter { it.serverId == serverId }.map { it.sectionKey } shouldContainExactly
                listOf("sec-movies")
            library.findSection(serverId, "sec-home").shouldBeRight().shouldBeNull()
            library.findSection(serverId, "sec-movies").shouldBeRight().shouldNotBeNull()
            library.findSectionsByKey("sec-home").shouldBeRight().filter { it.serverId == serverId }.shouldBeEmpty()
            library.findSectionsByServerIncludingExcluded(serverId).shouldBeRight().map { it.sectionKey } shouldContainExactlyInAnyOrder
                listOf("sec-movies", "sec-home")

            // Storage ROI excludes "sec-home" items.
            val roi = library.summarizeStorageRoi(serverId = serverId, sectionKey = null, fromMs = null).shouldBeRight()
            roi.map { it.sectionKey }.distinct() shouldContainExactly listOf("sec-movies")
            roi.sumOf { it.totalSizeBytes } shouldBe 10_000_000L

            // Stale media summary excludes "sec-home".
            val stale =
                library
                    .summarizeStaleMediaBySection(
                        serverId = serverId,
                        unwatchedCutoffMs = 100_000L,
                    ).shouldBeRight()
            stale.map { it.sectionKey } shouldContainExactly listOf("sec-movies")

            // Metadata enrichment counts skip "sec-home" (only rk-keep needs enrichment).
            library.countItemsNeedingMetadataEnrichment(serverId).shouldBeRight() shouldBe 1L
            library.findServerIdsNeedingMetadataEnrichment().shouldBeRight().contains(serverId) shouldBe true
            library.findSectionKeysNeedingMetadataEnrichment(serverId).shouldBeRight() shouldContainExactly listOf("sec-movies")

            // Rating-key lookup still resolves even for excluded items so live session filtering works for Jellyfin/Silo.
            library.findSectionKeyForRatingKey(serverId, "rk-hide").shouldBeRight() shouldBe "sec-home"
            library.findSectionKeyForRatingKey(serverId, "   ").shouldBeRight().shouldBeNull()

            // Excluding ALL sections removes server from metadata enrichment candidates.
            exclusions.replaceForServer(serverId, setOf("sec-home", "sec-movies"), 6_000L).shouldBeRight()
            library.countItemsNeedingMetadataEnrichment(serverId).shouldBeRight() shouldBe 0L
            library.findServerIdsNeedingMetadataEnrichment().shouldBeRight().contains(serverId) shouldBe false
            library.findSectionKeysNeedingMetadataEnrichment(serverId).shouldBeRight() shouldBe emptySet()

            // Re-enabling makes both sections visible again and preserves historical plays untouched.
            exclusions.replaceForServer(serverId, emptySet(), 7_000L).shouldBeRight()
            library.findSectionsByServer(serverId).shouldBeRight().map { it.sectionKey } shouldContainExactlyInAnyOrder
                listOf("sec-movies", "sec-home")
            library.summarizeStorageRoi(serverId = serverId, sectionKey = null, fromMs = null).shouldBeRight().sumOf {
                it.totalSizeBytes
            } shouldBe 35_000_000L

            servers.delete(serverId).shouldBeRight()
        }
    }
