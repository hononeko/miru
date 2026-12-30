package app.hononeko.miru.persistence

import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.ReconcileCandidateRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.rollup.RebuildChunkOutcome
import app.hononeko.miru.persistence.rollup.RebuildStartAction
import app.hononeko.miru.persistence.rollup.beginOrResumeRollupRebuildInTransaction
import app.hononeko.miru.persistence.rollup.isStatsRollupStateInSync
import app.hononeko.miru.persistence.rollup.processRollupRebuildChunkInTransaction
import app.hononeko.miru.persistence.rollup.reconcileStatsRollupsInTransaction
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.time.Instant

private val ROLLUP_PARITY_TABLES =
    listOf(
        "daily_playback_rollups",
        "daily_decision_rollups",
        "daily_media_rollups",
        "server_daily_media_rollups",
        "hourly_playback_rollups",
        "server_hourly_playback_rollups",
        "monthly_stream_tech_rollups",
        "monthly_decision_rollups",
        "monthly_dimension_rollups",
        "monthly_media_rollups",
        "server_monthly_media_rollups",
        "yearly_media_rollups",
    )

private data class RollupParitySnapshot(
    val tables: Map<String, List<String>>,
    val stateChecksum: List<String?>,
)

private fun captureRollupSnapshot(handle: DatabaseHandle): RollupParitySnapshot =
    handle.dataSource.connection.use { conn ->
        val tables =
            ROLLUP_PARITY_TABLES.associateWith { table ->
                dumpTableRowsSorted(conn, table)
            }
        val stateChecksum =
            conn
                .prepareStatement(
                    """
                    SELECT history_row_count, history_max_stopped_at_ms, history_sum_watched_sec, history_sum_completion_bp
                    FROM stats_rollup_state
                    WHERE id = 1
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) {
                            listOf(
                                rs.getObject(1)?.toString(),
                                rs.getObject(2)?.toString(),
                                rs.getObject(3)?.toString(),
                                rs.getObject(4)?.toString(),
                            )
                        } else {
                            emptyList()
                        }
                    }
                }
        RollupParitySnapshot(tables = tables, stateChecksum = stateChecksum)
    }

private fun dumpTableRowsSorted(
    conn: Connection,
    table: String,
): List<String> =
    conn.prepareStatement("SELECT * FROM $table").use { stmt ->
        stmt.executeQuery().use { rs ->
            val colCount = rs.metaData.columnCount
            val rows = mutableListOf<String>()
            while (rs.next()) {
                val cols = (1..colCount).map { idx -> rs.getObject(idx)?.toString() ?: "<NULL>" }
                rows += cols.joinToString("|")
            }
            rows.sorted()
        }
    }

private fun assertFullNineTableRollupParity(
    handle: DatabaseHandle,
    nowMs: Long = Instant.parse("2026-06-01T00:00:00Z").toEpochMilli(),
) {
    val inSync = transaction(handle.database) { isStatsRollupStateInSync() }
    withClue("stats_rollup_state should remain in sync before forced rebuild") {
        inSync.shouldBeTrue()
    }
    val incremental = captureRollupSnapshot(handle)

    // Force clean rebuild from playback_history and compare every single rollup table + state checksum
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("DELETE FROM stats_rollup_state")
        }
    }
    transaction(handle.database) {
        reconcileStatsRollupsInTransaction(nowMs = nowMs)
    }.shouldBeTrue()

    val rebuilt = captureRollupSnapshot(handle)
    withClue("stats_rollup_state checksum mismatch vs clean rebuild") {
        incremental.stateChecksum shouldBe rebuilt.stateChecksum
    }
    ROLLUP_PARITY_TABLES.forEach { table ->
        withClue("Rollup table $table drifted from clean rebuild") {
            incremental.tables[table] shouldBe rebuilt.tables[table]
        }
    }
}

private suspend fun seedAdr005ServersAndUsers(handle: DatabaseHandle) {
    val servers = ExposedMediaServerRepository(handle)
    val users = ExposedUserRepository(handle)
    servers
        .upsert(
            MediaServerRecord(
                id = "srv-plex",
                name = "Plex",
                serverType = "PLEX",
                machineId = "mach-plex",
                baseUrl = "http://plex.local:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    servers
        .upsert(
            MediaServerRecord(
                id = "srv-silo",
                name = "Silo",
                serverType = "SILO",
                machineId = "mach-silo",
                baseUrl = "http://silo.local:8080",
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L,
            ),
        ).shouldBeRight()
    users
        .upsert(UserRecord("u-plex-1", "srv-plex", "ext-1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
        .shouldBeRight()
    users
        .upsert(UserRecord("u-plex-2", "srv-plex", "ext-2", "bob", createdAtMs = 1_000L, updatedAtMs = 1_000L))
        .shouldBeRight()
    users
        .upsert(UserRecord("u-silo-1", "srv-silo", "silo-1", "alice", createdAtMs = 2_000L, updatedAtMs = 2_000L))
        .shouldBeRight()
}

@Suppress("LongParameterList")
private fun adr005Play(
    id: String,
    serverId: String,
    userId: String,
    ratingKey: String,
    mediaType: String = "movie",
    title: String = "Inception",
    grandparentTitle: String? = null,
    parentIndex: Int? = null,
    mediaIndex: Int? = null,
    year: Int? = 2010,
    providerGuid: String? = "tmdb://27205",
    grandparentProviderGuid: String? = null,
    librarySectionKey: String? = "1",
    durationMs: Long = 7_200_000L,
    watchedDurationSec: Int = 7_200,
    completionPercent: Double = 100.0,
    isWatched: Boolean = true,
    streamTech: StreamTechRecord = StreamTechRecord("direct_play"),
    player: PlayerRecord = PlayerRecord(),
    startedAtMs: Long,
    stoppedAtMs: Long,
    externalImportKey: String? = null,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = serverId,
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                grandparentTitle = grandparentTitle,
                parentIndex = parentIndex,
                mediaIndex = mediaIndex,
                year = year,
                librarySectionKey = librarySectionKey,
                durationMs = durationMs,
                providerGuid = providerGuid,
                grandparentProviderGuid = grandparentProviderGuid,
            ),
        viewOffsetMs = durationMs,
        watchedDurationSec = watchedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        streamTech = streamTech,
        player = player,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        externalImportKey = externalImportKey,
    )

@Suppress("LongMethod")
internal fun FunSpecRootScope.sparseUpgradeAndDuplicateReconcileContractTests(
    handleProvider: () -> DatabaseHandle,
) {
    context("MRU-286 sparse native counts, upgradeSparseBatch, deleteDuplicatesBatch & reconcile streaming dual-DB parity") {
        test("countSparseNativePlaysByServer and listSparseNativeUpgradeCandidates isolate sparse native rows via V75 index") {
            val handle = handleProvider()
            seedAdr005ServersAndUsers(handle)
            val history = ExposedPlaybackHistoryRepository(handle)
            val readRepo = ExposedHistoryReadRepository(handle)

            val t1 = Instant.parse("2025-05-01T10:00:00Z").toEpochMilli()
            val t2 = Instant.parse("2025-06-01T10:00:00Z").toEpochMilli()
            val t3 = Instant.parse("2025-07-01T10:00:00Z").toEpochMilli()

            history.insert(
                adr005Play(
                    id = "p-plex-sparse-old",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-1",
                    startedAtMs = t1 - 3_600_000L,
                    stoppedAtMs = t1,
                    externalImportKey = "plex-native:srv-plex:1",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-plex-sparse-new",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-ep",
                    mediaType = "episode",
                    title = "Kassa",
                    grandparentTitle = "Andor",
                    parentIndex = 1,
                    mediaIndex = 1,
                    providerGuid = null,
                    grandparentProviderGuid = "tvdb://393189",
                    startedAtMs = t2 - 2_400_000L,
                    stoppedAtMs = t2,
                    externalImportKey = "jellyfin-native:srv-plex:u1:rk-ep:$t2",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-plex-streamystats-inferred",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-inf",
                    startedAtMs = t1 + 10_000L,
                    stoppedAtMs = t1 + 20_000L,
                    externalImportKey = "streamystats-inferred:srv-plex:inf-1",
                ),
            ).shouldBeRight()
            // Rich & live plays on srv-plex must NOT be counted or listed as sparse
            history.insert(
                adr005Play(
                    id = "p-plex-tautulli",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-1",
                    startedAtMs = t3 - 3_600_000L,
                    stoppedAtMs = t3,
                    externalImportKey = "tautulli:srv-plex:55",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-plex-live",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-1",
                    startedAtMs = t3 + 10_000L,
                    stoppedAtMs = t3 + 3_610_000L,
                    externalImportKey = null,
                ),
            ).shouldBeRight()
            // silo-native is rich, NOT sparse
            history.insert(
                adr005Play(
                    id = "p-silo-native",
                    serverId = "srv-silo",
                    userId = "u-silo-1",
                    ratingKey = "s-1",
                    startedAtMs = t2,
                    stoppedAtMs = t2 + 3_600_000L,
                    externalImportKey = "silo-native:srv-silo:1",
                ),
            ).shouldBeRight()

            readRepo.countSparseNativePlaysByServer("   ").shouldBeRight() shouldBe 0L
            readRepo.countSparseNativePlaysByServer("srv-plex").shouldBeRight() shouldBe 3L
            readRepo.countSparseNativePlaysByServer("srv-silo").shouldBeRight() shouldBe 0L

            val allPlexSparse = readRepo.listSparseNativeUpgradeCandidates("srv-plex").shouldBeRight()
            allPlexSparse.map { it.id } shouldContainExactly
                listOf("p-plex-sparse-new", "p-plex-streamystats-inferred", "p-plex-sparse-old")
            val epCandidate = allPlexSparse.first()
            epCandidate.mediaType shouldBe "episode"
            epCandidate.title shouldBe "Kassa"
            epCandidate.parentIndex shouldBe 1
            epCandidate.mediaIndex shouldBe 1
            epCandidate.mediaEntityId.shouldNotBeNull()

            val bounded = readRepo.listSparseNativeUpgradeCandidates("srv-plex", minStoppedAtMs = t2).shouldBeRight()
            bounded.map { it.id } shouldContainExactly listOf("p-plex-sparse-new")
        }

        test(
            "upgradeSparseBatch swaps telemetry across UTC year boundary, preserves media dims, " +
                "rejects invalid targets, and keeps 9-table rollup parity",
        ) {
            val handle = handleProvider()
            seedAdr005ServersAndUsers(handle)
            val history = ExposedPlaybackHistoryRepository(handle)

            val sparseStopMs = Instant.parse("2025-12-31T23:59:30Z").toEpochMilli()
            val upgradedStopMs = Instant.parse("2026-01-01T00:05:00Z").toEpochMilli()

            history.insert(
                adr005Play(
                    id = "p-sparse-target",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "plex-deleted:999",
                    providerGuid = "tmdb://27205",
                    librarySectionKey = "1",
                    watchedDurationSec = 7_200,
                    completionPercent = 100.0,
                    isWatched = true,
                    streamTech = StreamTechRecord("direct_play"),
                    player = PlayerRecord(),
                    startedAtMs = sparseStopMs - 7_200_000L,
                    stoppedAtMs = sparseStopMs,
                    externalImportKey = "plex-native:srv-plex:42",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-streamystats-inferred-target",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "jf-inferred:777",
                    providerGuid = "tmdb://27205",
                    startedAtMs = sparseStopMs - 3_600_000L,
                    stoppedAtMs = sparseStopMs - 1_000L,
                    externalImportKey = "streamystats-inferred:srv-plex:inf-777",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-existing-tautulli",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-other",
                    title = "Interstellar",
                    year = 2014,
                    providerGuid = "tmdb://157336",
                    startedAtMs = sparseStopMs - 20_000_000L,
                    stoppedAtMs = sparseStopMs - 14_000_000L,
                    externalImportKey = "tautulli:srv-plex:existing",
                ),
            ).shouldBeRight()

            val richReplacement =
                adr005Play(
                    id = "ignored-incoming-id",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-real-27205",
                    providerGuid = null, // blank incoming -> must preserve existing tmdb://27205
                    librarySectionKey = null, // blank incoming -> must preserve existing "1"
                    watchedDurationSec = 6_800,
                    completionPercent = 94.4,
                    isWatched = true,
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            audioDecision = "copy",
                            videoCodec = "h264",
                            audioCodec = "aac",
                            videoResolution = "1080p",
                            audioChannels = 6,
                            container = "mkv",
                            bandwidthKbps = 8_500,
                            hwTranscode = true,
                        ),
                    player =
                        PlayerRecord(
                            playerName = "Living Room",
                            playerProduct = "Plex for Apple TV",
                            playerPlatform = "tvOS",
                            ipAddress = "10.0.0.5",
                            location = "lan",
                        ),
                    startedAtMs = upgradedStopMs - 6_800_000L,
                    stoppedAtMs = upgradedStopMs,
                    externalImportKey = "tautulli:srv-plex:42",
                )

            // Sparse-to-sparse upgrade must be rejected
            history
                .upgradeSparseBatch(
                    listOf(
                        PlaybackHistoryUpgrade(
                            "p-streamystats-inferred-target",
                            richReplacement.copy(externalImportKey = "streamystats-inferred:srv-plex:inf-999"),
                        ),
                    ),
                ).shouldBeRight() shouldBe 0

            val upgradedCount =
                history
                    .upgradeSparseBatch(
                        listOf(
                            // Valid upgrade
                            PlaybackHistoryUpgrade("p-sparse-target", richReplacement),
                            // Valid upgrade of streamystats-inferred row by richer measured play
                            PlaybackHistoryUpgrade(
                                "p-streamystats-inferred-target",
                                richReplacement.copy(externalImportKey = "streamystats:srv-plex:real-777"),
                            ),
                            // Invalid: wrong server
                            PlaybackHistoryUpgrade(
                                "p-sparse-target",
                                richReplacement.copy(serverId = "srv-silo", externalImportKey = "tautulli:srv-silo:1"),
                            ),
                            // Invalid: wrong user
                            PlaybackHistoryUpgrade(
                                "p-sparse-target",
                                richReplacement.copy(userId = "u-plex-2", externalImportKey = "tautulli:srv-plex:2"),
                            ),
                            // Invalid: target already rich
                            PlaybackHistoryUpgrade(
                                "p-existing-tautulli",
                                richReplacement.copy(externalImportKey = "tautulli:srv-plex:3"),
                            ),
                            // Invalid: colliding incoming import key
                            PlaybackHistoryUpgrade(
                                "p-sparse-target",
                                richReplacement.copy(externalImportKey = "tautulli:srv-plex:existing"),
                            ),
                            // Invalid: incoming key is itself sparse
                            PlaybackHistoryUpgrade(
                                "p-sparse-target",
                                richReplacement.copy(externalImportKey = "jellyfin-native:srv-plex:99"),
                            ),
                            // Invalid: non-existent target
                            PlaybackHistoryUpgrade(
                                "p-does-not-exist",
                                richReplacement.copy(externalImportKey = "tautulli:srv-plex:4"),
                            ),
                        ),
                    ).shouldBeRight()
            upgradedCount shouldBe 2

            history.findById("p-streamystats-inferred-target").shouldBeRight().shouldNotBeNull().externalImportKey shouldBe
                "streamystats:srv-plex:real-777"

            val updated = history.findById("p-sparse-target").shouldBeRight().shouldNotBeNull()
            updated.id shouldBe "p-sparse-target"
            updated.externalImportKey shouldBe "tautulli:srv-plex:42"
            updated.stoppedAtMs shouldBe upgradedStopMs
            updated.watchedDurationSec shouldBe 6_800
            updated.media.ratingKey shouldBe "rk-real-27205"
            updated.media.librarySectionKey shouldBe "1"
            val linkedProviderGuid =
                handle.dataSource.connection.use { conn ->
                    conn
                        .prepareStatement(
                            """
                            SELECT me.provider_guid
                            FROM playback_history ph
                            JOIN history_media_dim md ON md.id = ph.media_dim_id
                            JOIN media_entities me ON me.id = md.media_entity_id
                            WHERE ph.id = 'p-sparse-target'
                            """.trimIndent(),
                        ).use { stmt -> stmt.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } }
                }
            linkedProviderGuid shouldBe "tmdb://27205"
            updated.streamTech.streamDecision shouldBe "transcode"
            updated.streamTech.hwTranscode shouldBe true
            updated.streamTech.videoCodec shouldBe "h264"
            updated.player.playerProduct shouldBe "Plex for Apple TV"
            updated.player.playerPlatform shouldBe "tvOS"

            assertFullNineTableRollupParity(handle)
        }

        test(
            "deleteDuplicatesBatch enforces in-tx keeper verification, prunes zeroed rollup buckets, " +
                "recomputes watermark, and keeps 9-table parity",
        ) {
            val handle = handleProvider()
            seedAdr005ServersAndUsers(handle)
            val history = ExposedPlaybackHistoryRepository(handle)

            val t1 = Instant.parse("2025-08-10T14:00:00Z").toEpochMilli()
            val t2 = Instant.parse("2025-09-15T18:00:00Z").toEpochMilli()
            val tMax = Instant.parse("2025-11-20T22:00:00Z").toEpochMilli()

            history.insert(
                adr005Play(
                    id = "p-keep-movie",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-1",
                    startedAtMs = t1 - 7_200_000L,
                    stoppedAtMs = t1,
                    streamTech = StreamTechRecord("direct_play", videoCodec = "hevc"),
                    player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                    externalImportKey = null,
                ),
            ).shouldBeRight()
            // Loser sits in its own month/year/day/hour bucket AND is the global MAX(stopped_at_ms)
            history.insert(
                adr005Play(
                    id = "p-lose-max",
                    serverId = "srv-silo",
                    userId = "u-silo-1",
                    ratingKey = "s-1",
                    startedAtMs = tMax - 7_200_000L,
                    stoppedAtMs = tMax,
                    externalImportKey = "silo-native:srv-silo:1",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-keep-ep",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-ep",
                    mediaType = "episode",
                    title = "Kassa",
                    grandparentTitle = "Andor",
                    parentIndex = 1,
                    mediaIndex = 1,
                    providerGuid = null,
                    grandparentProviderGuid = "tvdb://393189",
                    startedAtMs = t2 - 2_400_000L,
                    stoppedAtMs = t2,
                    watchedDurationSec = 2_400,
                    externalImportKey = "tautulli:srv-plex:ep1",
                ),
            ).shouldBeRight()

            val deleted =
                history
                    .deleteDuplicatesBatch(
                        listOf(
                            // Valid removal
                            DuplicateRemovalSpec(loserId = "p-lose-max", keeperId = "p-keep-movie"),
                            // Invalid: missing keeper
                            DuplicateRemovalSpec(loserId = "p-keep-ep", keeperId = "p-missing"),
                            // Invalid: self-delete (keeper == loser)
                            DuplicateRemovalSpec(loserId = "p-keep-ep", keeperId = "p-keep-ep"),
                            // Invalid: keeper was deleted in an earlier spec of the same batch
                            DuplicateRemovalSpec(loserId = "p-keep-ep", keeperId = "p-lose-max"),
                        ),
                    ).shouldBeRight()
            deleted shouldBe 1

            history.findById("p-lose-max").shouldBeRight().shouldBeNull()
            history.findById("p-keep-movie").shouldBeRight().shouldNotBeNull()
            history.findById("p-keep-ep").shouldBeRight().shouldNotBeNull()

            // Verify zeroed rollup bucket for srv-silo was pruned and full 9-table parity holds
            val siloDailyRows =
                handle.dataSource.connection.use { conn ->
                    conn
                        .prepareStatement("SELECT COUNT(*) FROM daily_playback_rollups WHERE server_id = 'srv-silo'")
                        .use { stmt -> stmt.executeQuery().use { rs -> rs.next(); rs.getLong(1) } }
                }
            siloDailyRows shouldBe 0L
            assertFullNineTableRollupParity(handle)
        }

        test("upgradeSparseBatch and deleteDuplicatesBatch preserve cursor-scoped rebuild invariants including rebuildProcessedRows == 0") {
            val handle = handleProvider()
            seedAdr005ServersAndUsers(handle)
            val history = ExposedPlaybackHistoryRepository(handle)

            val t1 = Instant.parse("2025-07-01T10:00:00Z").toEpochMilli()
            val t2 = Instant.parse("2025-07-02T10:00:00Z").toEpochMilli()
            val t3 = Instant.parse("2025-07-03T10:00:00Z").toEpochMilli()

            history.insert(
                adr005Play(
                    id = "p-1-keep",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-1",
                    startedAtMs = t1 - 3_600_000L,
                    stoppedAtMs = t1,
                    watchedDurationSec = 1_000,
                    externalImportKey = null,
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-2-sparse",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-1",
                    startedAtMs = t2 - 3_600_000L,
                    stoppedAtMs = t2,
                    watchedDurationSec = 2_000,
                    externalImportKey = "plex-native:srv-plex:2",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-3-lose",
                    serverId = "srv-silo",
                    userId = "u-silo-1",
                    ratingKey = "s-1",
                    startedAtMs = t3 - 3_600_000L,
                    stoppedAtMs = t3,
                    watchedDurationSec = 3_000,
                    externalImportKey = "silo-native:srv-silo:3",
                ),
            ).shouldBeRight()

            // Start chunked rebuild and pause after chunk 1 (covering ONLY p-3-lose)
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
            }
            transaction(handle.database) {
                beginOrResumeRollupRebuildInTransaction(t3 + 60_000L) shouldBe RebuildStartAction.StartedFresh
                processRollupRebuildChunkInTransaction(chunkSize = 1, nowMs = t3 + 60_000L) shouldBe
                    RebuildChunkOutcome.MoreChunks(1L)
            }

            // Delete the ONLY cursor-covered row (p-3-lose) -> rebuild_processed_rows drops to 0 and
            // rebuild_max_stopped_at_ms MUST become NULL (must NOT leak uncovered p-2-sparse's t2!)
            history
                .deleteDuplicatesBatch(listOf(DuplicateRemovalSpec(loserId = "p-3-lose", keeperId = "p-1-keep")))
                .shouldBeRight() shouldBe 1

            val (processedAfterDelete, rebuildMaxAfterDelete) =
                handle.dataSource.connection.use { conn ->
                    conn
                        .prepareStatement(
                            "SELECT rebuild_processed_rows, rebuild_max_stopped_at_ms FROM stats_rollup_state WHERE id = 1",
                        ).use { stmt ->
                            stmt.executeQuery().use { rs ->
                                rs.next()
                                rs.getLong(1) to (rs.getObject(2) as? Number)?.toLong()
                            }
                        }
                }
            processedAfterDelete shouldBe 0L
            rebuildMaxAfterDelete.shouldBeNull()

            // Now upgrade uncovered p-2-sparse so its stoppedAtMs jumps ABOVE the rebuild cursor -> becomes covered
            val upgradedAboveCursorMs = t3 + 5_000L
            history
                .upgradeSparseBatch(
                    listOf(
                        PlaybackHistoryUpgrade(
                            targetId = "p-2-sparse",
                            upgradedRecord =
                                adr005Play(
                                    id = "ignored",
                                    serverId = "srv-plex",
                                    userId = "u-plex-1",
                                    ratingKey = "rk-1",
                                    startedAtMs = upgradedAboveCursorMs - 2_500_000L,
                                    stoppedAtMs = upgradedAboveCursorMs,
                                    watchedDurationSec = 2_500,
                                    externalImportKey = "tautulli:srv-plex:2",
                                ),
                        ),
                    ),
                ).shouldBeRight() shouldBe 1

            // Finish chunked rebuild and assert exact 9-table parity!
            val summary = history.reconcileStatsRollupsChunked(nowMs = t3 + 120_000L, chunkSize = 1).shouldBeRight()
            summary.rebuilt shouldBe true
            assertFullNineTableRollupParity(handle, nowMs = t3 + 180_000L)
        }

        test("streamReconcileCandidates streams telemetry flags with episode-only titles and findByIds hydrates full records") {
            val handle = handleProvider()
            seedAdr005ServersAndUsers(handle)
            val history = ExposedPlaybackHistoryRepository(handle)
            val readRepo = ExposedHistoryReadRepository(handle)

            val t1 = Instant.parse("2025-07-01T12:00:00Z").toEpochMilli()
            val t2 = Instant.parse("2025-07-02T12:00:00Z").toEpochMilli()

            history.insert(
                adr005Play(
                    id = "p-movie-rich",
                    serverId = "srv-plex",
                    userId = "u-plex-1",
                    ratingKey = "rk-mov",
                    mediaType = "movie",
                    title = "Inception",
                    startedAtMs = t1 - 3_600_000L,
                    stoppedAtMs = t1,
                    streamTech =
                        StreamTechRecord(
                            streamDecision = "transcode",
                            videoDecision = "transcode",
                            videoCodec = "hevc",
                            videoResolution = "4k",
                            bandwidthKbps = 12_000,
                        ),
                    player = PlayerRecord(playerProduct = "Infuse", playerPlatform = "tvOS"),
                    externalImportKey = "tautulli:srv-plex:1",
                ),
            ).shouldBeRight()
            history.insert(
                adr005Play(
                    id = "p-ep-sparse",
                    serverId = "srv-silo",
                    userId = "u-silo-1",
                    ratingKey = "s-ep",
                    mediaType = "episode",
                    title = "Kassa",
                    grandparentTitle = "Andor",
                    parentIndex = 1,
                    mediaIndex = 1,
                    providerGuid = null,
                    grandparentProviderGuid = "tvdb://393189",
                    startedAtMs = t2 - 2_400_000L,
                    stoppedAtMs = t2,
                    streamTech = StreamTechRecord("direct_play"),
                    player = PlayerRecord(),
                    externalImportKey = "plex-native:srv-silo:ep1",
                ),
            ).shouldBeRight()

            val streamed = mutableListOf<ReconcileCandidateRecord>()
            readRepo
                .streamReconcileCandidates(
                    userIds = setOf("u-plex-1", "u-silo-1"),
                    serverIds = null,
                    sinceMs = null,
                    untilMs = null,
                ) { streamed += it }
                .shouldBeRight()

            streamed shouldHaveSize 2
            val movieCand = streamed.single { it.id == "p-movie-rich" }
            movieCand.title shouldBe "" // non-episodes blank title for bounded memory
            movieCand.hasCodec.shouldBeTrue()
            movieCand.hasExplicitDecision.shouldBeTrue()
            movieCand.hasEnrichedTech.shouldBeTrue()
            movieCand.hasResolutionOrChannels.shouldBeTrue()
            movieCand.hasPlayerIdentity.shouldBeTrue()
            movieCand.hasPlatformOrOrigin.shouldBeTrue()
            movieCand.playerPlatform shouldBe "tvOS"

            val epCand = streamed.single { it.id == "p-ep-sparse" }
            epCand.title shouldBe "Kassa"
            epCand.parentIndex shouldBe 1
            epCand.mediaIndex shouldBe 1
            epCand.hasCodec.shouldBeFalse()
            epCand.hasExplicitDecision.shouldBeFalse()
            epCand.hasEnrichedTech.shouldBeFalse()
            epCand.hasResolutionOrChannels.shouldBeFalse()
            epCand.hasPlayerIdentity.shouldBeFalse()
            epCand.hasPlatformOrOrigin.shouldBeFalse()
            epCand.playerPlatform shouldBe null

            // Empty userIds filter fails closed
            val emptyStream = mutableListOf<ReconcileCandidateRecord>()
            readRepo
                .streamReconcileCandidates(userIds = emptySet(), serverIds = null, sinceMs = null, untilMs = null) {
                    emptyStream += it
                }.shouldBeRight()
            emptyStream.shouldBeEmpty()

            // Server + time bounds filter accurately
            val filtered = mutableListOf<ReconcileCandidateRecord>()
            readRepo
                .streamReconcileCandidates(
                    userIds = setOf("u-plex-1", "u-silo-1"),
                    serverIds = setOf("srv-silo"),
                    sinceMs = t2,
                    untilMs = t2,
                ) { filtered += it }
                .shouldBeRight()
            filtered.map { it.id } shouldContainExactly listOf("p-ep-sparse")

            // findByIds hydrates full PlaybackHistoryRecord map
            readRepo.findByIds(emptySet()).shouldBeRight() shouldBe emptyMap()
            val hydrated = readRepo.findByIds(setOf("p-movie-rich", "p-ep-sparse", "p-missing")).shouldBeRight()
            hydrated.keys shouldContainExactlyInAnyOrder setOf("p-movie-rich", "p-ep-sparse")
            hydrated["p-movie-rich"].shouldNotBeNull().media.title shouldBe "Inception"
            hydrated["p-ep-sparse"].shouldNotBeNull().media.grandparentTitle shouldBe "Andor"
        }
    }
}
