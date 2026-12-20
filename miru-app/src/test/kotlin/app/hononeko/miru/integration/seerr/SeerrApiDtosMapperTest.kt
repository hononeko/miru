package app.hononeko.miru.integration.seerr

import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

class SeerrApiDtosMapperTest :
    FunSpec({
        test("toExternalMediaRequest maps 4K vs standard status, type fallback, timestamps, and requester fallback chain") {
            // Unsupported type on both request and media returns null
            SeerrRequestDto(id = 1L, status = 2, type = "music", media = SeerrRequestMediaDto(mediaType = "unknown"))
                .toExternalMediaRequest()
                .shouldBeNull()

            // 4K movie with media type fallback, offset timestamps, and mediaAddedAt -> availableAtMs
            val req4k =
                SeerrRequestDto(
                    id = 42L,
                    status = 2,
                    type = null,
                    is4k = true,
                    createdAt = "not-a-date",
                    updatedAt = "2026-01-10T12:00:00+02:00",
                    media =
                        SeerrRequestMediaDto(
                            mediaType = "movie",
                            tmdbId = 550L,
                            tvdbId = 0L,
                            status = 1,
                            status4k = 5,
                            ratingKey = "  ",
                            ratingKey4k = " rk-4k ",
                            jellyfinMediaId = "jf-1",
                            jellyfinMediaId4k = " ",
                            mediaAddedAt = "2026-01-11T00:00:00Z",
                            updatedAt = "2026-01-12T00:00:00Z",
                        ),
                    requestedBy =
                        SeerrRequestUserDto(
                            id = 7L,
                            displayName = "  ",
                            username = "  ",
                            plexUsername = "  ",
                            jellyfinUsername = "jf_alice",
                            email = "alice@example.com",
                            plexId = JsonPrimitive(" 999 "),
                            jellyfinUserId = " jf-u1 ",
                        ),
                ).toExternalMediaRequest().shouldNotBeNull()

            req4k.mediaType shouldBe ExternalMediaType.MOVIE
            req4k.status shouldBe ExternalRequestStatus.APPROVED
            req4k.mediaStatus shouldBe ExternalMediaAvailabilityStatus.AVAILABLE
            req4k.tmdbId shouldBe 550L
            req4k.tvdbId.shouldBeNull()
            req4k.ratingKey.shouldBeNull()
            req4k.ratingKey4k shouldBe "rk-4k"
            req4k.jellyfinMediaId shouldBe "jf-1"
            req4k.jellyfinMediaId4k.shouldBeNull()
            req4k.requestedAtMs shouldBe req4k.updatedAtMs
            req4k.availableAtMs.shouldNotBeNull()
            req4k.requester.displayName shouldBe "jf_alice"
            req4k.requester.plexId shouldBe "999"
            req4k.requester.jellyfinUserId shouldBe "jf-u1"

            // Partially available TV request using media.updatedAt fallback, email displayName fallback, JsonNull plexId
            val partialTv =
                SeerrRequestDto(
                    id = 43L,
                    status = 1,
                    type = "tv",
                    is4k = false,
                    createdAt = null,
                    updatedAt = null,
                    media =
                        SeerrRequestMediaDto(
                            mediaType = "tv",
                            tmdbId = -1L,
                            tvdbId = 81189L,
                            status = 4,
                            mediaAddedAt = null,
                            updatedAt = "2026-01-15T00:00:00Z",
                        ),
                    requestedBy =
                        SeerrRequestUserDto(
                            id = 8L,
                            email = " bob@example.com ",
                            plexId = JsonNull,
                        ),
                ).toExternalMediaRequest().shouldNotBeNull()

            partialTv.mediaStatus shouldBe ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
            partialTv.requestedAtMs shouldBe 0L
            partialTv.availableAtMs.shouldNotBeNull()
            partialTv.tmdbId.shouldBeNull()
            partialTv.tvdbId shouldBe 81189L
            partialTv.requester.displayName shouldBe "bob@example.com"
            partialTv.requester.plexId.shouldBeNull()

            // Pending request with null requestedBy & null media -> availableAtMs is null, empty requester
            val pendingNulls =
                SeerrRequestDto(
                    id = 44L,
                    status = 3,
                    type = "movie",
                    media = null,
                    requestedBy = null,
                ).toExternalMediaRequest().shouldNotBeNull()
            pendingNulls.status shouldBe ExternalRequestStatus.DECLINED
            pendingNulls.mediaStatus shouldBe ExternalMediaAvailabilityStatus.UNKNOWN
            pendingNulls.availableAtMs.shouldBeNull()
            pendingNulls.requester.displayName.shouldBeNull()

            // Page wrapper defaults when pageInfo is null
            val page =
                SeerrRequestsPageDto(pageInfo = null, results = listOf(SeerrRequestDto(id = 44L, status = 2, type = "movie")))
                    .toExternalMediaRequestPage()
            page.page shouldBe 1
            page.totalPages shouldBe 0
            page.totalResults shouldBe 1
            page.results.size shouldBe 1
        }

        test("parseSeerrTimestampMs handles blank, ISO instant, offset datetime, and invalid strings") {
            parseSeerrTimestampMs(null).shouldBeNull()
            parseSeerrTimestampMs("   ").shouldBeNull()
            parseSeerrTimestampMs("garbage").shouldBeNull()
            parseSeerrTimestampMs("2026-01-01T00:00:00Z").shouldNotBeNull()
            parseSeerrTimestampMs("2026-01-01T02:00:00+02:00") shouldBe parseSeerrTimestampMs("2026-01-01T00:00:00Z")
        }
    })
