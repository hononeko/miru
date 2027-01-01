package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldContainIgnoringCase
import io.kotest.matchers.string.shouldNotContainIgnoringCase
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

/** The full CREATE INDEX definition DDL of [indexName] as reported by the catalog, or `null` when absent. */
internal fun indexDefinition(
    handle: DatabaseHandle,
    indexName: String,
): String? {
    val sql =
        when (handle.dialect) {
            DatabaseDialect.SQLITE ->
                "SELECT sql FROM sqlite_master WHERE type = 'index' AND name = ?"
            DatabaseDialect.POSTGRES ->
                "SELECT indexdef FROM pg_indexes WHERE schemaname = ANY (current_schemas(false)) AND indexname = ?"
        }
    return handle.dataSource.connection.use { conn ->
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, indexName)
            stmt.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1) else null
            }
        }
    }
}

private fun namedPlaybackHistoryIndexCount(handle: DatabaseHandle): Int {
    val sql =
        when (handle.dialect) {
            DatabaseDialect.SQLITE ->
                "SELECT COUNT(*) FROM sqlite_master " +
                    "WHERE type = 'index' AND tbl_name = 'playback_history' AND name LIKE 'idx_playback_history_%'"
            DatabaseDialect.POSTGRES ->
                "SELECT COUNT(*) FROM pg_indexes " +
                    "WHERE schemaname = ANY (current_schemas(false)) " +
                    "AND tablename = 'playback_history' AND indexname LIKE 'idx_playback_history_%'"
        }
    return handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                if (rs.next()) rs.getInt(1) else 0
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
        // V83 added 4 hot/partial indexes, reconciled PG/SQLite V51 drift, and tightened media_requests_cache predicates
        assertV83IndexesAndPredicates(handle)
        // V92 & V93 added reported_issue tracker filing/message indexes and partial unique filing_ref index
        assertV92AndV93TrackerIndexes(handle)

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

private fun assertV83IndexesAndPredicates(handle: DatabaseHandle) {
    // 4 new hot/partial indexes
    indexColumns(handle, "idx_media_items_cache_unsynced") shouldContainExactly listOf("server_id ASC", "section_key ASC")
    indexDefinition(handle, "idx_media_items_cache_unsynced")!! shouldContainIgnoringCase "metadata_synced_at_ms IS NULL"

    indexColumns(handle, "idx_history_media_dim_lower_type_live_tv") shouldContainExactly listOf("id ASC")
    indexDefinition(handle, "idx_history_media_dim_lower_type_live_tv")!! shouldContainIgnoringCase "live_tv"

    indexColumns(handle, "idx_history_media_dim_unlinked_episode") shouldContainExactly listOf("id ASC")
    indexDefinition(handle, "idx_history_media_dim_unlinked_episode")!!.let { ddl ->
        ddl shouldContainIgnoringCase "media_entity_id IS NULL"
        ddl shouldContainIgnoringCase "episode"
    }

    indexColumns(handle, "idx_active_sessions_rating_key") shouldContainExactly listOf("rating_key ASC")

    // Reconciled V51 drift: the 4 NOT NULL dimension FK indexes have no redundant WHERE clause on either engine
    for (name in listOf(
        "idx_playback_history_stopped_dims",
        "idx_playback_history_device_stopped",
        "idx_playback_history_profile_stopped",
        "idx_playback_history_media_stopped",
    )) {
        indexDefinition(handle, name)!! shouldNotContainIgnoringCase "WHERE"
    }
    namedPlaybackHistoryIndexCount(handle) shouldBe 12

    // Tightened partial predicates on the 5 nullable FK/mirror indexes of media_requests_cache
    val requestPartialChecks =
        listOf(
            "idx_media_requests_cache_media_entity" to listOf("media_entity_id IS NOT NULL"),
            "idx_media_requests_cache_miru_user" to listOf("miru_user_id IS NOT NULL"),
            "idx_media_requests_cache_miru_account" to listOf("miru_account_id IS NOT NULL"),
            "idx_media_requests_cache_server" to listOf("server_id IS NOT NULL"),
            "idx_media_requests_cache_mirror" to listOf("mirrored_provider_hint IS NOT NULL", "mirrored_external_id IS NOT NULL"),
        )
    for ((name, requiredPredicates) in requestPartialChecks) {
        val ddl = indexDefinition(handle, name)!!
        for (predicate in requiredPredicates) {
            ddl shouldContainIgnoringCase predicate
        }
    }
}

private fun assertV92AndV93TrackerIndexes(handle: DatabaseHandle) {
    indexColumns(handle, "idx_reported_issue_tracker_filings_issue") shouldContainExactly listOf("issue_id ASC")
    indexDefinition(handle, "idx_reported_issue_tracker_filings_issue")!! shouldContainIgnoringCase "issue_id IS NOT NULL"

    indexColumns(handle, "idx_reported_issue_tracker_filings_server") shouldContainExactly listOf("server_id ASC")
    indexDefinition(handle, "idx_reported_issue_tracker_filings_server")!! shouldContainIgnoringCase "server_id IS NOT NULL"

    indexColumns(handle, "idx_reported_issue_tracker_msg_silo_dedup") shouldContainExactly
        listOf("issue_id ASC", "silo_message_id ASC")
    indexDefinition(handle, "idx_reported_issue_tracker_msg_silo_dedup")!!.let { ddl ->
        ddl shouldContainIgnoringCase "UNIQUE"
        ddl shouldContainIgnoringCase "silo_message_id IS NOT NULL"
    }

    indexColumns(handle, "idx_reported_issue_tracker_msg_issue_cursor") shouldContainExactly
        listOf("issue_id ASC", "cursor_id ASC")

    indexColumns(handle, "idx_reported_issues_cache_filing_ref") shouldContainExactly
        listOf("source_type ASC", "source_instance_id ASC", "filing_ref ASC")
    indexDefinition(handle, "idx_reported_issues_cache_filing_ref")!!.let { ddl ->
        ddl shouldContainIgnoringCase "UNIQUE"
        ddl shouldContainIgnoringCase "filing_ref IS NOT NULL"
    }
}

private const val PLAN_SEED_ROWS = 5_000
private const val PLAN_HOT_ROWS = 5

/**
 * Seeds realistic skewed rows, refreshes planner statistics, and asserts SQLite `EXPLAIN QUERY PLAN` /
 * PostgreSQL `EXPLAIN` use V83's hot/partial indexes with zero sequential scans on the target tables.
 */
internal fun assertHotIndexQueryPlans(config: DatabaseConfig) {
    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        seedHotIndexPlanData(handle)
        val isSqlite = handle.dialect == DatabaseDialect.SQLITE
        val queries =
            listOf(
                PlanCheck(
                    label = "active_sessions by rating_key",
                    sql = "SELECT server_id, library_section_key FROM active_sessions WHERE rating_key = 'rk-active-42'",
                    expectedIndex = "idx_active_sessions_rating_key",
                    table = "active_sessions",
                ),
                PlanCheck(
                    label = "media_items_cache unsynced count with exclusion",
                    sql =
                        "SELECT COUNT(*) FROM media_items_cache " +
                            "WHERE metadata_synced_at_ms IS NULL AND NOT EXISTS (" +
                            "SELECT 1 FROM server_excluded_libraries " +
                            "WHERE server_excluded_libraries.server_id = media_items_cache.server_id " +
                            "AND server_excluded_libraries.section_key = media_items_cache.section_key)",
                    expectedIndex = "idx_media_items_cache_unsynced",
                    table = "media_items_cache",
                ),
                PlanCheck(
                    label = "media_items_cache unsynced server IDs with exclusion",
                    sql =
                        "SELECT DISTINCT server_id FROM media_items_cache " +
                            "WHERE metadata_synced_at_ms IS NULL AND NOT EXISTS (" +
                            "SELECT 1 FROM server_excluded_libraries " +
                            "WHERE server_excluded_libraries.server_id = media_items_cache.server_id " +
                            "AND server_excluded_libraries.section_key = media_items_cache.section_key)",
                    expectedIndex = "idx_media_items_cache_unsynced",
                    table = "media_items_cache",
                ),
                PlanCheck(
                    label = "history_media_dim live_tv lookup",
                    sql = "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim WHERE LOWER(media_type) = 'live_tv'",
                    expectedIndex = "idx_history_media_dim_lower_type_live_tv",
                    table = "history_media_dim",
                ),
                PlanCheck(
                    label = "history_media_dim unlinked episode lookup",
                    sql =
                        "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim " +
                            "WHERE media_entity_id IS NULL AND LOWER(media_type) = 'episode'",
                    expectedIndex = "idx_history_media_dim_unlinked_episode",
                    table = "history_media_dim",
                ),
            )
        for (check in queries) {
            val plan = explainQueryPlan(handle, check.sql)
            val fullTableScanPattern =
                if (isSqlite) {
                    Regex("""\bSCAN\s+${Regex.escape(check.table)}\b(?!\s+USING\s+(?:COVERING\s+)?INDEX)""", RegexOption.IGNORE_CASE)
                } else {
                    Regex("""\bSeq Scan on\s+${Regex.escape(check.table)}\b""", RegexOption.IGNORE_CASE)
                }
            withClue("${handle.dialect} plan for ${check.label}:\n$plan") {
                plan shouldContain check.expectedIndex
                fullTableScanPattern.containsMatchIn(plan) shouldBe false
            }
        }
    } finally {
        handle.close()
    }
}

