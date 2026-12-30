package app.hononeko.miru.persistence.model

import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueClientObservations
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssuePlaybackContext
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueSubtitle
import app.hononeko.miru.issues.CanonicalIssueVersion
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class ReportedIssueDeduplicatorTest :
    FunSpec({
        @Suppress("LongParameterList")
        fun issueRecord(
            id: String,
            sourceType: String,
            sourceInstanceId: String,
            externalIssueId: String,
            mediaType: CanonicalMediaType = CanonicalMediaType.MOVIE,
            mediaEntityId: Long? = null,
            tmdbId: Long? = null,
            tvdbId: Long? = null,
            imdbId: String? = null,
            title: String? = null,
            year: Int? = null,
            mirroredProviderHint: String? = null,
            mirroredExternalId: String? = null,
            mirroredExternalUrl: String? = null,
            detail: ReportedIssueDetailPayload = ReportedIssueDetailPayload.EMPTY,
            reportCount: Int = 1,
            reportedAtMs: Long = 1_000L,
            updatedAtMs: Long = 2_000L,
        ): ReportedIssueCacheRecord =
            ReportedIssueCacheRecord(
                id = id,
                sourceType = sourceType,
                sourceInstanceId = sourceInstanceId,
                externalIssueId = externalIssueId,
                status = CanonicalIssueStatus.OPEN,
                category = CanonicalIssueCategory.SUBTITLES,
                mediaType = mediaType,
                title = title,
                year = year,
                tmdbId = tmdbId,
                tvdbId = tvdbId,
                imdbId = imdbId,
                mediaEntityId = mediaEntityId,
                reportCount = reportCount,
                mirroredProviderHint = mirroredProviderHint,
                mirroredExternalId = mirroredExternalId,
                mirroredExternalUrl = mirroredExternalUrl,
                detail = detail,
                reportedAtMs = reportedAtMs,
                updatedAtMs = updatedAtMs,
                firstSeenAtMs = reportedAtMs,
                syncedAtMs = updatedAtMs,
            )

        test("merges Silo and Seerr mirror pair when media identity matches and preserves rich diagnostics plus comments") {
            val siloReport =
                CanonicalIssueReport(
                    id = "rep-1",
                    reporter = CanonicalActorRef(externalUserId = "u1", displayName = "Alice"),
                    description = "Subs out of sync",
                    positionMs = 42_000L,
                    playbackContext = CanonicalIssuePlaybackContext(playbackSessionId = "sess-99", playMethod = "direct_play"),
                    createdAtMs = 1_500L,
                )
            val siloFile =
                CanonicalIssueFile(
                    fileId = "f-1",
                    filePath = "/movies/dune.mkv",
                    resolution = "4k",
                    hdr = true,
                )
            val seerrComment =
                CanonicalIssueActivity(
                    id = "c-1",
                    kind = "comment",
                    authorName = "Bob",
                    body = "Looking into it",
                    createdAtMs = 2_500L,
                )
            val silo =
                issueRecord(
                    id = "iss-silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo-1",
                    externalIssueId = "silo-uuid-1",
                    tmdbId = 693134L,
                    title = "Dune: Part Two",
                    year = 2024,
                    mirroredProviderHint = null,
                    mirroredExternalId = "42",
                    mirroredExternalUrl = "https://seerr.example.com/issues/42",
                    detail =
                        ReportedIssueDetailPayload(
                            detailFetched = true,
                            version = CanonicalIssueVersion(fileId = "f-1", label = "4K Remux"),
                            reports = listOf(siloReport),
                            files = listOf(siloFile),
                            folderPaths = listOf("/movies"),
                        ),
                    reportCount = 2,
                    reportedAtMs = 1_500L,
                    updatedAtMs = 2_000L,
                )
            val seerr =
                issueRecord(
                    id = "iss-seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-seerr-1",
                    externalIssueId = "42",
                    tmdbId = 693134L,
                    mediaEntityId = 77L,
                    detail =
                        ReportedIssueDetailPayload(
                            detailFetched = true,
                            activity = listOf(seerrComment),
                        ),
                    reportedAtMs = 1_600L,
                    updatedAtMs = 2_500L,
                )

            val deduplicated =
                ReportedIssueDeduplicator.deduplicate(
                    records = listOf(seerr, silo),
                    sourceExternalBaseUrls = mapOf(("seerr" to "int-seerr-1") to "https://seerr.example.com"),
                )
            deduplicated shouldHaveSize 1
            val item = deduplicated.single()
            item.primary.id shouldBe "iss-silo-1"
            item.mirroredPartners.map { it.id } shouldContainExactly listOf("iss-seerr-42")
            item.merged.title shouldBe "Dune: Part Two"
            item.merged.mediaEntityId shouldBe 77L
            item.merged.reportCount shouldBe 2
            item.merged.detail.reports shouldHaveSize 1
            item.merged.detail.files shouldHaveSize 1
            item.merged.detail.activity shouldHaveSize 1
            item.merged.detail.folderPaths shouldContainExactly listOf("/movies")
            item.merged.detail.version?.label shouldBe "4K Remux"
            item.merged.updatedAtMs shouldBe 2_500L
        }

        test("rejects false merges on conflicting external IDs, mediaType mismatch, same instance, or mismatched URL origin") {
            val base =
                issueRecord(
                    id = "silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-1",
                    externalIssueId = "ext-silo",
                    mediaType = CanonicalMediaType.MOVIE,
                    tmdbId = 550L,
                    imdbId = "tt0137523",
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "42",
                    mirroredExternalUrl = "https://seerr-a.example.com/issues/42",
                )

            // Conflicting tmdbId
            ReportedIssueDeduplicator.deduplicate(
                listOf(base, issueRecord("seerr-bad-tmdb", "seerr", "int-1", "42", tmdbId = 999L)),
            ) shouldHaveSize 2

            // Conflicting imdbId
            ReportedIssueDeduplicator.deduplicate(
                listOf(base, issueRecord("seerr-bad-imdb", "seerr", "int-1", "42", imdbId = "tt9999999")),
            ) shouldHaveSize 2

            // Conflicting mediaType
            ReportedIssueDeduplicator.deduplicate(
                listOf(base, issueRecord("seerr-bad-type", "seerr", "int-1", "42", mediaType = CanonicalMediaType.EPISODE, tmdbId = 550L)),
            ) shouldHaveSize 2

            // Same instance
            ReportedIssueDeduplicator.deduplicate(
                listOf(base, issueRecord("silo-same", "silo", "srv-1", "42", tmdbId = 550L)),
            ) shouldHaveSize 2

            // Mismatched public mirror URL origin even with same tmdbId and numeric ID
            ReportedIssueDeduplicator.deduplicate(
                records = listOf(base, issueRecord("seerr-b", "seerr", "int-2", "42", tmdbId = 550L)),
                sourceExternalBaseUrls = mapOf(("seerr" to "int-2") to "https://seerr-b.example.com"),
            ) shouldHaveSize 2

            // Split-horizon internal mirror URL (Docker/K8s) vs public externalUrl coalesces when media identity matches
            val splitHorizonSilo =
                base.copy(
                    id = "silo-split",
                    mirroredExternalUrl = "http://seerr:5055/issues/42",
                )
            ReportedIssueDeduplicator.deduplicate(
                records = listOf(splitHorizonSilo, issueRecord("seerr-pub", "seerr", "int-2", "42", tmdbId = 550L)),
                sourceExternalBaseUrls = mapOf(("seerr" to "int-2") to "https://requests.example.com"),
            ) shouldHaveSize 1

            // TV hierarchy family coalescing (Season 0 Special vs Show, Episode vs Show; conflicting seasons rejected)
            val siloSeasonZero =
                issueRecord(
                    id = "silo-s0",
                    sourceType = "silo",
                    sourceInstanceId = "srv-1",
                    externalIssueId = "ext-s0",
                    mediaType = CanonicalMediaType.SEASON,
                    tmdbId = 1396L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "90",
                ).copy(seasonNumber = 0)
            val seerrShow =
                issueRecord(
                    id = "seerr-90",
                    sourceType = "seerr",
                    sourceInstanceId = "int-1",
                    externalIssueId = "90",
                    mediaType = CanonicalMediaType.SHOW,
                    tmdbId = 1396L,
                )
            ReportedIssueDeduplicator.deduplicate(listOf(siloSeasonZero, seerrShow)) shouldHaveSize 1

            val seerrSeasonTwo = seerrShow.copy(id = "seerr-90-s2", mediaType = CanonicalMediaType.SEASON, seasonNumber = 2)
            ReportedIssueDeduplicator.deduplicate(listOf(siloSeasonZero, seerrSeasonTwo)) shouldHaveSize 2

            // No shared identity IDs and no candidate base URL
            val bareSilo =
                issueRecord("silo-bare", "silo", "srv-1", "ext-1", mirroredExternalId = "42")
            val bareSeerr =
                issueRecord("seerr-bare", "seerr", "int-1", "42")
            ReportedIssueDeduplicator.deduplicate(listOf(bareSilo, bareSeerr)) shouldHaveSize 2
        }

        test("merges when mirror URL origin matches and zero IDs conflict even if origin lacked tmdbId") {
            val silo =
                issueRecord(
                    id = "silo-no-tmdb",
                    sourceType = "silo",
                    sourceInstanceId = "srv-1",
                    externalIssueId = "uuid-1",
                    mirroredExternalId = "42",
                    mirroredExternalUrl = "https://seerr.example.com/issues/42",
                )
            val seerr =
                issueRecord(
                    id = "seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-1",
                    externalIssueId = "42",
                    tmdbId = 550L,
                )

            val dedup =
                ReportedIssueDeduplicator.deduplicate(
                    records = listOf(silo, seerr),
                    sourceExternalBaseUrls = mapOf(("seerr" to "int-1") to "https://seerr.example.com"),
                )
            dedup shouldHaveSize 1
            dedup.single().merged.tmdbId shouldBe 550L
        }

        test("merged view and playbackSessionOwner inherit serverId and session owner from mirrored partner") {
            val seerrPrimary =
                issueRecord(
                    id = "seerr-42",
                    sourceType = "seerr",
                    sourceInstanceId = "int-1",
                    externalIssueId = "42",
                    tmdbId = 550L,
                    mirroredProviderHint = "silo",
                    mirroredExternalId = "silo-uuid-1",
                ).copy(serverId = null, playbackSessionId = null)
            val siloPartner =
                issueRecord(
                    id = "silo-1",
                    sourceType = "silo",
                    sourceInstanceId = "srv-silo",
                    externalIssueId = "silo-uuid-1",
                    tmdbId = 550L,
                ).copy(serverId = "srv-silo", playbackSessionId = "sess-99")

            val dedup = ReportedIssueDeduplicator.deduplicate(listOf(seerrPrimary, siloPartner)).single()
            dedup.primary.id shouldBe "seerr-42"
            dedup.merged.serverId shouldBe "srv-silo"
            dedup.merged.playbackSessionId shouldBe "sess-99"
            dedup.playbackSessionOwner?.id shouldBe "silo-1"
            dedup.playbackSessionOwner?.sourceType shouldBe "silo"
            dedup.playbackSessionOwner?.serverId shouldBe "srv-silo"
        }

        test("ReportedIssueJsonCodec round-trips full detail payload and handles corrupt JSON safely") {
            val payload =
                ReportedIssueDetailPayload(
                    detailFetched = true,
                    version = CanonicalIssueVersion(fileId = "f1", label = "WEB-DL", hdr = true),
                    reports =
                        listOf(
                            CanonicalIssueReport(
                                id = "r1",
                                reporter = CanonicalActorRef(externalUserId = "u1", displayName = "Alice"),
                                description = "Stuttering",
                                positionMs = 10_000L,
                                playbackContext =
                                    CanonicalIssuePlaybackContext(
                                        playbackSessionId = "s-1",
                                        subtitle = CanonicalIssueSubtitle(language = "eng", codec = "ass", forced = false),
                                        adaptationReasons = listOf("codec_unsupported"),
                                    ),
                                clientObservations = CanonicalIssueClientObservations(decodeEngine = "mpv", droppedFrames = 12L),
                                createdAtMs = 5_000L,
                            ),
                        ),
                    activity = listOf(CanonicalIssueActivity(id = "a1", kind = "comment", body = "Checking", createdAtMs = 6_000L)),
                    files = listOf(CanonicalIssueFile(fileId = "f1", filePath = "/media/a.mkv", present = true)),
                    folderPaths = listOf("/media"),
                    mirrorRefs = listOfNotNull(CanonicalMirrorRef.of("seerr", "42", "https://seerr.example.com/issues/42")),
                    externalReporterId = "u1",
                )
            val encoded = ReportedIssueJsonCodec.encodeDetail(payload)
            val decoded = ReportedIssueJsonCodec.decodeDetail(encoded)
            decoded shouldBe payload
            ReportedIssueJsonCodec.decodeDetail("{broken") shouldBe ReportedIssueDetailPayload.EMPTY
            ReportedIssueJsonCodec.decodeDetail("") shouldBe ReportedIssueDetailPayload.EMPTY
        }

        test("does not merge distinct public IPv4 or IPv6 origins, but still merges private IP split-horizon") {
            val publicIpv4Silo =
                issueRecord(
                    id = "silo-pub-v4",
                    sourceType = "silo",
                    sourceInstanceId = "srv-1",
                    externalIssueId = "s-v4",
                    tmdbId = 101L,
                    mirroredProviderHint = "seerr",
                    mirroredExternalId = "77",
                    mirroredExternalUrl = "http://203.0.113.10:5055/issues/77",
                )
            val publicIpv4Seerr =
                issueRecord(
                    id = "seerr-pub-v4",
                    sourceType = "seerr",
                    sourceInstanceId = "seerr-1",
                    externalIssueId = "77",
                    tmdbId = 101L,
                )
            ReportedIssueDeduplicator.deduplicate(
                records = listOf(publicIpv4Silo, publicIpv4Seerr),
                sourceExternalBaseUrls = mapOf(("seerr" to "seerr-1") to "http://198.51.100.20:5055"),
            ) shouldHaveSize 2

            val publicIpv6Silo =
                publicIpv4Silo.copy(
                    id = "silo-pub-v6",
                    mirroredExternalUrl = "http://[2001:db8::1]:5055/issues/77",
                )
            ReportedIssueDeduplicator.deduplicate(
                records = listOf(publicIpv6Silo, publicIpv4Seerr),
                sourceExternalBaseUrls = mapOf(("seerr" to "seerr-1") to "http://[2606:4700::1]:5055"),
            ) shouldHaveSize 2

            val privateIpv4Silo =
                publicIpv4Silo.copy(
                    id = "silo-priv-v4",
                    mirroredExternalUrl = "http://192.168.1.50:5055/issues/77",
                )
            ReportedIssueDeduplicator.deduplicate(
                records = listOf(privateIpv4Silo, publicIpv4Seerr),
                sourceExternalBaseUrls = mapOf(("seerr" to "seerr-1") to "https://seerr.example.com"),
            ) shouldHaveSize 1

            val privateIpv6Silo =
                publicIpv4Silo.copy(
                    id = "silo-priv-v6",
                    mirroredExternalUrl = "http://[fd00::5]:5055/issues/77",
                )
            ReportedIssueDeduplicator.deduplicate(
                records = listOf(privateIpv6Silo, publicIpv4Seerr),
                sourceExternalBaseUrls = mapOf(("seerr" to "seerr-1") to "https://seerr.example.com"),
            ) shouldHaveSize 1

            // Hex-encoded and expanded IPv4-mapped IPv6 addresses decode to their underlying IPv4 ranges
            for (privateMappedUrl in listOf(
                "http://[::ffff:c0a8:101]:5055/issues/77", // 192.168.1.1 (compressed hex)
                "http://[0:0:0:0:0:ffff:c0a8:101]:5055/issues/77", // 192.168.1.1 (expanded hex)
                "http://[::ffff:10.0.0.5]:5055/issues/77", // 10.0.0.5 (dotted-quad mapped)
                "http://[0:0:0:0:0:ffff:172.16.0.9]:5055/issues/77", // 172.16.0.9 (expanded dotted-quad)
                "http://[::1]:5055/issues/77", // loopback
                "http://[fe80::1]:5055/issues/77", // link-local
            )) {
                ReportedIssueDeduplicator.deduplicate(
                    records = listOf(publicIpv4Silo.copy(id = "silo-mapped-priv", mirroredExternalUrl = privateMappedUrl), publicIpv4Seerr),
                    sourceExternalBaseUrls = mapOf(("seerr" to "seerr-1") to "https://seerr.example.com"),
                ) shouldHaveSize 1
            }

            // Public IPv4-mapped IPv6 addresses (hex or dotted-quad) remain isolated from distinct public origins
            for (publicMappedUrl in listOf(
                "http://[::ffff:cb00:710a]:5055/issues/77", // 203.0.113.10 (hex)
                "http://[0:0:0:0:0:ffff:cb00:710a]:5055/issues/77", // 203.0.113.10 (expanded hex)
                "http://[::ffff:203.0.113.10]:5055/issues/77", // 203.0.113.10 (dotted-quad)
            )) {
                ReportedIssueDeduplicator.deduplicate(
                    records = listOf(publicIpv4Silo.copy(id = "silo-mapped-pub", mirroredExternalUrl = publicMappedUrl), publicIpv4Seerr),
                    sourceExternalBaseUrls = mapOf(("seerr" to "seerr-1") to "https://seerr.example.com"),
                ) shouldHaveSize 2
            }
        }
    })
