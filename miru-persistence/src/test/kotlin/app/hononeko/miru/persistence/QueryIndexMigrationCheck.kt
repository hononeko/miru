package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import java.sql.DriverManager
import app.hononeko.miru.persistence.port.DatabaseDialect

private data class MigrationTarget(
    val url: String,
    val user: String?,
    val password: String?,
    val location: String,
)

/** The key columns of [indexName] in order, each with its direction, as the database catalog describes them. */
internal fun indexColumns(
    handle: DatabaseHandle,
    indexName: String,
): List<String> {
    val sql =
        when (handle.dialect) {
            DatabaseDialect.SQLITE ->
                "SELECT name, \"desc\" = 1 FROM pragma_index_xinfo(?) WHERE key = 1 ORDER BY seqno"
            DatabaseDialect.POSTGRES ->
                """
                SELECT pg_get_indexdef(c.oid, k.n, true), pg_index_column_has_property(c.oid, k.n, 'desc')
                FROM pg_class c
                JOIN pg_index i ON i.indexrelid = c.oid
                CROSS JOIN generate_series(1, i.indnkeyatts) AS k(n)
                WHERE c.relname = ?
                ORDER BY k.n
                """.trimIndent()
        }
    return handle.dataSource.connection.use { conn ->
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, indexName)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.getString(1) + if (rs.getBoolean(2)) " DESC" else " ASC")
                }
            }
        }
    }
}

/**
 * Migrates an empty database to V15, stores plays and library items as an existing install has them, and runs the
 * remaining migrations. V16 and V17 must index those rows, and the reads they serve must still find them.
 */
