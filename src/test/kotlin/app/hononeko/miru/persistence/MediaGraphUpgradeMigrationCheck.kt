package app.hononeko.miru.persistence

import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_VERSION
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TrackTargetLookup
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import java.sql.Connection
import java.sql.DriverManager

private data class MediaGraphUpgradeTarget(
    val url: String,
    val user: String?,
    val password: String?,
    val migrationLocation: String,
    val isPostgres: Boolean,
)

/**
 * Migrates an empty database to `V56` (pre-Media-Graph), seeds `media_items_cache` and
 * `history_media_dim` + `playback_history` (including Unicode titles, stale rating keys, episodes
 * with show grandparents, and music tracks), then runs `DatabaseFactory.createAndMigrate` through
 * `V57`–`V59` and verifies full Canonical Media Graph backfill and rollup linking on SQLite & PostgreSQL.
 */
@Suppress("LongMethod")
internal suspend fun assertMediaGraphUpgradeFromV56(config: DatabaseConfig) {
    val target =
        when (config) {
            is DatabaseConfig.Sqlite ->
                MediaGraphUpgradeTarget(
                    url = "jdbc:sqlite:${config.path}",
                    user = null,
                    password = null,
                    migrationLocation = "classpath:db/migration/sqlite",
                    isPostgres = false,
                )

            is DatabaseConfig.Postgres ->
                MediaGraphUpgradeTarget(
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
            .javaMigrations(BackfillHistoryDimensionsMigration())
            .target("56")
    if (target.isPostgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
        seedPreMediaGraphV56Data(conn, target.isPostgres)
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        assertBackfilledGraphCounts(handle, target.isPostgres)

        val library = ExposedLibraryRepository(handle)
        val history = ExposedPlaybackHistoryRepository(handle)
        history.reconcileStatsRollupsIfNeeded().shouldBeRight()

        assertRollupEntityIdsPopulated(handle)

        // Availability via backfilled media_entity_keys (includes movie, episode, show grandparent, track, artist grandparent)
        library
            .findMediaAvailability(
                setOf(
                    "srv-1" to "mov-amelie-live",
                    "srv-1" to "ep-poke-live",
                    "srv-1" to "show-poke-live",
                    "srv-1" to "trk-joga-live",
                    "srv-1" to "artist-bjork-live",
                    "srv-1" to "mov-amelie-stale",
                ),
            ).shouldBeRight() shouldBe
            mapOf(
                ("srv-1" to "mov-amelie-live") to true,
                ("srv-1" to "ep-poke-live") to true,
                ("srv-1" to "show-poke-live") to true,
                ("srv-1" to "trk-joga-live") to true,
                ("srv-1" to "artist-bjork-live") to true,
                ("srv-1" to "mov-amelie-stale") to false,
            )

        // Stale non-ASCII plays resolve to live targets via backfilled media_entities without scanning media_items_cache
        val staleMovie = MovieTargetLookup("srv-1", "mov-amelie-stale", "Amélie", 2001)
        library.resolveLiveMovieTargets(listOf(staleMovie)).shouldBeRight()[staleMovie] shouldBe
            ResolvedMediaTarget("srv-1", "mov-amelie-live", hasThumb = true)

        val staleShow = ShowTargetLookup("srv-1", "ep-poke-stale", "POKÉMON")
        library.resolveLiveShowTargets(listOf(staleShow)).shouldBeRight()[staleShow] shouldBe
            ResolvedMediaTarget("srv-1", "show-poke-live", hasThumb = true)

        val staleTrack = TrackTargetLookup("srv-1", "trk-joga-stale", "Jóga", "Björk")
        library.resolveLiveTrackTargets(listOf(staleTrack)).shouldBeRight()[staleTrack] shouldBe
            ResolvedMediaTarget("srv-1", "trk-joga-live", hasThumb = true)

        // Top media & top music queries resolve Unicode entries via media_entity_id
        val topMedia = history.aggregateTopMediaStats(serverId = "srv-1", limit = 10).shouldBeRight()
        topMedia.topMovies.single().title shouldBe "Amélie"
        topMedia.topShows.single().title shouldBe "Pokémon"
        val topMusic = history.aggregateTopMusicStats(serverId = "srv-1", limit = 10).shouldBeRight()
        topMusic.topTracks.single().title shouldBe "Jóga"
        topMusic.topTracks.single().artist shouldBe "Björk"
    } finally {
        handle.close()
    }
}

private fun assertBackfilledGraphCounts(
    handle: DatabaseHandle,
    isPostgres: Boolean,
) {
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT COUNT(*) FROM history_media_dim WHERE media_entity_id IS NULL").use { rs ->
                rs.next() shouldBe true
                rs.getInt(1) shouldBe 0
            }
            val trueLit = if (isPostgres) "TRUE" else "1"
            stmt.executeQuery("SELECT COUNT(*) FROM media_entity_keys WHERE is_live = $trueLit").use { rs ->
                rs.next() shouldBe true
                // 3 cached items (movie, episode, track) + 2 grandparent keys (show, artist) = 5 live keys
                rs.getInt(1) shouldBe 5
            }
        }
    }
}

