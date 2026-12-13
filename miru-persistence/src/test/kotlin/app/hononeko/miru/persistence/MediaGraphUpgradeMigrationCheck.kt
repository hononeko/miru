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

/**
 * Migrates an empty database to `V62` (pre-`media_entity_guids`), seeds split duplicate
 * `media_entities` across 3 servers (Plex `tmdb://`, Jellyfin `tvdb://`/`imdb://`, Silo guidless)
 * plus genuinely distinct same-title same-year conflicting `tmdb://` movies and referencing
 * history/rollup rows, then upgrades through `V63`–`V64` and verifies deduplicated bundle storage,
 * secondary GUID indexing, and preserved conflicts on SQLite & PostgreSQL.
 */
@Suppress("LongMethod")
internal suspend fun assertMediaGraphReconciliationUpgradeFromV62(config: DatabaseConfig) {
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
            .target("62")
    if (target.isPostgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
        seedSplitV62MediaGraphData(conn, target.isPostgres)
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        val library = ExposedLibraryRepository(handle)
        val tvMembers = setOf("srv-p" to "tv", "srv-j" to "tv", "srv-s" to "tv")
        val tvCatalog =
            checkNotNull(
                library.summarizeBundledCatalog(listOf(Triple("b-tv", "show", tvMembers))).shouldBeRight()["b-tv"],
            )
        // 2 shows (Breaking Bad + The Office), 2 episodes (Pilot 6 GB + Diversity Day 4 GB) = 10 GB
        tvCatalog.itemCount shouldBe 2
        tvCatalog.leafCount shouldBe 2
        tvCatalog.totalSizeBytes shouldBe 10_000_000_000L

        val movMembers = setOf("srv-p" to "mov", "srv-j" to "mov")
        val movCatalog =
            checkNotNull(
                library.summarizeBundledCatalog(listOf(Triple("b-mov", "movie", movMembers))).shouldBeRight()["b-mov"],
            )
        // 3 movies: Interstellar merged (15 GB) + Crash #1 (5 GB) + Crash #2 (4 GB, conflicting tmdb IDs) = 24 GB
        movCatalog.itemCount shouldBe 3
        movCatalog.leafCount shouldBe 3
        movCatalog.totalSizeBytes shouldBe 24_000_000_000L

        handle.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                // Secondary GUIDs from media_items_cache.external_guids_json are indexed in media_entity_guids
                stmt.executeQuery(
                    "SELECT COUNT(DISTINCT entity_id) FROM media_entity_guids " +
                        "WHERE media_type = 'episode' " +
                        "AND provider_guid IN ('tmdb://62085', 'tvdb://349232', 'imdb://tt0959621')",
                ).use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 1
                }
                // History dim and rollup rows repointed cleanly to surviving entity IDs
                stmt.executeQuery(
                    "SELECT COUNT(*) FROM history_media_dim h JOIN media_entities e ON e.id = h.media_entity_id",
                ).use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 1
                }
                stmt.executeQuery(
                    "SELECT COUNT(*) FROM monthly_media_rollups r JOIN media_entities e ON e.id = r.media_entity_id",
                ).use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 1
                }
            }
        }
    } finally {
        handle.close()
    }
}

