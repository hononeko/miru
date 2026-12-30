package app.hononeko.miru.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe

class PlayRichnessTest :
    FunSpec({
        test("classifies provenance tiers and sparse native import keys accurately") {
            PlayRichness.isSparseNativeImportKey(null).shouldBeFalse()
            PlayRichness.isSparseNativeImportKey("   ").shouldBeFalse()
            PlayRichness.isSparseNativeImportKey("plex-native:srv-1:123").shouldBeTrue()
            PlayRichness.isSparseNativeImportKey("  jellyfin-native:srv-2:u:item:ts  ").shouldBeTrue()
            PlayRichness.isSparseNativeImportKey("streamystats-inferred:srv-2:sess-1").shouldBeTrue()
            PlayRichness.isSparseNativeImportKey("streamystats:srv-2:sess-1").shouldBeFalse()
            PlayRichness.isSparseNativeImportKey("silo-native:srv-3:abc").shouldBeFalse()
            PlayRichness.isSparseNativeImportKey("tautulli:srv-1:99").shouldBeFalse()
            PlayRichness.isSparseNativeImportKey("tracearr:srv-1:99").shouldBeFalse()

            PlayRichness.classifyProvenanceTier(null) shouldBe PlayProvenanceTier.LIVE_MIRU
            PlayRichness.classifyProvenanceTier("  ") shouldBe PlayProvenanceTier.LIVE_MIRU
            PlayRichness.classifyProvenanceTier("plex-native:srv-1:1") shouldBe PlayProvenanceTier.SPARSE_NATIVE
            PlayRichness.classifyProvenanceTier("jellyfin-native:srv-1:1") shouldBe PlayProvenanceTier.SPARSE_NATIVE
            PlayRichness.classifyProvenanceTier("streamystats-inferred:srv-1:1") shouldBe PlayProvenanceTier.SPARSE_NATIVE
            PlayRichness.classifyProvenanceTier("streamystats:srv-1:1") shouldBe PlayProvenanceTier.RICH_IMPORT
            PlayRichness.classifyProvenanceTier("silo-native:srv-1:1") shouldBe PlayProvenanceTier.RICH_IMPORT
            PlayRichness.classifyProvenanceTier("tautulli:srv-1:1") shouldBe PlayProvenanceTier.RICH_IMPORT
            PlayRichness.classifyProvenanceTier("tracearr:srv-1:1") shouldBe PlayProvenanceTier.RICH_IMPORT

            PlayRichness.classifyIngestionSource(null) shouldBe PlayRichness.INGESTION_SOURCE_LIVE
            PlayRichness.classifyIngestionSource("   ") shouldBe PlayRichness.INGESTION_SOURCE_LIVE
            PlayRichness.classifyIngestionSource("tautulli:srv-1:1") shouldBe "tautulli"
            PlayRichness.classifyIngestionSource("TAUTULLI:42") shouldBe "tautulli"
            PlayRichness.classifyIngestionSource("tracearr:srv-1:99") shouldBe "tracearr"
            PlayRichness.classifyIngestionSource("plex-native:srv-1:1") shouldBe "plex-native"
            PlayRichness.classifyIngestionSource("jellyfin-native:srv-1:1") shouldBe "jellyfin-native"
            PlayRichness.classifyIngestionSource("silo-native:srv-1:1") shouldBe "silo-native"
        }

        test("scores telemetry presence only (0..9) and keeps sparse native hasStreamTelemetry=false") {
            // Bare sparse native row with default direct_play scores 0 and hasStreamTelemetry=false
            val sparseBare =
                PlayRichness.assess(
                    PlayTelemetrySignals.fromFields(
                        externalImportKey = "plex-native:srv-1:42",
                        streamDecision = "direct_play",
                    ),
                )
            sparseBare.provenanceTier shouldBe PlayProvenanceTier.SPARSE_NATIVE
            sparseBare.hasStreamTelemetry.shouldBeFalse()
            sparseBare.richnessScore shouldBe 0

            // Even if a sparse native row somehow carried codecs, provenance tier caps hasStreamTelemetry=false
            val sparseWithCodec =
                PlayRichness.assess(
                    PlayTelemetrySignals.fromFields(
                        externalImportKey = "jellyfin-native:srv-1:42",
                        videoCodec = "hevc",
                    ),
                )
            sparseWithCodec.provenanceTier shouldBe PlayProvenanceTier.SPARSE_NATIVE
            sparseWithCodec.hasStreamTelemetry.shouldBeFalse()
            sparseWithCodec.richnessScore shouldBe 2

            // Full rich import scores MAX_RICHNESS_SCORE (9) with hasStreamTelemetry=true
            val fullRich =
                PlayRichness.assess(
                    PlayTelemetrySignals.fromFields(
                        externalImportKey = "tautulli:srv-1:99",
                        streamDecision = "transcode",
                        videoDecision = "transcode",
                        audioDecision = "copy",
                        videoCodec = "h264",
                        audioCodec = "aac",
                        videoResolution = "1080p",
                        audioChannels = 6,
                        container = "mkv",
                        bandwidthKbps = 8_500,
                        primaryTranscodeCause = "video_codec",
                        playerProduct = "Plex for Apple TV",
                        playerName = "Living Room",
                        playerPlatform = "tvOS",
                        ipAddress = "10.0.0.5",
                        location = "lan",
                    ),
                )
            fullRich.provenanceTier shouldBe PlayProvenanceTier.RICH_IMPORT
            fullRich.hasStreamTelemetry.shouldBeTrue()
            fullRich.richnessScore shouldBe PlayRichness.MAX_RICHNESS_SCORE
            fullRich.richnessScore shouldBe 9

            // Default "directplay" / "direct_play" without videoDecision/audioDecision does NOT count as explicit decision
            val defaultDirect =
                PlayRichness.assess(
                    PlayTelemetrySignals.fromFields(
                        externalImportKey = "tautulli:srv-1:100",
                        streamDecision = "DirectPlay",
                        playerName = "Chrome",
                    ),
                )
            defaultDirect.hasStreamTelemetry.shouldBeFalse()
            defaultDirect.richnessScore shouldBe 1

            // Non-default streamDecision ("direct_stream") counts as explicit decision -> hasStreamTelemetry=true
            val explicitStream =
                PlayRichness.assess(
                    PlayTelemetrySignals.fromFields(
                        externalImportKey = null,
                        streamDecision = "direct_stream",
                    ),
                )
            explicitStream.provenanceTier shouldBe PlayProvenanceTier.LIVE_MIRU
            explicitStream.hasStreamTelemetry.shouldBeTrue()
            explicitStream.richnessScore shouldBe 2
        }

        test("canUpgrade enforces same server, same user, sparse existing, and non-sparse incoming") {
            PlayRichness
                .canUpgrade(
                    existingServerId = "srv-1",
                    existingUserId = "u-1",
                    existingExternalImportKey = "plex-native:srv-1:10",
                    incomingServerId = "srv-1",
                    incomingUserId = "u-1",
                    incomingExternalImportKey = "tautulli:srv-1:10",
                ).shouldBeTrue()

            // Live play (null key) can also upgrade sparse native
            PlayRichness
                .canUpgrade(
                    existingServerId = "srv-1",
                    existingUserId = "u-1",
                    existingExternalImportKey = "jellyfin-native:srv-1:10",
                    incomingServerId = "srv-1",
                    incomingUserId = "u-1",
                    incomingExternalImportKey = null,
                ).shouldBeTrue()

            // Different server -> false
            PlayRichness
                .canUpgrade(
                    existingServerId = "srv-1",
                    existingUserId = "u-1",
                    existingExternalImportKey = "plex-native:srv-1:10",
                    incomingServerId = "srv-2",
                    incomingUserId = "u-1",
                    incomingExternalImportKey = "tautulli:srv-2:10",
                ).shouldBeFalse()

            // Different user -> false
            PlayRichness
                .canUpgrade(
                    existingServerId = "srv-1",
                    existingUserId = "u-1",
                    existingExternalImportKey = "plex-native:srv-1:10",
                    incomingServerId = "srv-1",
                    incomingUserId = "u-2",
                    incomingExternalImportKey = "tautulli:srv-1:10",
                ).shouldBeFalse()

            // Existing is already rich or live -> false
            PlayRichness
                .canUpgrade(
                    existingServerId = "srv-1",
                    existingUserId = "u-1",
                    existingExternalImportKey = "tautulli:srv-1:10",
                    incomingServerId = "srv-1",
                    incomingUserId = "u-1",
                    incomingExternalImportKey = null,
                ).shouldBeFalse()
            PlayRichness
                .canUpgrade(
                    existingServerId = "srv-1",
                    existingUserId = "u-1",
                    existingExternalImportKey = null,
                    incomingServerId = "srv-1",
                    incomingUserId = "u-1",
                    incomingExternalImportKey = "tautulli:srv-1:10",
                ).shouldBeFalse()

            // Incoming is also sparse -> false
            PlayRichness
                .canUpgrade(
                    existingServerId = "srv-1",
                    existingUserId = "u-1",
                    existingExternalImportKey = "plex-native:srv-1:10",
                    incomingServerId = "srv-1",
                    incomingUserId = "u-1",
                    incomingExternalImportKey = "jellyfin-native:srv-1:10",
                ).shouldBeFalse()
        }

        test("PlayKeeperComparator honors full ADR-005 precedence chain deterministically") {
            val sparse =
                PlayKeeperCandidate(
                    id = "p-sparse",
                    serverId = "srv-preferred",
                    startedAtMs = 1_000L,
                    assessment = PlayRichnessAssessment(PlayProvenanceTier.SPARSE_NATIVE, hasStreamTelemetry = false, richnessScore = 0),
                )
            val richNoTelemetry =
                PlayKeeperCandidate(
                    id = "p-rich-low",
                    serverId = "srv-other",
                    startedAtMs = 2_000L,
                    assessment = PlayRichnessAssessment(PlayProvenanceTier.RICH_IMPORT, hasStreamTelemetry = false, richnessScore = 1),
                )
            val richWithTelemetry =
                PlayKeeperCandidate(
                    id = "p-rich-high",
                    serverId = "srv-other",
                    startedAtMs = 3_000L,
                    assessment = PlayRichnessAssessment(PlayProvenanceTier.RICH_IMPORT, hasStreamTelemetry = true, richnessScore = 6),
                )
            val richWithTelemetryPreferred =
                PlayKeeperCandidate(
                    id = "p-rich-pref",
                    serverId = "srv-preferred",
                    startedAtMs = 4_000L,
                    assessment = PlayRichnessAssessment(PlayProvenanceTier.RICH_IMPORT, hasStreamTelemetry = true, richnessScore = 4),
                )
            val liveWithTelemetryOther =
                PlayKeeperCandidate(
                    id = "p-live-other",
                    serverId = "srv-other",
                    startedAtMs = 5_000L,
                    assessment = PlayRichnessAssessment(PlayProvenanceTier.LIVE_MIRU, hasStreamTelemetry = true, richnessScore = 9),
                )

            val cmpWithPref = PlayKeeperComparator(preferredServerId = "srv-preferred")
            // 1. Non-sparse beats sparse even when sparse is on preferred server
            cmpWithPref.compare(richNoTelemetry, sparse) shouldBeLessThan 0
            // 2. Coarse stream telemetry band beats no-telemetry
            cmpWithPref.compare(richWithTelemetry, richNoTelemetry) shouldBeLessThan 0
            // 3. Preferred server beats non-preferred within same telemetry band (even if non-preferred is LIVE_MIRU / higher score)
            cmpWithPref.compare(richWithTelemetryPreferred, liveWithTelemetryOther) shouldBeLessThan 0

            // 4. Without preferred server, LIVE_MIRU beats RICH_IMPORT within same telemetry band
            val cmpNoPref =
                PlayKeeperComparator(
                    serverMetaById =
                        mapOf(
                            "srv-connected-new" to ServerTieBreakMeta("srv-connected-new", connected = true, createdAtMs = 2_000L),
                            "srv-connected-old" to ServerTieBreakMeta("srv-connected-old", connected = true, createdAtMs = 1_000L),
                            "srv-offline" to ServerTieBreakMeta("srv-offline", connected = false, createdAtMs = 500L),
                        ),
                )
            cmpNoPref.compare(liveWithTelemetryOther, richWithTelemetry) shouldBeLessThan 0

            // 5. Higher fine richnessScore wins when provenance tier & telemetry band tie
            cmpNoPref.compare(richWithTelemetry, richWithTelemetryPreferred) shouldBeLessThan 0

            // 6. Connected server beats offline placeholder even if offline server is older
            val sameScoreConnectedNew =
                PlayKeeperCandidate(
                    id = "p-c-new",
                    serverId = "srv-connected-new",
                    startedAtMs = 5_000L,
                    assessment = PlayRichnessAssessment(PlayProvenanceTier.RICH_IMPORT, hasStreamTelemetry = true, richnessScore = 5),
                )
            val sameScoreOfflineOld = sameScoreConnectedNew.copy(id = "p-off-old", serverId = "srv-offline")
            val sameScoreConnectedOld = sameScoreConnectedNew.copy(id = "p-c-old", serverId = "srv-connected-old")
            cmpNoPref.compare(sameScoreConnectedNew, sameScoreOfflineOld) shouldBeLessThan 0

            // 7. Older connected server beats newer connected server
            cmpNoPref.compare(sameScoreConnectedOld, sameScoreConnectedNew) shouldBeLessThan 0

            // 8. Earlier startedAtMs then lexicographical id tie-breaks identically-ranked plays
            val earlier = sameScoreConnectedOld.copy(id = "p-z", startedAtMs = 1_000L)
            val later = sameScoreConnectedOld.copy(id = "p-a", startedAtMs = 2_000L)
            cmpNoPref.compare(earlier, later) shouldBeLessThan 0
            cmpNoPref.compare(earlier.copy(id = "p-a"), earlier.copy(id = "p-b")) shouldBeLessThan 0
            cmpNoPref.compare(earlier.copy(id = "p-b"), earlier.copy(id = "p-a")) shouldBeGreaterThan 0
            cmpNoPref.compare(earlier, earlier) shouldBe 0
        }
    })
