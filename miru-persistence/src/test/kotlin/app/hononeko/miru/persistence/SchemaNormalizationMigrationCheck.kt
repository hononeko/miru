package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.persistence.exposed.ExposedLibraryAccessRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryCatalogRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedWebhookTargetRepository
import app.hononeko.miru.persistence.exposed.HistoryDimensionStore
import app.hononeko.miru.persistence.exposed.buildProfileTranscodeCauseSqlCondition
import app.hononeko.miru.persistence.exposed.playbackHistoryWithDimensions
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.rollup.queryPersonalPriorHistorySummaryForPatterns
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.DriverManager
import java.time.ZoneOffset

private data class SchemaNormalizationTarget(
    val url: String,
    val user: String?,
    val password: String?,
    val migrationLocation: String,
    val isPostgres: Boolean,
)

private data class SeededProfileIds(
    val multiCause: Int,
    val unknownCause: Int,
    val legacyNull: Int,
    val whitespaceOnly: Int,
    val directPlay: Int,
)

/**
 * Migrates an empty database to `V83`, seeds pre-normalization rows across
 * `history_stream_profile_dim`, `user_library_access`, and `media_items_cache`,
 * then runs `DatabaseFactory.createAndMigrate` to apply `V84` and verifies:
 * 1. V84 indexes exist with exact ordered columns.
 * 2. `history_stream_profile_causes` backfill, SQL filtering, fallback predicate, rolling-update fallback, and cascade delete.
 * 3. `media_items_cache.has_enriched_metadata` backfill, DB trigger sync for raw/old-pod writes, upsert maintenance,
 *    and `WrappedPatternQueries` prior-genre inheritance.
 * 4. `webhook_targets.subscribed_events` fails closed on non-JSON CSV values.
 * 5. `user_library_access_sections` backfill (including null/empty/malformed/mixed/tab-whitespace JSON), normalized reads,
 *    dual-write, rolling-update fallback, and multi-hop server cascade delete.
 */
internal suspend fun assertSchemaNormalizationUpgradeFromV83(config: DatabaseConfig) {
    val target =
        when (config) {
            is DatabaseConfig.Sqlite ->
                SchemaNormalizationTarget(
                    url = "jdbc:sqlite:${config.path}",
                    user = null,
                    password = null,
                    migrationLocation = "classpath:db/migration/sqlite",
                    isPostgres = false,
                )

            is DatabaseConfig.Postgres ->
                SchemaNormalizationTarget(
                    url = config.url,
                    user = config.user,
                    password = config.password,
                    migrationLocation = "classpath:db/migration/postgres",
                    isPostgres = true,
                )
        }

    val flywayConfig =
        Flyway
            .configure()
            .dataSource(target.url, target.user, target.password)
            .locations(target.migrationLocation)
            .javaMigrations(
                BackfillHistoryDimensionsMigration(),
                BackfillMediaGraphMigration(),
                ReconcileMediaGraphMigration(),
            ).target("83")
    if (target.isPostgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    val profileIds =
        DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
            seedPreV84NormalizationRows(conn, target.isPostgres)
        }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        assertV84Indexes(handle, target.isPostgres)
        assertTranscodeCauseNormalization(handle, profileIds)
        assertEnrichedMetadataFlagAndTriggers(handle)
        assertWebhookSubscribedEventsRejectsLegacyCsv(handle)
        assertUserLibraryAccessNormalization(handle, target.isPostgres)
    } finally {
        handle.close()
    }
}

private fun assertV84Indexes(
    handle: DatabaseHandle,
    isPostgres: Boolean,
) {
    handle.dataSource.connection.use { conn ->
        orderedIndexColumns(conn, "idx_history_stream_profile_causes_code_profile", isPostgres) shouldBe
            listOf("cause_code", "profile_id")
        orderedIndexColumns(conn, "idx_user_library_access_sections_server_section", isPostgres) shouldBe
            listOf("server_id", "section_key")
    }
}