@Suppress("LongMethod")
private fun seedSplitV62MediaGraphData(
    conn: Connection,
    isPostgres: Boolean,
) {
    val boolTrue = if (isPostgres) "TRUE" else "1"
    conn.createStatement().use { stmt ->
        for ((id, slug, type) in listOf(
            Triple("srv-p", "v62-plex", "PLEX"),
            Triple("srv-j", "v62-jf", "JELLYFIN"),
            Triple("srv-s", "v62-silo", "SILO"),
        )) {
            stmt.executeUpdate(
                "INSERT INTO media_servers " +
                    "(id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                    "VALUES ('$id', '$slug', '$slug', '$type', 'mach-$slug', 'http://$slug.local', 1000, 1000)",
            )
            stmt.executeUpdate(
                "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                    "VALUES ('u-$id', '$id', 'ext-$id', 'alice', 1000, 1000)",
            )
            stmt.executeUpdate(
                "INSERT INTO library_sections (server_id, section_key, title, section_type, updated_at_ms) " +
                    "VALUES ('$id', 'tv', 'TV Shows', 'show', 1000)",
            )
            stmt.executeUpdate(
                "INSERT INTO library_sections (server_id, section_key, title, section_type, updated_at_ms) " +
                    "VALUES ('$id', 'mov', 'Movies', 'movie', 1000)",
            )
        }

        // Split show entities:
        //   Breaking Bad (id 1 tmdb, id 2 tvdb, id 3 guidless)
        //   The Office (id 4 "The Office (US)" tmdb://2316, id 5 "The Office" fallback)
        stmt.executeUpdate(
            "INSERT INTO media_entities " +
                "(id, media_type, provider_guid, canonical_key, title, norm_title, is_available, last_synced_at_ms) " +
                "VALUES " +
                "(1, 'show', 'tmdb://1396', 'guid:show:tmdb://1396', 'Breaking Bad', 'breaking bad', $boolTrue, 1000), " +
                "(2, 'show', 'tvdb://81189', 'guid:show:tvdb://81189', 'Breaking Bad', 'breaking bad', $boolTrue, 1000), " +
                "(3, 'show', NULL, 'fb:s\u001Fbreaking bad', 'Breaking Bad', 'breaking bad', $boolTrue, 1000), " +
                "(4, 'show', 'tmdb://2316', 'guid:show:tmdb://2316', 'The Office (US)', 'the office (us)', $boolTrue, 1000), " +
                "(5, 'show', NULL, 'fb:s\u001Fthe office', 'The Office', 'the office', $boolTrue, 1000)",
        )

        // Split episode entities:
        //   Pilot: id 10 (Plex tmdb://62085), id 11 (Jellyfin tvdb://349232), id 12 (Silo guidless)
        //   Diversity Day: id 13 (Plex under show 4), id 14 (Jellyfin under show 5)
        stmt.executeUpdate(
            "INSERT INTO media_entities " +
                "(id, media_type, provider_guid, canonical_key, title, norm_title, " +
                "parent_title, norm_parent_title, parent_entity_id, is_available, last_synced_at_ms) VALUES " +
                "(10, 'episode', 'tmdb://62085', 'guid:episode:tmdb://62085', 'Pilot', 'pilot', " +
                "'Breaking Bad', 'breaking bad', 1, $boolTrue, 1000), " +
                "(11, 'episode', 'tvdb://349232', 'guid:episode:tvdb://349232', 'Pilot', 'pilot', " +
                "'Breaking Bad', 'breaking bad', 2, $boolTrue, 1000), " +
                "(12, 'episode', NULL, 'fb:e\u001Fbreaking bad\u001Fpilot', 'Pilot', 'pilot', " +
                "'Breaking Bad', 'breaking bad', 3, $boolTrue, 1000), " +
                "(13, 'episode', 'tmdb://170335', 'guid:episode:tmdb://170335', 'Diversity Day', 'diversity day', " +
                "'The Office (US)', 'the office (us)', 4, $boolTrue, 1000), " +
                "(14, 'episode', 'tvdb://110414', 'guid:episode:tvdb://110414', 'Diversity Day', 'diversity day', " +
                "'The Office', 'the office', 5, $boolTrue, 1000)",
        )

        // Split movies: Interstellar (merge) + Crash 2004 (same-scheme conflict -> keep separate)
        stmt.executeUpdate(
            "INSERT INTO media_entities " +
                "(id, media_type, provider_guid, canonical_key, title, norm_title, year, is_available, last_synced_at_ms) " +
                "VALUES " +
                "(20, 'movie', 'tmdb://157336', 'guid:movie:tmdb://157336', 'Interstellar', 'interstellar', 2014, $boolTrue, 1000), " +
                "(21, 'movie', 'imdb://tt0816692', 'guid:movie:imdb://tt0816692', " +
                "'Interstellar', 'interstellar', 2014, $boolTrue, 1000), " +
                "(22, 'movie', 'tmdb://1640', 'guid:movie:tmdb://1640', 'Crash', 'crash', 2004, $boolTrue, 1000), " +
                "(23, 'movie', 'tmdb://884', 'guid:movie:tmdb://884', 'Crash', 'crash', 2004, $boolTrue, 1000)",
        )

        stmt.executeUpdate(
            """
            INSERT INTO media_items_cache
                (server_id, rating_key, section_key, media_type, title, parent_title, grandparent_title,
                 year, file_size_bytes, added_at_ms, updated_at_ms, provider_guid, external_guids_json,
                 grandparent_provider_guid) VALUES
                ('srv-p', 'p-ep-1', 'tv', 'episode', 'Pilot', 'Season 1', 'Breaking Bad', NULL, 6000000000,
                 1000, 1000, 'tmdb://62085', '["tmdb://62085","tvdb://349232","imdb://tt0959621"]', 'tmdb://1396'),
                ('srv-j', 'j-ep-1', 'tv', 'episode', 'Pilot', 'Season 1', 'Breaking Bad', NULL, 6000000000,
                 1000, 1000, 'tvdb://349232', '["tvdb://349232","imdb://tt0959621"]', 'tvdb://81189'),
                ('srv-s', 's-ep-1', 'tv', 'episode', 'Pilot', 'Season 1', 'Breaking Bad', NULL, 6000000000,
                 1000, 1000, NULL, NULL, NULL),
                ('srv-p', 'p-ep-2', 'tv', 'episode', 'Diversity Day', 'Season 1', 'The Office (US)', NULL, 4000000000,
                 1000, 1000, 'tmdb://170335', '["tmdb://170335"]', 'tmdb://2316'),
                ('srv-j', 'j-ep-2', 'tv', 'episode', 'Diversity Day', 'Season 1', 'The Office', NULL, 4000000000,
                 1000, 1000, 'tvdb://110414', '["tvdb://110414"]', 'tmdb://2316'),
                ('srv-p', 'p-mov-1', 'mov', 'movie', 'Interstellar', NULL, NULL, 2014, 15000000000,
                 1000, 1000, 'tmdb://157336', '["tmdb://157336"]', NULL),
                ('srv-j', 'j-mov-1', 'mov', 'movie', 'Interstellar', NULL, NULL, 2014, 15000000000,
                 1000, 1000, 'imdb://tt0816692', '["imdb://tt0816692"]', NULL),
                ('srv-p', 'p-crash', 'mov', 'movie', 'Crash', NULL, NULL, 2004, 5000000000,
                 1000, 1000, 'tmdb://1640', '["tmdb://1640"]', NULL),
                ('srv-j', 'j-crash', 'mov', 'movie', 'Crash', NULL, NULL, 2004, 4000000000,
                 1000, 1000, 'tmdb://884', '["tmdb://884"]', NULL)
            """.trimIndent(),
        )

        stmt.executeUpdate(
            "INSERT INTO media_entity_keys " +
                "(server_id, rating_key, entity_id, media_type, is_live, last_seen_at_ms) VALUES " +
                "('srv-p', 'p-ep-1', 10, 'episode', $boolTrue, 1000), " +
                "('srv-j', 'j-ep-1', 11, 'episode', $boolTrue, 1000), " +
                "('srv-s', 's-ep-1', 12, 'episode', $boolTrue, 1000), " +
                "('srv-p', 'p-ep-2', 13, 'episode', $boolTrue, 1000), " +
                "('srv-j', 'j-ep-2', 14, 'episode', $boolTrue, 1000), " +
                "('srv-p', 'p-mov-1', 20, 'movie', $boolTrue, 1000), " +
                "('srv-j', 'j-mov-1', 21, 'movie', $boolTrue, 1000), " +
                "('srv-p', 'p-crash', 22, 'movie', $boolTrue, 1000), " +
                "('srv-j', 'j-crash', 23, 'movie', $boolTrue, 1000)",
        )

        // Seed history_media_dim & monthly_media_rollups pointing at duplicate entity 21 to verify repointing
        stmt.executeUpdate(
            "INSERT INTO history_media_dim " +
                "(id, server_id, fingerprint, rating_key, media_type, title, year, duration_ms, media_entity_id) " +
                "VALUES (1, 'srv-j', 'fp-v62-interstellar', 'j-mov-1', 'movie', 'Interstellar', 2014, 9000000, 21)",
        )
        stmt.executeUpdate(
            "INSERT INTO monthly_media_rollups " +
                "(utc_month, server_id, user_id, media_type, media_key, " +
                "play_count, watch_duration_sec, media_entity_id) " +
                "VALUES (202612, 'srv-j', 'u-srv-j', 'movie', 'interstellar|2014', 1, 3600, 21)",
        )

        if (isPostgres) {
            stmt.execute("SELECT setval(pg_get_serial_sequence('media_entities', 'id'), 100)")
            stmt.execute("SELECT setval(pg_get_serial_sequence('history_media_dim', 'id'), 10)")
        }
    }
}