private fun assertRollupEntityIdsPopulated(handle: DatabaseHandle) {
    handle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT rollup_version FROM stats_rollup_state WHERE id = 1").use { rs ->
                rs.next() shouldBe true
                rs.getInt(1) shouldBe STATS_ROLLUP_VERSION
            }
            for (table in listOf("monthly_media_rollups", "server_monthly_media_rollups", "yearly_media_rollups")) {
                stmt.executeQuery("SELECT COUNT(*) FROM $table WHERE media_entity_id IS NULL").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 0
                }
            }
        }
    }
}

private fun seedPreMediaGraphV56Data(
    conn: Connection,
    isPostgres: Boolean,
) {
    val boolTrue = if (isPostgres) "TRUE" else "1"
    val boolFalse = if (isPostgres) "FALSE" else "0"
    conn.createStatement().use { stmt ->
        stmt.executeUpdate(
            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                "VALUES ('srv-1', 'plex-1', 'Plex', 'plex', 'mach-v56', 'http://plex.local:32400', 1000, 1000)",
        )
        stmt.executeUpdate(
            "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                "VALUES ('u-1', 'srv-1', '1', 'alice', 1000, 1000)",
        )
        stmt.executeUpdate(
            "INSERT INTO library_sections (server_id, section_key, title, section_type, updated_at_ms) " +
                "VALUES ('srv-1', '1', 'Movies', 'movie', 1000)",
        )
        stmt.executeUpdate(
            "INSERT INTO library_snapshots (id, server_id, section_key, captured_at_ms, item_count, child_count, leaf_count, " +
                "total_size_bytes, total_duration_ms) VALUES ('snap-1', 'srv-1', '1', 1000, 3, 0, 3, 1000, 1000)",
        )
        // Live cached items (different rating keys from stale history plays)
        stmt.executeUpdate(
            "INSERT INTO media_items_cache (server_id, rating_key, section_key, media_type, title, year, thumb_path, " +
                "added_at_ms, updated_at_ms) " +
                "VALUES ('srv-1', 'mov-amelie-live', '1', 'movie', 'Amélie', 2001, '/thumb/amelie-live', 1000, 2000)",
        )
        stmt.executeUpdate(
            "INSERT INTO media_items_cache (server_id, rating_key, section_key, media_type, title, grandparent_title, " +
                "grandparent_rating_key, thumb_path, added_at_ms, updated_at_ms) " +
                "VALUES ('srv-1', 'ep-poke-live', '1', 'episode', 'I Choose You', 'Pokémon', 'show-poke-live', " +
                "'/thumb/poke-live', 1000, 2000)",
        )
        stmt.executeUpdate(
            "INSERT INTO media_items_cache (server_id, rating_key, section_key, media_type, title, parent_title, " +
                "grandparent_title, grandparent_rating_key, thumb_path, added_at_ms, updated_at_ms) " +
                "VALUES ('srv-1', 'trk-joga-live', '1', 'track', 'Jóga', 'Homogenic', 'Björk', 'artist-bjork-live', " +
                "'/thumb/joga-live', 1000, 2000)",
        )

        // Dimension rows & historical plays with stale rating keys
        stmt.executeUpdate(
            "INSERT INTO history_device_dim (id, fingerprint, player_name, player_product, player_platform, normalized_platform) " +
                "VALUES (1, 'fp-dev-1', 'Apple TV', 'Plex', 'tvOS', 'tvOS')",
        )
        stmt.executeUpdate(
            "INSERT INTO history_stream_profile_dim (id, fingerprint, media_type, stream_decision, hw_transcode, hdr_tone_mapped) " +
                "VALUES (1, 'fp-prof-1', 'movie', 'direct_play', $boolFalse, $boolFalse)",
        )
        stmt.executeUpdate(
            "INSERT INTO history_media_dim (id, server_id, fingerprint, rating_key, media_type, title, year, thumb_path, duration_ms) " +
                "VALUES (1, 'srv-1', 'fp-mov-1', 'mov-amelie-stale', 'movie', 'Amélie', 2001, '/thumb/amelie-old', 7200000)",
        )
        stmt.executeUpdate(
            "INSERT INTO history_media_dim (id, server_id, fingerprint, rating_key, media_type, title, grandparent_title, " +
                "thumb_path, duration_ms) " +
                "VALUES (2, 'srv-1', 'fp-ep-1', 'ep-poke-stale', 'episode', 'Pilot', 'Pokémon', '/thumb/poke-old', 1500000)",
        )
        stmt.executeUpdate(
            "INSERT INTO history_media_dim (id, server_id, fingerprint, rating_key, media_type, title, parent_title, " +
                "grandparent_title, thumb_path, duration_ms) " +
                "VALUES (3, 'srv-1', 'fp-trk-1', 'trk-joga-stale', 'track', 'Jóga', 'Homogenic', 'Björk', '/thumb/joga-old', 300000)",
        )

        val baseMs = 1_750_000_000_000L
        stmt.executeUpdate(
            "INSERT INTO playback_history (id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec, " +
                "paused_duration_sec, completion_percent, is_watched, device_dim_id, stream_profile_dim_id, media_dim_id, " +
                "started_at_ms, stopped_at_ms) " +
                "VALUES ('p-1', 'srv-1', 'u-1', 'mov-amelie-stale', 7200000, 7200, 0, 100.0, $boolTrue, 1, 1, 1, " +
                "${baseMs - 7_200_000L}, $baseMs)",
        )
        stmt.executeUpdate(
            "INSERT INTO playback_history (id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec, " +
                "paused_duration_sec, completion_percent, is_watched, device_dim_id, stream_profile_dim_id, media_dim_id, " +
                "started_at_ms, stopped_at_ms) " +
                "VALUES ('p-2', 'srv-1', 'u-1', 'ep-poke-stale', 1500000, 1500, 0, 100.0, $boolTrue, 1, 1, 2, " +
                "${baseMs + 1000L}, ${baseMs + 1_501_000L})",
        )
        stmt.executeUpdate(
            "INSERT INTO playback_history (id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec, " +
                "paused_duration_sec, completion_percent, is_watched, device_dim_id, stream_profile_dim_id, media_dim_id, " +
                "started_at_ms, stopped_at_ms) " +
                "VALUES ('p-3', 'srv-1', 'u-1', 'trk-joga-stale', 300000, 300, 0, 100.0, $boolTrue, 1, 1, 3, " +
                "${baseMs + 2_000_000L}, ${baseMs + 2_300_000L})",
        )
        // Advance PostgreSQL sequences past seeded explicit IDs
        if (isPostgres) {
            stmt.execute("SELECT setval(pg_get_serial_sequence('history_device_dim', 'id'), 10)")
            stmt.execute("SELECT setval(pg_get_serial_sequence('history_stream_profile_dim', 'id'), 10)")
            stmt.execute("SELECT setval(pg_get_serial_sequence('history_media_dim', 'id'), 10)")
        }
    }
}

