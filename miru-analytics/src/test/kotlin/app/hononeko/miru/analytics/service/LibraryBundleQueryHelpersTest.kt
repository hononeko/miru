package app.hononeko.miru.analytics.service

import app.hononeko.miru.persistence.model.BundleServerWatchShareRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiBucketRecord
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class LibraryBundleQueryHelpersTest :
    FunSpec({
        val plex =
            MediaServerRecord(
                id = "srv-plex",
                serverType = "PLEX",
                name = "Plex Home",
                machineId = "m1",
                baseUrl = "http://plex:32400",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val jf =
            MediaServerRecord(
                id = "srv-jf",
                serverType = "JELLYFIN",
                name = "Jellyfin",
                machineId = "m2",
                baseUrl = "http://jf:8096",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

        fun section(
            serverId: String,
            key: String,
            title: String,
            type: String,
            lastSyncedAtMs: Long? = 100L,
        ) = LibrarySectionRecord(
            serverId = serverId,
            sectionKey = key,
            title = title,
            sectionType = type,
            itemCount = 10,
            totalSizeBytes = 100_000L,
            lastSyncedAtMs = lastSyncedAtMs,
            updatedAtMs = 100L,
        )

        test("resolveActiveBundlesForSections and buildBundleSummaryResult handle empty, partial, unsynced, and null catalog cases") {
            val bundle =
                LibraryBundleRecord(
                    id = "b-1",
                    name = "Music Bundle",
                    sectionType = "artist",
                    members =
                        listOf(
                            LibraryBundleMemberRecord("b-1", "srv-plex", "m1", 1L),
                            LibraryBundleMemberRecord("b-1", "srv-jf", "m2", 1L),
                        ),
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val s1 = section("srv-plex", "m1", "Music A", "artist", lastSyncedAtMs = null)
            val s2 = section("srv-jf", "m2", "Music B", "artist", lastSyncedAtMs = null)

            resolveActiveBundlesForSections(emptyList(), listOf(s1, s2)).shouldBeEmpty()
            resolveActiveBundlesForSections(listOf(bundle), listOf(s1)).shouldBeEmpty()

            val active = resolveActiveBundlesForSections(listOf(bundle), listOf(s1, s2)).single()
            active.memberKeys shouldBe setOf("srv-plex" to "m1", "srv-jf" to "m2")

            val summaryNoCatalog = buildBundleSummaryResult(active, catalog = null, serversById = emptyMap())
            summaryNoCatalog.itemCount shouldBe 0
            summaryNoCatalog.totalSizeBytes shouldBe 0L
            summaryNoCatalog.unsyncedMemberCount shouldBe 2
            summaryNoCatalog.lastSyncedAtMs.shouldBeNull()
            summaryNoCatalog.members.first().serverName.shouldBeNull()

            val summaryWithCatalog =
                buildBundleSummaryResult(
                    active,
                    catalog =
                        BundledLibrarySummaryRecord(
                            bundleId = "b-1",
                            itemCount = 50,
                            childCount = 5,
                            leafCount = 200,
                            totalSizeBytes = 9_000L,
                            totalDurationMs = 50_000L,
                            lastSyncedAtMs = 999L,
                            unmatchedItemCount = 3,
                        ),
                    serversById = mapOf(plex.id to plex, jf.id to jf),
                )
            summaryWithCatalog.itemCount shouldBe 50
            summaryWithCatalog.lastSyncedAtMs shouldBe 999L
            summaryWithCatalog.unmatchedItemCount shouldBe 3
        }

        test("buildBundledLibraryStorageRoi and buildSingleBundleStorageRoi cover non-video types, zero-size tiers, and missing shares") {
            val musicSec1 = section("srv-plex", "m1", "Music", "artist")
            val musicSec2 = section("srv-jf", "m2", "Music", "artist")
            val standalonePhoto = section("srv-plex", "p1", "Photos", "photo")
            val standaloneMovie = section("srv-plex", "v1", "Movies", "movie")
            val musicBundle =
                ResolvedActiveBundle(
                    bundle =
                        LibraryBundleRecord(
                            id = "b-music",
                            name = "Music",
                            sectionType = "artist",
                            members =
                                listOf(
                                    LibraryBundleMemberRecord("b-music", "srv-plex", "m1", 1L),
                                    LibraryBundleMemberRecord("b-music", "srv-jf", "m2", 1L),
                                ),
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    activeSections = listOf(musicSec1, musicSec2),
                )

            val roi =
                buildBundledLibraryStorageRoi(
                    rangeLabel = "30d",
                    standaloneSections = listOf(standalonePhoto, standaloneMovie),
                    standaloneBuckets =
                        listOf(
                            // Orphan bucket ignored
                            StorageRoiBucketRecord("srv-other", "x", "1080", 1, 100L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L),
                            // Non-video standalone photo skips quality tiers
                            StorageRoiBucketRecord("srv-plex", "p1", null, 5, 500L, 0L, 0L, 500L, 0L, 0L, 0L, 0L, 0L),
                            // Zero-size & zero-item tier omitted by buildBundleQualityTiers
                            StorageRoiBucketRecord("srv-plex", "v1", "720", 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L),
                            // Real 4K video bucket
                            StorageRoiBucketRecord("srv-plex", "v1", "4k", 2, 10_000L, 5_000L, 5_000L, 0L, 0L, 4L, 3_600L, 1L, 1L),
                        ),
                    bundleResults =
                        listOf(
                            musicBundle to
                                listOf(
                                    BundleStorageRoiBucketRecord(null, 10, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L),
                                ),
                        ),
                    serversById = mapOf(plex.id to plex),
                )
            roi.qualityTiers.map { it.tier } shouldContainExactly listOf("4K")
            roi.bundles.single().watchHoursPerTiB.shouldBeNull()
            roi.bundles.single().activePercent.shouldBeNull()

            // Single non-video bundle ROI with zero shares and missing server record tie-breaker
            val singleMusic =
                buildSingleBundleStorageRoi(
                    rangeLabel = "30d",
                    resolved = musicBundle,
                    buckets = listOf(BundleStorageRoiBucketRecord(null, 3, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L)),
                    serverShares = emptyList(),
                    serversById = mapOf(plex.id to plex),
                )
            singleMusic.qualityTiers.shouldBeEmpty()
            singleMusic.serverContributions.map { it.watchSharePercent } shouldContainExactly listOf(0.0, 0.0)
            singleMusic.serverContributions.map { it.serverId } shouldContainExactly listOf("srv-plex", "srv-jf")

            // Single video bundle ROI with partial server shares
            val videoBundle =
                ResolvedActiveBundle(
                    bundle = musicBundle.bundle.copy(id = "b-vid", name = "Movies", sectionType = "movie"),
                    activeSections = listOf(standaloneMovie, section("srv-jf", "v2", "Movies JF", "movie")),
                )
            val singleVideo =
                buildSingleBundleStorageRoi(
                    rangeLabel = "30d",
                    resolved = videoBundle,
                    buckets = listOf(BundleStorageRoiBucketRecord("1080", 4, 2_000L, 2_000L, 0L, 0L, 0L, 2L, 600L, 0L, 0L)),
                    serverShares =
                        listOf(
                            BundleServerWatchShareRecord("srv-plex", "v1", 2L, 600L, 4, 2_000L),
                        ),
                    serversById = mapOf(plex.id to plex, jf.id to jf),
                )
            singleVideo.qualityTiers.map { it.tier } shouldContainExactly listOf("1080p")
            singleVideo.serverContributions[0].watchSharePercent shouldBe 100.0
            singleVideo.serverContributions[1].watchSharePercent shouldBe 0.0
        }
    })