private fun orderedIndexColumns(
    conn: Connection,
    indexName: String,
    isPostgres: Boolean,
): List<String> =
    if (isPostgres) {
        conn
            .prepareStatement(
                """
                SELECT a.attname
                FROM pg_class idx
                JOIN pg_index i ON i.indexrelid = idx.oid
                JOIN pg_class tbl ON tbl.oid = i.indrelid
                JOIN unnest(i.indkey) WITH ORDINALITY AS k(attnum, ord) ON TRUE
                JOIN pg_attribute a ON a.attrelid = tbl.oid AND a.attnum = k.attnum
                WHERE idx.relname = ?
                ORDER BY k.ord
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, indexName)
                stmt.executeQuery().use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
    } else {
        conn.createStatement().use { stmt ->
            stmt.executeQuery("PRAGMA index_info('$indexName')").use { rs ->
                buildList { while (rs.next()) add(rs.getString("name")) }
            }
        }
    }

private fun seedPreV84NormalizationRows(
    conn: Connection,
    isPostgres: Boolean,
): SeededProfileIds {
    val boolTrue = if (isPostgres) "TRUE" else "1"
    val boolFalse = if (isPostgres) "FALSE" else "0"
    val tab = "\t"
    val crlf = "\r\n"
    conn.createStatement().use { stmt ->
        stmt.executeUpdate(
            "INSERT INTO media_servers (id, slug, server_type, name, machine_id, base_url, created_at_ms, updated_at_ms) " +
                "VALUES ('srv-v84', 'srv-v84', 'plex', 'V84 Plex', 'mach-v84', 'http://plex:32400', 1000, 1000)",
        )
        stmt.executeUpdate(
            "INSERT INTO users (id, server_id, external_user_id, username, display_name, created_at_ms, updated_at_ms) " +
                "VALUES ('u-v84', 'srv-v84', 'ext-multi', 'alice', 'Alice', 1000, 1000)",
        )
        stmt.executeUpdate(
            """
            INSERT INTO history_stream_profile_dim (
                fingerprint, media_type, stream_decision, video_decision, audio_decision,
                hw_transcode, video_codec, audio_codec, transcode_audio_codec, hdr_tone_mapped,
                primary_transcode_cause, transcode_causes
            ) VALUES
            ('fp-multi', 'movie', 'transcode', 'transcode', 'copy', $boolTrue, 'hevc', 'eac3', NULL, $boolTrue,
             'subtitle_burn_in', '${tab}subtitle_burn_in, HDR_TONE_MAPPING$crlf, , subtitle_burn_in'),
            ('fp-unknown', 'movie', 'transcode', 'transcode', 'copy', $boolFalse, 'av1', 'aac', NULL, $boolFalse,
             'video_codec', 'video_codec,unknown_legacy_code'),
            ('fp-legacy-null', 'movie', 'transcode', 'copy', 'transcode', $boolFalse, 'h264', 'dts', 'aac', $boolFalse,
             NULL, NULL),
            ('fp-whitespace', 'movie', 'transcode', 'transcode', 'copy', $boolFalse, 'hevc', 'aac', NULL, $boolFalse,
             NULL, ' $tab$crlf '),
            ('fp-direct', 'movie', 'direct_play', 'direct_play', 'direct_play', $boolFalse, 'h264', 'aac', NULL, $boolFalse,
             NULL, NULL)
            """.trimIndent(),
        )
        stmt.executeUpdate(
            """
            INSERT INTO user_library_access (server_id, external_user_id, all_libraries, section_keys_json, updated_at_ms) VALUES
            ('srv-v84', 'ext-multi', $boolFalse, '["sec-2", "\tsec-1\r\n", "", "sec-2"]', 1000),
            ('srv-v84', 'ext-empty', $boolFalse, '[]', 1000),
            ('srv-v84', 'ext-blank', $boolFalse, ' $tab$crlf ', 1000),
            ('srv-v84', 'ext-all', $boolTrue, '["should-ignore"]', 1000),
            ('srv-v84', 'ext-malformed', $boolFalse, '{not-valid-json', 1000),
            ('srv-v84', 'ext-obj', $boolFalse, '{"a":"b"}', 1000),
            ('srv-v84', 'ext-mixed', $boolFalse, '["sec-9", 123, null, true, {}, "sec-10"]', 1000)
            """.trimIndent(),
        )
        stmt.executeUpdate(
            """
            INSERT INTO media_items_cache (
                server_id, rating_key, section_key, media_type, title,
                grandparent_rating_key, genres_json, directors_json, cast_json, studio,
                metadata_synced_at_ms, added_at_ms, updated_at_ms
            ) VALUES
            ('srv-v84', 'm-genres', '1', 'movie', 'Genre Movie', NULL, '["Sci-Fi"]', NULL, NULL, NULL, 2000, 1000, 2000),
            ('srv-v84', 'm-directors', '1', 'movie', 'Director Movie', NULL, NULL, '["Nolan"]', NULL, NULL, 2000, 1000, 2000),
            ('srv-v84', 'm-cast', '1', 'movie', 'Cast Movie', NULL, NULL, NULL, '["Actor"]', NULL, 2000, 1000, 2000),
            ('srv-v84', 'm-studio', '1', 'movie', 'Studio Movie', NULL, ' []$tab', NULL, NULL, 'A24', 2000, 1000, 2000),
            ('srv-v84', 'm-empty-arr', '1', 'movie', 'Empty Movie', NULL, ' $tab[]$crlf ', '', '[]', ' $tab$crlf ', 2000, 1000, 2000),
            ('srv-v84', 'm-null', '1', 'movie', 'Null Movie', NULL, NULL, NULL, NULL, NULL, NULL, 1000, 1000),
            ('srv-v84', 'show-1', '2', 'show', 'Comedy Show', NULL, '["Comedy"]', NULL, NULL, NULL, 2000, 1000, 2000),
            ('srv-v84', 'ep-1', '2', 'episode', 'Pilot', 'show-1', NULL, NULL, NULL, NULL, 2000, 1000, 2000)
            """.trimIndent(),
        )
    }

    val idByFp =
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT fingerprint, id FROM history_stream_profile_dim").use { rs ->
                buildMap {
                    while (rs.next()) put(rs.getString(1), rs.getInt(2))
                }
            }
        }
    return SeededProfileIds(
        multiCause = idByFp.getValue("fp-multi"),
        unknownCause = idByFp.getValue("fp-unknown"),
        legacyNull = idByFp.getValue("fp-legacy-null"),
        whitespaceOnly = idByFp.getValue("fp-whitespace"),
        directPlay = idByFp.getValue("fp-direct"),
    )
}

private suspend fun assertTranscodeCauseNormalization(
    handle: DatabaseHandle,
    ids: SeededProfileIds,
) {
    val causesByProfile =
        handle.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt
                    .executeQuery(
                        "SELECT profile_id, cause_code FROM history_stream_profile_causes ORDER BY profile_id, cause_code",
                    ).use { rs ->
                        val grouped = linkedMapOf<Int, MutableList<String>>()
                        while (rs.next()) {
                            grouped.getOrPut(rs.getInt(1)) { mutableListOf() } += rs.getString(2)
                        }
                        grouped
                    }
            }
        }

    causesByProfile[ids.multiCause] shouldBe listOf("hdr_tone_mapping", "subtitle_burn_in")
    causesByProfile[ids.unknownCause] shouldBe listOf("unknown_legacy_code", "video_codec")
    causesByProfile[ids.legacyNull] shouldBe null
    causesByProfile[ids.whitespaceOnly] shouldBe null
    causesByProfile[ids.directPlay] shouldBe null

    val store = HistoryDimensionStore()

    handle.readDatabase
        .exposedReadQuery("verify_find_matching_causes") {
            store.findMatchingStreamProfileIds(emptyList()) shouldContainExactlyInAnyOrder
                listOf(ids.multiCause, ids.unknownCause, ids.legacyNull, ids.whitespaceOnly)
            store.findMatchingStreamProfileIds(listOf(setOf(TranscodeCause.SUBTITLE_BURN_IN))) shouldContainExactly
                listOf(ids.multiCause)
            store.findMatchingStreamProfileIds(
                listOf(setOf(TranscodeCause.SUBTITLE_BURN_IN), setOf(TranscodeCause.HDR_TONE_MAPPING)),
            ) shouldContainExactly listOf(ids.multiCause)
            store.findMatchingStreamProfileIds(
                listOf(setOf(TranscodeCause.SUBTITLE_BURN_IN, TranscodeCause.VIDEO_CODEC)),
            ) shouldContainExactlyInAnyOrder listOf(ids.multiCause, ids.unknownCause)
            store.findMatchingStreamProfileIds(listOf(setOf(TranscodeCause.AUDIO_CODEC))) shouldContainExactly
                listOf(ids.legacyNull)
            store.findMatchingStreamProfileIds(listOf(setOf(TranscodeCause.RESOLUTION_OR_BITRATE))).shouldBeEmpty()
            store.findMatchingStreamProfileIds(listOf(emptySet())).shouldBeEmpty()
        }.shouldBeRight()

    val oldPodProfileId = insertOldPodProfile(handle)
    handle.readDatabase
        .exposedReadQuery("verify_old_pod_fallback") {
            store.findMatchingStreamProfileIds(listOf(setOf(TranscodeCause.SUBTITLE_TRANSCODE))) shouldContainExactly
                listOf(oldPodProfileId)
        }.shouldBeRight()

    assertDualWriteAndFallbackSqlCondition(handle, oldPodProfileId, ids.unknownCause)
}

private suspend fun insertOldPodProfile(handle: DatabaseHandle): Int =
    handle.database
        .exposedQuery("insert_old_pod_profile") {
            val sql =
                "INSERT INTO history_stream_profile_dim (fingerprint, media_type, stream_decision, transcode_causes) " +
                    "VALUES ('fp-old-pod', 'movie', 'transcode', 'subtitle_transcode')"
            buildSql(SqlDialectOps.forTransaction(this)) { append(sql) }.executeUpdate(this)
            buildSql(SqlDialectOps.forTransaction(this)) {
                append("SELECT id FROM history_stream_profile_dim WHERE fingerprint = 'fp-old-pod'")
            }.query(this) { rs ->
                rs.next()
                rs.getInt(1)
            }
        }.shouldBeRight()

private suspend fun assertDualWriteAndFallbackSqlCondition(
    handle: DatabaseHandle,
    oldPodProfileId: Int,
    cascadeProfileId: Int,
) {
    val history = ExposedPlaybackHistoryRepository(handle)
    history
        .insert(
            samplePlay(
                id = "play-v84-dual",
                ratingKey = "m-genres",
                streamDecision = "transcode",
                primaryCause = "video_codec",
                transcodeCauses = "video_codec,audio_channels",
                offsetMs = 1_000_000L,
            ),
        ).shouldBeRight()
    history
        .insert(
            samplePlay(
                id = "play-v84-other",
                ratingKey = "m-genres",
                streamDecision = "transcode",
                primaryCause = "audio_codec",
                transcodeCauses = "audio_codec",
                offsetMs = 1_100_000L,
            ),
        ).shouldBeRight()
    history
        .insert(
            samplePlay(
                id = "play-v84-direct",
                ratingKey = "m-genres",
                streamDecision = "direct_play",
                primaryCause = null,
                transcodeCauses = null,
                offsetMs = 1_200_000L,
            ),
        ).shouldBeRight()

    // Insert a play referencing the unindexed old-pod profile (no bridge rows)
    handle.database
        .exposedQuery("insert_old_pod_play") {
            val dialect = SqlDialectOps.forTransaction(this)
            val mediaDimId =
                buildSql(dialect) {
                    append("SELECT media_dim_id FROM playback_history WHERE id = 'play-v84-dual'")
                }.query(this) { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            val deviceDimId =
                buildSql(dialect) {
                    append("SELECT device_dim_id FROM playback_history WHERE id = 'play-v84-dual'")
                }.query(this) { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            buildSql(dialect) {
                append(
                    """
                    INSERT INTO playback_history (
                        id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec,
                        paused_duration_sec, completion_percent, is_watched, device_dim_id,
                        stream_profile_dim_id, media_dim_id, started_at_ms, stopped_at_ms
                    ) VALUES (
                        'play-v84-old-pod', 'srv-v84', 'u-v84', 'm-genres', 60000, 60,
                        0, 100.0, ${dialect.trueLiteral}, :deviceDimId,
                        :profileDimId, :mediaDimId, 1300000, 1360000
                    )
                    """.trimIndent(),
                )
                bind("deviceDimId", deviceDimId)
                bind("profileDimId", oldPodProfileId)
                bind("mediaDimId", mediaDimId)
            }.executeUpdate(this)
        }.shouldBeRight()

    // Verify the >MAX_DIM_IN_LIST_SIZE SQL fallback predicate matches normalized + unindexed rows,
    // excludes non-matching normalized rows and direct_play rows, and returns Op.FALSE on empty set.
    handle.readDatabase
        .exposedReadQuery("verify_fallback_cause_sql_condition") {
            buildProfileTranscodeCauseSqlCondition(emptySet()) shouldBe Op.FALSE
            val predicate = buildProfileTranscodeCauseSqlCondition(setOf(TranscodeCause.VIDEO_CODEC))
            playbackHistoryWithDimensions()
                .select(PlaybackHistoryTable.id)
                .where { predicate }
                .map { it[PlaybackHistoryTable.id] } shouldContainExactlyInAnyOrder
                listOf("play-v84-dual", "play-v84-old-pod")
        }.shouldBeRight()

    val dualProfileCauses =
        handle.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt
                    .executeQuery(
                        """
                        SELECT c.cause_code
                        FROM history_stream_profile_causes c
                        JOIN playback_history p ON p.stream_profile_dim_id = c.profile_id
                        WHERE p.id = 'play-v84-dual'
                        ORDER BY c.cause_code
                        """.trimIndent(),
                    ).use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1)) }
                    }
            }
        }
    dualProfileCauses shouldBe listOf("audio_channels", "video_codec")

    // Cascade delete on history_stream_profile_dim cleans up history_stream_profile_causes
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("DELETE FROM history_stream_profile_dim WHERE id = $cascadeProfileId")
            stmt.executeQuery("SELECT COUNT(*) FROM history_stream_profile_causes WHERE profile_id = $cascadeProfileId").use { rs ->
                rs.next()
                rs.getInt(1) shouldBe 0
            }
        }
    }
}

private suspend fun assertUserLibraryAccessNormalization(
    handle: DatabaseHandle,
    isPostgres: Boolean,
) {
    val accessRepo = ExposedLibraryAccessRepository(handle)
    val initial = accessRepo.findUserLibraryAccessByServer("srv-v84").shouldBeRight().associateBy { it.externalUserId }

    initial.getValue("ext-multi").sectionKeys shouldBe setOf("sec-1", "sec-2")
    initial.getValue("ext-mixed").sectionKeys shouldBe setOf("sec-9", "sec-10")
    initial.getValue("ext-empty").sectionKeys shouldBe emptySet()
    initial.getValue("ext-blank").sectionKeys shouldBe emptySet()
    initial.getValue("ext-all").allLibraries shouldBe true
    initial.getValue("ext-all").sectionKeys shouldBe emptySet()
    initial.getValue("ext-malformed").sectionKeys shouldBe emptySet()
    initial.getValue("ext-obj").sectionKeys shouldBe emptySet()

    // Prove reads come from the normalized join table even when legacy section_keys_json is cleared
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                "UPDATE user_library_access SET section_keys_json = '[]' " +
                    "WHERE server_id = 'srv-v84' AND external_user_id = 'ext-multi'",
            )
            // Simulate an older pod writing legacy JSON without normalized child rows
            val boolFalse = if (isPostgres) "FALSE" else "0"
            stmt.executeUpdate(
                """
                INSERT INTO user_library_access (server_id, external_user_id, all_libraries, section_keys_json, updated_at_ms)
                VALUES ('srv-v84', 'ext-old-pod', $boolFalse, '["sec-old-1","sec-old-2"]', 2000)
                """.trimIndent(),
            )
        }
    }

    val afterSqlCheck = accessRepo.findUserLibraryAccessByServer("srv-v84").shouldBeRight().associateBy { it.externalUserId }
    afterSqlCheck.getValue("ext-multi").sectionKeys shouldBe setOf("sec-1", "sec-2")
    afterSqlCheck.getValue("ext-old-pod").sectionKeys shouldBe setOf("sec-old-1", "sec-old-2")

    // Dual-write on replaceUserLibraryAccess updates both legacy JSON and normalized table
    accessRepo
        .replaceUserLibraryAccess(
            serverId = "srv-v84",
            records =
                listOf(
                    UserLibraryAccessRecord(
                        serverId = "srv-v84",
                        externalUserId = "ext-multi",
                        allLibraries = false,
                        sectionKeys = setOf("sec-b", "sec-a"),
                        updatedAtMs = 3_000L,
                    ),
                ),
        ).shouldBeRight()

    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt
                .executeQuery(
                    "SELECT section_keys_json FROM user_library_access WHERE server_id = 'srv-v84' AND external_user_id = 'ext-multi'",
                ).use { rs ->
                    rs.next() shouldBe true
                    rs.getString(1) shouldBe """["sec-a","sec-b"]"""
                }
            stmt
                .executeQuery(
                    "SELECT section_key FROM user_library_access_sections WHERE server_id = 'srv-v84' ORDER BY section_key",
                ).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) } shouldBe listOf("sec-a", "sec-b")
                }
        }
    }

    val resolved = accessRepo.findAccessibleLibrariesForMediaUsers(setOf("u-v84")).shouldBeRight()
    resolved.allowedSections shouldBe setOf("srv-v84" to "sec-a", "srv-v84" to "sec-b")

    // Verify all_libraries=TRUE-only server resolves cleanly without reading child rows
    accessRepo
        .replaceUserLibraryAccess(
            serverId = "srv-v84",
            records =
                listOf(
                    UserLibraryAccessRecord(
                        serverId = "srv-v84",
                        externalUserId = "ext-multi",
                        allLibraries = true,
                        sectionKeys = emptySet(),
                        updatedAtMs = 4_000L,
                    ),
                ),
        ).shouldBeRight()
    accessRepo.findUserLibraryAccessByServer("srv-v84").shouldBeRight().single().allLibraries shouldBe true
    accessRepo.findAccessibleLibrariesForMediaUsers(setOf("u-v84")).shouldBeRight().allLibrariesServerIds shouldBe setOf("srv-v84")

    // Cascade delete from media_servers -> user_library_access -> user_library_access_sections
    ExposedMediaServerRepository(handle).delete("srv-v84").shouldBeRight() shouldBe true
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM user_library_access_sections WHERE server_id = 'srv-v84'").use { rs ->
                rs.next()
                rs.getInt(1) shouldBe 0
            }
        }
    }
}

private suspend fun assertEnrichedMetadataFlagAndTriggers(handle: DatabaseHandle) {
    fun readFlags(): Map<String, Boolean> =
        handle.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT rating_key, has_enriched_metadata FROM media_items_cache").use { rs ->
                    buildMap {
                        while (rs.next()) {
                            put(rs.getString(1), rs.getBoolean(2))
                        }
                    }
                }
            }
        }

    readFlags() shouldBe
        mapOf(
            "m-genres" to true,
            "m-directors" to true,
            "m-cast" to true,
            "m-studio" to true,
            "m-empty-arr" to false,
            "m-null" to false,
            "show-1" to true,
            "ep-1" to false,
        )

    assertOldPodEnrichedMetadataTriggers(handle, ::readFlags)
    assertWrappedPriorGenresAndUpsertMaintenance(handle, ::readFlags)
}

private fun assertOldPodEnrichedMetadataTriggers(
    handle: DatabaseHandle,
    readFlags: () -> Map<String, Boolean>,
) {
    // Raw SQL INSERT/UPDATE omitting has_enriched_metadata simulates an older pod during rolling update.
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                """
                INSERT INTO media_items_cache (
                    server_id, rating_key, section_key, media_type, title,
                    genres_json, added_at_ms, updated_at_ms
                ) VALUES (
                    'srv-v84', 'm-old-pod', '1', 'movie', 'Old Pod Movie',
                    '["Mystery"]', 1000, 2000
                )
                """.trimIndent(),
            )
            stmt.executeUpdate(
                """UPDATE media_items_cache SET genres_json = '["Thriller"]' WHERE rating_key = 'm-null'""",
            )
        }
    }
    readFlags()["m-old-pod"] shouldBe true
    readFlags()["m-null"] shouldBe true

    // Clearing genres_json to whitespace-padded empty array auto-clears has_enriched_metadata via trigger.
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("UPDATE media_items_cache SET genres_json = ' \t[]\r\n ' WHERE rating_key = 'm-null'")
        }
    }
    readFlags()["m-null"] shouldBe false
}

private suspend fun assertWrappedPriorGenresAndUpsertMaintenance(
    handle: DatabaseHandle,
    readFlags: () -> Map<String, Boolean>,
) {
    val history = ExposedPlaybackHistoryRepository(handle)
    listOf(
        Triple("p-genres", "m-genres", "movie") to "Genre Movie",
        Triple("p-studio", "m-studio", "movie") to "Studio Movie",
        Triple("p-empty", "m-empty-arr", "movie") to "Empty Movie",
        Triple("p-old-pod", "m-old-pod", "movie") to "Old Pod Movie",
        Triple("p-ep", "ep-1", "episode") to "Pilot",
    ).forEachIndexed { idx, (triple, title) ->
        val (playId, ratingKey, mediaType) = triple
        history
            .insert(
                samplePlay(
                    id = playId,
                    ratingKey = ratingKey,
                    mediaType = mediaType,
                    title = title,
                    grandparentTitle = if (mediaType == "episode") "Comedy Show" else null,
                    offsetMs = 500_000L + idx * 10_000L,
                ),
            ).shouldBeRight()
    }

    val summary =
        handle.readDatabase
            .exposedReadQuery("verify_wrapped_prior_genres") {
                queryPersonalPriorHistorySummaryForPatterns(
                    tx = this,
                    userIds = setOf("u-v84"),
                    beforeMs = 999_000L,
                    timeZone = ZoneOffset.UTC,
                    candidateMovieKeys = emptySet(),
                    candidateShowKeys = emptySet(),
                    includePriorGenresFromCache = true,
                )
            }.shouldBeRight()
    summary.priorGenresByTitle shouldBe
        mapOf(
            "movie:genre movie" to listOf("Sci-Fi"),
            "movie:old pod movie" to listOf("Mystery"),
            "show:comedy show" to listOf("Comedy"),
        )

    // Unenriched upsert preserves has_enriched_metadata = true; enriched empty upsert clears it
    val catalog = ExposedLibraryCatalogRepository(handle)
    catalog
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-v84",
                    ratingKey = "m-genres",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "Genre Movie",
                    metadataSyncedAtMs = null,
                    addedAtMs = 1_000L,
                    updatedAtMs = 3_000L,
                ),
            ),
        ).shouldBeRight()
    readFlags()["m-genres"] shouldBe true

    catalog
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-v84",
                    ratingKey = "m-genres",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "Genre Movie",
                    genres = emptyList(),
                    directors = emptyList(),
                    cast = emptyList(),
                    studio = "   ",
                    metadataSyncedAtMs = 4_000L,
                    addedAtMs = 1_000L,
                    updatedAtMs = 4_000L,
                ),
            ),
        ).shouldBeRight()
    readFlags()["m-genres"] shouldBe false
}

private suspend fun assertWebhookSubscribedEventsRejectsLegacyCsv(handle: DatabaseHandle) {
    val webhooks = ExposedWebhookTargetRepository(handle)
    webhooks
        .insert(
            WebhookTargetRecord(
                id = "wh-csv-check",
                name = "CSV Check",
                url = "https://hooks.example.test/miru",
                enabled = true,
                subscribedEvents = listOf(WebhookEventType.TRANSCODE_STARTED),
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    webhooks.findById("wh-csv-check").shouldBeRight()?.subscribedEvents shouldBe listOf(WebhookEventType.TRANSCODE_STARTED)

    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                "UPDATE webhook_targets SET subscribed_events = 'transcode.started,playback.watched' WHERE id = 'wh-csv-check'",
            )
        }
    }
    webhooks.findById("wh-csv-check").shouldBeRight()?.subscribedEvents.shouldBeEmpty()
}

private fun samplePlay(
    id: String,
    ratingKey: String,
    mediaType: String = "movie",
    title: String = "Genre Movie",
    grandparentTitle: String? = null,
    streamDecision: String = "direct_play",
    primaryCause: String? = null,
    transcodeCauses: String? = null,
    offsetMs: Long,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-v84",
        userId = "u-v84",
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                grandparentTitle = grandparentTitle,
                durationMs = 1_800_000L,
            ),
        viewOffsetMs = 1_800_000L,
        watchedDurationSec = 1_800,
        completionPercent = 100.0,
        isWatched = true,
        streamTech =
            StreamTechRecord(
                streamDecision = streamDecision,
                videoDecision = if (streamDecision == "transcode") "transcode" else "direct_play",
            ),
        player = PlayerRecord(playerName = "Web"),
        startedAtMs = offsetMs,
        stoppedAtMs = offsetMs + 60_000L,
        primaryTranscodeCause = primaryCause,
        transcodeCauses = transcodeCauses,
    )