@Suppress("LongMethod")
internal suspend fun assertQueryIndexesBuildOverExistingRows(config: DatabaseConfig) {
    val target =
        when (config) {
            is DatabaseConfig.Sqlite -> MigrationTarget("jdbc:sqlite:${config.path}", null, null, "classpath:db/migration/sqlite")
            is DatabaseConfig.Postgres -> MigrationTarget(config.url, config.user, config.password, "classpath:db/migration/postgres")
        }
    Flyway
        .configure()
        .dataSource(target.url, target.user, target.password)
        .locations(target.location)
        .target("15")
        .load()
        .migrate()

    DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                "INSERT INTO media_servers (id, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                    "VALUES ('srv-1', 'Plex', 'PLEX', 'mach-1', 'http://plex.local:32400', 1, 1)",
            )
            stmt.executeUpdate(
                "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                    "VALUES ('u-1', 'srv-1', 'ext-1', 'alice', 1, 1)",
            )
            stmt.executeUpdate(
                "INSERT INTO media_items_cache (server_id, rating_key, section_key, media_type, title, file_size_bytes, " +
                    "added_at_ms, updated_at_ms) VALUES ('srv-1', 'rk-1', 'sec-1', 'movie', 'Movie', 1000, 1, 1)",
            )
            for ((id, stoppedAtMs) in listOf("h-1" to 2_000L, "h-2" to 3_000L)) {
                stmt.executeUpdate(
                    "INSERT INTO playback_history (id, server_id, user_id, rating_key, media_type, title, library_section_key, " +
                        "duration_ms, view_offset_ms, watched_duration_sec, completion_percent, stream_decision, " +
                        "started_at_ms, stopped_at_ms) VALUES ('$id', 'srv-1', 'u-1', 'rk-1', 'movie', 'Movie', 'sec-1', " +
                        "100000, 50000, 50, 50.0, 'direct_play', ${stoppedAtMs - 1_000L}, $stoppedAtMs)",
                )
            }
        }
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        indexColumns(handle, "idx_playback_history_stopped_at") shouldContainExactly listOf("stopped_at_ms DESC", "id ASC")
        indexColumns(handle, "idx_media_items_cache_rating_key") shouldContainExactly
            listOf("rating_key ASC", "server_id ASC", "section_key ASC")
        indexColumns(handle, "idx_playback_history_server_rating_stopped") shouldContainExactly
            listOf("server_id ASC", "rating_key ASC", "stopped_at_ms DESC")
        indexColumns(handle, "idx_playback_history_watched_rewatch") shouldContainExactly
            listOf("stopped_at_ms ASC", "server_id ASC", "user_id ASC", "rating_key ASC")
        indexColumns(handle, "idx_playback_history_user_watched_rewatch") shouldContainExactly
            listOf("user_id ASC", "stopped_at_ms ASC", "server_id ASC", "rating_key ASC")
        // V51 dropped legacy expression & missing-dim indexes on playback_history
        indexColumns(handle, "idx_playback_history_type_stopped") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_server_grandparent_title") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_episode_show_stopped") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_movie_key_stopped") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_missing_dims") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_missing_media_dim") shouldContainExactly emptyList()
        indexColumns(handle, "idx_scheduled_job_runs_job_started") shouldContainExactly
            listOf("job_id ASC", "started_at_ms DESC")
        indexColumns(handle, "idx_wrapped_snapshots_year_computed") shouldContainExactly
            listOf("utc_year ASC", "computed_at_ms ASC")
        indexColumns(handle, "idx_personal_highlights_snapshots_computed") shouldContainExactly
            listOf("computed_at_ms ASC")
        indexColumns(handle, "idx_playback_history_stopped_dims") shouldContainExactly
            listOf(
                "stopped_at_ms ASC",
                "server_id ASC",
                "user_id ASC",
                "device_dim_id ASC",
                "stream_profile_dim_id ASC",
                "watched_duration_sec ASC",
            )
        indexColumns(handle, "idx_playback_history_device_stopped") shouldContainExactly
            listOf("device_dim_id ASC", "stopped_at_ms DESC")
        indexColumns(handle, "idx_playback_history_profile_stopped") shouldContainExactly
            listOf("stream_profile_dim_id ASC", "stopped_at_ms DESC")
        indexColumns(handle, "idx_history_media_dim_server_rating") shouldContainExactly
            listOf("server_id ASC", "rating_key ASC")
        indexColumns(handle, "idx_history_media_dim_rating_key") shouldContainExactly
            listOf("rating_key ASC")
        indexColumns(handle, "idx_history_media_dim_type_grandparent").let { cols ->
            cols.size shouldBe 3
            cols.first() shouldBe "media_type ASC"
            cols.last() shouldBe "server_id ASC"
        }
        indexColumns(handle, "idx_history_media_dim_type_parent").let { cols ->
            cols.size shouldBe 3
            cols.first() shouldBe "media_type ASC"
            cols.last() shouldBe "server_id ASC"
        }
        indexColumns(handle, "idx_playback_history_media_stopped") shouldContainExactly
            listOf("media_dim_id ASC", "stopped_at_ms DESC")
        indexColumns(handle, "idx_history_media_dim_episode_show_key").size shouldBe 1
        indexColumns(handle, "idx_history_media_dim_movie_key").size shouldBe 2
        indexColumns(handle, "idx_history_media_dim_server_section") shouldContainExactly
            listOf("server_id ASC", "library_section_key ASC")
        indexColumns(handle, "idx_playback_history_rating_key") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_primary_transcode_cause") shouldContainExactly emptyList()
        // V52 pruned superseded rewatch and rating-key indexes on playback_history
        indexColumns(handle, "idx_playback_history_stopped_rewatch") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_user_stopped_rewatch") shouldContainExactly emptyList()
        indexColumns(handle, "idx_playback_history_rating_stopped_id") shouldContainExactly emptyList()
        // V53 & V54 added stream-tech, hourly playback, and partial track-key lookup indexes
        indexColumns(handle, "idx_monthly_stream_tech_rollups_user_month") shouldContainExactly
            listOf("user_id ASC", "utc_month ASC")
        indexColumns(handle, "idx_monthly_stream_tech_rollups_server_month") shouldContainExactly
            listOf("server_id ASC", "utc_month ASC")
        indexColumns(handle, "idx_hourly_playback_rollups_user_hour") shouldContainExactly
            listOf("user_id ASC", "utc_hour ASC")
        indexColumns(handle, "idx_hourly_playback_rollups_server_hour") shouldContainExactly
            listOf("server_id ASC", "utc_hour ASC")
        indexColumns(handle, "idx_server_hourly_playback_rollups_server_hour") shouldContainExactly
            listOf("server_id ASC", "utc_hour ASC")
        indexColumns(handle, "idx_history_media_dim_track_key").size shouldBe 2
        // V55 added engine-native history search indexes over existing history_media_dim rows
        assertV55SearchIndexes(handle)
        // V57 & V58 added Canonical Media Graph tables, columns, and partial indexes
        indexColumns(handle, "idx_media_entities_type_guid") shouldContainExactly listOf("media_type ASC", "provider_guid ASC")
        indexColumns(handle, "idx_media_entities_type_norm_title") shouldContainExactly
            listOf("media_type ASC", "norm_title ASC", "year ASC")
        indexColumns(handle, "idx_media_entity_keys_entity_live") shouldContainExactly
            listOf("entity_id ASC", "is_live ASC", "server_id ASC", "rating_key ASC")
        indexColumns(handle, "idx_history_media_dim_entity") shouldContainExactly listOf("media_entity_id ASC")
        indexColumns(handle, "idx_media_items_cache_provider_guid") shouldContainExactly listOf("media_type ASC", "provider_guid ASC")
        // V70 added partial media_entity_id indexes on media rollup tables for Canonical Media Graph merges
        indexColumns(handle, "idx_monthly_media_rollups_entity") shouldContainExactly listOf("media_entity_id ASC")
        indexColumns(handle, "idx_server_monthly_media_rollups_entity") shouldContainExactly listOf("media_entity_id ASC")
        indexColumns(handle, "idx_yearly_media_rollups_entity") shouldContainExactly listOf("media_entity_id ASC")
        // V75 added partial index on sparse native playback_history rows for ADR-005 counts & upgrade scans
        indexColumns(handle, "idx_playback_history_sparse_native") shouldContainExactly
            listOf("server_id ASC", "stopped_at_ms DESC")
        // V76 added lookup indexes on history_device_dim and history_stream_profile_dim
        indexColumns(handle, "idx_history_device_dim_machine_id") shouldContainExactly listOf("player_machine_id ASC")
        indexColumns(handle, "idx_history_device_dim_normalized_platform").size shouldBe 1
        indexColumns(handle, "idx_history_stream_profile_dim_decision") shouldContainExactly listOf("stream_decision ASC")
        // V82 added daily decision and media rollup tables and indexes
        indexColumns(handle, "idx_daily_decision_rollups_user_day") shouldContainExactly listOf("user_id ASC", "utc_day ASC")
        indexColumns(handle, "idx_daily_decision_rollups_server_day") shouldContainExactly listOf("server_id ASC", "utc_day ASC")
        indexColumns(handle, "idx_daily_media_rollups_user_day") shouldContainExactly
            listOf("user_id ASC", "utc_day ASC", "media_type ASC")
        indexColumns(handle, "idx_daily_media_rollups_server_day") shouldContainExactly
            listOf("server_id ASC", "utc_day ASC", "media_type ASC")
        indexColumns(handle, "idx_server_daily_media_rollups_server_day") shouldContainExactly
            listOf("server_id ASC", "utc_day ASC", "media_type ASC")

        val library = ExposedLibraryRepository(handle)
        library.findSectionKeysByRatingKey("rk-1").shouldBeRight() shouldBe setOf("srv-1" to "sec-1")
        val stale = library.findStaleMedia("srv-1", "sec-1", unwatchedCutoffMs = 5_000L).shouldBeRight()
        stale.items.map { Triple(it.item.ratingKey, it.playCount, it.lastPlayedAtMs) } shouldContainExactly
            listOf(Triple("rk-1", 2L, 3_000L))
        val history = ExposedPlaybackHistoryRepository(handle)
        history
            .query(HistoryFilter())
            .shouldBeRight()
            .items
            .map { it.id } shouldContainExactly listOf("h-2", "h-1")
        history
            .query(HistoryFilter(q = "ovi"))
            .shouldBeRight()
            .items
            .map { it.id } shouldContainExactly listOf("h-2", "h-1")
    } finally {
        handle.close()
    }
}

private fun assertV55SearchIndexes(handle: DatabaseHandle) {
    when (handle.dialect) {
        DatabaseDialect.POSTGRES ->
            indexColumns(handle, "idx_history_media_dim_search_trgm").size shouldBe 3
        DatabaseDialect.SQLITE ->
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt
                        .executeQuery(
                            "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'history_media_dim_fts'",
                        ).use { rs ->
                            rs.next() shouldBe true
                            rs.getString(1) shouldBe "history_media_dim_fts"
                        }
                    stmt.execute("INSERT INTO history_media_dim_fts(history_media_dim_fts) VALUES ('integrity-check')")
                }
            }
    }
}
