package app.hononeko.miru.persistence.model

import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.requests.CanonicalRequestTarget
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class MediaRequestDeduplicatorTest :
    FunSpec({
        @Suppress("LongParameterList")
        fun sampleRecord(
            id: String,
            sourceType: String,
            sourceInstanceId: String,
            externalRequestId: String,
            mediaType: CanonicalRequestMediaType = CanonicalRequestMediaType.MOVIE,
            mediaEntityId: Long? = null,
            tmdbId: Long? = null,
            tvdbId: Long? = null,
            title: String? = null,
            year: Int? = null,
            miruAccountId: String? = null,
            mirroredProviderHint: String? = null,
            mirroredExternalId: String? = null,
            extraMirrors: List<CanonicalMirrorRef> = emptyList(),
            targets: List<CanonicalRequestTarget> = emptyList(),
        ): MediaRequestCacheRecord =
            MediaRequestCacheRecord(
                id = id,
                sourceType = sourceType,
                sourceInstanceId = sourceInstanceId,
                externalRequestId = externalRequestId,
                requestStatus = CanonicalRequestStatus.APPROVED,
                mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                mediaType = mediaType,
                title = title,
                year = year,
                tmdbId = tmdbId,
                tvdbId = tvdbId,
                mediaEntityId = mediaEntityId,
                miruAccountId = miruAccountId,
                mirroredProviderHint = mirroredProviderHint,
                mirroredExternalId = mirroredExternalId,
                detail = MediaRequestDetailPayload(targets = targets, mirrorRefs = extraMirrors),
                requestedAtMs = 1_000L,
                syncedAtMs = 2_000L,
            )

        test("merges mirrored Silo and Seerr pair when tmdbId and mediaType match and enriches missing fields") {
            val silo =
                sampleRecord(
                    id = "req-silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "silo-uuid-1",
                    tmdbId = 550L,
                    title = "Fight Club",
                    year = 1999,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                )
            val seerr =
                sampleRecord(
                    id = "req-seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    externalRequestId = "42",
                    tmdbId = 550L,
                    mediaEntityId = 99L,
                    miruAccountId = "acc-1",
                )

            val deduplicated = MediaRequestDeduplicator.deduplicate(listOf(silo, seerr))
            deduplicated shouldHaveSize 1
            val item = deduplicated.single()
            item.primary.id shouldBe "req-silo-1"
            item.mirroredPartners.map { it.id } shouldBe listOf("req-seerr-42")
            item.merged.title shouldBe "Fight Club"
            item.merged.mediaEntityId shouldBe 99L
            item.merged.miruAccountId shouldBe "acc-1"
        }

        test("does NOT merge when mirrored external ID matches but tmdbId contradicts (cross-instance collision guard)") {
            val silo =
                sampleRecord(
                    id = "req-silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "silo-uuid-1",
                    tmdbId = 550L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                )
            val unrelatedSeerr =
                sampleRecord(
                    id = "req-seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-other",
                    externalRequestId = "42",
                    tmdbId = 999L,
                )

            val deduplicated = MediaRequestDeduplicator.deduplicate(listOf(silo, unrelatedSeerr))
            deduplicated shouldHaveSize 2
            deduplicated.all { it.mirroredPartners.isEmpty() } shouldBe true
        }

        test("does NOT merge when neither record shares mediaEntityId, tmdbId, or tvdbId") {
            val silo =
                sampleRecord(
                    id = "req-silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "silo-uuid-1",
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                )
            val seerr =
                sampleRecord(
                    id = "req-seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    externalRequestId = "42",
                )

            val deduplicated = MediaRequestDeduplicator.deduplicate(listOf(silo, seerr))
            deduplicated shouldHaveSize 2
        }

        test("does NOT merge when mediaType differs even with identical numeric IDs") {
            val silo =
                sampleRecord(
                    id = "req-silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "silo-uuid-1",
                    mediaType = CanonicalRequestMediaType.MOVIE,
                    tmdbId = 100L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                )
            val seerr =
                sampleRecord(
                    id = "req-seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    externalRequestId = "42",
                    mediaType = CanonicalRequestMediaType.TV,
                    tmdbId = 100L,
                )

            val deduplicated = MediaRequestDeduplicator.deduplicate(listOf(silo, seerr))
            deduplicated shouldHaveSize 2
        }

        test("merges via tvdbId match for TV shows and supports detail.mirrorRefs") {
            val silo =
                sampleRecord(
                    id = "req-silo-tv",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "silo-tv-1",
                    mediaType = CanonicalRequestMediaType.TV,
                    tvdbId = 81189L,
                    extraMirrors = listOfNotNull(CanonicalMirrorRef.of("seerr", "77")),
                )
            val seerr =
                sampleRecord(
                    id = "req-seerr-77",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    externalRequestId = "77",
                    mediaType = CanonicalRequestMediaType.TV,
                    tvdbId = 81189L,
                )

            val deduplicated = MediaRequestDeduplicator.deduplicate(listOf(seerr, silo))
            deduplicated shouldHaveSize 1
            deduplicated.single().primary.id shouldBe "req-silo-tv"
            deduplicated.single().mirroredPartners.map { it.id } shouldBe listOf("req-seerr-77")
        }

        test("merges when providerHint is omitted (e.g. Silo Seerr plugin target) and media identity matches") {
            val silo =
                sampleRecord(
                    id = "req-silo-77",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "158230746086042555",
                    tmdbId = 1831555L,
                    title = "A Deadly Affair",
                    targets =
                        listOf(
                            CanonicalRequestTarget(
                                id = "11",
                                status = "completed",
                                integrationKind = null,
                                externalId = "77",
                            ),
                        ),
                )
            val seerr =
                sampleRecord(
                    id = "req-seerr-77",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    externalRequestId = "77",
                    tmdbId = 1831555L,
                    mediaEntityId = 9339L,
                )

            val deduplicated = MediaRequestDeduplicator.deduplicate(listOf(seerr, silo))
            deduplicated shouldHaveSize 1
            deduplicated.single().primary.id shouldBe "req-silo-77"
            deduplicated.single().mirroredPartners.map { it.id } shouldBe listOf("req-seerr-77")
            deduplicated.single().merged.mediaEntityId shouldBe 9339L
        }

        test("does NOT merge unhinted mirror ref when tmdbId contradicts or target is an arr server") {
            val siloWrongTitle =
                sampleRecord(
                    id = "req-silo-mismatch",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "silo-1",
                    tmdbId = 111L,
                    extraMirrors = listOfNotNull(CanonicalMirrorRef.of(null, "77")),
                )
            val siloRadarrTarget =
                sampleRecord(
                    id = "req-silo-radarr",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalRequestId = "silo-2",
                    tmdbId = 1831555L,
                    targets =
                        listOf(
                            CanonicalRequestTarget(
                                id = "12",
                                status = "completed",
                                integrationKind = "radarr",
                                externalId = "77",
                            ),
                        ),
                )
            val seerr =
                sampleRecord(
                    id = "req-seerr-77",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    externalRequestId = "77",
                    tmdbId = 1831555L,
                )

            MediaRequestDeduplicator.deduplicate(listOf(siloWrongTitle, seerr)) shouldHaveSize 2
            MediaRequestDeduplicator.deduplicate(listOf(siloRadarrTarget, seerr)) shouldHaveSize 2
        }

        test("deterministicLegacyRequestId is stable and within JS safe integer range") {
            val id1 = deterministicLegacyRequestId("silo", "srv-1", "req-abc-123")
            val id2 = deterministicLegacyRequestId("silo", "srv-1", "req-abc-123")
            val id3 = deterministicLegacyRequestId("silo", "srv-1", "req-abc-124")
            id1 shouldBe id2
            (id1 > 0L) shouldBe true
            (id1 <= 0x001F_FFFF_FFFF_FFFFL) shouldBe true
            (id1 != id3) shouldBe true
        }

        test("MediaRequestJsonCodec round-trips seasons, decisions, and detail payload safely") {
            val detail = MediaRequestDetailPayload(outcomeReason = "No 4K release yet", posterPath = "/odyssey_1.jpg")
            val encoded = MediaRequestJsonCodec.encodeDetail(detail)
            val decoded = MediaRequestJsonCodec.decodeDetail(encoded)
            decoded.outcomeReason shouldBe "No 4K release yet"
            decoded.posterPath shouldBe "/odyssey_1.jpg"
            MediaRequestJsonCodec.decodeDetail("""{"posterPath":"/../evil.jpg"}""").posterPath shouldBe null
            MediaRequestJsonCodec.decodeDetail("not-json") shouldBe MediaRequestDetailPayload.EMPTY
            MediaRequestJsonCodec.decodeSeasons(MediaRequestJsonCodec.encodeSeasons(listOf(1, 2, 2, -1))) shouldBe listOf(1, 2)
            MediaRequestJsonCodec.decodeDecisions("bad-json").shouldBeEmpty()
        }

        test("merged inherits valid posterPath from mirrored partner") {
            val primary =
                sampleRecord(
                    id = "silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo",
                    externalRequestId = "silo-1",
                    tmdbId = 1170608L,
                )
            val partner =
                sampleRecord(
                    id = "seerr-4",
                    sourceType = "seerr",
                    sourceInstanceId = "ext-seerr",
                    externalRequestId = "4",
                    tmdbId = 1170608L,
                ).copy(detail = MediaRequestDetailPayload(posterPath = "/odyssey.jpg"))
            val merged = DeduplicatedMediaRequest(primary = primary, mirroredPartners = listOf(partner)).merged
            merged.detail.posterPath shouldBe "/odyssey.jpg"
        }

        test("merged promotes stronger partner mediaStatus for non-terminal primary but not terminal negative primary") {
            val processingPrimary =
                sampleRecord(
                    id = "silo-proc",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo",
                    externalRequestId = "silo-proc",
                    tmdbId = 550L,
                ).copy(
                    requestStatus = CanonicalRequestStatus.APPROVED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.PROCESSING,
                )
            val availablePartner =
                sampleRecord(
                    id = "seerr-avail",
                    sourceType = "seerr",
                    sourceInstanceId = "ext-seerr",
                    externalRequestId = "99",
                    tmdbId = 550L,
                ).copy(
                    requestStatus = CanonicalRequestStatus.COMPLETED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.AVAILABLE,
                    availableAtMs = 9_000L,
                )
            val promoted =
                DeduplicatedMediaRequest(primary = processingPrimary, mirroredPartners = listOf(availablePartner)).merged
            promoted.mediaStatus shouldBe CanonicalMediaAvailabilityStatus.AVAILABLE
            promoted.availableAtMs shouldBe 9_000L

            val declinedPrimary =
                processingPrimary.copy(
                    requestStatus = CanonicalRequestStatus.DECLINED,
                    mediaStatus = CanonicalMediaAvailabilityStatus.UNKNOWN,
                )
            val keptDeclined =
                DeduplicatedMediaRequest(primary = declinedPrimary, mirroredPartners = listOf(availablePartner)).merged
            keptDeclined.mediaStatus shouldBe CanonicalMediaAvailabilityStatus.UNKNOWN
        }
    })
