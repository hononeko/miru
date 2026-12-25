package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ReconcileCandidateRecord
import app.hononeko.miru.persistence.model.SemanticDedupPlayRecord
import app.hononeko.miru.persistence.model.SparseUpgradeCandidateRecord
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.Connection
import java.sql.ResultSet

private const val IMPORT_QUERY_KEY_CHUNK_SIZE = 500
private const val IMPORT_STREAM_FETCH_SIZE = 500
private const val RECONCILE_STREAM_FETCH_SIZE = 5_000
private val DEFAULT_DIRECT_PLAY_VALUES = setOf("direct_play", "directplay")

/**
 * Exposed implementation of [ImportHistoryQueryRepository] backed strictly by [readDatabase]
 * (`exposedReadQuery`, SQLite read pool / PostgreSQL read pool).
 */
class ExposedImportHistoryQueryRepository(
    private val readDatabase: Database,
) : ImportHistoryQueryRepository {
    constructor(handle: DatabaseHandle) : this(readDatabase = handle.readDatabase)

    override suspend fun listSemanticDedupPlays(
        userIds: Set<String>,
        minStoppedAtMs: Long?,
    ): Either<MiruError.PersistenceError, List<SemanticDedupPlayRecord>> {
        if (userIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_semantic_dedup_plays") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val results = ArrayList<SemanticDedupPlayRecord>()
            val sortedUsers = userIds.sorted()
            for (chunk in sortedUsers.chunked(IMPORT_QUERY_KEY_CHUNK_SIZE)) {
                val query =
                    buildSql(dialect) {
                        append(
                            """
                            SELECT ph.user_id,
                                   m.media_entity_id,
                                   m.media_type,
                                   m.title,
                                   m.parent_index,
                                   m.media_index,
                                   ph.started_at_ms,
                                   ph.stopped_at_ms
                            FROM playback_history ph
                            JOIN history_media_dim m ON m.id = ph.media_dim_id
                            WHERE 
                            """.trimIndent(),
                        )
                        inStrings("ph.user_id", chunk)
                        append(" AND m.media_entity_id IS NOT NULL")
                        if (minStoppedAtMs != null) {
                            append(" AND ph.stopped_at_ms >= ")
                            param(minStoppedAtMs)
                        }
                    }
                query.forEachRow(jdbc, dialect, fetchSize = IMPORT_STREAM_FETCH_SIZE) { rs ->
                    results +=
                        SemanticDedupPlayRecord(
                            userId = rs.getString(1),
                            mediaEntityId = rs.getLong(2),
                            mediaType = rs.getString(3),
                            title = rs.getString(4),
                            parentIndex = rs.getNullableInt(5),
                            mediaIndex = rs.getNullableInt(6),
                            startedAtMs = rs.getLong(7),
                            stoppedAtMs = rs.getLong(8),
                        )
                }
            }
            results
        }
    }

    override suspend fun resolveExistingMediaEntityIds(
        inputs: List<CanonicalMediaEntityLookupInput>,
    ): Either<MiruError.PersistenceError, Map<Int, Long>> {
        if (inputs.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("playback_history_resolve_existing_media_entity_ids") {
            val jdbc = connection.connection as Connection
            MediaGraphQueries.resolveExistingHistoryMediaEntityIds(jdbc, inputs)
        }
    }

    override suspend fun countSparseNativePlaysByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, Long> {
        val trimmedServerId = serverId.trim()
        if (trimmedServerId.isEmpty()) return Either.Right(0L)
        return readDatabase.exposedReadQuery("playback_history_count_sparse_native_plays") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val predicate = sparseNativeKeySqlPredicate(dialect)
            buildSql(dialect) {
                append("SELECT COUNT(*) FROM playback_history ph WHERE ph.server_id = ")
                param(trimmedServerId)
                append(" AND ($predicate)")
            }.query(jdbc, dialect) { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    override suspend fun listSparseNativeUpgradeCandidates(
        serverId: String,
        minStoppedAtMs: Long?,
    ): Either<MiruError.PersistenceError, List<SparseUpgradeCandidateRecord>> {
        val trimmedServerId = serverId.trim()
        if (trimmedServerId.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_sparse_native_upgrade_candidates") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val predicate = sparseNativeKeySqlPredicate(dialect)
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT ph.id,
                               ph.server_id,
                               ph.user_id,
                               ph.external_import_key,
                               m.media_entity_id,
                               m.media_type,
                               m.title,
                               m.parent_index,
                               m.media_index,
                               ph.started_at_ms,
                               ph.stopped_at_ms
                        FROM playback_history ph
                        JOIN history_media_dim m ON m.id = ph.media_dim_id
                        WHERE ph.server_id = 
                        """.trimIndent(),
                    )
                    param(trimmedServerId)
                    append(" AND ($predicate) AND m.media_entity_id IS NOT NULL")
                    if (minStoppedAtMs != null) {
                        append(" AND ph.stopped_at_ms >= ")
                        param(minStoppedAtMs)
                    }
                    append(" ORDER BY ph.stopped_at_ms DESC, ph.id ASC")
                }
            val results = ArrayList<SparseUpgradeCandidateRecord>()
            query.forEachRow(jdbc, dialect, fetchSize = IMPORT_STREAM_FETCH_SIZE) { rs ->
                results +=
                    SparseUpgradeCandidateRecord(
                        id = rs.getString(1),
                        serverId = rs.getString(2),
                        userId = rs.getString(3),
                        externalImportKey = rs.getString(4),
                        mediaEntityId = rs.getLong(5),
                        mediaType = rs.getString(6),
                        title = rs.getString(7),
                        parentIndex = rs.getNullableInt(8),
                        mediaIndex = rs.getNullableInt(9),
                        startedAtMs = rs.getLong(10),
                        stoppedAtMs = rs.getLong(11),
                    )
            }
            results
        }
    }

    override suspend fun streamReconcileCandidates(
        userIds: Set<String>,
        serverIds: Set<String>?,
        sinceMs: Long?,
        untilMs: Long?,
        onRow: (ReconcileCandidateRecord) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds.isEmpty() || (serverIds != null && serverIds.isEmpty())) {
            return Either.Right(Unit)
        }
        return readDatabase.exposedReadQuery("playback_history_stream_reconcile_candidates") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val sortedUsers = userIds.sorted()
            val sortedServers = serverIds?.sorted()
            for (userChunk in sortedUsers.chunked(IMPORT_QUERY_KEY_CHUNK_SIZE)) {
                val where =
                    buildWhere(dialect, prefix = "WHERE ") {
                        andRaw("m.media_entity_id IS NOT NULL")
                        andStringsFilter("ph.user_id", userChunk)
                        andStringsFilter("ph.server_id", sortedServers)
                        sinceMs?.let {
                            and {
                                append("ph.stopped_at_ms >= ")
                                param(it)
                            }
                        }
                        untilMs?.let {
                            and {
                                append("ph.stopped_at_ms <= ")
                                param(it)
                            }
                        }
                    }
                val query =
                    buildSql(dialect) {
                        append(
                            """
                            SELECT ph.id,
                                   ph.server_id,
                                   ph.user_id,
                                   ph.external_import_key,
                                   m.media_entity_id,
                                   m.media_type,
                                   m.title,
                                   m.parent_index,
                                   m.media_index,
                                   ph.started_at_ms,
                                   ph.stopped_at_ms,
                                   ph.watched_duration_sec,
                                   ph.bandwidth_kbps,
                                   ph.ip_address,
                                   ph.location,
                                   s.stream_decision,
                                   s.video_decision,
                                   s.audio_decision,
                                   s.video_codec,
                                   s.audio_codec,
                                   s.video_resolution,
                                   s.audio_channels,
                                   s.container,
                                   s.primary_transcode_cause,
                                   d.player_product,
                                   d.player_name,
                                   d.player_platform,
                                   d.normalized_platform
                            FROM playback_history ph
                            JOIN history_media_dim m ON m.id = ph.media_dim_id
                            JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
                            JOIN history_device_dim d ON d.id = ph.device_dim_id
                            
                            """.trimIndent(),
                        )
                        appendQuery(where)
                    }
                query.forEachRow(jdbc, dialect, fetchSize = RECONCILE_STREAM_FETCH_SIZE) { rs ->
                    onRow(rs.toReconcileCandidateRecord())
                }
            }
        }
    }

    override suspend fun findByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, PlaybackHistoryRecord>> {
        val uniqueIds = ids.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        if (uniqueIds.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("playback_history_find_by_ids") {
            val result = LinkedHashMap<String, PlaybackHistoryRecord>(uniqueIds.size)
            for (chunk in uniqueIds.chunked(IMPORT_QUERY_KEY_CHUNK_SIZE)) {
                playbackHistoryWithDimensions()
                    .selectAll()
                    .where { PlaybackHistoryTable.id inList chunk }
                    .forEach { row ->
                        val record = row.toPlaybackHistoryRecord()
                        result[record.id] = record
                    }
            }
            result
        }
    }

    private fun sparseNativeKeySqlPredicate(dialect: SqlDialectOps): String =
        "${dialect.caseSensitivePrefixMatch("ph.external_import_key", "plex-native:")} OR " +
            dialect.caseSensitivePrefixMatch("ph.external_import_key", "jellyfin-native:")

    private fun ResultSet.toReconcileCandidateRecord(): ReconcileCandidateRecord {
        val mediaType = getString(6)
        val rawTitle = if (mediaType.equals("episode", ignoreCase = true)) getString(7) else ""
        val bandwidth = getNullableInt(13)
        val ip = getString(14)
        val loc = getString(15)
        val streamDec = getString(16)?.trim()?.lowercase()
        val videoDec = getString(17)
        val audioDec = getString(18)
        val videoCodec = getString(19)
        val audioCodec = getString(20)
        val videoRes = getString(21)
        val audioCh = getNullableInt(22)
        val container = getString(23)
        val cause = getString(24)
        val playerProduct = getString(25)
        val playerName = getString(26)
        val playerPlatform = getString(27)
        val normalizedPlatform = getString(28)
        val resolvedPlatform =
            normalizedPlatform?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
                ?: playerPlatform?.trim()?.takeIf { it.isNotEmpty() }
        return ReconcileCandidateRecord(
            id = getString(1),
            serverId = getString(2),
            userId = getString(3),
            externalImportKey = getString(4),
            mediaEntityId = getLong(5),
            mediaType = mediaType,
            title = rawTitle,
            parentIndex = getNullableInt(8),
            mediaIndex = getNullableInt(9),
            startedAtMs = getLong(10),
            stoppedAtMs = getLong(11),
            watchedDurationSec = getInt(12),
            hasCodec = !videoCodec.isNullOrBlank() || !audioCodec.isNullOrBlank(),
            hasExplicitDecision =
                !videoDec.isNullOrBlank() ||
                    !audioDec.isNullOrBlank() ||
                    (!streamDec.isNullOrEmpty() && streamDec !in DEFAULT_DIRECT_PLAY_VALUES),
            hasEnrichedTech =
                !cause.isNullOrBlank() ||
                    !container.isNullOrBlank() ||
                    (bandwidth != null && bandwidth > 0),
            hasResolutionOrChannels = !videoRes.isNullOrBlank() || (audioCh != null && audioCh > 0),
            hasPlayerIdentity = !playerProduct.isNullOrBlank() || !playerName.isNullOrBlank(),
            hasPlatformOrOrigin = !playerPlatform.isNullOrBlank() || !ip.isNullOrBlank() || !loc.isNullOrBlank(),
            playerPlatform = resolvedPlatform,
        )
    }
}
