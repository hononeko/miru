package app.hononeko.miru.persistence

import app.hononeko.miru.persistence.repository.HistoryDeviceDimKey
import app.hononeko.miru.persistence.repository.HistoryMediaDimKey
import app.hononeko.miru.persistence.repository.HistoryStreamProfileDimKey
import org.flywaydb.core.api.MigrationVersion
import org.flywaydb.core.api.migration.Context
import org.flywaydb.core.api.migration.JavaMigration
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

private const val V50_BATCH_SIZE = 5_000
private const val V50_LOOKUP_CHUNK_SIZE = 500
private const val V50_MAX_MEDIA_CACHE_ENTRIES = 50_000

/**
 * Flyway `V50` Java migration: deterministically backfills `history_device_dim`,
 * `history_stream_profile_dim`, and `history_media_dim` and links all three FK columns on
 * `playback_history` in a single batched pass before `V51` drops the 35 legacy denormalized columns.
 *
 * Works identically on SQLite and PostgreSQL and exits in O(1) on fresh or already-backfilled DBs.
 */
class BackfillHistoryDimensionsMigration : JavaMigration {
    private val logger = LoggerFactory.getLogger(BackfillHistoryDimensionsMigration::class.java)

    override fun getVersion(): MigrationVersion = MigrationVersion.fromVersion("50")

    override fun getDescription(): String = "backfill history dimensions"

    override fun getChecksum(): Int? = null

    override fun canExecuteInTransaction(): Boolean = true

    override fun migrate(context: Context) {
        val conn = context.connection
        if (!hasMissingDimensions(conn)) return

        val isPostgres = conn.metaData.databaseProductName.contains("postgresql", ignoreCase = true)
        val deviceCache = HashMap<String, Int>()
        val profileCache = HashMap<String, Int>()
        val mediaCache = HashMap<String, Long>()
        var lastId: String? = null
        var totalBackfilled = 0

        while (true) {
            val batch = loadBatch(conn, lastId)
            if (batch.isEmpty()) break

            resolveBatchDevices(conn, isPostgres, batch, deviceCache)
            resolveBatchProfiles(conn, isPostgres, batch, profileCache)
            resolveBatchMedia(conn, isPostgres, batch, mediaCache)
            applyBatchUpdates(conn, batch, deviceCache, profileCache, mediaCache)

            totalBackfilled += batch.size
            lastId = batch.last().id
            if (mediaCache.size > V50_MAX_MEDIA_CACHE_ENTRIES) {
                mediaCache.clear()
            }
            if (batch.size < V50_BATCH_SIZE) break
        }

        logger.info(
            "V50 backfilled playback_history dimension FKs for {} plays (dialect={})",
            totalBackfilled,
            if (isPostgres) "POSTGRES" else "SQLITE",
        )
    }

    private fun hasMissingDimensions(conn: Connection): Boolean =
        conn
            .prepareStatement(
                "SELECT 1 FROM playback_history " +
                    "WHERE device_dim_id IS NULL OR stream_profile_dim_id IS NULL OR media_dim_id IS NULL LIMIT 1",
            ).use { stmt ->
                stmt.executeQuery().use { rs -> rs.next() }
            }

