package app.hononeko.miru.persistence.repository

import app.hononeko.miru.integration.ExternalMediaType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

private data class TestSeerrDescriptor(
    override val mediaType: ExternalMediaType = ExternalMediaType.MOVIE,
    override val is4k: Boolean = false,
    override val ratingKey: String? = null,
    override val ratingKey4k: String? = null,
    override val jellyfinMediaId: String? = null,
    override val jellyfinMediaId4k: String? = null,
    override val entityLiveServerId: String? = null,
) : SeerrMediaRequestDescriptor

class SeerrQuerySupportTest :
    FunSpec({
        fun footprint(
            serverId: String = "srv-1",
            ratingKey: String = "rk-1",
            fileSizeBytes: Long? = 1_000L,
            resolutionRank: Int? = SEERR_RES_RANK_1080,
            thumbPath: String? = "/thumb/1",
        ) = SeerrLiveMediaFootprint(
            entityId = 1L,
            serverId = serverId,
            ratingKey = ratingKey,
            sectionKey = "sec-1",
            title = "Movie",
            year = 2024,
            thumbPath = thumbPath,
            fileSizeBytes = fileSizeBytes,
            videoResolution = seerrRankToResolutionLabel(resolutionRank),
            resolutionRank = resolutionRank,
            minAddedAtMs = 1_000L,
            episodeCount = null,
        )

        test("selectSeerrFootprintForRequest handles empty list, preferred rating keys, 4K filtering, and tie-breaking") {
            selectSeerrFootprintForRequest(TestSeerrDescriptor(), emptyList()).shouldBeNull()

            val f1080 = footprint(serverId = "srv-a", ratingKey = "rk-1080", fileSizeBytes = 5_000L, resolutionRank = SEERR_RES_RANK_1080)
            val f4k = footprint(serverId = "srv-b", ratingKey = "rk-4k", fileSizeBytes = 20_000L, resolutionRank = SEERR_RES_RANK_4K)

            // Preferred key match wins over size
            selectSeerrFootprintForRequest(
                TestSeerrDescriptor(is4k = false, ratingKey = "rk-1080"),
                listOf(f1080, f4k),
            ) shouldBe f1080
            selectSeerrFootprintForRequest(
                TestSeerrDescriptor(is4k = true, jellyfinMediaId4k = "rk-4k"),
                listOf(f1080, f4k),
            ) shouldBe f4k

            // Movie 4K preference filters to 4K or non-4K, falling back when none match
            selectSeerrFootprintForRequest(TestSeerrDescriptor(is4k = false), listOf(f1080, f4k)) shouldBe f1080
            selectSeerrFootprintForRequest(TestSeerrDescriptor(is4k = true), listOf(f1080, f4k)) shouldBe f4k
            selectSeerrFootprintForRequest(TestSeerrDescriptor(is4k = true), listOf(f1080)) shouldBe f1080
            selectSeerrFootprintForRequest(TestSeerrDescriptor(is4k = false), listOf(f4k)) shouldBe f4k

            // TV ignores 4K filter and breaks ties by fileSize -> liveServerId -> thumbPath -> serverId -> ratingKey
            val tieNoThumb = footprint(serverId = "srv-a", ratingKey = "rk-a", fileSizeBytes = null, thumbPath = null)
            val tieWithThumb = footprint(serverId = "srv-b", ratingKey = "rk-b", fileSizeBytes = null, thumbPath = "/t")
            selectSeerrFootprintForRequest(
                TestSeerrDescriptor(mediaType = ExternalMediaType.TV, entityLiveServerId = "srv-x"),
                listOf(tieNoThumb, tieWithThumb),
            ) shouldBe tieWithThumb

            val tieLiveServer = footprint(serverId = "srv-live", ratingKey = "rk-z", fileSizeBytes = null, thumbPath = null)
            selectSeerrFootprintForRequest(
                TestSeerrDescriptor(mediaType = ExternalMediaType.TV, entityLiveServerId = "srv-live"),
                listOf(tieWithThumb, tieLiveServer),
            ) shouldBe tieLiveServer
        }

        test("maps resolution ranks, canonical requester keys, and requester media user IDs") {
            seerrRankToResolutionLabel(null).shouldBeNull()
            seerrRankToResolutionLabel(4320) shouldBe "4k"
            seerrRankToResolutionLabel(2160) shouldBe "4k"
            seerrRankToResolutionLabel(1440) shouldBe "1440"
            seerrRankToResolutionLabel(1080) shouldBe "1080"
            seerrRankToResolutionLabel(720) shouldBe "720"
            seerrRankToResolutionLabel(480) shouldBe "480"

            canonicalSeerrRequesterKey("acc-1", "u-1", 10L) shouldBe "account:acc-1"
            canonicalSeerrRequesterKey(null, "u-1", 10L) shouldBe "user:u-1"
            canonicalSeerrRequesterKey(null, null, 10L) shouldBe "seerr:10"
            canonicalSeerrRequesterKey(null, null, null) shouldBe "unknown"

            resolveSeerrRequesterMediaUserIds(
                miruUserId = "u-1",
                effectiveAccountId = "acc-1",
                mediaUserIdsByAccount = mapOf("acc-1" to setOf("u-2", "u-3")),
            ) shouldContainExactlyInAnyOrder setOf("u-1", "u-2", "u-3")
            resolveSeerrRequesterMediaUserIds(null, "missing", emptyMap()) shouldBe emptySet()
        }
    })