private data class PlanCheck(
    val label: String,
    val sql: String,
    val expectedIndex: String,
    val table: String,
)

private fun seedHotIndexPlanData(handle: DatabaseHandle) {
    handle.dataSource.connection.use { conn ->
        conn.autoCommit = false
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                    "VALUES ('srv-plan-1', 'plan-1', 'Plan', 'PLEX', 'mach-plan-1', 'http://plan.local:32400', 1, 1)",
            )
            stmt.executeUpdate(
                "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                    "VALUES ('u-plan-1', 'srv-plan-1', 'ext-plan-1', 'planner', 1, 1)",
            )
            stmt.executeUpdate(
                "INSERT INTO server_excluded_libraries (server_id, section_key, excluded_at_ms) " +
                    "VALUES ('srv-plan-1', 'sec-excluded', 1)",
            )
            val isAvailLiteral = if (handle.dialect == DatabaseDialect.SQLITE) "1" else "TRUE"
            stmt.executeUpdate(
                "INSERT INTO media_entities (media_type, canonical_key, title, norm_title, year, is_available, last_synced_at_ms) " +
                    "VALUES ('movie', 'movie:entity-movie:2024', 'Entity Movie', 'entity movie', 2024, $isAvailLiteral, 1)",
            )
        }
        val entityId =
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT id FROM media_entities LIMIT 1").use { rs ->
                    rs.next()
                    rs.getLong(1)
                }
            }
        conn
            .prepareStatement(
                "INSERT INTO media_items_cache (server_id, rating_key, section_key, media_type, title, " +
                    "file_size_bytes, added_at_ms, updated_at_ms, metadata_synced_at_ms) " +
                    "VALUES ('srv-plan-1', ?, ?, 'movie', ?, 1000, 1, 1, ?)",
            ).use { ps ->
                for (i in 1..PLAN_SEED_ROWS) {
                    val isUnsynced = i <= PLAN_HOT_ROWS
                    ps.setString(1, "rk-item-$i")
                    ps.setString(2, if (i == 1) "sec-excluded" else "sec-1")
                    ps.setString(3, "Movie $i")
                    if (isUnsynced) ps.setNull(4, java.sql.Types.BIGINT) else ps.setLong(4, 1_000L)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        conn
            .prepareStatement(
                "INSERT INTO active_sessions (server_id, session_key, rating_key, user_id, media_type, title, " +
                    "library_section_key, duration_ms, view_offset_ms, state, stream_decision, player_name, " +
                    "started_at_ms, last_seen_at_ms) " +
                    "VALUES ('srv-plan-1', ?, ?, 'u-plan-1', 'movie', ?, 'sec-1', 100000, 5000, 'playing', " +
                    "'direct_play', 'TV', 1, 1)",
            ).use { ps ->
                for (i in 1..PLAN_SEED_ROWS) {
                    ps.setString(1, "sk-$i")
                    ps.setString(2, "rk-active-$i")
                    ps.setString(3, "Active $i")
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        conn
            .prepareStatement(
                "INSERT INTO history_media_dim (server_id, fingerprint, rating_key, media_type, title, " +
                    "duration_ms, media_entity_id) VALUES ('srv-plan-1', ?, ?, ?, ?, 100000, ?)",
            ).use { ps ->
                for (i in 1..PLAN_SEED_ROWS) {
                    val type =
                        when {
                            i <= PLAN_HOT_ROWS -> "live_tv"
                            i <= PLAN_HOT_ROWS * 2 -> "episode"
                            else -> "movie"
                        }
                    ps.setString(1, "fp-plan-$i")
                    ps.setString(2, "rk-dim-$i")
                    ps.setString(3, type)
                    ps.setString(4, "Dim $i")
                    if (type == "episode") ps.setNull(5, java.sql.Types.BIGINT) else ps.setLong(5, entityId)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        conn.commit()
        conn.autoCommit = true
        conn.createStatement().use { stmt ->
            when (handle.dialect) {
                DatabaseDialect.SQLITE -> stmt.execute("ANALYZE")
                DatabaseDialect.POSTGRES ->
                    stmt.execute("VACUUM ANALYZE active_sessions, media_items_cache, history_media_dim, server_excluded_libraries")
            }
        }
    }
}

private fun explainQueryPlan(
    handle: DatabaseHandle,
    sql: String,
): String {
    val prefix = if (handle.dialect == DatabaseDialect.SQLITE) "EXPLAIN QUERY PLAN " else "EXPLAIN "
    return handle.openReadConnection().use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery(prefix + sql).use { rs ->
                buildList {
                    while (rs.next()) {
                        add(if (handle.dialect == DatabaseDialect.SQLITE) rs.getString("detail") else rs.getString(1))
                    }
                }.joinToString("\n")
            }
        }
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