    private fun loadBatch(
        conn: Connection,
        lastId: String?,
    ): List<PendingBackfillRow> {
        val idFilter = if (lastId != null) "id > ? AND " else ""
        val sql =
            """
            SELECT id, server_id, rating_key,
                   device_dim_id, stream_profile_dim_id, media_dim_id,
                   player_name, player_product, player_platform, player_machine_id,
                   media_type, stream_decision, video_decision, audio_decision, hw_transcode,
                   video_codec, audio_codec, video_resolution,
                   transcode_video_codec, transcode_audio_codec, transcode_video_resolution,
                   container, transcode_container, subtitle_decision, subtitle_codec,
                   audio_channels, transcode_audio_channels, hdr_tone_mapped,
                   server_transcode_reasons, primary_transcode_cause, transcode_causes,
                   title, parent_title, grandparent_title, parent_index, media_index,
                   year, thumb_path, library_section_key, duration_ms
            FROM playback_history
            WHERE $idFilter(device_dim_id IS NULL OR stream_profile_dim_id IS NULL OR media_dim_id IS NULL)
            ORDER BY id ASC
            LIMIT $V50_BATCH_SIZE
            """.trimIndent()
        val rows = ArrayList<PendingBackfillRow>(minOf(V50_BATCH_SIZE, 256))
        conn.prepareStatement(sql).use { stmt ->
            if (lastId != null) {
                stmt.setString(1, lastId)
            }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    rows += readPendingRow(rs)
                }
            }
        }
        return rows
    }

    private fun readPendingRow(rs: ResultSet): PendingBackfillRow {
        val deviceDimId = rs.nullableInt("device_dim_id")
        val profileDimId = rs.nullableInt("stream_profile_dim_id")
        val mediaDimId = rs.nullableLong("media_dim_id")
        val mediaType = rs.getString("media_type")
        return PendingBackfillRow(
            id = rs.getString("id"),
            existingDeviceId = deviceDimId,
            existingProfileId = profileDimId,
            existingMediaId = mediaDimId,
            deviceKey =
                if (deviceDimId == null) {
                    HistoryDeviceDimKey(
                        playerName = rs.getString("player_name"),
                        playerProduct = rs.getString("player_product"),
                        playerPlatform = rs.getString("player_platform"),
                        playerMachineId = rs.getString("player_machine_id"),
                    )
                } else {
                    null
                },
            profileKey =
                if (profileDimId == null) {
                    HistoryStreamProfileDimKey(
                        mediaType = mediaType,
                        streamDecision = rs.getString("stream_decision"),
                        videoDecision = rs.getString("video_decision"),
                        audioDecision = rs.getString("audio_decision"),
                        hwTranscode = rs.getBoolean("hw_transcode"),
                        videoCodec = rs.getString("video_codec"),
                        audioCodec = rs.getString("audio_codec"),
                        videoResolution = rs.getString("video_resolution"),
                        transcodeVideoCodec = rs.getString("transcode_video_codec"),
                        transcodeAudioCodec = rs.getString("transcode_audio_codec"),
                        transcodeVideoResolution = rs.getString("transcode_video_resolution"),
                        container = rs.getString("container"),
                        transcodeContainer = rs.getString("transcode_container"),
                        subtitleDecision = rs.getString("subtitle_decision"),
                        subtitleCodec = rs.getString("subtitle_codec"),
                        audioChannels = rs.nullableInt("audio_channels"),
                        transcodeAudioChannels = rs.nullableInt("transcode_audio_channels"),
                        hdrToneMapped = rs.getBoolean("hdr_tone_mapped"),
                        serverTranscodeReasons = rs.getString("server_transcode_reasons"),
                        primaryTranscodeCause = rs.getString("primary_transcode_cause"),
                        transcodeCauses = rs.getString("transcode_causes"),
                    )
                } else {
                    null
                },
            mediaKey =
                if (mediaDimId == null) {
                    HistoryMediaDimKey(
                        serverId = rs.getString("server_id"),
                        ratingKey = rs.getString("rating_key"),
                        mediaType = mediaType,
                        title = rs.getString("title"),
                        parentTitle = rs.getString("parent_title"),
                        grandparentTitle = rs.getString("grandparent_title"),
                        parentIndex = rs.nullableInt("parent_index"),
                        mediaIndex = rs.nullableInt("media_index"),
                        year = rs.nullableInt("year"),
                        thumbPath = rs.getString("thumb_path"),
                        librarySectionKey = rs.getString("library_section_key"),
                        durationMs = rs.getLong("duration_ms"),
                    )
                } else {
                    null
                },
        )
    }

    private fun resolveBatchDevices(
        conn: Connection,
        isPostgres: Boolean,
        batch: List<PendingBackfillRow>,
        cache: MutableMap<String, Int>,
    ) {
        val missing = LinkedHashMap<String, HistoryDeviceDimKey>()
        for (row in batch) {
            val key = row.deviceKey ?: continue
            if (key.fingerprint !in cache) {
                missing.putIfAbsent(key.fingerprint, key)
            }
        }
        if (missing.isEmpty()) return

        val sql =
            if (isPostgres) {
                "INSERT INTO history_device_dim " +
                    "(fingerprint, player_name, player_product, player_platform, normalized_platform, player_machine_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (fingerprint) DO NOTHING"
            } else {
                "INSERT OR IGNORE INTO history_device_dim " +
                    "(fingerprint, player_name, player_product, player_platform, normalized_platform, player_machine_id) " +
                    "VALUES (?, ?, ?, ?, ?, ?)"
            }
        conn.prepareStatement(sql).use { stmt ->
            for ((fp, key) in missing) {
                stmt.setString(1, fp)
                stmt.setNullableString(2, key.playerName)
                stmt.setNullableString(3, key.playerProduct)
                stmt.setNullableString(4, key.playerPlatform)
                stmt.setString(5, key.normalizedPlatform)
                stmt.setNullableString(6, key.playerMachineId)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
        fetchIntIdsByFingerprint(conn, IntDimensionTable.DEVICE, missing.keys, cache)
    }

    private fun resolveBatchProfiles(
        conn: Connection,
        isPostgres: Boolean,
        batch: List<PendingBackfillRow>,
        cache: MutableMap<String, Int>,
    ) {
        val missing = LinkedHashMap<String, HistoryStreamProfileDimKey>()
        for (row in batch) {
            val key = row.profileKey ?: continue
            if (key.fingerprint !in cache) {
                missing.putIfAbsent(key.fingerprint, key)
            }
        }
        if (missing.isEmpty()) return

        val cols =
            "(fingerprint, media_type, stream_decision, video_decision, audio_decision, hw_transcode, " +
                "video_codec, audio_codec, video_resolution, transcode_video_codec, transcode_audio_codec, " +
                "transcode_video_resolution, container, transcode_container, subtitle_decision, subtitle_codec, " +
                "audio_channels, transcode_audio_channels, hdr_tone_mapped, server_transcode_reasons, " +
                "primary_transcode_cause, transcode_causes)"
        val placeholders = List(PROFILE_PARAM_COUNT) { "?" }.joinToString(", ")
        val sql =
            if (isPostgres) {
                "INSERT INTO history_stream_profile_dim $cols VALUES ($placeholders) ON CONFLICT (fingerprint) DO NOTHING"
            } else {
                "INSERT OR IGNORE INTO history_stream_profile_dim $cols VALUES ($placeholders)"
            }
        conn.prepareStatement(sql).use { stmt ->
            for ((fp, key) in missing) {
                bindProfileParams(stmt, fp, key, isPostgres)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
        fetchIntIdsByFingerprint(conn, IntDimensionTable.STREAM_PROFILE, missing.keys, cache)
    }

    private fun bindProfileParams(
        stmt: PreparedStatement,
        fingerprint: String,
        key: HistoryStreamProfileDimKey,
        isPostgres: Boolean,
    ) {
        var i = 1
        stmt.setString(i++, fingerprint)
        stmt.setString(i++, key.mediaType)
        stmt.setString(i++, key.streamDecision)
        stmt.setNullableString(i++, key.videoDecision)
        stmt.setNullableString(i++, key.audioDecision)
        stmt.setDialectBoolean(i++, key.hwTranscode, isPostgres)
        stmt.setNullableString(i++, key.videoCodec)
        stmt.setNullableString(i++, key.audioCodec)
        stmt.setNullableString(i++, key.videoResolution)
        stmt.setNullableString(i++, key.transcodeVideoCodec)
        stmt.setNullableString(i++, key.transcodeAudioCodec)
        stmt.setNullableString(i++, key.transcodeVideoResolution)
        stmt.setNullableString(i++, key.container)
        stmt.setNullableString(i++, key.transcodeContainer)
        stmt.setNullableString(i++, key.subtitleDecision)
        stmt.setNullableString(i++, key.subtitleCodec)
        stmt.setNullableInt(i++, key.audioChannels)
        stmt.setNullableInt(i++, key.transcodeAudioChannels)
        stmt.setDialectBoolean(i++, key.hdrToneMapped, isPostgres)
        stmt.setNullableString(i++, key.serverTranscodeReasons)
        stmt.setNullableString(i++, key.primaryTranscodeCause)
        stmt.setNullableString(i, key.transcodeCauses)
    }

    private fun resolveBatchMedia(
        conn: Connection,
        isPostgres: Boolean,
        batch: List<PendingBackfillRow>,
        cache: MutableMap<String, Long>,
    ) {
        val missing = LinkedHashMap<String, HistoryMediaDimKey>()
        for (row in batch) {
            val key = row.mediaKey ?: continue
            if (key.fingerprint !in cache) {
                missing.putIfAbsent(key.fingerprint, key)
            }
        }
        if (missing.isEmpty()) return

        val cols =
            "(server_id, fingerprint, rating_key, media_type, title, parent_title, grandparent_title, " +
                "parent_index, media_index, year, thumb_path, library_section_key, duration_ms)"
        val placeholders = List(MEDIA_PARAM_COUNT) { "?" }.joinToString(", ")
        val sql =
            if (isPostgres) {
                "INSERT INTO history_media_dim $cols VALUES ($placeholders) ON CONFLICT (fingerprint) DO NOTHING"
            } else {
                "INSERT OR IGNORE INTO history_media_dim $cols VALUES ($placeholders)"
            }
        conn.prepareStatement(sql).use { stmt ->
            for ((fp, key) in missing) {
                bindMediaParams(stmt, fp, key)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
        fetchMediaDimIdsByFingerprint(conn, missing.keys, cache)
    }

    private fun bindMediaParams(
        stmt: PreparedStatement,
        fingerprint: String,
        key: HistoryMediaDimKey,
    ) {
        var i = 1
        stmt.setString(i++, key.serverId)
        stmt.setString(i++, fingerprint)
        stmt.setString(i++, key.ratingKey)
        stmt.setString(i++, key.mediaType)
        stmt.setString(i++, key.title)
        stmt.setNullableString(i++, key.parentTitle)
        stmt.setNullableString(i++, key.grandparentTitle)
        stmt.setNullableInt(i++, key.parentIndex)
        stmt.setNullableInt(i++, key.mediaIndex)
        stmt.setNullableInt(i++, key.year)
        stmt.setNullableString(i++, key.thumbPath)
        stmt.setNullableString(i++, key.librarySectionKey)
        stmt.setLong(i, key.durationMs)
    }

    private fun applyBatchUpdates(
        conn: Connection,
        batch: List<PendingBackfillRow>,
        deviceCache: Map<String, Int>,
        profileCache: Map<String, Int>,
        mediaCache: Map<String, Long>,
    ) {
        val sql =
            "UPDATE playback_history " +
                "SET device_dim_id = ?, stream_profile_dim_id = ?, media_dim_id = ? " +
                "WHERE id = ?"
        conn.prepareStatement(sql).use { stmt ->
            for (row in batch) {
                val deviceId =
                    row.existingDeviceId
                        ?: deviceCache.getValue(requireNotNull(row.deviceKey) { "Missing deviceKey for ${row.id}" }.fingerprint)
                val profileId =
                    row.existingProfileId
                        ?: profileCache.getValue(requireNotNull(row.profileKey) { "Missing profileKey for ${row.id}" }.fingerprint)
                val mediaId =
                    row.existingMediaId
                        ?: mediaCache.getValue(requireNotNull(row.mediaKey) { "Missing mediaKey for ${row.id}" }.fingerprint)
                stmt.setInt(1, deviceId)
                stmt.setInt(2, profileId)
                stmt.setLong(3, mediaId)
                stmt.setString(4, row.id)
                stmt.addBatch()
            }
            stmt.executeBatch()
        }
    }

    private enum class IntDimensionTable(
        val tableName: String,
    ) {
        DEVICE("history_device_dim"),
        STREAM_PROFILE("history_stream_profile_dim"),
    }

    private fun fetchIntIdsByFingerprint(
        conn: Connection,
        table: IntDimensionTable,
        fingerprints: Collection<String>,
        target: MutableMap<String, Int>,
    ) {
        for (chunk in fingerprints.chunked(V50_LOOKUP_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            conn.prepareStatement("SELECT fingerprint, id FROM ${table.tableName} WHERE fingerprint IN ($placeholders)").use { stmt ->
                chunk.forEachIndexed { idx, fp -> stmt.setString(idx + 1, fp) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        target[rs.getString(1)] = rs.getInt(2)
                    }
                }
            }
        }
    }

    private fun fetchMediaDimIdsByFingerprint(
        conn: Connection,
        fingerprints: Collection<String>,
        target: MutableMap<String, Long>,
    ) {
        for (chunk in fingerprints.chunked(V50_LOOKUP_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            conn.prepareStatement("SELECT fingerprint, id FROM history_media_dim WHERE fingerprint IN ($placeholders)").use { stmt ->
                chunk.forEachIndexed { idx, fp -> stmt.setString(idx + 1, fp) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        target[rs.getString(1)] = rs.getLong(2)
                    }
                }
            }
        }
    }

    private data class PendingBackfillRow(
        val id: String,
        val existingDeviceId: Int?,
        val existingProfileId: Int?,
        val existingMediaId: Long?,
        val deviceKey: HistoryDeviceDimKey?,
        val profileKey: HistoryStreamProfileDimKey?,
        val mediaKey: HistoryMediaDimKey?,
    )

    companion object {
        private const val PROFILE_PARAM_COUNT = 22
        private const val MEDIA_PARAM_COUNT = 13
    }
}

private fun ResultSet.nullableInt(column: String): Int? = (getObject(column) as? Number)?.toInt()

private fun ResultSet.nullableLong(column: String): Long? = (getObject(column) as? Number)?.toLong()

private fun PreparedStatement.setNullableString(
    index: Int,
    value: String?,
) {
    if (value == null) setNull(index, Types.VARCHAR) else setString(index, value)
}

private fun PreparedStatement.setNullableInt(
    index: Int,
    value: Int?,
) {
    if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)
}

private fun PreparedStatement.setDialectBoolean(
    index: Int,
    value: Boolean,
    isPostgres: Boolean,
) {
    if (isPostgres) setBoolean(index, value) else setInt(index, if (value) 1 else 0)
}
