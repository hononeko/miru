package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.HistoryDimensionStore
import app.hononeko.miru.persistence.exposed.HistoryMediaDimKey
import app.hononeko.miru.persistence.exposed.MediaEntitySpec
import app.hononeko.miru.persistence.exposed.MediaGraphStore
import app.hononeko.miru.persistence.rollup.isStatsRollupStateInSync
import app.hononeko.miru.persistence.table.MonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.ServerMonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.YearlyMediaRollupsTable
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.datatest.withTests
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.time.Instant

private suspend fun withPersistenceTempDb(block: suspend (DatabaseHandle) -> Unit) {
    val dir = withContext(Dispatchers.IO) { Files.createTempDirectory("miru-persist-bughunt-") }
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    try {
        block(handle)
    } finally {
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

private suspend fun seedBasicServerAndUser(handle: DatabaseHandle) {
    ExposedMediaServerRepository(handle)
        .upsert(
            MediaServerRecord(
                id = "srv-1",
                slug = "plex-1",
                name = "Plex 1",
                serverType = "plex",
                machineId = "mach-1",
                baseUrl = "http://plex.local:32400",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    ExposedUserRepository(handle)
        .upsert(UserRecord("u-1", "srv-1", "ext-1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L))
        .shouldBeRight()
}

private fun samplePlay(
    id: String,
    media: MediaMetadataRecord =
        MediaMetadataRecord(
            ratingKey = "rk-1",
            mediaType = "movie",
            title = "Inception",
            year = 2010,
            durationMs = 7_200_000L,
        ),
    externalImportKey: String? = "plex-native:srv-1:$id",
    liveSessionKey: String? = null,
    watchedDurationSec: Int = 7_200,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = "u-1",
        externalImportKey = externalImportKey,
        liveSessionKey = liveSessionKey,
        media = media,
        viewOffsetMs = 7_200_000L,
        watchedDurationSec = watchedDurationSec,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = StreamTechRecord("direct_play"),
        player = PlayerRecord(),
        startedAtMs = Instant.parse("2025-07-01T18:00:00Z").toEpochMilli(),
        stoppedAtMs = Instant.parse("2025-07-01T20:00:00Z").toEpochMilli(),
    )

class ImporterPersistenceBugHuntTest :
    FunSpec({
        test("insertBatchIfAbsentByImportKey deduplicates liveSessionKey conflicts without inflating rollups (B-04)") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)

                val existingLive =
                    samplePlay(
                        id = "ph-live-existing",
                        externalImportKey = null,
                        liveSessionKey = "sess-1",
                    )
                writeRepo.insert(existingLive).shouldBeRight()

                val collidingWithExisting =
                    samplePlay(
                        id = "ph-live-dup-db",
                        externalImportKey = "tautulli:srv-1:dup-db",
                        liveSessionKey = "sess-1",
                    )
                val inBatchFirst =
                    samplePlay(
                        id = "ph-live-b1",
                        externalImportKey = "tautulli:srv-1:b1",
                        liveSessionKey = "sess-2",
                    )
                val inBatchDup =
                    samplePlay(
                        id = "ph-live-b2",
                        externalImportKey = "tautulli:srv-1:b2",
                        liveSessionKey = "sess-2",
                    )

                val inserted =
                    writeRepo
                        .insertBatchIfAbsentByImportKey(listOf(collidingWithExisting, inBatchFirst, inBatchDup))
                        .shouldBeRight()
                inserted shouldBe 1

                transaction(handle.database) {
                    isStatsRollupStateInSync() shouldBe true
                }
            }
        }

        test("upgradeSparseBatch backfills titles, rejects blank keys, preserves plex-deleted (B-22)") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)

                // Sparse episode missing parentTitle & grandparentTitle + plex-deleted ratingKey
                val sparseEp =
                    samplePlay(
                        id = "ph-sparse-ep",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "plex-deleted:1",
                                mediaType = "episode",
                                title = "Pilot",
                                parentTitle = null,
                                grandparentTitle = null,
                                year = 2023,
                                durationMs = 7_200_000L,
                            ),
                        externalImportKey = "plex-native:srv-1:ep1",
                    )
                writeRepo.insert(sparseEp).shouldBeRight()

                // 1) Blank externalImportKey must be rejected
                val blankUpgrades =
                    writeRepo
                        .upgradeSparseBatch(
                            listOf(
                                PlaybackHistoryUpgrade(
                                    targetId = "ph-sparse-ep",
                                    upgradedRecord = sparseEp.copy(externalImportKey = "   "),
                                ),
                            ),
                        ).shouldBeRight()
                blankUpgrades shouldBe 0

                // 2) Invalid earlier target sharing the same incoming key must NOT drop the valid target
                //    AND parentTitle/grandparentTitle backfill while plex-deleted:2 does NOT overwrite plex-deleted:1
                val incomingRich =
                    sparseEp.copy(
                        externalImportKey = "tautulli:srv-1:500",
                        media =
                            sparseEp.media.copy(
                                ratingKey = "plex-deleted:2",
                                parentTitle = "Season 1",
                                grandparentTitle = "Frieren",
                            ),
                    )
                val upgraded =
                    writeRepo
                        .upgradeSparseBatch(
                            listOf(
                                PlaybackHistoryUpgrade(targetId = "nonexistent-target", upgradedRecord = incomingRich),
                                PlaybackHistoryUpgrade(targetId = "ph-sparse-ep", upgradedRecord = incomingRich),
                            ),
                        ).shouldBeRight()
                upgraded shouldBe 1

                val reloaded = readRepo.findById("ph-sparse-ep").shouldBeRight().shouldNotBeNull()
                reloaded.externalImportKey shouldBe "tautulli:srv-1:500"
                reloaded.media.ratingKey shouldBe "plex-deleted:1"
                reloaded.media.parentTitle shouldBe "Season 1"
                reloaded.media.grandparentTitle shouldBe "Frieren"
                transaction(handle.database) {
                    isStatsRollupStateInSync() shouldBe true
                }
            }
        }

        test("upgradeSparseBatch backfills media_entity_id in all 3 media rollup tables even on zero count/duration delta (B-21)") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)

                // Insert a sparse play with a punctuation-only title (media_entity_id = NULL)
                val sparse =
                    samplePlay(
                        id = "ph-null-entity",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-1",
                                mediaType = "movie",
                                title = "!!!",
                                year = 2024,
                                durationMs = 7_200_000L,
                                providerGuid = null,
                            ),
                        externalImportKey = "plex-native:srv-1:ne1",
                        watchedDurationSec = 3_600,
                    )
                writeRepo.insert(sparse).shouldBeRight()

                // Upgrade with exact same duration/completion/timestamps, adding a real providerGuid
                val rich =
                    sparse.copy(
                        externalImportKey = "tautulli:srv-1:ne1",
                        media = sparse.media.copy(providerGuid = "tmdb://999888"),
                    )
                writeRepo.upgradeSparseBatch(listOf(PlaybackHistoryUpgrade("ph-null-entity", rich))).shouldBeRight() shouldBe 1

                transaction(handle.database) {
                    val monthlyIds =
                        MonthlyMediaRollupsTable.selectAll().map { it[MonthlyMediaRollupsTable.mediaEntityId] }
                    val serverMonthlyIds =
                        ServerMonthlyMediaRollupsTable
                            .selectAll()
                            .map { it[ServerMonthlyMediaRollupsTable.mediaEntityId] }
                    val yearlyIds =
                        YearlyMediaRollupsTable.selectAll().map { it[YearlyMediaRollupsTable.mediaEntityId] }
                    monthlyIds.single().shouldNotBeNull()
                    serverMonthlyIds.single().shouldNotBeNull()
                    yearlyIds.single().shouldNotBeNull()
                    isStatsRollupStateInSync() shouldBe true
                }
            }
        }

        context("MediaGraphStore.resolveOrCreateEntities single-batch mixed-GUID/localized-title deduplication (B-06)") {
            withTests(
                nameFn = { canonicalFirst ->
                    if (canonicalFirst) {
                        "canonical title spec first, localized title spec second"
                    } else {
                        "localized title spec first, canonical title spec second"
                    }
                },
                listOf(true, false),
            ) { canonicalFirst ->
                withPersistenceTempDb { handle ->
                    transaction(handle.database) {
                        val conn = connection.connection as java.sql.Connection
                        val existingSpec =
                            MediaEntitySpec(
                                mediaType = "show",
                                title = "The Office",
                                normTitle = "the office",
                                normParentTitle = "",
                                year = 2005,
                                parentEntityId = null,
                                providerGuid = "tvdb://73244",
                                externalGuids = listOf("tvdb://73244"),
                            )
                        val existingId =
                            MediaGraphStore
                                .resolveOrCreateEntities(conn, dialect = SqlDialectOps.SQLITE, specs = listOf(existingSpec), nowMs = 1_000L)
                                .getValue(existingSpec)

                        val specCanonical =
                            MediaEntitySpec(
                                mediaType = "show",
                                title = "The Office",
                                normTitle = "the office",
                                normParentTitle = "",
                                year = 2005,
                                parentEntityId = null,
                                providerGuid = "tmdb://2316",
                                externalGuids = listOf("tmdb://2316"),
                            )
                        val specLocalized =
                            MediaEntitySpec(
                                mediaType = "show",
                                title = "The Office (US)",
                                normTitle = "the office us",
                                normParentTitle = "",
                                year = 2005,
                                parentEntityId = null,
                                providerGuid = "tmdb://2316",
                                externalGuids = listOf("tmdb://2316"),
                            )
                        val batch = if (canonicalFirst) listOf(specCanonical, specLocalized) else listOf(specLocalized, specCanonical)
                        val resolved =
                            MediaGraphStore.resolveOrCreateEntities(conn, dialect = SqlDialectOps.SQLITE, specs = batch, nowMs = 2_000L)

                        resolved[specCanonical] shouldBe existingId
                        resolved[specLocalized] shouldBe existingId
                        buildSql { append("SELECT COUNT(*) FROM media_entities") }.query(this) { rs ->
                            rs.next() shouldBe true
                            rs.getLong(1)
                        } shouldBe 1L
                    }
                }
            }
        }

        test("MediaGraphQueries rejects recycled ratingKey bound to a different mediaType (B-20)") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val readRepo = ExposedHistoryReadRepository(handle)

                // Insert a track entity bound to ratingKey "recycled-1"
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                writeRepo
                    .insert(
                        samplePlay(
                            id = "ph-track-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "recycled-1",
                                    mediaType = "track",
                                    title = "Old Song",
                                    grandparentTitle = "Artist",
                                    year = null,
                                    durationMs = 7_200_000L,
                                    providerGuid = "mbid://11111111-1111-1111-1111-111111111111",
                                ),
                            externalImportKey = "tautulli:srv-1:t1",
                        ),
                    ).shouldBeRight()

                // Ensure media_entity_keys has ("srv-1", "recycled-1") pointing to the track entity
                transaction(handle.database) {
                    val trackEntityId =
                        buildSql {
                            append("SELECT id FROM media_entities WHERE media_type = ")
                            param("track")
                        }.query(this) { rs ->
                            rs.next() shouldBe true
                            rs.getLong("id")
                        }
                    val conn = jdbcConnection()
                    conn.prepareStatement(
                        "INSERT OR IGNORE INTO media_entity_keys " +
                            "(server_id, rating_key, entity_id, media_type, is_live, last_seen_at_ms) " +
                            "VALUES ('srv-1', 'recycled-1', ?, 'track', 1, 1000)",
                    ).use { stmt ->
                        stmt.setLong(1, trackEntityId)
                        stmt.executeUpdate()
                    }
                    buildSql { append("SELECT COUNT(*) FROM media_entity_keys") }.query(this) { rs ->
                        rs.next() shouldBe true
                        rs.getLong(1)
                    } shouldBe 1L
                }

                // Looking up a MOVIE with the recycled ratingKey must NOT resolve to the track entity
                val resolved =
                    readRepo
                        .resolveExistingMediaEntityIds(
                            listOf(
                                CanonicalMediaEntityLookupInput(
                                    serverId = "srv-1",
                                    ratingKey = "recycled-1",
                                    mediaType = "movie",
                                    title = "Brand New Movie",
                                    year = 2025,
                                ),
                            ),
                        ).shouldBeRight()
                resolved shouldBe emptyMap()
            }
        }

        test("HistoryDimensionStore preserves grandparentProviderGuid across duplicate batch fingerprints (B-23)") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val store = HistoryDimensionStore()
                val epWithoutGuid =
                    MediaMetadataRecord(
                        ratingKey = "ep-1",
                        mediaType = "episode",
                        title = "Kassa",
                        parentTitle = "Season 1",
                        grandparentTitle = "Andor",
                        parentIndex = 1,
                        mediaIndex = 1,
                        durationMs = 2_400_000L,
                        grandparentProviderGuid = null,
                    )
                val epWithGuid = epWithoutGuid.copy(grandparentProviderGuid = "tmdb://83867")
                val key = HistoryMediaDimKey.fromMedia("srv-1", epWithoutGuid)

                transaction(handle.database) {
                    val result = store.resolveMediaIdsWithEntities(listOf(key to epWithoutGuid, key to epWithGuid))
                    val (_, entityId) = result.getValue(key.fingerprint)
                    entityId.shouldNotBeNull()
                    val savedGuid =
                        buildSql {
                            append("SELECT provider_guid FROM media_entities WHERE id = ")
                            param(entityId)
                        }.query(this) { rs ->
                            rs.next() shouldBe true
                            rs.getString("provider_guid")
                        }
                    savedGuid shouldBe "tmdb://83867"
                }
            }
        }

        test("upgradeSparseBatch preserves existing playerMachineId and non-blank player fields when incoming lacks them") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)

                val sparse =
                    samplePlay(
                        id = "ph-sparse-player",
                        externalImportKey = "plex-native:srv-1:901",
                    ).copy(
                        player =
                            PlayerRecord(
                                playerName = "Living Room Apple TV",
                                playerProduct = "Plex for Apple TV",
                                playerPlatform = "tvOS",
                                playerMachineId = "plex-dev-abc123",
                                ipAddress = "10.0.0.12",
                                location = "lan",
                            ),
                    )
                writeRepo.insert(sparse).shouldBeRight()

                val incomingFromTracearr =
                    sparse.copy(
                        id = "incoming-tracearr",
                        externalImportKey = "tracearr:srv-1:tr-901",
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "direct play",
                                videoDecision = "direct play",
                                audioDecision = "direct play",
                                videoCodec = "hevc",
                                audioCodec = "eac3",
                                videoResolution = "4k",
                                audioChannels = 6,
                            ),
                        player =
                            PlayerRecord(
                                playerName = "Apple TV",
                                playerProduct = "Plex for Apple TV",
                                playerPlatform = "tvOS",
                                playerMachineId = null,
                                ipAddress = null,
                                location = null,
                            ),
                    )
                writeRepo
                    .upgradeSparseBatch(listOf(PlaybackHistoryUpgrade(targetId = sparse.id, upgradedRecord = incomingFromTracearr)))
                    .shouldBeRight() shouldBe 1

                val upgraded = readRepo.findById(sparse.id).shouldBeRight().shouldNotBeNull()
                upgraded.externalImportKey shouldBe "tracearr:srv-1:tr-901"
                upgraded.player.playerMachineId shouldBe "plex-dev-abc123"
                upgraded.player.ipAddress shouldBe "10.0.0.12"
                upgraded.player.location shouldBe "lan"
                upgraded.player.playerName shouldBe "Apple TV"
            }
        }

        test("MediaGraphStore resolveByAnyProviderGuid propagates assignedGuidToId across a batch without duplicating entities") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val existingSpec =
                    MediaEntitySpec(
                        mediaType = "movie",
                        providerGuid = "tmdb://78",
                        title = "Blade Runner",
                        normTitle = "blade runner",
                        year = 1982,
                        externalGuids = listOf("tmdb://78"),
                    )
                val existingId =
                    transaction(handle.database) {
                        val conn = connection.connection as java.sql.Connection
                        MediaGraphStore
                            .resolveOrCreateEntities(conn, dialect = SqlDialectOps.SQLITE, listOf(existingSpec), nowMs = 1_000L)
                            .getValue(existingSpec)
                    }

                val specA =
                    MediaEntitySpec(
                        mediaType = "movie",
                        providerGuid = "tmdb://78",
                        title = "Blade Runner",
                        normTitle = "blade runner",
                        year = 1982,
                        externalGuids = listOf("tmdb://78", "imdb://tt0083658"),
                    )
                val specB =
                    MediaEntitySpec(
                        mediaType = "movie",
                        providerGuid = "imdb://tt0083658",
                        title = "Blade Runner: The Final Cut",
                        normTitle = "blade runner the final cut",
                        year = 2007,
                        externalGuids = listOf("imdb://tt0083658"),
                    )

                transaction(handle.database) {
                    val conn = connection.connection as java.sql.Connection
                    val resolved =
                        MediaGraphStore.resolveOrCreateEntities(
                            conn,
                            dialect = SqlDialectOps.SQLITE,
                            listOf(specA, specB),
                            nowMs = 2_000L,
                        )
                    resolved[specA] shouldBe existingId
                    resolved[specB] shouldBe existingId
                    buildSql {
                        append("SELECT COUNT(*) FROM media_entities WHERE media_type = ")
                        param("movie")
                    }.query(this) { rs ->
                        rs.next() shouldBe true
                        rs.getLong(1)
                    } shouldBe 1L
                }
            }
        }

        test("deleteDuplicatesBatch returns exact deleted count via RETURNING id and keeps rollups in sync") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)

                val keeper = samplePlay(id = "ph-keep-1", externalImportKey = "tautulli:srv-1:k1")
                val loser = samplePlay(id = "ph-lose-1", externalImportKey = "plex-native:srv-1:l1")
                writeRepo.insert(keeper).shouldBeRight()
                writeRepo.insert(loser).shouldBeRight()

                val deleted =
                    writeRepo
                        .deleteDuplicatesBatch(
                            listOf(
                                DuplicateRemovalSpec(loserId = loser.id, keeperId = keeper.id),
                                DuplicateRemovalSpec(loserId = "ph-missing", keeperId = keeper.id),
                            ),
                        ).shouldBeRight()
                deleted shouldBe 1
                readRepo.findById(keeper.id).shouldBeRight().shouldNotBeNull()
                readRepo.findById(loser.id).shouldBeRight() shouldBe null
                transaction(handle.database) {
                    isStatsRollupStateInSync() shouldBe true
                }
            }
        }

        test("streamReconcileCandidates exposes normalized_platform for V50 legacy raw player_platform rows") {
            withPersistenceTempDb { handle ->
                seedBasicServerAndUser(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)

                val play =
                    samplePlay(
                        id = "ph-legacy-plat",
                        externalImportKey = "tautulli:srv-1:p1",
                    ).copy(
                        player =
                            PlayerRecord(
                                playerName = "Living Room",
                                playerProduct = "Plex for Apple TV",
                                playerPlatform = "Apple TV",
                            ),
                    )
                writeRepo.insert(play).shouldBeRight()

                val candidates = mutableListOf<app.hononeko.miru.persistence.model.ReconcileCandidateRecord>()
                readRepo
                    .streamReconcileCandidates(userIds = setOf("u-1"), serverIds = null, sinceMs = null, untilMs = null) {
                        candidates += it
                    }.shouldBeRight()
                candidates shouldHaveSize 1
                candidates.single().playerPlatform shouldBe "tvOS"
                candidates.single().hasPlatformOrOrigin shouldBe true
            }
        }
    })
