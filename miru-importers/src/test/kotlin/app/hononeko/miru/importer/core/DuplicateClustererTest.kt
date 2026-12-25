package app.hononeko.miru.importer.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import app.hononeko.miru.domain.PlayKeeperComparator
import app.hononeko.miru.domain.PlayProvenanceTier
import app.hononeko.miru.domain.PlayRichnessAssessment

private val RICH_TELEMETRY =
    PlayRichnessAssessment(PlayProvenanceTier.RICH_IMPORT, hasStreamTelemetry = true, richnessScore = 7)
private val LIVE_TELEMETRY =
    PlayRichnessAssessment(PlayProvenanceTier.LIVE_MIRU, hasStreamTelemetry = true, richnessScore = 9)
private val SPARSE_ASSESSMENT =
    PlayRichnessAssessment(PlayProvenanceTier.SPARSE_NATIVE, hasStreamTelemetry = false, richnessScore = 0)

@Suppress("LongParameterList")
private fun clusterPlay(
    id: String,
    serverId: String,
    startedAtMs: Long,
    stoppedAtMs: Long,
    mediaType: String = "movie",
    title: String = "Inception",
    parentIndex: Int? = null,
    mediaIndex: Int? = null,
    watchedDurationSec: Int = ((stoppedAtMs - startedAtMs) / 1_000L).toInt().coerceAtLeast(0),
    assessment: PlayRichnessAssessment = RICH_TELEMETRY,
    mediaEntityId: Long = 100L,
    externalImportKey: String? =
        when (assessment.provenanceTier) {
            PlayProvenanceTier.LIVE_MIRU -> null
            PlayProvenanceTier.SPARSE_NATIVE -> "plex-native:$serverId:$id"
            PlayProvenanceTier.RICH_IMPORT -> "tautulli:$serverId:$id"
        },
    playerPlatform: String? = null,
): ClusterablePlay =
    ClusterablePlay(
        id = id,
        serverId = serverId,
        userId = "u-$serverId",
        mediaEntityId = mediaEntityId,
        mediaType = mediaType,
        title = title,
        parentIndex = parentIndex,
        mediaIndex = mediaIndex,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        watchedDurationSec = watchedDurationSec,
        assessment = assessment,
        externalImportKey = externalImportKey,
        playerPlatform = playerPlatform,
    )

