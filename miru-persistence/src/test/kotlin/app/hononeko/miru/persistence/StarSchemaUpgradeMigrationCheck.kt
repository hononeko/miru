package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import java.sql.Connection
import java.sql.DriverManager

private data class StarSchemaUpgradeTarget(
    val url: String,
    val user: String?,
    val password: String?,
    val migrationLocation: String,
    val isPostgres: Boolean,
)

/**
 * Migrates an empty database to `V44` (pre-Star-Schema `2.0.0` schema), seeds rich legacy rows into
 * `playback_history` (non-ASCII titles, missing `normalized_platform`, HDR transcode telemetry,
 * NULL thumbnails, and shared device/profile/media tuples), then runs `DatabaseFactory.createAndMigrate`
 * through `V50` (and `V51`) and verifies zero data loss and exact deduplication on both SQLite and PostgreSQL.
 */
internal suspend fun assertStarSchemaUpgradeFromV44(config: DatabaseConfig) {
    val target =
        when (config) {
            is DatabaseConfig.Sqlite ->
                StarSchemaUpgradeTarget(
                    url = "jdbc:sqlite:${config.path}",
                    user = null,
                    password = null,
                    migrationLocation = "classpath:db/migration/sqlite",
                    isPostgres = false,
                )

            is DatabaseConfig.Postgres ->
                StarSchemaUpgradeTarget(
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
            .target("44")
    if (target.isPostgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
        seedPreStarSchemaV44History(conn, target.isPostgres)
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        handle.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM playback_history WHERE device_dim_id IS NULL").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 0
                }
                stmt.executeQuery("SELECT COUNT(*) FROM playback_history WHERE stream_profile_dim_id IS NULL").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 0
                }
                stmt.executeQuery("SELECT COUNT(*) FROM playback_history WHERE media_dim_id IS NULL").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 0
                }
                stmt.executeQuery("SELECT COUNT(*) FROM history_device_dim").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 2
                }
                stmt.executeQuery("SELECT COUNT(*) FROM history_stream_profile_dim").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 2
                }
                stmt.executeQuery("SELECT COUNT(*) FROM history_stream_profile_causes").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 2
                }
                stmt.executeQuery("SELECT COUNT(*) FROM history_media_dim").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 3
                }
            }
        }

        val repo = ExposedPlaybackHistoryRepository(handle)
        repo.reconcileStatsRollupsIfNeeded().shouldBeRight()

        val moviePlay = repo.findById("legacy-mov-1").shouldBeRight()!!
        moviePlay.media.title shouldBe "Am\u00e9lie"
        moviePlay.media.year shouldBe 2001
        moviePlay.media.thumbPath shouldBe "/thumb/amelie"
        moviePlay.media.librarySectionKey shouldBe "1"
        moviePlay.media.durationMs shouldBe 7_200_000L
        moviePlay.player.playerName shouldBe "Living Room Apple TV"
        moviePlay.player.playerPlatform shouldBe "tvOS"
        moviePlay.player.playerProduct shouldBe "Plex for Apple TV"
        moviePlay.player.playerMachineId shouldBe "mach-atv"
        moviePlay.streamTech.streamDecision shouldBe "transcode"
        moviePlay.streamTech.hwTranscode shouldBe true
        moviePlay.streamTech.hdrToneMapped shouldBe true
        moviePlay.streamTech.audioChannels shouldBe 6
        moviePlay.streamTech.transcodeAudioChannels shouldBe 2
        moviePlay.primaryTranscodeCause shouldBe "video_codec"
        moviePlay.transcodeCauses shouldBe "video_codec,hdr_tonemap"

        val epPlay = repo.findById("legacy-ep-1").shouldBeRight()!!
        epPlay.media.grandparentTitle shouldBe "It\u2019s Always Sunny"
        epPlay.media.parentIndex shouldBe 1
        epPlay.media.mediaIndex shouldBe 2
        epPlay.media.thumbPath shouldBe "/thumb/sunny"
        epPlay.player.playerProduct shouldBe "Plex Web"

        // Platform filter exercises normalized_platform backfilled by V50 from NULL legacy column
        val tvOsPlays = repo.query(HistoryFilter(platform = "tvOS")).shouldBeRight()
        tvOsPlays.items shouldHaveSize 2
        val chromePlays = repo.query(HistoryFilter(platform = "Chrome")).shouldBeRight()
        chromePlays.items shouldHaveSize 2

        // Top media + thumb fallback across non-ASCII show and movie
        val topMedia = repo.aggregateTopMediaStats(serverId = "srv-legacy", limit = 10).shouldBeRight()
        topMedia.topMovies.first().title shouldBe "Am\u00e9lie"
        topMedia.topMovies.first().thumbPath shouldBe "/thumb/amelie"
        topMedia.topShows.first().title shouldBe "It\u2019s Always Sunny"
        topMedia.topShows.first().thumbPath shouldBe "/thumb/sunny"
    } finally {
        handle.close()
    }
}

