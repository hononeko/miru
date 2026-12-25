package app.hononeko.miru.persistence.repository

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files

private fun samplePlayForDim(
    id: String,
    player: PlayerRecord,
    streamTech: StreamTechRecord = StreamTechRecord(streamDecision = "direct_play"),
    mediaType: String = "movie",
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = "u-1",
        media = MediaMetadataRecord(ratingKey = "rk-$id", mediaType = mediaType, title = "Title $id", durationMs = 3_600_000L),
        viewOffsetMs = 3_600_000L,
        watchedDurationSec = 3_600,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = streamTech,
        player = player,
        startedAtMs = 1_000L,
        stoppedAtMs = 3_601_000L,
    )

class HistoryDimensionStoreTest :
    FunSpec({
        test("findDeviceIdsByMachineId, findMatchingDeviceIds, and findStreamProfileIdsForDecisions push predicates accurately") {
            val dir = Files.createTempDirectory("miru-dim-store-query-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val store = HistoryDimensionStore()
                val devApple = HistoryDeviceDimKey("Living Room", "Infuse", "tvOS", "mach-apple")
                val devAndroid = HistoryDeviceDimKey("SHIELD", "Plex for Android (TV)", "Android", "mach-android")
                val devNullMach = HistoryDeviceDimKey("Web Browser", "Plex Web", "Chrome", null)
                val devUnicode = HistoryDeviceDimKey("Salon", "PlayerX", "Télé", "mach-uni")

                val profDirectPlay =
                    HistoryStreamProfileDimKey.fromRecord(
                        samplePlayForDim("p1", PlayerRecord(), StreamTechRecord(streamDecision = "direct_play")),
                    )
                val profDirectStream =
                    HistoryStreamProfileDimKey.fromRecord(
                        samplePlayForDim("p2", PlayerRecord(), StreamTechRecord(streamDecision = "direct_stream")),
                    )
                val profAudioOnlyCopy =
                    HistoryStreamProfileDimKey.fromRecord(
                        samplePlayForDim(
                            "p3",
                            PlayerRecord(),
                            StreamTechRecord(streamDecision = "transcode", videoDecision = "copy", audioDecision = "transcode"),
                        ),
                    )
                val profHwTranscode =
                    HistoryStreamProfileDimKey.fromRecord(
                        samplePlayForDim(
                            "p4",
                            PlayerRecord(),
                            StreamTechRecord(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                audioDecision = "copy",
                                hwTranscode = true,
                            ),
                        ),
                    )
                val profSwTranscode =
                    HistoryStreamProfileDimKey.fromRecord(
                        samplePlayForDim(
                            "p5",
                            PlayerRecord(),
                            StreamTechRecord(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                audioDecision = "copy",
                                hwTranscode = false,
                            ),
                        ),
                    )
                val profTrackAudioTranscode =
                    HistoryStreamProfileDimKey.fromRecord(
                        samplePlayForDim(
                            "p6",
                            PlayerRecord(),
                            StreamTechRecord(streamDecision = "transcode", videoDecision = null, audioDecision = "transcode"),
                            mediaType = "track",
                        ),
                    )

                transaction(handle.database) {
                    val (devIds, devPending) = store.resolveDeviceIds(listOf(devApple, devAndroid, devNullMach, devUnicode))
                    val (profIds, profPending) =
                        store.resolveStreamProfileIds(
                            listOf(
                                profDirectPlay,
                                profDirectStream,
                                profAudioOnlyCopy,
                                profHwTranscode,
                                profSwTranscode,
                                profTrackAudioTranscode,
                            ),
                        )
                    store.cacheCommitted(PendingDimensionCacheUpdates(devPending, profPending))

                    val idApple = devIds.getValue(devApple.fingerprint)
                    val idAndroid = devIds.getValue(devAndroid.fingerprint)
                    val idNullMach = devIds.getValue(devNullMach.fingerprint)
                    val idUnicode = devIds.getValue(devUnicode.fingerprint)

                    // findDeviceIdsByMachineId handles non-null, null, and missing machine IDs
                    store.findDeviceIdsByMachineId("mach-apple") shouldContainExactly listOf(idApple)
                    store.findDeviceIdsByMachineId(null) shouldContainExactly listOf(idNullMach)
                    store.findDeviceIdsByMachineId("mach-missing").shouldBeEmpty()

                    // findMatchingDeviceIds pushes ASCII normalized_platform SQL, handles intersections, Unicode, and players
                    store.findMatchingDeviceIds(emptyList(), listOf(setOf("tvos"))) shouldContainExactly listOf(idApple)
                    store.findMatchingDeviceIds(emptyList(), listOf(setOf("tvos", "chrome"))) shouldContainExactlyInAnyOrder
                        listOf(idApple, idNullMach)
                    store.findMatchingDeviceIds(emptyList(), listOf(setOf("tvos"), setOf("chrome"))).shouldBeEmpty()
                    store.findMatchingDeviceIds(listOf(setOf("infuse")), listOf(setOf("tvos"))) shouldContainExactly listOf(idApple)
                    store.findMatchingDeviceIds(listOf(setOf("infuse")), listOf(setOf("android tv"))).shouldBeEmpty()
                    store.findMatchingDeviceIds(emptyList(), listOf(setOf("télé"))) shouldContainExactly listOf(idUnicode)
                    store.findMatchingDeviceIds(listOf(setOf("plex for android (tv)")), emptyList()) shouldContainExactly
                        listOf(idAndroid)

                    // findStreamProfileIdsForDecisions pushes stream_decision IN (...) and preserves exact decision semantics
                    val idDp = profIds.getValue(profDirectPlay.fingerprint)
                    val idDs = profIds.getValue(profDirectStream.fingerprint)
                    val idAudioCopy = profIds.getValue(profAudioOnlyCopy.fingerprint)
                    val idHw = profIds.getValue(profHwTranscode.fingerprint)
                    val idSw = profIds.getValue(profSwTranscode.fingerprint)
                    val idTrack = profIds.getValue(profTrackAudioTranscode.fingerprint)

                    store.findStreamProfileIdsForDecisions(listOf(setOf("direct_play"))) shouldContainExactly listOf(idDp)
                    store.findStreamProfileIdsForDecisions(listOf(setOf("direct_stream"))) shouldContainExactlyInAnyOrder
                        listOf(idDs, idAudioCopy)
                    store.findStreamProfileIdsForDecisions(listOf(setOf("hw_transcode"))) shouldContainExactly listOf(idHw)
                    store.findStreamProfileIdsForDecisions(listOf(setOf("sw_transcode"))) shouldContainExactly listOf(idSw)
                    store.findStreamProfileIdsForDecisions(listOf(setOf("audio_transcode"))) shouldContainExactly listOf(idTrack)
                    store.findStreamProfileIdsForDecisions(listOf(setOf("transcode"))) shouldContainExactlyInAnyOrder
                        listOf(idHw, idSw, idTrack)
                    store.findStreamProfileIdsForDecisions(listOf(setOf("direct_play"), setOf("transcode"))).shouldBeEmpty()
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("HistoryDimensionStore strictly bounds in-memory device and profile caches with LRU eviction and DB fallback") {
            val dir = Files.createTempDirectory("miru-dim-store-lru-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val store = HistoryDimensionStore(maxDeviceCacheEntries = 3, maxProfileCacheEntries = 3)
                val deviceKeys = (1..8).map { i -> HistoryDeviceDimKey("Dev $i", "Prod $i", "tvOS", "mach-$i") }
                val profileKeys =
                    (1..8).map { i ->
                        HistoryStreamProfileDimKey.fromRecord(
                            samplePlayForDim(
                                "p-$i",
                                PlayerRecord(),
                                StreamTechRecord(streamDecision = "direct_play", videoCodec = "codec-$i"),
                            ),
                        )
                    }

                transaction(handle.database) {
                    val (devIds, devPending) = store.resolveDeviceIds(deviceKeys)
                    val (profIds, profPending) = store.resolveStreamProfileIds(profileKeys)
                    store.cacheCommitted(PendingDimensionCacheUpdates(devPending, profPending))

                    // Cache size never exceeds cap (3)
                    store.cachedDeviceCount() shouldBe 3
                    store.cachedDeviceFingerprintCount() shouldBe 3
                    store.cachedProfileCount() shouldBe 3
                    store.cachedProfileFingerprintCount() shouldBe 3

                    // Evicted oldest entries transparently fall back to DB and stay bounded at 3
                    val allDevIds = devIds.values.toSet()
                    val loadedDevices = store.loadDevicesByIds(allDevIds)
                    loadedDevices.size shouldBe 8
                    store.cachedDeviceCount() shouldBe 3
                    (store.cachedDeviceFingerprintCount() <= 3) shouldBe true

                    val allProfIds = profIds.values.toSet()
                    val loadedProfiles = store.loadStreamProfilesByIds(allProfIds)
                    loadedProfiles.size shouldBe 8
                    store.cachedProfileCount() shouldBe 3
                    (store.cachedProfileFingerprintCount() <= 3) shouldBe true

                    // Re-resolving an evicted device key resolves the same DB ID without inserting a duplicate
                    val (reResolved, _) = store.resolveDeviceIds(listOf(deviceKeys.first()))
                    reResolved.getValue(deviceKeys.first().fingerprint) shouldBe devIds.getValue(deviceKeys.first().fingerprint)
                }
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("finalizeActiveSession acquires rollup state cleanly for both existing and already-finalized sessions") {
            val dir = Files.createTempDirectory("miru-finalize-lock-order-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val servers = ExposedMediaServerRepository(handle)
                val users = ExposedUserRepository(handle)
                val sessions = ExposedActiveSessionRepository(handle)
                val writes = ExposedPlaybackWriteRepository(handle)

                servers
                    .upsert(MediaServerRecord("srv-1", "Plex", "PLEX", "mach-1", "http://plex.local", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                users
                    .upsert(UserRecord("u-1", "srv-1", "ext-1", "alice", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()

                val active =
                    ActiveSessionRecord(
                        serverId = "srv-1",
                        sessionKey = "sk-1",
                        userId = "u-1",
                        media = MediaMetadataRecord("rk-1", "movie", "Dune", durationMs = 7_200_000L),
                        viewOffsetMs = 7_000_000L,
                        state = "playing",
                        streamTech = StreamTechRecord("direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerMachineId = "atv-1"),
                        startedAtMs = 10_000L,
                        lastSeenAtMs = 110_000L,
                    )
                val req =
                    SessionFinalizationRequest(
                        session = active,
                        watchedDurationSec = 100,
                        pausedDurationSec = 0,
                        completionPercent = 97.0,
                        isWatched = true,
                        peakStreamTech = active.streamTech,
                        stoppedAtMs = 110_000L,
                        minPlayDurationSeconds = 30,
                        resumeMergeWindowSeconds = 120,
                        watchedThresholdPercent = 85,
                    )

                // Missing session returns AlreadyFinalized without error or side effects
                writes.finalizeActiveSession(req).shouldBeRight() shouldBe SessionFinalizationOutcome.AlreadyFinalized

                // Seed active session -> finalizes cleanly -> second call returns AlreadyFinalized
                sessions.upsert(active).shouldBeRight()
                writes.finalizeActiveSession(req).shouldBeRight().shouldBeInstanceOf<SessionFinalizationOutcome.Inserted>()
                writes.finalizeActiveSession(req).shouldBeRight() shouldBe SessionFinalizationOutcome.AlreadyFinalized
                writes.reconcileStatsRollupsIfNeeded(200_000L).shouldBeRight() shouldBe false
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