class DuplicateClustererTest :
    FunSpec({
        test("returns empty for fewer than two plays and skips same-server pairs unless includeSameServer=true") {
            val base = 1_750_000_000_000L
            val a = clusterPlay("p-1", "srv-plex", base, base + 3_600_000L, assessment = LIVE_TELEMETRY)
            val b = clusterPlay("p-2", "srv-plex", base + 10_000L, base + 3_605_000L, assessment = SPARSE_ASSESSMENT)

            DuplicateClusterer.clusterEntityPlays(listOf(a)).let { res ->
                res.clusters.shouldBeEmpty()
                res.ambiguousClusters.shouldBeEmpty()
            }

            DuplicateClusterer.clusterEntityPlays(listOf(a, b), includeSameServer = false).let { res ->
                res.clusters.shouldBeEmpty()
                res.ambiguousClusters.shouldBeEmpty()
            }

            DuplicateClusterer.clusterEntityPlays(listOf(a, b), includeSameServer = true).let { res ->
                res.ambiguousClusters.shouldBeEmpty()
                res.clusters shouldHaveSize 1
                val cluster = res.clusters.single()
                cluster.clusterId shouldStartWith "dup-"
                cluster.keeper.id shouldBe "p-1"
                cluster.losers.map { it.id } shouldContainExactly listOf("p-2")
                cluster.watchDurationSecToRemove shouldBe 3_595L
            }
        }

        test("forms deterministic cross-server cliques of size 2 and 3 and picks keeper via PlayKeeperComparator") {
            val base = 1_750_000_000_000L
            val plex = clusterPlay("p-plex", "srv-plex", base, base + 5_400_000L, assessment = RICH_TELEMETRY)
            val silo = clusterPlay("p-silo", "srv-silo", base + 5_000L, base + 5_400_000L, assessment = SPARSE_ASSESSMENT)
            val jelly = clusterPlay("p-jf", "srv-jf", base + 15_000L, base + 5_400_000L, assessment = LIVE_TELEMETRY)

            val res1 = DuplicateClusterer.clusterEntityPlays(listOf(silo, plex, jelly))
            val res2 = DuplicateClusterer.clusterEntityPlays(listOf(jelly, silo, plex))
            res1.clusters shouldHaveSize 1
            res1.ambiguousClusters.shouldBeEmpty()
            res1.clusters.single().clusterId shouldBe res2.clusters.single().clusterId
            res1.clusters.single().keeper.id shouldBe "p-jf"
            res1.clusters.single().losers.map { it.id } shouldContainExactly listOf("p-plex", "p-silo")

            // Preferred server overrides LIVE_MIRU when both have stream telemetry
            val resPref = DuplicateClusterer.clusterEntityPlays(listOf(silo, plex, jelly), preferredServerId = "srv-plex")
            resPref.clusters.single().keeper.id shouldBe "p-plex"
            resPref.clusters.single().losers.map { it.id } shouldContainExactly listOf("p-silo", "p-jf")
        }

        test("routes non-clique transitive chains of 3+ plays to ambiguousClusters instead of auto-deleting") {
            val base = 1_750_000_000_000L
            // A: [0, 30m] on srv-1, B: [20m, 50m] on srv-2, C: [45m, 75m] on srv-3
            // A overlaps B, B overlaps C, but A does NOT overlap C (gap = 15m > 5m tolerance)
            val a = clusterPlay("p-a", "srv-1", base, base + 1_800_000L)
            val b = clusterPlay("p-b", "srv-2", base + 1_200_000L, base + 3_000_000L)
            val c = clusterPlay("p-c", "srv-3", base + 2_700_000L, base + 4_500_000L)

            val res = DuplicateClusterer.clusterEntityPlays(listOf(a, b, c))
            res.clusters.shouldBeEmpty()
            res.ambiguousClusters shouldHaveSize 1
            res.ambiguousClusters.single().plays.map { it.id } shouldContainExactly listOf("p-a", "p-b", "p-c")
        }

        test("enforces episode S/E vs folded-title compatibility without colliding distinct S/E episodes sharing a title") {
            val base = 1_750_000_000_000L
            // S01E01 "Pilot" vs title-only "Pilot" -> compatible
            val indexedEp =
                clusterPlay(
                    id = "ep-1",
                    serverId = "srv-plex",
                    startedAtMs = base,
                    stoppedAtMs = base + 2_400_000L,
                    mediaType = "episode",
                    title = "Pilot",
                    parentIndex = 1,
                    mediaIndex = 1,
                )
            val titleOnlyEp =
                clusterPlay(
                    id = "ep-2",
                    serverId = "srv-silo",
                    startedAtMs = base + 5_000L,
                    stoppedAtMs = base + 2_405_000L,
                    mediaType = "episode",
                    title = "  PILOT ",
                    parentIndex = null,
                    mediaIndex = null,
                )
            val matched = DuplicateClusterer.clusterEntityPlays(listOf(indexedEp, titleOnlyEp))
            matched.clusters shouldHaveSize 1

            // S01E01 "Pilot" vs S02E01 "Pilot" -> BOTH have indices -> must NOT match
            val season2Ep =
                indexedEp.copy(
                    id = "ep-s2",
                    serverId = "srv-silo",
                    parentIndex = 2,
                    mediaIndex = 1,
                )
            val distinctSeasons = DuplicateClusterer.clusterEntityPlays(listOf(indexedEp, season2Ep))
            distinctSeasons.clusters.shouldBeEmpty()
            distinctSeasons.ambiguousClusters.shouldBeEmpty()
        }

        test("does not collide back-to-back short music tracks across servers") {
            val base = 1_750_000_000_000L
            // Two 3-minute listens of the same track separated by 45s (> 30s track tolerance cap)
            val play1 =
                clusterPlay(
                    id = "t-1",
                    serverId = "srv-plex",
                    startedAtMs = base,
                    stoppedAtMs = base + 180_000L,
                    mediaType = "track",
                    title = "Time",
                )
            val play2 =
                clusterPlay(
                    id = "t-2",
                    serverId = "srv-silo",
                    startedAtMs = base + 225_000L,
                    stoppedAtMs = base + 405_000L,
                    mediaType = "track",
                    title = "Time",
                )
            val res = DuplicateClusterer.clusterEntityPlays(listOf(play1, play2))
            res.clusters.shouldBeEmpty()
            res.ambiguousClusters.shouldBeEmpty()
        }

        test("with includeSameServer=false, two plays on srv-1 plus one overlapping play on srv-2 are flagged ambiguous") {
            val base = 1_750_000_000_000L
            val s1a = clusterPlay("p-s1a", "srv-1", base, base + 3_600_000L, assessment = LIVE_TELEMETRY)
            val s1b = clusterPlay("p-s1b", "srv-1", base + 5_000L, base + 3_605_000L, assessment = RICH_TELEMETRY)
            val s2 = clusterPlay("p-s2", "srv-2", base + 10_000L, base + 3_610_000L, assessment = SPARSE_ASSESSMENT)

            val crossOnly = DuplicateClusterer.clusterEntityPlays(listOf(s1a, s1b, s2), includeSameServer = false)
            crossOnly.clusters.shouldBeEmpty()
            crossOnly.ambiguousClusters shouldHaveSize 1

            val withSame = DuplicateClusterer.clusterEntityPlays(listOf(s1a, s1b, s2), includeSameServer = true)
            withSame.ambiguousClusters.shouldBeEmpty()
            withSame.clusters shouldHaveSize 1
            withSame.clusters.single().losers shouldHaveSize 2
        }

        test("same-server overlaps never pair same-source sessions or conflicting known platforms") {
            val base = 1_750_000_000_000L

            // Device handoff on same server: Live Miru on iOS (60%) overlapping Live Miru on Android TV (100%)
            val liveIos =
                clusterPlay(
                    id = "p-live-ios",
                    serverId = "srv-plex",
                    startedAtMs = base,
                    stoppedAtMs = base + 1_918_000L,
                    assessment = LIVE_TELEMETRY,
                    externalImportKey = null,
                    playerPlatform = "iOS",
                )
            val liveAndroidTv =
                clusterPlay(
                    id = "p-live-tv",
                    serverId = "srv-plex",
                    startedAtMs = base + 1_800_000L,
                    stoppedAtMs = base + 3_187_000L,
                    assessment = LIVE_TELEMETRY,
                    externalImportKey = null,
                    playerPlatform = "Android TV",
                )
            DuplicateClusterer.clusterEntityPlays(listOf(liveIos, liveAndroidTv), includeSameServer = true).let { res ->
                res.clusters.shouldBeEmpty()
                res.ambiguousClusters.shouldBeEmpty()
            }

            // Even on the same platform, two Live Miru rows or two Tautulli rows on the same server are not paired
            val liveIos2 = liveIos.copy(id = "p-live-ios-2", startedAtMs = base + 5_000L)
            DuplicateClusterer.clusterEntityPlays(listOf(liveIos, liveIos2), includeSameServer = true).clusters.shouldBeEmpty()

            val tautulli1 =
                clusterPlay(
                    id = "p-t1",
                    serverId = "srv-plex",
                    startedAtMs = base,
                    stoppedAtMs = base + 1_900_000L,
                    assessment = RICH_TELEMETRY,
                    externalImportKey = "tautulli:srv-plex:101",
                    playerPlatform = "iOS",
                )
            val tautulli2 =
                tautulli1.copy(
                    id = "p-t2",
                    startedAtMs = base + 1_800_000L,
                    stoppedAtMs = base + 3_100_000L,
                    externalImportKey = "tautulli:srv-plex:102",
                    playerPlatform = "iOS",
                )
            DuplicateClusterer.clusterEntityPlays(listOf(tautulli1, tautulli2), includeSameServer = true).clusters.shouldBeEmpty()

            // Cross-source on the same server with conflicting known platforms (iOS vs Android TV) must NOT match
            val tautulliTv = tautulli1.copy(id = "p-t-tv", playerPlatform = "Android TV")
            DuplicateClusterer.clusterEntityPlays(listOf(liveIos, tautulliTv), includeSameServer = true).clusters.shouldBeEmpty()

            // Cross-source on the same server with matching platform (case-insensitive) DOES match
            val tautulliIos = tautulli1.copy(id = "p-t-ios", playerPlatform = "ios")
            DuplicateClusterer.clusterEntityPlays(listOf(liveIos, tautulliIos), includeSameServer = true).clusters shouldHaveSize 1

            // Cross-source on the same server with legacy raw platform alias ("iPhoneOS" vs "iOS", "Apple TV" vs "tvOS") DOES match
            val tautulliLegacyIos = tautulli1.copy(id = "p-t-legacy-ios", playerPlatform = "iPhoneOS")
            DuplicateClusterer.clusterEntityPlays(listOf(liveIos, tautulliLegacyIos), includeSameServer = true).clusters shouldHaveSize 1

            val liveTvOs = liveIos.copy(id = "p-live-tvos", playerPlatform = "tvOS")
            val tautulliAppleTv = tautulli1.copy(id = "p-t-appletv", playerPlatform = "Apple TV")
            DuplicateClusterer.clusterEntityPlays(listOf(liveTvOs, tautulliAppleTv), includeSameServer = true).clusters shouldHaveSize 1

            // Cross-source on the same server where one side lacks platform (sparse native import) DOES match
            val sparseNative =
                clusterPlay(
                    id = "p-sparse",
                    serverId = "srv-plex",
                    startedAtMs = base + 1_915_000L,
                    stoppedAtMs = base + 1_915_000L,
                    assessment = SPARSE_ASSESSMENT,
                    externalImportKey = "plex-native:srv-plex:1",
                    playerPlatform = null,
                )
            DuplicateClusterer.clusterEntityPlays(listOf(liveIos, sparseNative), includeSameServer = true).clusters shouldHaveSize 1

            // Cross-server matching still pairs overlapping plays even with same source or different platforms
            val otherServerLive = liveAndroidTv.copy(id = "p-silo-live", serverId = "srv-silo")
            DuplicateClusterer.clusterEntityPlays(listOf(liveIos, otherServerLive), includeSameServer = false).clusters shouldHaveSize 1

            // Two Live Miru sessions on srv-plex + one overlapping Silo play stays ambiguous even with includeSameServer=true
            val siloOverlap =
                clusterPlay(
                    id = "p-silo-overlap",
                    serverId = "srv-silo",
                    startedAtMs = base + 1_820_000L,
                    stoppedAtMs = base + 1_910_000L,
                    assessment = SPARSE_ASSESSMENT,
                    externalImportKey = "silo-native:srv-silo:1",
                )
            DuplicateClusterer
                .clusterEntityPlays(listOf(liveIos, liveAndroidTv, siloOverlap), includeSameServer = true)
                .let { res ->
                    res.clusters.shouldBeEmpty()
                    res.ambiguousClusters shouldHaveSize 1
                }
        }
    })
