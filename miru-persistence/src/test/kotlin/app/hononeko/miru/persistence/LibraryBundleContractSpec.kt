package app.hononeko.miru.persistence

import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.CachingLibraryBundleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryBundleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

/**
 * Dual-DB (SQLite + PostgreSQL) contract spec for Cross-Server Library Bundles:
 * CRUD, snapshot caching, stats cache invalidation, and 3-server (Plex + Jellyfin + Silo)
 * Canonical Media Graph deduplication across catalog, Storage ROI, stale media, recent items,
 * and overlap suggestions.
 */
@Suppress("LongMethod")
internal fun libraryBundleContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        test("LibraryBundleRepository CRUD, snapshot caching, stats invalidation, and conflict checks") {
            val db = handleProvider()
            val servers = ExposedMediaServerRepository(db)
            val statsCache = StatsResultCache(maxEntries = 16, ttlMs = 60_000L)
            val baseRepo = ExposedLibraryBundleRepository(db)
            val cachedRepo = CachingLibraryBundleRepository(baseRepo).invalidatingStats(statsCache)

            val srvPlex = "srv-bun-crud-plex"
            val srvJf = "srv-bun-crud-jf"
            val srvSilo = "srv-bun-crud-silo"
            listOf(
                Triple(srvPlex, "bun-crud-plex", "PLEX"),
                Triple(srvJf, "bun-crud-jf", "JELLYFIN"),
                Triple(srvSilo, "bun-crud-silo", "SILO"),
            ).forEach { (id, slug, type) ->
                servers
                    .upsert(
                        MediaServerRecord(
                            id = id,
                            slug = slug,
                            name = slug,
                            serverType = type,
                            machineId = "mach-$slug",
                            baseUrl = "http://$slug.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
            }

            val gen0 = statsCache.currentGeneration()
            val created =
                cachedRepo
                    .create(
                        id = "bundle-crud-1",
                        name = "Movies",
                        sectionType = "movie",
                        members =
                            listOf(
                                LibraryBundleMemberRefRecord(srvPlex, "1"),
                                LibraryBundleMemberRefRecord(srvJf, "jf-mov"),
                            ),
                        nowMs = 2_000L,
                    ).shouldBeRight()
            created.members shouldHaveSize 2
            (statsCache.currentGeneration() > gen0) shouldBe true

            // Creating a second bundle containing an already-bundled member returns Conflict.
            cachedRepo
                .create(
                    id = "bundle-crud-conflict",
                    name = "Conflict",
                    sectionType = "movie",
                    members =
                        listOf(
                            LibraryBundleMemberRefRecord(srvPlex, "1"),
                            LibraryBundleMemberRefRecord(srvSilo, "silo-mov"),
                        ),
                    nowMs = 2_500L,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Updating name and adding third server (Silo) refreshes snapshot and invalidates stats cache.
            val gen1 = statsCache.currentGeneration()
            val updated =
                cachedRepo
                    .update(
                        id = "bundle-crud-1",
                        name = "Shared Movies",
                        sectionType = "movie",
                        members =
                            listOf(
                                LibraryBundleMemberRefRecord(srvPlex, "1"),
                                LibraryBundleMemberRefRecord(srvJf, "jf-mov"),
                                LibraryBundleMemberRefRecord(srvSilo, "silo-mov"),
                            ),
                        nowMs = 3_000L,
                    ).shouldBeRight()
            updated.name shouldBe "Shared Movies"
            updated.members shouldHaveSize 3
            (statsCache.currentGeneration() > gen1) shouldBe true
            cachedRepo.findById("bundle-crud-1").shouldBeRight()!!.members shouldHaveSize 3

            // Updating a missing bundle returns NotFound.
            cachedRepo
                .update("missing-bundle", "X", "movie", listOf(LibraryBundleMemberRefRecord(srvPlex, "9")), 3_100L)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()

            // Deleting removes bundle and invalidates stats cache.
            val gen2 = statsCache.currentGeneration()
            cachedRepo.delete("bundle-crud-1").shouldBeRight() shouldBe true
            (statsCache.currentGeneration() > gen2) shouldBe true
            cachedRepo.delete("bundle-crud-1").shouldBeRight() shouldBe false

            listOf(srvPlex, srvJf, srvSilo).forEach { servers.delete(it).shouldBeRight() }
        }

        test("deduplicates 3-server (Plex + Jellyfin + Silo) catalog, Storage ROI, stale media, recent items, and overlap suggestions") {
            val db = handleProvider()
            val servers = ExposedMediaServerRepository(db)
            val users = ExposedUserRepository(db)
            val library = ExposedLibraryRepository(db)
            val history = ExposedPlaybackHistoryRepository(db)

            val srvPlex = "srv-bun-3-plex"
            val srvJf = "srv-bun-3-jf"
            val srvSilo = "srv-bun-3-silo"
            listOf(
                Triple(srvPlex, "b3-plex", "PLEX"),
                Triple(srvJf, "b3-jf", "JELLYFIN"),
                Triple(srvSilo, "b3-silo", "SILO"),
            ).forEach { (id, slug, type) ->
                servers
                    .upsert(
                        MediaServerRecord(
                            id = id,
                            slug = slug,
                            name = slug,
                            serverType = type,
                            machineId = "mach-$slug",
                            baseUrl = "http://$slug.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-$slug",
                            serverId = id,
                            externalUserId = "ext-$slug",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                library
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = id,
                            sectionKey = "sec-mov",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 2,
                            leafCount = 2,
                            totalSizeBytes = 30_000_000_000L,
                            lastSyncedAtMs = 5_000L,
                            updatedAtMs = 5_000L,
                        ),
                    ).shouldBeRight()
            }

            // Movie A ("Dune", 20 GB 4K): present on all 3 servers with same providerGuid ("tmdb://438631")
            // Movie B ("Arrival", 10 GB 1080p): present on Plex + Jellyfin with same providerGuid ("tmdb://329865")
            // Movie C ("Indie Short", 2 GB 720p): only on Silo (unmatched unique item)
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-dune",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            durationMs = 9_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 20_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            providerGuid = "tmdb://438631",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvJf,
                            ratingKey = "j-dune",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            durationMs = 9_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 20_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 11_000L,
                            updatedAtMs = 11_000L,
                            providerGuid = "tmdb://438631",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvSilo,
                            ratingKey = "s-dune",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            durationMs = 9_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 20_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 12_000L,
                            updatedAtMs = 12_000L,
                            providerGuid = "tmdb://438631",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-arrival",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            durationMs = 7_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 10_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 5_000L,
                            updatedAtMs = 5_000L,
                            providerGuid = "tmdb://329865",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvJf,
                            ratingKey = "j-arrival",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            durationMs = 7_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 10_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 6_000L,
                            updatedAtMs = 6_000L,
                            providerGuid = "tmdb://329865",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvSilo,
                            ratingKey = "s-indie",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Indie Short",
                            year = 2024,
                            durationMs = 1_800_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 2_000_000_000L, videoResolution = "720"),
                            addedAtMs = 15_000L,
                            updatedAtMs = 15_000L,
                        ),
                    ),
                ).shouldBeRight()

            // Play Dune once on Plex (3600s) and once on Silo (1800s) -> combined 5400s, 2 plays, ZERO fan-out!
            // Arrival has 0 plays -> stale on BOTH Plex & Jellyfin, reclaimable = 10 GB once!
            history
                .insert(
                    PlaybackHistoryRecord(
                        id = "h-b3-plex-dune",
                        serverId = srvPlex,
                        userId = "u-b3-plex",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "p-dune",
                                mediaType = "movie",
                                title = "Dune",
                                librarySectionKey = "sec-mov",
                                durationMs = 9_000_000L,
                            ),
                        viewOffsetMs = 3_600_000L,
                        watchedDurationSec = 3_600,
                        completionPercent = 40.0,
                        isWatched = false,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = 90_000L,
                        stoppedAtMs = 93_600L,
                    ),
                ).shouldBeRight()
            history
                .insert(
                    PlaybackHistoryRecord(
                        id = "h-b3-silo-dune",
                        serverId = srvSilo,
                        userId = "u-b3-silo",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "s-dune",
                                mediaType = "movie",
                                title = "Dune",
                                librarySectionKey = "sec-mov",
                                durationMs = 9_000_000L,
                            ),
                        viewOffsetMs = 1_800_000L,
                        watchedDurationSec = 1_800,
                        completionPercent = 20.0,
                        isWatched = false,
                        streamTech = StreamTechRecord(streamDecision = "transcode", videoDecision = "transcode"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 95_000L,
                        stoppedAtMs = 96_800L,
                    ),
                ).shouldBeRight()

            val members = setOf(srvPlex to "sec-mov", srvJf to "sec-mov", srvSilo to "sec-mov")

            // 1. Deduplicated catalog: 3 movies (not 6!), 32 GB (not 82 GB!)
            val catalog =
                library.summarizeBundledCatalog(listOf(Triple("b-movies", "movie", members))).shouldBeRight()["b-movies"]!!
            catalog.itemCount shouldBe 3
            catalog.leafCount shouldBe 3
            catalog.totalSizeBytes shouldBe 32_000_000_000L
            catalog.totalDurationMs shouldBe 17_800_000L

            // 2. Deduplicated Storage ROI + Watch Contribution by Server
            val roi = library.summarizeBundleStorageRoi(members, fromMs = 50_000L).shouldBeRight()
            roi.buckets.sumOf { it.itemCount } shouldBe 3
            roi.buckets.sumOf { it.totalSizeBytes } shouldBe 32_000_000_000L
            roi.buckets.sumOf { it.activeSizeBytes } shouldBe 20_000_000_000L
            roi.buckets.sumOf { it.neverPlayedSizeBytes } shouldBe 12_000_000_000L
            roi.buckets.sumOf { it.playCount } shouldBe 2L
            roi.buckets.sumOf { it.watchDurationSec } shouldBe 5_400L
            roi.buckets.first { it.videoResolution == "4k" }.let { fourK ->
                fourK.itemCount shouldBe 1
                fourK.totalSizeBytes shouldBe 20_000_000_000L
                fourK.playCount shouldBe 2L
                fourK.videoTranscodePlayCount shouldBe 1L
            }
            roi.serverShares.associate { it.serverId to it.watchDurationSec } shouldBe
                mapOf(srvPlex to 3_600L, srvSilo to 1_800L, srvJf to 0L)

            // 3. Bundled Stale Media: Dune was watched at 96_800 -> NOT stale! Arrival (10 GB) + Indie (2 GB) ARE stale!
            val hygiene =
                library
                    .summarizeBundledStaleMedia(
                        bundleMembers = mapOf("b-movies" to members),
                        unwatchedCutoffMs = 80_000L,
                        neverPlayedOnly = false,
                    ).shouldBeRight()["b-movies"]!!
            hygiene.staleCount shouldBe 2
            hygiene.reclaimableBytes shouldBe 12_000_000_000L
            hygiene.neverPlayedCount shouldBe 2

            val staleReport =
                library
                    .findBundledStaleMedia(
                        members = members,
                        unwatchedCutoffMs = 80_000L,
                        neverPlayedOnly = false,
                        sort = StaleMediaSort.SIZE_DESC,
                        limit = 10,
                        offset = 0,
                    ).shouldBeRight()
            staleReport.totalStaleCount shouldBe 2
            staleReport.totalReclaimableBytes shouldBe 12_000_000_000L
            staleReport.items.map { it.item.title } shouldContainExactly listOf("Arrival", "Indie Short")
            staleReport.items.first().serverIds shouldContainExactlyInAnyOrder listOf(srvPlex, srvJf)
            staleReport.items[1].serverIds shouldContainExactly listOf(srvSilo)

            // 4. Deduplicated Recently Added: Dune appears ONCE (not 3 times!)
            val recent =
                library
                    .findBundledRecentlyAdded(
                        standaloneSections = emptySet(),
                        bundleMembersByBundleId = mapOf("b-movies" to members),
                        limit = 10,
                    ).shouldBeRight()
            recent.map { it.item.title } shouldContainExactly listOf("Indie Short", "Dune", "Arrival")
            recent.first { it.item.title == "Dune" }.serverIds shouldContainExactlyInAnyOrder listOf(srvPlex, srvJf, srvSilo)

            // 5. Overlap pair detection across all 3 servers
            val overlapPairs =
                library
                    .findBundleOverlapPairs(
                        listOf(
                            Triple(srvPlex, "sec-mov", "movie"),
                            Triple(srvJf, "sec-mov", "movie"),
                            Triple(srvSilo, "sec-mov", "movie"),
                        ),
                    ).shouldBeRight()
            overlapPairs shouldHaveSize 3
            overlapPairs.first { it.serverIdA == srvJf && it.serverIdB == srvPlex }.sharedEntityCount shouldBe 2

            listOf(srvPlex, srvJf, srvSilo).forEach { servers.delete(it).shouldBeRight() }
        }

        test("deduplicates 3-server TV shows and movies across secondary GUIDs, cross-scheme GUIDs, guidless items, and live merges") {
            val db = handleProvider()
            val servers = ExposedMediaServerRepository(db)
            val users = ExposedUserRepository(db)
            val library = ExposedLibraryRepository(db)
            val history = ExposedPlaybackHistoryRepository(db)

            val srvPlex = "srv-bun-mg-plex"
            val srvJf = "srv-bun-mg-jf"
            val srvSilo = "srv-bun-mg-silo"
            listOf(
                Triple(srvPlex, "bmg-plex", "PLEX"),
                Triple(srvJf, "bmg-jf", "JELLYFIN"),
                Triple(srvSilo, "bmg-silo", "SILO"),
            ).forEach { (id, slug, type) ->
                servers
                    .upsert(
                        MediaServerRecord(
                            id = id,
                            slug = slug,
                            name = slug,
                            serverType = type,
                            machineId = "mach-$slug",
                            baseUrl = "http://$slug.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-$slug",
                            serverId = id,
                            externalUserId = "ext-$slug",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                library
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = id,
                            sectionKey = "sec-tv",
                            title = "TV Shows",
                            sectionType = "show",
                            itemCount = 2,
                            childCount = 2,
                            leafCount = 2,
                            totalSizeBytes = 10_000_000_000L,
                            lastSyncedAtMs = 5_000L,
                            updatedAtMs = 5_000L,
                        ),
                    ).shouldBeRight()
                library
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = id,
                            sectionKey = "sec-mov",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 3,
                            leafCount = 3,
                            totalSizeBytes = 30_000_000_000L,
                            lastSyncedAtMs = 5_000L,
                            updatedAtMs = 5_000L,
                        ),
                    ).shouldBeRight()
            }

            // 1. TV Episodes synced server-by-server (realistic sync order):
            //    - Plex has [tmdb://62085, tvdb://349232, imdb://tt0959621] (primary: tmdb)
            //    - Jellyfin has [tvdb://349232, imdb://tt0959621] (NO tmdb -> primary: tvdb)
            //    - Silo has NO episode GUIDs (providerGuid = null)
            //    Also test show title variant ("The Office (US)" vs "The Office") sharing grandparentProviderGuid = tmdb://2316
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-bb-1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Pilot",
                            parentTitle = "Season 1",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "p-show-bb",
                            grandparentProviderGuid = "tmdb://1396",
                            durationMs = 3_400_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 6_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            providerGuid = "tmdb://62085",
                            externalGuids = listOf("tmdb://62085", "tvdb://349232", "imdb://tt0959621"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-off-1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Diversity Day",
                            parentTitle = "Season 1",
                            grandparentTitle = "The Office (US)",
                            grandparentRatingKey = "p-show-off",
                            grandparentProviderGuid = "tmdb://2316",
                            durationMs = 1_320_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 4_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 10_500L,
                            updatedAtMs = 10_500L,
                            providerGuid = "tmdb://170335",
                            externalGuids = listOf("tmdb://170335"),
                        ),
                    ),
                ).shouldBeRight()

            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvJf,
                            ratingKey = "j-bb-1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Pilot",
                            parentTitle = "Season 1",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "j-show-bb",
                            grandparentProviderGuid = "tvdb://81189",
                            durationMs = 3_400_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 6_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 11_000L,
                            updatedAtMs = 11_000L,
                            providerGuid = "tvdb://349232",
                            externalGuids = listOf("tvdb://349232", "imdb://tt0959621"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvJf,
                            ratingKey = "j-off-1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Diversity Day",
                            parentTitle = "Season 1",
                            grandparentTitle = "The Office",
                            grandparentRatingKey = "j-show-off",
                            grandparentProviderGuid = "tmdb://2316",
                            durationMs = 1_320_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 4_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 11_500L,
                            updatedAtMs = 11_500L,
                            providerGuid = "tvdb://110414",
                            externalGuids = listOf("tvdb://110414"),
                        ),
                    ),
                ).shouldBeRight()

            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvSilo,
                            ratingKey = "s-bb-1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Pilot",
                            parentTitle = "Season 1",
                            grandparentTitle = "Breaking Bad",
                            grandparentRatingKey = "s-show-bb",
                            durationMs = 3_400_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 6_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 12_000L,
                            updatedAtMs = 12_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = srvSilo,
                            ratingKey = "s-off-1",
                            sectionKey = "sec-tv",
                            mediaType = "episode",
                            title = "Diversity Day",
                            parentTitle = "Season 1",
                            grandparentTitle = "The Office",
                            grandparentRatingKey = "s-show-off",
                            grandparentProviderGuid = "tmdb://2316",
                            durationMs = 1_320_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 4_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 12_500L,
                            updatedAtMs = 12_500L,
                        ),
                    ),
                ).shouldBeRight()

            val tvMembers = setOf(srvPlex to "sec-tv", srvJf to "sec-tv", srvSilo to "sec-tv")
            val tvCatalog =
                library.summarizeBundledCatalog(listOf(Triple("b-tv", "show", tvMembers))).shouldBeRight()["b-tv"]!!
            // 2 shows, 2 seasons, 2 episodes, 10 GB total (NOT 20 GB or 30 GB!)
            tvCatalog.itemCount shouldBe 2
            tvCatalog.childCount shouldBe 2
            tvCatalog.leafCount shouldBe 2
            tvCatalog.totalSizeBytes shouldBe 10_000_000_000L

            // Overlap suggestions detect 100% overlap across all 3 TV server pairs
            val tvOverlap =
                library
                    .findBundleOverlapPairs(
                        listOf(
                            Triple(srvPlex, "sec-tv", "show"),
                            Triple(srvJf, "sec-tv", "show"),
                            Triple(srvSilo, "sec-tv", "show"),
                        ),
                    ).shouldBeRight()
            tvOverlap shouldHaveSize 3
            tvOverlap.forEach { it.sharedEntityCount shouldBe 2 }

            // 2. Movies covering:
            //    (a) Disjoint schemes ("Interstellar" 2014: Plex tmdb://157336,
            //        Jellyfin imdb://tt0816692, Silo guidless) -> 1 entity (15 GB)
            //    (b) Same-scheme conflict ("Crash" 2004: tmdb://1640 vs tmdb://884)
            //        -> MUST stay 2 separate entities (5 GB + 4 GB = 9 GB)
            //    (c) Live self-healing merge ("Spirited Away" / "Sen to Chihiro"
            //        initially disjoint title & scheme -> bridged by 3rd server) -> 1 entity (8 GB)
            //    (d) Within-batch collapse (single upsert with GUID-bearing + guidless "Arrival" 2016) -> 1 entity (6 GB)
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-interstellar",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Interstellar",
                            year = 2014,
                            tech = MediaItemTechRecord(fileSizeBytes = 15_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            providerGuid = "tmdb://157336",
                            externalGuids = listOf("tmdb://157336"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-crash-1",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Crash",
                            year = 2004,
                            tech = MediaItemTechRecord(fileSizeBytes = 5_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            providerGuid = "tmdb://1640",
                            externalGuids = listOf("tmdb://1640"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-spirited",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Spirited Away",
                            year = 2001,
                            tech = MediaItemTechRecord(fileSizeBytes = 8_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            providerGuid = "tmdb://129",
                            externalGuids = listOf("tmdb://129"),
                        ),
                    ),
                ).shouldBeRight()

            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvJf,
                            ratingKey = "j-interstellar",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Interstellar",
                            year = 2014,
                            tech = MediaItemTechRecord(fileSizeBytes = 15_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 11_000L,
                            updatedAtMs = 11_000L,
                            providerGuid = "imdb://tt0816692",
                            externalGuids = listOf("imdb://tt0816692"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvJf,
                            ratingKey = "j-crash-2",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Crash",
                            year = 2004,
                            tech = MediaItemTechRecord(fileSizeBytes = 4_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 11_000L,
                            updatedAtMs = 11_000L,
                            providerGuid = "tmdb://884",
                            externalGuids = listOf("tmdb://884"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvJf,
                            ratingKey = "j-spirited",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Sen to Chihiro no Kamikakushi",
                            year = 2001,
                            tech = MediaItemTechRecord(fileSizeBytes = 8_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 11_000L,
                            updatedAtMs = 11_000L,
                            providerGuid = "imdb://tt0245429",
                            externalGuids = listOf("imdb://tt0245429"),
                        ),
                    ),
                ).shouldBeRight()

            // Record a play on Jellyfin's Spirited Away before the bridging 3rd server triggers a live merge
            history
                .insert(
                    PlaybackHistoryRecord(
                        id = "h-bmg-jf-spirited",
                        serverId = srvJf,
                        userId = "u-bmg-jf",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "j-spirited",
                                mediaType = "movie",
                                title = "Sen to Chihiro no Kamikakushi",
                                year = 2001,
                                librarySectionKey = "sec-mov",
                                durationMs = 7_500_000L,
                                providerGuid = "imdb://tt0245429",
                            ),
                        viewOffsetMs = 3_600_000L,
                        watchedDurationSec = 3_600,
                        completionPercent = 48.0,
                        isWatched = false,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 90_000L,
                        stoppedAtMs = 93_600L,
                    ),
                ).shouldBeRight()

            // Silo syncs: guidless Interstellar, bridging Spirited Away ([tmdb://129, imdb://tt0245429]),
            // plus within-batch GUID + guidless Arrival in the same call.
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvSilo,
                            ratingKey = "s-interstellar",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Interstellar",
                            year = 2014,
                            tech = MediaItemTechRecord(fileSizeBytes = 15_000_000_000L, videoResolution = "4k"),
                            addedAtMs = 12_000L,
                            updatedAtMs = 12_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = srvSilo,
                            ratingKey = "s-spirited",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Spirited Away",
                            year = 2001,
                            tech = MediaItemTechRecord(fileSizeBytes = 8_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 12_000L,
                            updatedAtMs = 12_000L,
                            providerGuid = "tmdb://129",
                            externalGuids = listOf("tmdb://129", "imdb://tt0245429"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvPlex,
                            ratingKey = "p-arrival",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            tech = MediaItemTechRecord(fileSizeBytes = 6_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 13_000L,
                            updatedAtMs = 13_000L,
                            providerGuid = "tmdb://329865",
                            externalGuids = listOf("tmdb://329865"),
                        ),
                        MediaItemCacheRecord(
                            serverId = srvSilo,
                            ratingKey = "s-arrival",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            tech = MediaItemTechRecord(fileSizeBytes = 6_000_000_000L, videoResolution = "1080"),
                            addedAtMs = 13_500L,
                            updatedAtMs = 13_500L,
                        ),
                    ),
                ).shouldBeRight()

            val movMembers = setOf(srvPlex to "sec-mov", srvJf to "sec-mov", srvSilo to "sec-mov")
            val movCatalog =
                library.summarizeBundledCatalog(listOf(Triple("b-mov", "movie", movMembers))).shouldBeRight()["b-mov"]!!
            // 5 distinct movies: Interstellar (15 GB) + Crash #1 (5 GB) + Crash #2 (4 GB) + Spirited Away (8 GB) + Arrival (6 GB) = 38 GB
            movCatalog.itemCount shouldBe 5
            movCatalog.leafCount shouldBe 5
            movCatalog.totalSizeBytes shouldBe 38_000_000_000L

            // Storage ROI sees Spirited Away active (8 GB) with 1 play after the live merge
            val movRoi = library.summarizeBundleStorageRoi(movMembers, fromMs = 50_000L).shouldBeRight()
            movRoi.buckets.sumOf { it.totalSizeBytes } shouldBe 38_000_000_000L
            movRoi.buckets.sumOf { it.activeSizeBytes } shouldBe 8_000_000_000L
            movRoi.buckets.sumOf { it.playCount } shouldBe 1L

            listOf(srvPlex, srvJf, srvSilo).forEach { servers.delete(it).shouldBeRight() }
        }

        test("findBundledRecentlyAdded handles intra-section duplicates, ties, standalone items, and holding-server toggle") {
            val db = handleProvider()
            val servers = ExposedMediaServerRepository(db)
            val library = ExposedLibraryRepository(db)

            val srvA = "srv-rec-a"
            val srvB = "srv-rec-b"
            listOf(srvA to "PLEX", srvB to "JELLYFIN").forEach { (id, type) ->
                servers
                    .upsert(
                        MediaServerRecord(
                            id = id,
                            slug = id,
                            name = id,
                            serverType = type,
                            machineId = "mach-$id",
                            baseUrl = "http://$id.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                library
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = id,
                            sectionKey = "sec-mov",
                            title = "Movies",
                            sectionType = "movie",
                            lastSyncedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
            }
            library
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = srvA,
                        sectionKey = "sec-standalone",
                        title = "Docs",
                        sectionType = "movie",
                        lastSyncedAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            // srvA/sec-mov holds 4 versions of the same movie (tmdb://9001) at the very top of addedAtMs,
            // including tied timestamps, followed by older distinct movies so limit=3 MUST trigger keyset refill.
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-dune-4k",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            addedAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            providerGuid = "tmdb://9001",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-dune-1080",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            addedAtMs = 9_900L,
                            updatedAtMs = 9_900L,
                            providerGuid = "tmdb://9001",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-dune-720-a",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            addedAtMs = 9_800L,
                            updatedAtMs = 9_800L,
                            providerGuid = "tmdb://9001",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-dune-720-b",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            addedAtMs = 9_800L,
                            updatedAtMs = 9_800L,
                            providerGuid = "tmdb://9001",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-arrival",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            addedAtMs = 9_500L,
                            updatedAtMs = 9_500L,
                            providerGuid = "tmdb://9002",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-blade",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Blade Runner 2049",
                            year = 2017,
                            addedAtMs = 9_200L,
                            updatedAtMs = 9_200L,
                            providerGuid = "tmdb://9003",
                        ),
                        // srvB holds Dune (older copy) and Blade Runner 2049 (tied addedAtMs with srvA -> srvA wins tie-break)
                        MediaItemCacheRecord(
                            serverId = srvB,
                            ratingKey = "b-dune",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            addedAtMs = 9_700L,
                            updatedAtMs = 9_700L,
                            providerGuid = "tmdb://9001",
                        ),
                        MediaItemCacheRecord(
                            serverId = srvB,
                            ratingKey = "b-blade",
                            sectionKey = "sec-mov",
                            mediaType = "movie",
                            title = "Blade Runner 2049",
                            year = 2017,
                            addedAtMs = 9_200L,
                            updatedAtMs = 9_200L,
                            providerGuid = "tmdb://9003",
                        ),
                        // Standalone item sits between Arrival and Blade Runner
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "s-doc",
                            sectionKey = "sec-standalone",
                            mediaType = "movie",
                            title = "Planet Earth",
                            year = 2006,
                            addedAtMs = 9_300L,
                            updatedAtMs = 9_300L,
                            providerGuid = "tmdb://9999",
                        ),
                    ),
                ).shouldBeRight()

            val bundleMembers = mapOf("b-mov" to setOf(srvA to "sec-mov", srvB to "sec-mov"))
            val standalone = setOf(srvA to "sec-standalone")

            // Empty / zero-limit boundaries
            library.findBundledRecentlyAdded(emptySet(), emptyMap(), limit = 5).shouldBeRight() shouldHaveSize 0
            library.findBundledRecentlyAdded(standalone, bundleMembers, limit = 0).shouldBeRight() shouldHaveSize 0

            // Top 4 across bundle + standalone: Dune (10_000, srvA+srvB), Arrival (9_500, srvA), Planet Earth (9_300, standalone),
            // Blade Runner 2049 (9_200, srvA wins tie-break, held by srvA+srvB).
            val withHolding =
                library
                    .findBundledRecentlyAdded(
                        standaloneSections = standalone,
                        bundleMembersByBundleId = bundleMembers,
                        limit = 4,
                        includeHoldingServers = true,
                    ).shouldBeRight()
            withHolding.map { Triple(it.item.title, it.item.serverId, it.bundleId) } shouldContainExactly
                listOf(
                    Triple("Dune", srvA, "b-mov"),
                    Triple("Arrival", srvA, "b-mov"),
                    Triple("Planet Earth", srvA, null),
                    Triple("Blade Runner 2049", srvA, "b-mov"),
                )
            withHolding[0].serverIds shouldContainExactly listOf(srvA, srvB)
            withHolding[1].serverIds shouldContainExactly listOf(srvA)
            withHolding[2].serverIds shouldContainExactly listOf(srvA)
            withHolding[3].serverIds shouldContainExactly listOf(srvA, srvB)

            // When includeHoldingServers = false, results/order match while skipping multi-server holding enrichment.
            val withoutHolding =
                library
                    .findBundledRecentlyAdded(
                        standaloneSections = standalone,
                        bundleMembersByBundleId = bundleMembers,
                        limit = 4,
                        includeHoldingServers = false,
                    ).shouldBeRight()
            withoutHolding.map { it.item.ratingKey } shouldContainExactly withHolding.map { it.item.ratingKey }
            withoutHolding.forEach { entry -> entry.serverIds shouldContainExactly listOf(entry.item.serverId) }

            // Unmatched item (no media_entity_keys row) falls back cleanly to k:<server>:<ratingKey> and single serverId.
            db.dataSource.connection.use { conn ->
                conn.prepareStatement("DELETE FROM media_entity_keys WHERE server_id = ? AND rating_key = ?").use { stmt ->
                    stmt.setString(1, srvA)
                    stmt.setString(2, "a-arrival")
                    stmt.executeUpdate()
                }
            }
            val withUnmatched =
                library
                    .findBundledRecentlyAdded(
                        standaloneSections = emptySet(),
                        bundleMembersByBundleId = bundleMembers,
                        limit = 3,
                        includeHoldingServers = true,
                    ).shouldBeRight()
            withUnmatched.map { it.item.title } shouldContainExactly listOf("Dune", "Arrival", "Blade Runner 2049")
            withUnmatched[1].serverIds shouldContainExactly listOf(srvA)

            val staleUnmatched =
                library
                    .findBundledStaleMedia(
                        members = setOf(srvA to "sec-mov", srvB to "sec-mov"),
                        unwatchedCutoffMs = null,
                        neverPlayedOnly = true,
                        sort = StaleMediaSort.AGE_ASC,
                        limit = 10,
                        offset = 0,
                    ).shouldBeRight()
            staleUnmatched.items.first { it.item.title == "Arrival" }.serverIds shouldContainExactly listOf(srvA)
            staleUnmatched.items.first { it.item.title == "Dune" }.serverIds shouldContainExactly listOf(srvA, srvB)

            listOf(srvA, srvB).forEach { servers.delete(it).shouldBeRight() }
        }

        test("summarizeBundledCatalog and summarizeBundledStaleMedia batch multiple bundles including empty sections") {
            val db = handleProvider()
            val servers = ExposedMediaServerRepository(db)
            val library = ExposedLibraryRepository(db)
            val users = ExposedUserRepository(db)
            val history = ExposedPlaybackHistoryRepository(db)

            val srvA = "srv-bun-batch-a"
            val srvB = "srv-bun-batch-b"
            listOf(srvA to "PLEX", srvB to "JELLYFIN").forEach { (id, type) ->
                servers
                    .upsert(
                        MediaServerRecord(
                            id = id,
                            slug = id,
                            name = id,
                            serverType = type,
                            machineId = "mach-$id",
                            baseUrl = "http://$id.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
            }
            users
                .upsert(
                    UserRecord(
                        id = "u-bun-batch",
                        serverId = srvA,
                        externalUserId = "1",
                        username = "alice",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()
            listOf(
                Triple(srvA, "mov", "movie"),
                Triple(srvB, "mov", "movie"),
                Triple(srvA, "tv", "show"),
                Triple(srvA, "empty", "movie"),
            ).forEach { (sid, sec, type) ->
                library
                    .upsertSection(LibrarySectionRecord(sid, sec, sec, type, 0, 0, 0, 0L, 0L, 1_000L, 1_000L))
                    .shouldBeRight()
            }
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-m1",
                            sectionKey = "mov",
                            mediaType = "movie",
                            title = "Alien",
                            year = 1979,
                            durationMs = 7_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 10_000L),
                            providerGuid = "tmdb://348",
                            addedAtMs = 1_000L,
                            updatedAtMs = 2_000L,
                        ),
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-m2",
                            sectionKey = "mov",
                            mediaType = "movie",
                            title = "Aliens",
                            year = 1986,
                            durationMs = 8_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 20_000L),
                            providerGuid = "tmdb://679",
                            addedAtMs = 1_500L,
                            updatedAtMs = 2_500L,
                        ),
                    ),
                ).shouldBeRight()
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvB,
                            ratingKey = "b-m1",
                            sectionKey = "mov",
                            mediaType = "movie",
                            title = "Alien",
                            year = 1979,
                            durationMs = 7_000_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 15_000L),
                            providerGuid = "tmdb://348",
                            addedAtMs = 1_000L,
                            updatedAtMs = 3_000L,
                        ),
                    ),
                ).shouldBeRight()
            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = srvA,
                            ratingKey = "a-ep1",
                            sectionKey = "tv",
                            mediaType = "episode",
                            title = "Pilot",
                            parentTitle = "Season 1",
                            grandparentTitle = "Andor",
                            grandparentRatingKey = "a-show1",
                            parentIndex = 1,
                            mediaIndex = 1,
                            durationMs = 2_400_000L,
                            tech = MediaItemTechRecord(fileSizeBytes = 5_000L),
                            grandparentProviderGuid = "tvdb://393189",
                            addedAtMs = 1_000L,
                            updatedAtMs = 4_000L,
                        ),
                    ),
                ).shouldBeRight()
            history
                .insert(
                    PlaybackHistoryRecord(
                        id = "h-bun-alien",
                        serverId = srvA,
                        userId = "u-bun-batch",
                        media = MediaMetadataRecord(ratingKey = "a-m1", mediaType = "movie", title = "Alien", durationMs = 7_000_000L),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7_000,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 5_000L,
                        stoppedAtMs = 12_000L,
                    ),
                ).shouldBeRight()

            val movMembers = setOf(srvA to "mov", srvB to "mov")
            val tvMembers = setOf(srvA to "tv")
            val emptySecMembers = setOf(srvA to "empty")
            val catalog =
                library
                    .summarizeBundledCatalog(
                        listOf(
                            Triple("b-mov", "movie", movMembers),
                            Triple("b-tv", "show", tvMembers),
                            Triple("b-empty-sec", "movie", emptySecMembers),
                            Triple("b-no-members", "movie", emptySet()),
                        ),
                    ).shouldBeRight()
            catalog.keys shouldBe setOf("b-mov", "b-tv", "b-empty-sec")
            catalog.getValue("b-mov").let {
                it.itemCount shouldBe 2
                it.leafCount shouldBe 2
                it.totalSizeBytes shouldBe 35_000L
                it.lastSyncedAtMs shouldBe 3_000L
            }
            catalog.getValue("b-tv").let {
                it.itemCount shouldBe 1
                it.childCount shouldBe 1
                it.leafCount shouldBe 1
                it.totalSizeBytes shouldBe 5_000L
            }
            catalog.getValue("b-empty-sec").let {
                it.itemCount shouldBe 0
                it.leafCount shouldBe 0
                it.lastSyncedAtMs shouldBe null
            }

            val staleNever =
                library
                    .summarizeBundledStaleMedia(
                        bundleMembers =
                            mapOf(
                                "b-mov" to movMembers,
                                "b-tv" to tvMembers,
                                "b-empty-sec" to emptySecMembers,
                                "b-no-members" to emptySet(),
                            ),
                        unwatchedCutoffMs = null,
                        neverPlayedOnly = true,
                    ).shouldBeRight()
            staleNever.keys shouldBe setOf("b-mov", "b-tv", "b-empty-sec")
            staleNever.getValue("b-mov").let {
                it.staleCount shouldBe 1
                it.reclaimableBytes shouldBe 20_000L
                it.neverPlayedCount shouldBe 1
            }
            staleNever.getValue("b-tv").let {
                it.staleCount shouldBe 1
                it.reclaimableBytes shouldBe 5_000L
                it.neverPlayedCount shouldBe 1
            }
            staleNever.getValue("b-empty-sec").staleCount shouldBe 0

            val staleCutoff =
                library
                    .summarizeBundledStaleMedia(
                        bundleMembers = mapOf("b-mov" to movMembers, "b-tv" to tvMembers),
                        unwatchedCutoffMs = 15_000L,
                        neverPlayedOnly = false,
                    ).shouldBeRight()
            staleCutoff.getValue("b-mov").let {
                it.staleCount shouldBe 2
                it.reclaimableBytes shouldBe 35_000L
                it.neverPlayedCount shouldBe 1
            }

            listOf(srvA, srvB).forEach { servers.delete(it).shouldBeRight() }
        }
    }