private fun seedPreStarSchemaV44History(
    conn: Connection,
    isPostgres: Boolean,
) {
    val boolTrue = if (isPostgres) "TRUE" else "1"
    val boolFalse = if (isPostgres) "FALSE" else "0"
    conn.createStatement().use { stmt ->
        stmt.executeUpdate(
            "INSERT INTO media_servers (id, slug, server_type, name, machine_id, base_url, created_at_ms, updated_at_ms) " +
                "VALUES ('srv-legacy', 'legacy-plex', 'plex', 'Legacy Plex', 'mach-legacy', 'http://plex:32400', 1000, 1000)",
        )
        stmt.executeUpdate(
            "INSERT INTO users (id, server_id, external_user_id, username, display_name, created_at_ms, updated_at_ms) " +
                "VALUES ('u-legacy', 'srv-legacy', '1', 'alice', 'Alice', 1000, 1000)",
        )
        stmt.executeUpdate(
            """
            INSERT INTO playback_history (
                id, server_id, user_id, rating_key, media_type, title, parent_title, grandparent_title,
                parent_index, media_index, year, thumb_path, library_section_key, duration_ms,
                view_offset_ms, watched_duration_sec, paused_duration_sec, completion_percent, is_watched,
                stream_decision, video_decision, audio_decision, hw_transcode,
                video_codec, audio_codec, video_resolution, bandwidth_kbps,
                transcode_video_codec, transcode_audio_codec, container, transcode_container,
                subtitle_decision, subtitle_codec, transcode_video_resolution,
                audio_channels, transcode_audio_channels, hdr_tone_mapped, server_transcode_reasons,
                primary_transcode_cause, transcode_causes,
                player_name, player_platform, normalized_platform, player_product, player_machine_id,
                ip_address, location, started_at_ms, stopped_at_ms
            ) VALUES
            (
                'legacy-mov-1', 'srv-legacy', 'u-legacy', 'rk-mov-1', 'movie', 'Amélie', NULL, NULL,
                NULL, NULL, 2001, '/thumb/amelie', '1', 7200000,
                7000000, 7000, 10, 97.2, $boolTrue,
                'transcode', 'transcode', 'copy', $boolTrue,
                'hevc', 'eac3', '4k', 18000,
                'h264', 'aac', 'mkv', 'mp4',
                'burn', 'pgs', '1080p',
                6, 2, $boolTrue, 'video',
                'video_codec', 'video_codec,hdr_tonemap',
                'Living Room Apple TV', 'tvOS', NULL, 'Plex for Apple TV', 'mach-atv',
                '10.0.0.5', 'lan', 1750000000000, 1750007000000
            ),
            (
                'legacy-mov-2', 'srv-legacy', 'u-legacy', 'rk-mov-1', 'movie', 'Amélie', NULL, NULL,
                NULL, NULL, 2001, NULL, '1', 7200000,
                7100000, 7100, 0, 98.6, $boolTrue,
                'transcode', 'transcode', 'copy', $boolTrue,
                'hevc', 'eac3', '4k', 18000,
                'h264', 'aac', 'mkv', 'mp4',
                'burn', 'pgs', '1080p',
                6, 2, $boolTrue, 'video',
                'video_codec', 'video_codec,hdr_tonemap',
                'Living Room Apple TV', 'tvOS', NULL, 'Plex for Apple TV', 'mach-atv',
                '10.0.0.5', 'lan', 1750100000000, 1750107100000
            ),
            (
                'legacy-ep-1', 'srv-legacy', 'u-legacy', 'rk-ep-1', 'episode', 'Charlie Wants an Abortion',
                'Season 1', 'It’s Always Sunny',
                1, 2, 2005, '/thumb/sunny', '2', 1800000,
                1750000, 1750, 0, 97.2, $boolTrue,
                'direct_play', 'direct_play', 'direct_play', $boolFalse,
                'h264', 'aac', '1080p', 6000,
                NULL, NULL, 'mkv', NULL,
                NULL, NULL, NULL,
                2, NULL, $boolFalse, NULL,
                NULL, NULL,
                'Chrome', 'Chrome', NULL, 'Plex Web', 'mach-web',
                '10.0.0.8', 'lan', 1750200000000, 1750201750000
            ),
            (
                'legacy-ep-2', 'srv-legacy', 'u-legacy', 'rk-ep-1', 'episode', 'Charlie Wants an Abortion',
                'Season 1', 'It’s Always Sunny',
                1, 2, 2005, '/thumb/sunny', '2', 1800000,
                1750000, 1750, 0, 97.2, $boolTrue,
                'direct_play', 'direct_play', 'direct_play', $boolFalse,
                'h264', 'aac', '1080p', 6000,
                NULL, NULL, 'mkv', NULL,
                NULL, NULL, NULL,
                2, NULL, $boolFalse, NULL,
                NULL, NULL,
                'Chrome', 'Chrome', NULL, 'Plex Web', 'mach-web',
                '10.0.0.8', 'lan', 1750300000000, 1750301750000
            )
            """.trimIndent(),
        )
    }
}