/**
 * Migrates an empty database to `V59`, seeds cached episodes (one lacking show-level genres/studio
 * and one already enriched) plus a movie, then upgrades through `V60` and verifies only unenriched
 * episodes have `metadata_synced_at_ms` reset to `NULL`.
 */
internal suspend fun assertEpisodeMetadataResetUpgradeFromV59(config: DatabaseConfig) {
    val target =
        when (config) {
            is DatabaseConfig.Sqlite ->
                MediaGraphUpgradeTarget(
                    url = "jdbc:sqlite:${config.path}",
                    user = null,
                    password = null,
                    migrationLocation = "classpath:db/migration/sqlite",
                    isPostgres = false,
                )

            is DatabaseConfig.Postgres ->
                MediaGraphUpgradeTarget(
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
            .javaMigrations(BackfillHistoryDimensionsMigration(), BackfillMediaGraphMigration())
            .target("59")
    if (target.isPostgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    val conn =
        if (target.user != null) {
            DriverManager.getConnection(target.url, target.user, target.password)
        } else {
            DriverManager.getConnection(target.url)
        }
    conn.use { jdbc ->
        jdbc.createStatement().use { stmt ->
            stmt.executeUpdate(
                "INSERT INTO media_servers " +
                    "(id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                    "VALUES ('srv-v60', 'srv-v60', 'Plex', 'plex', 'm-v60', 'http://plex:32400', 1000, 1000)",
            )
            // Pre-V60 episode with metadata_synced_at_ms set but genres_json & studio both NULL -> must reset
            stmt.executeUpdate(
                "INSERT INTO media_items_cache " +
                    "(server_id, rating_key, section_key, media_type, title, grandparent_title, " +
                    "grandparent_rating_key, added_at_ms, updated_at_ms, genres_json, studio, " +
                    "metadata_synced_at_ms) " +
                    "VALUES ('srv-v60', 'ep-unenriched', '2', 'episode', 'Pilot', 'Severance', " +
                    "'show-1', 1000, 1000, NULL, NULL, 2000)",
            )
            // Episode that already has genres_json -> must keep metadata_synced_at_ms
            stmt.executeUpdate(
                "INSERT INTO media_items_cache " +
                    "(server_id, rating_key, section_key, media_type, title, grandparent_title, " +
                    "grandparent_rating_key, added_at_ms, updated_at_ms, genres_json, studio, " +
                    "metadata_synced_at_ms) " +
                    "VALUES ('srv-v60', 'ep-enriched', '2', 'episode', 'Half Loop', 'Severance', " +
                    "'show-1', 1000, 1000, '[\"Drama\"]', NULL, 2000)",
            )
            // Movie with no genres/studio -> must NOT be reset by episode-only V60
            stmt.executeUpdate(
                "INSERT INTO media_items_cache " +
                    "(server_id, rating_key, section_key, media_type, title, added_at_ms, updated_at_ms, " +
                    "genres_json, studio, metadata_synced_at_ms) " +
                    "VALUES ('srv-v60', 'mov-1', '1', 'movie', 'Dune', 1000, 1000, NULL, NULL, 2000)",
            )
        }
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        val library = ExposedLibraryRepository(handle)
        library.countItemsNeedingMetadataEnrichment("srv-v60").shouldBeRight() shouldBe 1L
        val items = library.findRecentlyAdded("srv-v60", limit = 10).shouldBeRight().associateBy { it.ratingKey }
        items.getValue("ep-unenriched").metadataSyncedAtMs shouldBe null
        items.getValue("ep-enriched").metadataSyncedAtMs shouldBe 2000L
        items.getValue("mov-1").metadataSyncedAtMs shouldBe 2000L
    } finally {
        handle.close()
    }
}
