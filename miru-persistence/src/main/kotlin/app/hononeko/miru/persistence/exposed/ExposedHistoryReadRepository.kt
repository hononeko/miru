@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.TenantScope
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.escapeLikePattern
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.HistoryCursor
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.MediaItemDetailedStatsRecord
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.MediaUserWatchStatRecord
import app.hononeko.miru.persistence.model.MediaWatchWindowStatRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ReconcileCandidateRecord
import app.hononeko.miru.persistence.model.SemanticDedupPlayRecord
import app.hononeko.miru.persistence.model.SparseUpgradeCandidateRecord
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.model.classify
import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_STATE_ID
import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_VERSION
import app.hononeko.miru.persistence.rollup.bindParams
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Coalesce
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LikePattern
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.Connection
import java.sql.ResultSet
import kotlin.math.roundToLong
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository

private const val WATCH_TIME_KEY_CHUNK_SIZE = 500
private const val QUERY_KEY_CHUNK_SIZE = 500
private const val STATS_STREAM_FETCH_SIZE = 500
private const val RECONCILE_STREAM_FETCH_SIZE = 5_000
private const val MAX_DIM_IN_LIST_SIZE = 2_000
private const val COMPLETION_ROUNDING_SCALE = 100.0
private val DIRECT_STREAM_TRACK_FILTER_VALUES = listOf("direct_play", "directplay", "direct_stream", "directstream", "copy")
private val DEFAULT_DIRECT_PLAY_VALUES = setOf("direct_play", "directplay")

/**
 * Exposed implementation of [HistoryReadRepository] backed strictly by [readDatabase]
 * (`exposedReadQuery`, SQLite `PRAGMA query_only = ON` read pool / PostgreSQL read pool).
 */
@Suppress("TooManyFunctions")
class ExposedHistoryReadRepository(
    private val readDatabase: Database,
    private val dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
) : HistoryReadRepository,
    ImportHistoryQueryRepository {
    constructor(
        handle: DatabaseHandle,
        dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    ) : this(
        readDatabase = handle.readDatabase,
        dimensionStore = dimensionStore,
    )

    override suspend fun hasUserSeenDevice(
        userId: String,
        playerMachineId: String,
    ): Either<MiruError.PersistenceError, Boolean> {
        val trimmedMachineId = playerMachineId.trim()
        if (trimmedMachineId.isEmpty()) return Either.Right(false)
        return readDatabase.exposedReadQuery("playback_history_has_user_seen_device") {
            val deviceIds = dimensionStore.findDeviceIdsByMachineId(trimmedMachineId)
            if (deviceIds.isEmpty()) return@exposedReadQuery false
            PlaybackHistoryTable
                .select(PlaybackHistoryTable.id)
                .where { (PlaybackHistoryTable.userId eq userId) and (PlaybackHistoryTable.deviceDimId inList deviceIds) }
                .limit(1)
                .any()
        }
    }

    override suspend fun listSemanticDedupPlays(
        userIds: Set<String>,
        minStoppedAtMs: Long?,
    ): Either<MiruError.PersistenceError, List<SemanticDedupPlayRecord>> {
        if (userIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_semantic_dedup_plays") {
            val jdbc = connection.connection as Connection
            val results = ArrayList<SemanticDedupPlayRecord>()
            val sortedUsers = userIds.sorted()
            for (chunk in sortedUsers.chunked(QUERY_KEY_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val minClause = if (minStoppedAtMs != null) " AND ph.stopped_at_ms >= ?" else ""
                val sql =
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
                    WHERE ph.user_id IN ($placeholders)
                      AND m.media_entity_id IS NOT NULL$minClause
                    """.trimIndent()
                jdbc.prepareStatement(sql).use { stmt ->
                    stmt.fetchSize = STATS_STREAM_FETCH_SIZE
                    chunk.forEachIndexed { idx, userId -> stmt.setString(idx + 1, userId) }
                    if (minStoppedAtMs != null) {
                        stmt.setLong(chunk.size + 1, minStoppedAtMs)
                    }
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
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
            val predicate = sparseNativeKeySqlPredicate(readDatabase.dialect is SQLiteDialect)
            val sql = "SELECT COUNT(*) FROM playback_history ph WHERE ph.server_id = ? AND ($predicate)"
            jdbc.prepareStatement(sql).use { stmt ->
                stmt.setString(1, trimmedServerId)
                stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
            }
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
            val predicate = sparseNativeKeySqlPredicate(readDatabase.dialect is SQLiteDialect)
            val minClause = if (minStoppedAtMs != null) " AND ph.stopped_at_ms >= ?" else ""
            val sql =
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
                WHERE ph.server_id = ?
                  AND ($predicate)
                  AND m.media_entity_id IS NOT NULL$minClause
                ORDER BY ph.stopped_at_ms DESC, ph.id ASC
                """.trimIndent()
            val results = ArrayList<SparseUpgradeCandidateRecord>()
            jdbc.prepareStatement(sql).use { stmt ->
                stmt.fetchSize = STATS_STREAM_FETCH_SIZE
                stmt.setString(1, trimmedServerId)
                if (minStoppedAtMs != null) {
                    stmt.setLong(2, minStoppedAtMs)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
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
                }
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
            val sortedUsers = userIds.sorted()
            val sortedServers = serverIds?.sorted()
            for (userChunk in sortedUsers.chunked(QUERY_KEY_CHUNK_SIZE)) {
                val clauses = mutableListOf("m.media_entity_id IS NOT NULL")
                val params = mutableListOf<Any>()
                appendInClause(clauses, params, "ph.user_id", userChunk)
                appendInClause(clauses, params, "ph.server_id", sortedServers)
                if (sinceMs != null) {
                    clauses += "ph.stopped_at_ms >= ?"
                    params += sinceMs
                }
                if (untilMs != null) {
                    clauses += "ph.stopped_at_ms <= ?"
                    params += untilMs
                }
                val sql =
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
                    WHERE ${clauses.joinToString(" AND ")}
                    """.trimIndent()
                jdbc.prepareStatement(sql).use { stmt ->
                    stmt.fetchSize = RECONCILE_STREAM_FETCH_SIZE
                    bindParams(stmt, params, startIndex = 1)
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
                            onRow(rs.toReconcileCandidateRecord())
                        }
                    }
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
            for (chunk in uniqueIds.chunked(QUERY_KEY_CHUNK_SIZE)) {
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

    private fun sparseNativeKeySqlPredicate(isSqlite: Boolean): String =
        if (isSqlite) {
            "ph.external_import_key GLOB 'plex-native:*' OR ph.external_import_key GLOB 'jellyfin-native:*'"
        } else {
            "ph.external_import_key LIKE 'plex-native:%' OR ph.external_import_key LIKE 'jellyfin-native:%'"
        }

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


    override suspend fun findById(id: String): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> =
        readDatabase.exposedReadQuery("playback_history_find_by_id") {
            playbackHistoryWithDimensions()
                .selectAll()
                .where { PlaybackHistoryTable.id eq id }
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
        }


    private data class HistoryPushdownPlan(
        val condition: Op<Boolean>,
        val needsPlatformPostFilter: Boolean,
        val needsCausePostFilter: Boolean,
        val isEmptyResult: Boolean = false,
        val needsDimJoinForCount: Boolean = false,
    ) {
        val needsPostFilter: Boolean
            get() = needsPlatformPostFilter || needsCausePostFilter
    }

    override suspend fun query(filter: HistoryFilter): Either<MiruError.PersistenceError, HistoryPage> {
        val safeLimit = filter.limit.coerceAtLeast(0)
        val safeOffset = filter.offset.coerceAtLeast(0)
        if (hasEmptyFilterSet(filter)) {
            return Either.Right(HistoryPage(emptyList(), 0L, safeLimit, safeOffset))
        }
        val parsedFilters = ParsedPostFilters.from(filter)
        if (parsedFilters.isImpossible) {
            return Either.Right(HistoryPage(emptyList(), 0L, safeLimit, safeOffset))
        }

        return readDatabase.exposedReadQuery("playback_history_query") {
            val useSqliteFts5 = readDatabase.dialect is SQLiteDialect
            val trimmedQuery = filter.q?.trim()?.takeIf { it.isNotEmpty() }
            var mediaSearchIds: List<Long>? = null
            if (trimmedQuery != null) {
                val matched =
                    dimensionStore.findMatchingMediaIdsForSearch(
                        filter = filter,
                        queryText = trimmedQuery,
                        limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                        useSqliteFts5 = useSqliteFts5,
                    )
                if (matched.isEmpty()) {
                    return@exposedReadQuery HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                }
                if (matched.size <= MAX_DIM_IN_LIST_SIZE) {
                    mediaSearchIds = matched
                }
            }

            val decisionGroups =
                buildList {
                    filter.streamDecision?.let { add(setOf(it)) }
                    filter.streamDecisions?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            var decisionProfileIds: List<Int>? = null
            if (decisionGroups.isNotEmpty()) {
                val matched = dimensionStore.findStreamProfileIdsForDecisions(decisionGroups)
                if (matched.isEmpty()) {
                    return@exposedReadQuery HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                }
                if (matched.size <= MAX_DIM_IN_LIST_SIZE) {
                    decisionProfileIds = matched
                }
            }

            val includeSearchPredicate = trimmedQuery != null && mediaSearchIds == null
            val includeDecisionPredicate = decisionGroups.isNotEmpty() && decisionProfileIds == null
            val rawPlan =
                resolveDimensionPushdownPlan(
                    filter = filter,
                    parsedFilters = parsedFilters,
                    includeSearchPredicate = includeSearchPredicate,
                    includeDecisionPredicate = includeDecisionPredicate,
                    useSqliteFts5 = useSqliteFts5,
                )
            var finalCondition = rawPlan.condition
            if (mediaSearchIds != null && !rawPlan.isEmptyResult) {
                finalCondition = finalCondition and (PlaybackHistoryTable.mediaDimId inList mediaSearchIds)
            }
            if (decisionProfileIds != null && !rawPlan.isEmptyResult) {
                finalCondition = finalCondition and (PlaybackHistoryTable.streamProfileDimId inList decisionProfileIds)
            }
            val plan = rawPlan.copy(condition = finalCondition)
            val needsDimJoinForCount =
                includeSearchPredicate ||
                    includeDecisionPredicate ||
                    plan.needsDimJoinForCount ||
                    filter.mediaType != null ||
                    !filter.mediaTypes.isNullOrEmpty() ||
                    filter.librarySectionKey != null ||
                    !filter.librarySectionKeys.isNullOrEmpty()
            when {
                plan.isEmptyResult -> HistoryPage(emptyList(), 0L, safeLimit, safeOffset)
                !plan.needsPostFilter ->
                    queryDirectHistoryPage(
                        condition = plan.condition,
                        filter = filter,
                        safeLimit = safeLimit,
                        safeOffset = safeOffset,
                        needsDimJoinForCount = needsDimJoinForCount,
                    )
                else ->
                    queryPostFilteredHistoryPage(
                        plan = plan,
                        parsedFilters = parsedFilters,
                        filter = filter,
                        safeLimit = safeLimit,
                        safeOffset = safeOffset,
                    )
            }
        }
    }

    private fun resolveDimensionPushdownPlan(
        filter: HistoryFilter,
        parsedFilters: ParsedPostFilters,
        includeSearchPredicate: Boolean,
        includeDecisionPredicate: Boolean,
        useSqliteFts5: Boolean,
    ): HistoryPushdownPlan {
        var condition =
            buildFilterCondition(
                filter = filter,
                includeSearchPredicate = includeSearchPredicate,
                includeDecisionPredicate = includeDecisionPredicate,
                useSqliteFts5 = useSqliteFts5,
            )
        var needsDimJoinForCount = false
        var needsCausePostFilter = false

        if (parsedFilters.playerSets.isNotEmpty() || parsedFilters.platformSets.isNotEmpty()) {
            val matchingDeviceIds =
                dimensionStore.findMatchingDeviceIds(
                    playerSets = parsedFilters.playerSets,
                    platformSets = parsedFilters.platformSets,
                )
            if (matchingDeviceIds.isEmpty()) {
                return HistoryPushdownPlan(Op.TRUE, needsPlatformPostFilter = false, needsCausePostFilter = false, isEmptyResult = true)
            }
            if (matchingDeviceIds.size <= MAX_DIM_IN_LIST_SIZE) {
                condition = condition and (PlaybackHistoryTable.deviceDimId inList matchingDeviceIds)
            } else {
                needsDimJoinForCount = true
                for (playerSet in parsedFilters.playerSets) {
                    condition = condition and (NormalizedDevicePlayerExpression inList playerSet.toList())
                }
                for (platformSet in parsedFilters.platformSets) {
                    condition = condition and (HistoryDeviceDimTable.normalizedPlatform.lowerCase() inList platformSet.toList())
                }
            }
        }

        if (parsedFilters.transcodeCauseSets.isNotEmpty()) {
            val matchingProfileIds = dimensionStore.findMatchingStreamProfileIds(parsedFilters.transcodeCauseSets)
            if (matchingProfileIds.isEmpty()) {
                return HistoryPushdownPlan(Op.TRUE, needsPlatformPostFilter = false, needsCausePostFilter = false, isEmptyResult = true)
            }
            if (matchingProfileIds.size <= MAX_DIM_IN_LIST_SIZE) {
                condition = condition and (PlaybackHistoryTable.streamProfileDimId inList matchingProfileIds)
            } else {
                needsDimJoinForCount = true
                needsCausePostFilter = true
                for (causeSet in parsedFilters.transcodeCauseSets) {
                    condition = condition and buildProfileTranscodeCauseSqlCondition(causeSet)
                }
            }
        }

        return HistoryPushdownPlan(
            condition = condition,
            needsPlatformPostFilter = false,
            needsCausePostFilter = needsCausePostFilter,
            needsDimJoinForCount = needsDimJoinForCount,
        )
    }

    private fun hasEmptyFilterSet(filter: HistoryFilter): Boolean =
        listOfNotNull(
            filter.userIds,
            filter.ratingKeys,
            filter.grandparentRatingKeys,
            filter.librarySectionKeys,
            filter.mediaTypes,
            filter.streamDecisions,
            filter.transcodeCauses,
            filter.players,
            filter.platforms,
        ).any { it.isEmpty() }

    private fun applyHistoryOrdering(
        query: Query,
        sortBy: HistorySortField,
        sortDir: HistorySortDirection,
    ): Query {
        val sortOrder =
            when (sortDir) {
                HistorySortDirection.ASC -> SortOrder.ASC
                HistorySortDirection.DESC -> SortOrder.DESC
            }
        val sortExpressions: List<Expression<*>> =
            when (sortBy) {
                HistorySortField.STOPPED_AT -> listOf(PlaybackHistoryTable.stoppedAtMs)
                HistorySortField.STARTED_AT -> listOf(PlaybackHistoryTable.startedAtMs)
                HistorySortField.WATCHED_DURATION -> listOf(PlaybackHistoryTable.watchedDurationSec)
                HistorySortField.COMPLETION_PERCENT -> listOf(PlaybackHistoryTable.completionPercent)
                HistorySortField.TITLE -> displayTitleSortExpressions()
            }
        // Plays that tie, e.g. rewatches or 100% completions, are listed newest first. Repeating the
        // stopped_at_ms key would keep SQLite from reading the default page in index order.
        val primaryOrdered = sortExpressions.fold(query) { acc, expr -> acc.orderBy(expr to sortOrder) }
        val tieBroken =
            if (sortBy == HistorySortField.STOPPED_AT) {
                primaryOrdered
            } else {
                primaryOrdered.orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC)
            }
        return tieBroken.orderBy(PlaybackHistoryTable.id to SortOrder.ASC)
    }

    private fun queryDirectHistoryPage(
        condition: Op<Boolean>,
        filter: HistoryFilter,
        safeLimit: Int,
        safeOffset: Int,
        needsDimJoinForCount: Boolean,
    ): HistoryPage {
        val supportsCursor = filter.sortBy == HistorySortField.STOPPED_AT
        val activeCursor = filter.cursor?.takeIf { supportsCursor }
        val effectiveOffset = if (activeCursor != null) 0 else safeOffset
        val itemsCondition =
            if (activeCursor != null) {
                val cursorCondition = buildCursorCondition(activeCursor, filter.sortDir)
                if (condition == Op.TRUE) cursorCondition else condition and cursorCondition
            } else {
                condition
            }

        val (items, nextCursor) =
            if (safeLimit == 0) {
                emptyList<PlaybackHistoryRecord>() to null
            } else {
                val fetchLimit = if (supportsCursor && safeLimit < Int.MAX_VALUE) safeLimit + 1 else safeLimit
                val fetched =
                    applyHistoryOrdering(
                        query = playbackHistoryWithDimensions().selectAll().where { itemsCondition },
                        sortBy = filter.sortBy,
                        sortDir = filter.sortDir,
                    ).limit(fetchLimit)
                        .offset(effectiveOffset.toLong())
                        .map { it.toPlaybackHistoryRecord() }
                if (supportsCursor && fetched.size > safeLimit) {
                    val pageItems = fetched.subList(0, safeLimit)
                    val lastItem = pageItems.lastOrNull()
                    pageItems to lastItem?.let { HistoryCursor(it.stoppedAtMs, it.id) }
                } else {
                    fetched to null
                }
            }

        val totalCount =
            if (filter.includeTotal) {
                val knownLatestStoppedAtMs =
                    if (isUnfilteredFirstDescPage(condition, activeCursor, effectiveOffset, safeLimit, filter)) {
                        KnownLatestStoppedAt.Known(items.firstOrNull()?.stoppedAtMs)
                    } else {
                        KnownLatestStoppedAt.Unknown
                    }
                tryResolveRollupHistoryCount(filter, knownLatestStoppedAtMs)
                    ?: run {
                        val countSource = if (needsDimJoinForCount) playbackHistoryWithDimensions() else PlaybackHistoryTable
                        countSource
                            .select(PlaybackHistoryTable.id)
                            .where { condition }
                            .count()
                    }
            } else {
                0L
            }

        return HistoryPage(
            items = items,
            totalCount = totalCount,
            limit = safeLimit,
            offset = effectiveOffset,
            nextCursor = nextCursor,
        )
    }

    private fun tryResolveRollupHistoryCount(
        filter: HistoryFilter,
        knownLatestStoppedAt: KnownLatestStoppedAt,
    ): Long? {
        if (!isCountEligibleForRollups(filter)) return null
        val state =
            StatsRollupStateTable
                .selectAll()
                .where { StatsRollupStateTable.id eq STATS_ROLLUP_STATE_ID }
                .singleOrNull()
                ?: return null
        if (state[StatsRollupStateTable.rollupVersion] != STATS_ROLLUP_VERSION) return null
        if (state[StatsRollupStateTable.rebuildTargetVersion] != null) return null

        val latestStoppedAtMs =
            when (knownLatestStoppedAt) {
                is KnownLatestStoppedAt.Known -> knownLatestStoppedAt.stoppedAtMs
                KnownLatestStoppedAt.Unknown ->
                    PlaybackHistoryTable
                        .select(PlaybackHistoryTable.stoppedAtMs)
                        .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                        .limit(1)
                        .singleOrNull()
                        ?.get(PlaybackHistoryTable.stoppedAtMs)
            }
        if (latestStoppedAtMs != state[StatsRollupStateTable.historyMaxStoppedAtMs]) return null

        val effectiveUserIds = resolveEffectiveRollupCountUserIds(filter)
        if (effectiveUserIds != null && effectiveUserIds.isEmpty()) return 0L
        if (filter.serverId == null && effectiveUserIds == null) {
            return state[StatsRollupStateTable.historyRowCount]
        }
        return sumMonthlyDecisionRollupPlays(serverId = filter.serverId, userIds = effectiveUserIds)
    }

    private fun sumMonthlyDecisionRollupPlays(
        serverId: String?,
        userIds: Set<String>?,
    ): Long {
        val playCountSum = MonthlyDecisionRollupsTable.playCount.sum()
        if (userIds == null) {
            return MonthlyDecisionRollupsTable
                .select(playCountSum)
                .where { MonthlyDecisionRollupsTable.serverId eq requireNotNull(serverId) }
                .singleOrNull()
                ?.get(playCountSum)
                ?: 0L
        }
        var total = 0L
        for (chunk in userIds.chunked(QUERY_KEY_CHUNK_SIZE)) {
            var cond: Op<Boolean> = MonthlyDecisionRollupsTable.userId inList chunk
            if (serverId != null) {
                cond = cond and (MonthlyDecisionRollupsTable.serverId eq serverId)
            }
            total +=
                MonthlyDecisionRollupsTable
                    .select(playCountSum)
                    .where { cond }
                    .singleOrNull()
                    ?.get(playCountSum)
                    ?: 0L
        }
        return total
    }

    private fun queryPostFilteredHistoryPage(
        plan: HistoryPushdownPlan,
        parsedFilters: ParsedPostFilters,
        filter: HistoryFilter,
        safeLimit: Int,
        safeOffset: Int,
    ): HistoryPage {
        val supportsCursor = filter.sortBy == HistorySortField.STOPPED_AT
        val activeCursor = filter.cursor?.takeIf { supportsCursor }
        val effectiveOffset = if (activeCursor != null) 0 else safeOffset
        val pushCursorIntoSql = activeCursor != null && !filter.includeTotal
        val queryCondition =
            if (pushCursorIntoSql) {
                val cursorCond = buildCursorCondition(activeCursor, filter.sortDir)
                if (plan.condition == Op.TRUE) cursorCond else plan.condition and cursorCond
            } else {
                plan.condition
            }
        val ordered =
            applyHistoryOrdering(
                query = playbackHistoryWithDimensions().selectAll().where { queryCondition },
                sortBy = filter.sortBy,
                sortDir = filter.sortDir,
            ).fetchSize(STATS_STREAM_FETCH_SIZE)

        val collector =
            PostFilteredPageCollector(
                safeLimit = safeLimit,
                effectiveOffset = effectiveOffset,
                supportsCursor = supportsCursor,
                activeCursor = if (pushCursorIntoSql) null else activeCursor,
                cursorMode = activeCursor != null,
                sortDir = filter.sortDir,
                includeTotal = filter.includeTotal,
            )
        for (row in ordered) {
            val record = row.toPlaybackHistoryRecord()
            val matches =
                parsedFilters.matchesPostFilter(
                    record = record,
                    checkCauses = plan.needsCausePostFilter,
                    checkPlatforms = plan.needsPlatformPostFilter,
                )
            if (matches && collector.acceptAndCheckStop(record)) {
                break
            }
        }
        return collector.toHistoryPage()
    }

    override suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (mediaTypes.isEmpty() || (userIds != null && userIds.isEmpty())) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_stream_media_plays") {
            val jdbc = connection.connection as Connection
            val clauses = mutableListOf("ph.server_id = ?", "ph.stopped_at_ms >= ?")
            val params = mutableListOf<Any>(serverId, fromMs)
            appendInClause(clauses, params, "ph.user_id", userIds)
            appendInClause(clauses, params, "m.media_type", mediaTypes)
            val sql =
                """
                SELECT ph.user_id,
                       m.media_type,
                       m.rating_key,
                       m.title,
                       m.grandparent_title,
                       m.year,
                       m.thumb_path,
                       m.library_section_key,
                       mic.section_key,
                       mic.grandparent_rating_key,
                       ph.watched_duration_sec,
                       ph.started_at_ms,
                       ph.stopped_at_ms
                FROM playback_history ph
                JOIN history_media_dim m ON m.id = ph.media_dim_id
                LEFT JOIN media_items_cache mic
                       ON mic.server_id = ph.server_id
                      AND mic.rating_key = ph.rating_key
                WHERE ${clauses.joinToString(" AND ")}
                ORDER BY ph.started_at_ms ASC, ph.id ASC
                """.trimIndent()
            jdbc.prepareStatement(sql).use { stmt ->
                stmt.fetchSize = STATS_STREAM_FETCH_SIZE
                bindParams(stmt, params, startIndex = 1)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        onRow(rs.toJoinedMediaPlayRow(colOffset = 0))
                    }
                }
            }
        }
    }

    override suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String?,
        itemRatingKey: String?,
        grandparentTitle: String?,
        mediaTypes: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (mediaTypes != null && mediaTypes.isEmpty()) {
            return Either.Right(Unit)
        }
        return readDatabase.exposedReadQuery("playback_history_stream_watch_time_plays") {
            val jdbc = connection.connection as Connection
            val baseClauses = mutableListOf("ph.server_id = ?")
            val baseParams = mutableListOf<Any>(serverId)
            userId?.let {
                baseClauses += "ph.user_id = ?"
                baseParams += it
            }
            appendInClause(baseClauses, baseParams, "m.media_type", mediaTypes)

            if (itemRatingKey == null) {
                // User/server watch-time stats need neither the library cache join nor sorting.
                streamPlainMediaPlaysJdbc(jdbc, baseClauses, baseParams, onRow)
            } else {
                val childRatingKeys =
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.grandparentRatingKey eq itemRatingKey)
                        }.map { it[MediaItemsCacheTable.ratingKey] }
                val targetRatingKeys = LinkedHashSet<String>(childRatingKeys.size + 1)
                targetRatingKeys.add(itemRatingKey)
                targetRatingKeys.addAll(childRatingKeys)

                val seenIds = if (grandparentTitle != null) HashSet<String>() else null
                for (chunk in targetRatingKeys.chunked(WATCH_TIME_KEY_CHUNK_SIZE)) {
                    val clauses = baseClauses.toMutableList()
                    val params = baseParams.toMutableList()
                    appendInClause(clauses, params, "ph.rating_key", chunk)
                    streamUnorderedJoinedMediaPlaysJdbc(jdbc, clauses, params, seenIds, onRow)
                }
                if (grandparentTitle != null) {
                    val mediaIds =
                        dimensionStore.findMediaIdsByExactGrandparentTitle(
                            serverId = serverId,
                            grandparentTitle = grandparentTitle,
                            limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                        )
                    if (mediaIds.isNotEmpty()) {
                        val clauses = baseClauses.toMutableList()
                        val params = baseParams.toMutableList()
                        if (mediaIds.size <= MAX_DIM_IN_LIST_SIZE) {
                            appendLongInClause(clauses, params, "ph.media_dim_id", mediaIds)
                        } else {
                            clauses += "m.grandparent_title = ?"
                            params += grandparentTitle
                        }
                        streamUnorderedJoinedMediaPlaysJdbc(jdbc, clauses, params, seenIds, onRow)
                    }
                }
            }
        }
    }

    /** Plays from `playback_history` joined with `history_media_dim`, without `media_items_cache` or sorting. */
    private fun streamPlainMediaPlaysJdbc(
        jdbc: Connection,
        clauses: List<String>,
        params: List<Any>,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        val sql =
            """
            SELECT ph.user_id,
                   m.media_type,
                   m.rating_key,
                   m.title,
                   m.grandparent_title,
                   m.year,
                   m.thumb_path,
                   m.library_section_key,
                   ph.watched_duration_sec,
                   ph.started_at_ms,
                   ph.stopped_at_ms
            FROM playback_history ph
            JOIN history_media_dim m ON m.id = ph.media_dim_id
            WHERE ${clauses.joinToString(" AND ")}
            """.trimIndent()
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.fetchSize = STATS_STREAM_FETCH_SIZE
            bindParams(stmt, params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    onRow(
                        MediaPlayRow(
                            userId = rs.getString(1),
                            mediaType = rs.getString(2),
                            ratingKey = rs.getString(3),
                            title = rs.getString(4),
                            grandparentTitle = rs.getString(5),
                            year = rs.getNullableInt(6),
                            thumbPath = rs.getString(7),
                            sectionKey = rs.getString(8)?.takeIf { it.isNotBlank() },
                            grandparentRatingKey = null,
                            watchedDurationSec = rs.getInt(9),
                            startedAtMs = rs.getLong(10),
                            stoppedAtMs = rs.getLong(11),
                        ),
                    )
                }
            }
        }
    }

    /** Plays with their cached library item, without sorting, deduplicating by play id when [seenIds] is provided. */
    private fun streamUnorderedJoinedMediaPlaysJdbc(
        jdbc: Connection,
        clauses: List<String>,
        params: List<Any>,
        seenIds: MutableSet<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        val sql =
            """
            SELECT ph.id,
                   ph.user_id,
                   m.media_type,
                   m.rating_key,
                   m.title,
                   m.grandparent_title,
                   m.year,
                   m.thumb_path,
                   m.library_section_key,
                   mic.section_key,
                   mic.grandparent_rating_key,
                   ph.watched_duration_sec,
                   ph.started_at_ms,
                   ph.stopped_at_ms
            FROM playback_history ph
            JOIN history_media_dim m ON m.id = ph.media_dim_id
            LEFT JOIN media_items_cache mic
                   ON mic.server_id = ph.server_id
                  AND mic.rating_key = ph.rating_key
            WHERE ${clauses.joinToString(" AND ")}
            """.trimIndent()
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.fetchSize = STATS_STREAM_FETCH_SIZE
            bindParams(stmt, params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    if (seenIds == null || seenIds.add(rs.getString(1))) {
                        onRow(rs.toJoinedMediaPlayRow(colOffset = 1))
                    }
                }
            }
        }
    }

    /** Titles as the UI lists them: episodes under their show, in season and episode order. */
    private fun displayTitleSortExpressions(): List<Expression<*>> {
        val isEpisodeOfShow = (HistoryMediaDimTable.mediaType eq "episode") and HistoryMediaDimTable.grandparentTitle.isNotNull()
        return listOf(
            Case()
                .When(isEpisodeOfShow, HistoryMediaDimTable.grandparentTitle.lowerCase())
                .Else(HistoryMediaDimTable.title.lowerCase()),
            // Coalesced because SQLite and PostgreSQL order NULLs differently
            Coalesce(HistoryMediaDimTable.parentIndex, intLiteral(0)),
            Coalesce(HistoryMediaDimTable.mediaIndex, intLiteral(0)),
            HistoryMediaDimTable.title.lowerCase(),
        )
    }

    override suspend fun summarizeByUser(
        userIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptyMap())
        }
        return readDatabase.exposedReadQuery("playback_history_summarize_by_user") {
            val jdbc = connection.connection as Connection
            val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix
            val summaries = linkedMapOf<String, UserPlaybackSummary>()

            fun accumulate(chunk: Collection<String>?) {
                val clauses = mutableListOf<String>()
                val params = mutableListOf<Any>()
                appendInClause(clauses, params, "user_id", chunk)
                serverId?.let {
                    clauses += "server_id = ?"
                    params += it
                }
                val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
                val sql =
                    "SELECT user_id, COALESCE(SUM(play_count)$cast, 0), COALESCE(SUM(watch_duration_sec)$cast, 0) " +
                        "FROM daily_playback_rollups $whereSql GROUP BY user_id"
                jdbc.prepareStatement(sql).use { stmt ->
                    bindParams(stmt, params, startIndex = 1)
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
                            val uid = rs.getString(1)
                            val plays = rs.getLong(2)
                            val watched = rs.getLong(3)
                            if (plays > 0L || watched > 0L) {
                                val existing = summaries[uid]
                                summaries[uid] =
                                    if (existing == null) {
                                        UserPlaybackSummary(
                                            userId = uid,
                                            totalPlays = plays,
                                            totalWatchDurationSec = watched,
                                        )
                                    } else {
                                        existing.copy(
                                            totalPlays = existing.totalPlays + plays,
                                            totalWatchDurationSec = existing.totalWatchDurationSec + watched,
                                        )
                                    }
                            }
                        }
                    }
                }
            }

            if (userIds == null) {
                accumulate(null)
            } else {
                userIds.chunked(QUERY_KEY_CHUNK_SIZE).forEach(::accumulate)
            }
            summaries
        }
    }

    override suspend fun summarizeByRatingKey(
        ratingKey: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        if (ratingKey.isBlank()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_by_rating_key",
            tenantScope = tenantScope,
            serverId = serverId,
            recentLimit = 0,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsByRatingKey(
                    ratingKey = ratingKey,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) {
            PlaybackHistoryTable.ratingKey eq ratingKey
        }.map { it.summary }
    }

    override suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        val trimmed = seriesTitle.trim()
        if (trimmed.isEmpty()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_series_by_title",
            tenantScope = tenantScope,
            serverId = serverId,
            recentLimit = 0,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsBySeriesTitle(
                    seriesTitle = trimmed,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) {
            (HistoryMediaDimTable.mediaType eq "episode") and
                (HistoryMediaDimTable.grandparentTitle.lowerCase() eq trimmed.lowercase())
        }.map { it.summary }
    }

    override suspend fun summarizeAndListRecent(
        criteria: MediaPlayMatchCriteria,
        tenantScope: TenantScope,
        serverId: String?,
        recentLimit: Int,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> {
        val predicate = buildMediaMatchPredicate(criteria) ?: return Either.Right(MediaPlaySummaryWithRecent.EMPTY)
        return summarizeMatching(
            operation = "playback_history_summarize_and_list_recent",
            tenantScope = tenantScope,
            serverId = serverId,
            recentLimit = recentLimit,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsForCriteria(
                    criteria = criteria,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) { predicate }
    }

    override suspend fun summarizeMediaDetailedStats(
        criteria: MediaPlayMatchCriteria,
        windowDays: List<Int>,
        nowMs: Long,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaItemDetailedStatsRecord> {
        if (tenantScope.isFailClosedEmpty) {
            return Either.Right(MediaItemDetailedStatsRecord.empty(windowDays))
        }
        val predicate = buildMediaMatchPredicate(criteria) ?: return Either.Right(MediaItemDetailedStatsRecord.empty(windowDays))
        val millisPerDay = 86_400_000L
        val windowCutoffs = windowDays.map { days -> if (days > 0) nowMs - days.toLong() * millisPerDay else Long.MIN_VALUE }

        return readDatabase.exposedReadQuery("playback_history_summarize_media_detailed_stats") {
            val matchedMediaIds =
                dimensionStore.findMediaIdsForCriteria(
                    criteria = criteria,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            if (matchedMediaIds != null && matchedMediaIds.isEmpty()) {
                return@exposedReadQuery MediaItemDetailedStatsRecord.empty(windowDays)
            }
            val fastDimIds = matchedMediaIds?.takeIf { it.size <= MAX_DIM_IN_LIST_SIZE }
            if (fastDimIds != null) {
                summarizeMediaDetailedStatsByDimIdsJdbc(
                    jdbc = connection.connection as Connection,
                    mediaDimIds = fastDimIds,
                    windowDays = windowDays,
                    windowCutoffs = windowCutoffs,
                    serverId = serverId,
                    tenantScope = tenantScope,
                )
            } else {
                var condition = predicate
                if (serverId != null) {
                    condition = condition and (PlaybackHistoryTable.serverId eq serverId)
                }
                when (tenantScope) {
                    TenantScope.AllUsers -> Unit
                    is TenantScope.Users -> {
                        condition = condition and (PlaybackHistoryTable.userId inList tenantScope.userIds)
                    }
                }
                val windowPlays = LongArray(windowDays.size)
                val windowSec = LongArray(windowDays.size)
                val userTotals = LinkedHashMap<String, LongArray>()
                PlaybackHistoryTable
                    .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                    .select(
                        PlaybackHistoryTable.userId,
                        PlaybackHistoryTable.watchedDurationSec,
                        PlaybackHistoryTable.stoppedAtMs,
                    ).where { condition }
                    .fetchSize(STATS_STREAM_FETCH_SIZE)
                    .forEach { row ->
                        val uid = row[PlaybackHistoryTable.userId]
                        val sec = row[PlaybackHistoryTable.watchedDurationSec].toLong()
                        val stoppedMs = row[PlaybackHistoryTable.stoppedAtMs]
                        for (i in windowCutoffs.indices) {
                            if (stoppedMs >= windowCutoffs[i]) {
                                windowPlays[i]++
                                windowSec[i] += sec
                            }
                        }
                        val agg = userTotals.getOrPut(uid) { longArrayOf(0L, 0L, Long.MIN_VALUE) }
                        agg[0]++
                        agg[1] += sec
                        if (stoppedMs > agg[2]) agg[2] = stoppedMs
                    }
                MediaItemDetailedStatsRecord(
                    windows =
                        windowDays.mapIndexed { idx, days ->
                            MediaWatchWindowStatRecord(
                                days = days,
                                totalPlays = windowPlays[idx],
                                totalWatchDurationSec = windowSec[idx],
                            )
                        },
                    users =
                        userTotals.entries
                            .map { (uid, agg) ->
                                MediaUserWatchStatRecord(
                                    userId = uid,
                                    totalPlays = agg[0],
                                    totalWatchDurationSec = agg[1],
                                    lastWatchedAtMs = agg[2],
                                )
                            }.sortedWith(
                                compareByDescending<MediaUserWatchStatRecord> { it.totalPlays }
                                    .thenByDescending { it.totalWatchDurationSec }
                                    .thenByDescending { it.lastWatchedAtMs }
                                    .thenBy { it.userId },
                            ),
                )
            }
        }
    }

    private fun summarizeMediaDetailedStatsByDimIdsJdbc(
        jdbc: Connection,
        mediaDimIds: List<Long>,
        windowDays: List<Int>,
        windowCutoffs: List<Long>,
        serverId: String?,
        tenantScope: TenantScope,
    ): MediaItemDetailedStatsRecord {
        if (tenantScope.isFailClosedEmpty) {
            return MediaItemDetailedStatsRecord.empty(windowDays)
        }
        val scopedUsers = tenantScope.toUserIdsOrNull()
        val predicates = ArrayList<String>(3)
        val params = ArrayList<Any>(mediaDimIds.size + (scopedUsers?.size ?: 0) + 1)
        val dimPlaceholders = mediaDimIds.joinToString(",") { "?" }
        predicates += "media_dim_id IN ($dimPlaceholders)"
        params.addAll(mediaDimIds)
        if (serverId != null) {
            predicates += "server_id = ?"
            params += serverId
        }
        if (scopedUsers != null) {
            val userPlaceholders = scopedUsers.joinToString(",") { "?" }
            predicates += "user_id IN ($userPlaceholders)"
            params.addAll(scopedUsers)
        }
        val whereClause = predicates.joinToString(" AND ")

        val windows =
            if (windowDays.isEmpty()) {
                emptyList()
            } else {
                val selectParts = ArrayList<String>(windowDays.size * 2)
                val winParams = ArrayList<Any>(windowDays.size * 2 + params.size)
                for (i in windowDays.indices) {
                    val cutoff = windowCutoffs[i]
                    if (cutoff == Long.MIN_VALUE) {
                        selectParts += "COUNT(*) AS p_$i"
                        selectParts += "COALESCE(SUM(watched_duration_sec), 0) AS s_$i"
                    } else {
                        selectParts += "COALESCE(SUM(CASE WHEN stopped_at_ms >= ? THEN 1 ELSE 0 END), 0) AS p_$i"
                        selectParts += "COALESCE(SUM(CASE WHEN stopped_at_ms >= ? THEN watched_duration_sec ELSE 0 END), 0) AS s_$i"
                        winParams += cutoff
                        winParams += cutoff
                    }
                }
                winParams.addAll(params)
                val winSql = "SELECT ${selectParts.joinToString(", ")} FROM playback_history WHERE $whereClause"
                jdbc.prepareStatement(winSql).use { stmt ->
                    bindJdbcParams(stmt, winParams)
                    stmt.executeQuery().use { rs ->
                        if (rs.next()) {
                            windowDays.mapIndexed { idx, days ->
                                MediaWatchWindowStatRecord(
                                    days = days,
                                    totalPlays = rs.getLong("p_$idx"),
                                    totalWatchDurationSec = rs.getLong("s_$idx"),
                                )
                            }
                        } else {
                            windowDays.map { MediaWatchWindowStatRecord(it, 0L, 0L) }
                        }
                    }
                }
            }

        val usersSql =
            """
            SELECT
                user_id,
                COUNT(*) AS total_plays,
                COALESCE(SUM(watched_duration_sec), 0) AS total_sec,
                MAX(stopped_at_ms) AS last_watched_at_ms
            FROM playback_history
            WHERE $whereClause
            GROUP BY user_id
            ORDER BY total_plays DESC, total_sec DESC, last_watched_at_ms DESC, user_id ASC
            """.trimIndent()
        val users = ArrayList<MediaUserWatchStatRecord>()
        jdbc.prepareStatement(usersSql).use { stmt ->
            bindJdbcParams(stmt, params)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    users +=
                        MediaUserWatchStatRecord(
                            userId = rs.getString("user_id"),
                            totalPlays = rs.getLong("total_plays"),
                            totalWatchDurationSec = rs.getLong("total_sec"),
                            lastWatchedAtMs = rs.getLong("last_watched_at_ms"),
                        )
                }
            }
        }
        return MediaItemDetailedStatsRecord(windows = windows, users = users)
    }

    private fun bindJdbcParams(
        stmt: java.sql.PreparedStatement,
        params: List<Any>,
    ) {
        params.forEachIndexed { idx, value ->
            when (value) {
                is Long -> stmt.setLong(idx + 1, value)
                is Int -> stmt.setInt(idx + 1, value)
                is String -> stmt.setString(idx + 1, value)
                else -> stmt.setObject(idx + 1, value)
            }
        }
    }

    override suspend fun findLatestByRatingKey(
        ratingKey: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> {
        if (ratingKey.isBlank() || tenantScope.isFailClosedEmpty) {
            return Either.Right(null)
        }
        return readDatabase.exposedReadQuery("playback_history_find_latest_by_rating_key") {
            val mediaIds =
                dimensionStore.findMediaIdsByRatingKey(
                    ratingKey = ratingKey,
                    serverId = serverId,
                    limitPlusOne = MAX_DIM_IN_LIST_SIZE + 1,
                )
            if (mediaIds.isEmpty()) {
                return@exposedReadQuery null
            }
            var condition: Op<Boolean> =
                if (mediaIds.size <= MAX_DIM_IN_LIST_SIZE) {
                    PlaybackHistoryTable.mediaDimId inList mediaIds
                } else {
                    PlaybackHistoryTable.ratingKey eq ratingKey
                }
            if (serverId != null) {
                condition = condition and (PlaybackHistoryTable.serverId eq serverId)
            }
            when (tenantScope) {
                TenantScope.AllUsers -> Unit
                is TenantScope.Users -> {
                    condition = condition and (PlaybackHistoryTable.userId inList tenantScope.userIds)
                }
            }
            playbackHistoryWithDimensions()
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(1)
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
        }
    }

    private suspend fun summarizeMatching(
        operation: String,
        tenantScope: TenantScope,
        serverId: String? = null,
        recentLimit: Int = 0,
        mediaDimIdsResolver: (() -> List<Long>?)? = null,
        predicate: () -> Op<Boolean>,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> {
        if (tenantScope.isFailClosedEmpty) {
            return Either.Right(MediaPlaySummaryWithRecent.EMPTY)
        }
        val safeRecentLimit = recentLimit.coerceAtLeast(0)
        return readDatabase.exposedReadQuery(operation) {
            val resolvedMediaIds =
                if (mediaDimIdsResolver != null) {
                    val mediaIds = mediaDimIdsResolver()
                    if (mediaIds.isNullOrEmpty()) return@exposedReadQuery MediaPlaySummaryWithRecent.EMPTY
                    mediaIds.takeIf { it.size <= MAX_DIM_IN_LIST_SIZE }
                } else {
                    null
                }

            val acc = MediaSummaryAccumulator(safeRecentLimit)

            if (resolvedMediaIds != null) {
                scanSummaryByMediaDimIdsJdbc(
                    jdbc = connection.connection as Connection,
                    mediaDimIds = resolvedMediaIds,
                    serverId = serverId,
                    tenantScope = tenantScope,
                    onRow = acc::recordRow,
                )
            } else {
                var condition = predicate()
                if (serverId != null) {
                    condition = condition and (PlaybackHistoryTable.serverId eq serverId)
                }
                when (tenantScope) {
                    TenantScope.AllUsers -> Unit
                    is TenantScope.Users -> {
                        condition = condition and (PlaybackHistoryTable.userId inList tenantScope.userIds)
                    }
                }
                PlaybackHistoryTable
                    .join(
                        HistoryStreamProfileDimTable,
                        JoinType.INNER,
                        PlaybackHistoryTable.streamProfileDimId,
                        HistoryStreamProfileDimTable.id,
                    ).join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                    .select(
                        PlaybackHistoryTable.id,
                        PlaybackHistoryTable.userId,
                        PlaybackHistoryTable.watchedDurationSec,
                        PlaybackHistoryTable.completionPercent,
                        PlaybackHistoryTable.stoppedAtMs,
                        HistoryStreamProfileDimTable.mediaType,
                        HistoryStreamProfileDimTable.streamDecision,
                        HistoryStreamProfileDimTable.videoDecision,
                        HistoryStreamProfileDimTable.audioDecision,
                        HistoryStreamProfileDimTable.hwTranscode,
                    ).where { condition }
                    .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                    .fetchSize(STATS_STREAM_FETCH_SIZE)
                    .forEach { row ->
                        acc.recordRow(
                            id = row[PlaybackHistoryTable.id],
                            uid = row[PlaybackHistoryTable.userId],
                            watchedSec = row[PlaybackHistoryTable.watchedDurationSec],
                            completionPct = row[PlaybackHistoryTable.completionPercent],
                            stoppedMs = row[PlaybackHistoryTable.stoppedAtMs],
                            mediaType = row[HistoryStreamProfileDimTable.mediaType],
                            decision = classifySummaryRowDecision(row),
                        )
                    }
            }

            if (acc.totalPlays == 0L) {
                return@exposedReadQuery MediaPlaySummaryWithRecent.EMPTY
            }

            val recentPlays = loadRecentPlaysByIds(acc.recentIds)
            val deduplicatedUsersCount = countDeduplicatedUsers(acc.uniqueUsers)
            val lastWatchedUsername = resolveLastWatchedUsername(acc.lastUserId)

            MediaPlaySummaryWithRecent(
                summary = acc.toSummary(deduplicatedUsersCount, lastWatchedUsername),
                recentPlays = recentPlays,
            )
        }
    }

    private class MediaSummaryAccumulator(
        private val recentLimit: Int,
    ) {
        val uniqueUsers = hashSetOf<String>()
        val recentIds = ArrayList<String>(recentLimit)
        var totalPlays: Long = 0L
            private set
        var lastUserId: String? = null
            private set
        private var totalWatchDurationSec = 0L
        private var completionEligiblePlays = 0L
        private var completionSum = 0.0
        private var directPlayCount = 0L
        private var directStreamCount = 0L
        private var transcodeCount = 0L
        private var hwTranscodeCount = 0L
        private var swTranscodeCount = 0L
        private var audioTranscodeCount = 0L
        private var lastWatchedAtMs: Long? = null

        fun recordRow(
            id: String,
            uid: String,
            watchedSec: Int,
            completionPct: Double,
            stoppedMs: Long,
            mediaType: String?,
            decision: EffectiveStreamDecision,
        ) {
            if (totalPlays == 0L) {
                lastUserId = uid
                lastWatchedAtMs = stoppedMs
            }
            if (recentIds.size < recentLimit) {
                recentIds += id
            }
            totalPlays++
            uniqueUsers += uid
            totalWatchDurationSec += watchedSec.toLong()
            if (MediaPlaybackSemantics.supportsCompletionPercent(mediaType)) {
                completionEligiblePlays++
                completionSum += completionPct
            }
            when (decision) {
                EffectiveStreamDecision.DIRECT_PLAY -> directPlayCount++
                EffectiveStreamDecision.DIRECT_STREAM -> directStreamCount++
                EffectiveStreamDecision.AUDIO_TRANSCODE -> {
                    transcodeCount++
                    audioTranscodeCount++
                }
                EffectiveStreamDecision.HW_TRANSCODE -> {
                    transcodeCount++
                    hwTranscodeCount++
                }
                EffectiveStreamDecision.SW_TRANSCODE -> {
                    transcodeCount++
                    swTranscodeCount++
                }
                EffectiveStreamDecision.UNKNOWN -> Unit
            }
        }

        fun toSummary(
            uniqueUsersCount: Int,
            lastWatchedUsername: String?,
        ): MediaPlaySummary {
            val avgCompletionPercent =
                if (completionEligiblePlays > 0L) {
                    ((completionSum / completionEligiblePlays) * COMPLETION_ROUNDING_SCALE).roundToLong() / COMPLETION_ROUNDING_SCALE
                } else {
                    null
                }
            return MediaPlaySummary(
                totalPlays = totalPlays,
                uniqueUsers = uniqueUsersCount,
                lastWatchedAtMs = lastWatchedAtMs,
                lastWatchedUserId = lastUserId,
                lastWatchedUsername = lastWatchedUsername,
                avgCompletionPercent = avgCompletionPercent,
                directPlayCount = directPlayCount,
                directStreamCount = directStreamCount,
                transcodeCount = transcodeCount,
                hwTranscodeCount = hwTranscodeCount,
                swTranscodeCount = swTranscodeCount,
                audioTranscodeCount = audioTranscodeCount,
                totalWatchDurationSec = totalWatchDurationSec,
            )
        }
    }

    private fun classifySummaryRowDecision(row: org.jetbrains.exposed.v1.core.ResultRow): EffectiveStreamDecision =
        classifyStreamDecision(
            streamDecision = row[HistoryStreamProfileDimTable.streamDecision],
            videoDecision = row[HistoryStreamProfileDimTable.videoDecision],
            audioDecision = row[HistoryStreamProfileDimTable.audioDecision],
            hwTranscode = row[HistoryStreamProfileDimTable.hwTranscode],
            mediaType = row[HistoryStreamProfileDimTable.mediaType],
        )

    private fun loadRecentPlaysByIds(recentIds: List<String>): List<PlaybackHistoryRecord> {
        if (recentIds.isEmpty()) return emptyList()
        val byId =
            playbackHistoryWithDimensions()
                .selectAll()
                .where { PlaybackHistoryTable.id inList recentIds }
                .associate { row ->
                    val record = row.toPlaybackHistoryRecord()
                    record.id to record
                }
        return recentIds.mapNotNull { byId[it] }
    }

    private fun countDeduplicatedUsers(uniqueUsers: Set<String>): Int {
        if (uniqueUsers.isEmpty()) return 0
        val linksByMediaUser =
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                .where { AuthAccountMediaUsersTable.mediaUserId inList uniqueUsers }
                .associate { it[AuthAccountMediaUsersTable.mediaUserId] to it[AuthAccountMediaUsersTable.accountId] }
        return uniqueUsers
            .mapTo(hashSetOf()) { rawUserId -> linksByMediaUser[rawUserId] ?: rawUserId }
            .size
    }

    private fun resolveLastWatchedUsername(lastUserId: String?): String? =
        lastUserId?.let { uid ->
            UsersTable
                .select(UsersTable.alias, UsersTable.displayName, UsersTable.username)
                .where { UsersTable.id eq uid }
                .singleOrNull()
                ?.let { userRow ->
                    userRow[UsersTable.alias]?.takeIf { it.isNotBlank() }
                        ?: userRow[UsersTable.displayName]?.takeIf { it.isNotBlank() }
                        ?: userRow[UsersTable.username]
                }
        }

    private fun buildMediaMatchPredicate(criteria: MediaPlayMatchCriteria): Op<Boolean>? =
        when (criteria) {
            is MediaPlayMatchCriteria.ExactItem ->
                criteria.ratingKey.trim().takeIf { it.isNotEmpty() }?.let { PlaybackHistoryTable.ratingKey eq it }
            is MediaPlayMatchCriteria.Show -> buildShowPredicate(criteria)
            is MediaPlayMatchCriteria.Season -> buildSeasonPredicate(criteria)
            is MediaPlayMatchCriteria.Album -> buildAlbumPredicate(criteria)
            is MediaPlayMatchCriteria.Artist -> buildArtistPredicate(criteria)
        }

    private fun buildShowPredicate(criteria: MediaPlayMatchCriteria.Show): Op<Boolean>? {
        val showKey = criteria.showRatingKey.trim().takeIf { it.isNotEmpty() }
        val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
        val episodeMatch =
            listOfNotNull(
                showKey?.let(::cachedGrandparentMatch),
                seriesTitle?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = episodeMatch?.let { (HistoryMediaDimTable.mediaType eq "episode") and it }
        return listOfNotNull(
            showKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun buildSeasonPredicate(criteria: MediaPlayMatchCriteria.Season): Op<Boolean>? {
        val seasonKey = criteria.seasonRatingKey.trim().takeIf { it.isNotEmpty() }
        val showKey = criteria.showRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
        val seasonTitle = criteria.seasonTitle?.trim()?.takeIf { it.isNotEmpty() }

        val seriesMatch =
            listOfNotNull(
                showKey?.let(::cachedGrandparentMatch),
                seriesTitle?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }

        val seasonFilter =
            criteria.seasonIndex?.let { HistoryMediaDimTable.parentIndex eq it }
                ?: seasonTitle?.let { HistoryMediaDimTable.parentTitle.lowerCase() eq it.lowercase() }

        val childCondition =
            if (seriesMatch != null && seasonFilter != null) {
                (HistoryMediaDimTable.mediaType eq "episode") and seriesMatch and seasonFilter
            } else {
                null
            }

        return listOfNotNull(
            seasonKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    internal fun buildAlbumPredicate(criteria: MediaPlayMatchCriteria.Album): Op<Boolean>? {
        val albumKey = criteria.albumRatingKey.trim().takeIf { it.isNotEmpty() }
        val albumTitle = criteria.albumTitle?.trim()?.takeIf { it.isNotEmpty() }
        val artistKey = criteria.artistRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }

        val cachedTrackMatch =
            if (albumTitle != null && artistKey != null) {
                exists(
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                                (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey) and
                                (MediaItemsCacheTable.mediaType eq "track") and
                                (MediaItemsCacheTable.grandparentRatingKey eq artistKey) and
                                (MediaItemsCacheTable.parentTitle.lowerCase() eq albumTitle.lowercase())
                        },
                )
            } else {
                null
            }

        val titleTrackMatch =
            albumTitle?.let { album ->
                val albumCond =
                    HistoryMediaDimTable.parentTitle.isNotNull() and
                        (HistoryMediaDimTable.parentTitle.lowerCase() eq album.lowercase())
                if (artistName != null && !isCompilationArtistName(artistName)) {
                    albumCond and
                        HistoryMediaDimTable.grandparentTitle.isNotNull() and
                        (HistoryMediaDimTable.grandparentTitle.lowerCase() eq artistName.lowercase())
                } else {
                    albumCond
                }
            }

        val trackMatch = listOfNotNull(cachedTrackMatch, titleTrackMatch).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
        return listOfNotNull(
            albumKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun buildArtistPredicate(criteria: MediaPlayMatchCriteria.Artist): Op<Boolean>? {
        val artistKey = criteria.artistRatingKey.trim().takeIf { it.isNotEmpty() }
        val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }
        val trackMatch =
            listOfNotNull(
                artistKey?.let(::cachedGrandparentMatch),
                artistName?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
        return listOfNotNull(
            artistKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun cachedGrandparentMatch(grandparentKey: String): Op<Boolean> =
        exists(
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.ratingKey)
                .where {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey) and
                        (MediaItemsCacheTable.grandparentRatingKey eq grandparentKey)
                },
        )

    override suspend fun listRecentByUser(
        userId: String,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>> =
        readDatabase.exposedReadQuery("playback_history_list_recent_by_user") {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) {
                emptyList()
            } else {
                playbackHistoryWithDimensions()
                    .selectAll()
                    .where { PlaybackHistoryTable.userId eq userId }
                    .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                    .limit(safeLimit)
                    .map { it.toPlaybackHistoryRecord() }
            }
        }

    override suspend fun listRecentByUsers(
        userIds: Set<String>,
        serverId: String?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>> {
        val safeLimit = limit.coerceAtLeast(0)
        if (userIds.isEmpty() || safeLimit == 0) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_recent_by_users") {
            val condition =
                if (userIds.size == 1) {
                    (PlaybackHistoryTable.userId eq userIds.single()).onServer(serverId)
                } else {
                    // An IN list cannot be read in idx_playback_history_user_stopped order, so the database would sort
                    // every play of every profile. The overall latest plays are among each profile's own latest ones.
                    val candidateIds =
                        userIds.flatMap { userId ->
                            PlaybackHistoryTable
                                .select(PlaybackHistoryTable.id)
                                .where { (PlaybackHistoryTable.userId eq userId).onServer(serverId) }
                                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                                .limit(safeLimit)
                                .map { it[PlaybackHistoryTable.id] }
                        }
                    if (candidateIds.isEmpty()) return@exposedReadQuery emptyList()
                    PlaybackHistoryTable.id inList candidateIds
                }
            // Ordered by the database, not merged here, so ties fall in its collation as they always have
            playbackHistoryWithDimensions()
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(safeLimit)
                .map { it.toPlaybackHistoryRecord() }
        }
    }

    override suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>> {
        if (userIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_summarize_user_breakdown") {
            val jdbc = connection.connection as Connection
            val cast = SqlDialectOps.forConnection(jdbc).bigintCastSuffix
            val clauses = mutableListOf<String>()
            val params = mutableListOf<Any>()
            appendInClause(clauses, params, "ph.user_id", userIds)
            serverId?.let {
                clauses += "ph.server_id = ?"
                params += it
            }
            val sql =
                """
                SELECT ph.server_id,
                       ph.device_dim_id,
                       ph.stream_profile_dim_id,
                       m.library_section_key,
                       COUNT(*)$cast,
                       COALESCE(SUM(ph.watched_duration_sec)$cast, 0)
                FROM playback_history ph
                JOIN history_media_dim m ON m.id = ph.media_dim_id
                WHERE ${clauses.joinToString(" AND ")}
                GROUP BY ph.server_id, ph.device_dim_id, ph.stream_profile_dim_id, m.library_section_key
                """.trimIndent()
            val grouped = ArrayList<UserBreakdownDimAggregate>()
            jdbc.prepareStatement(sql).use { stmt ->
                bindParams(stmt, params, startIndex = 1)
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        grouped +=
                            UserBreakdownDimAggregate(
                                serverId = rs.getString(1),
                                deviceDimId = rs.getInt(2),
                                streamProfileDimId = rs.getInt(3),
                                librarySectionKey = rs.getString(4),
                                playCount = rs.getLong(5),
                                watchDurationSec = rs.getLong(6),
                            )
                    }
                }
            }
            if (grouped.isEmpty()) return@exposedReadQuery emptyList()
            val devices = dimensionStore.loadDevicesByIds(grouped.mapTo(HashSet()) { it.deviceDimId })
            val profiles = dimensionStore.loadStreamProfilesByIds(grouped.mapTo(HashSet()) { it.streamProfileDimId })
            grouped.map { agg ->
                val device = devices.getValue(agg.deviceDimId)
                val profile = profiles.getValue(agg.streamProfileDimId).key
                UserPlaybackBreakdownRow(
                    clientName = device.playerProduct ?: device.playerName,
                    playerPlatform = device.playerPlatform,
                    streamDecision = profile.streamDecision,
                    hwTranscode = profile.hwTranscode,
                    librarySectionKey = agg.librarySectionKey,
                    playCount = agg.playCount,
                    watchDurationSec = agg.watchDurationSec,
                    playerProduct = device.playerProduct,
                    playerName = device.playerName,
                    mediaType = profile.mediaType,
                    videoDecision = profile.videoDecision,
                    audioDecision = profile.audioDecision,
                    serverId = agg.serverId,
                )
            }
        }
    }

    override suspend fun summarizeByLibrarySection(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, LibrarySectionPlaySummary>> =
        summarizeByLibrarySections(tenantScope = TenantScope.AllUsers, serverId = serverId).map { byServerAndSection ->
            byServerAndSection.entries.associate { (key, summary) -> key.second to summary }
        }

    override suspend fun summarizeByLibrarySections(
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, LibrarySectionPlaySummary>> {
        if (tenantScope.isFailClosedEmpty) {
            return Either.Right(emptyMap())
        }
        return readDatabase.exposedReadQuery("playback_history_summarize_by_library_sections") {
            val predicates =
                mutableListOf(
                    "m.library_section_key IS NOT NULL",
                    "m.library_section_key <> ''",
                )
            val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
            if (serverId != null) {
                predicates += "p.server_id = ?"
                args += TextColumnType() to serverId
            }
            when (tenantScope) {
                TenantScope.AllUsers -> Unit
                is TenantScope.Users -> {
                    val placeholders = tenantScope.userIds.joinToString(",") { "?" }
                    predicates += "p.user_id IN ($placeholders)"
                    for (uid in tenantScope.userIds) {
                        args += TextColumnType() to uid
                    }
                }
            }
            val whereClause = predicates.joinToString("\n                      AND ")
            val sql =
                """
                WITH filtered AS (
                    SELECT
                        p.server_id,
                        m.library_section_key,
                        p.watched_duration_sec,
                        p.started_at_ms,
                        p.stopped_at_ms,
                        p.id,
                        m.rating_key,
                        m.media_type,
                        m.title,
                        m.grandparent_title
                    FROM playback_history p
                    JOIN history_media_dim m ON m.id = p.media_dim_id
                    WHERE $whereClause
                ),
                agg AS (
                    SELECT
                        server_id,
                        library_section_key,
                        COUNT(*) AS plays,
                        COALESCE(SUM(watched_duration_sec), 0) AS duration_sec
                    FROM filtered
                    GROUP BY server_id, library_section_key
                ),
                latest AS (
                    SELECT
                        server_id,
                        library_section_key,
                        started_at_ms,
                        rating_key,
                        media_type,
                        title,
                        grandparent_title,
                        ROW_NUMBER() OVER (
                            PARTITION BY server_id, library_section_key
                            ORDER BY started_at_ms DESC, stopped_at_ms DESC, id DESC
                        ) AS rn
                    FROM filtered
                )
                SELECT
                    a.server_id,
                    a.library_section_key,
                    a.plays,
                    a.duration_sec,
                    l.started_at_ms,
                    l.rating_key,
                    l.media_type,
                    l.title,
                    l.grandparent_title
                FROM agg a
                JOIN latest l
                  ON l.server_id = a.server_id
                 AND l.library_section_key = a.library_section_key
                 AND l.rn = 1
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                val result = LinkedHashMap<Pair<String, String>, LibrarySectionPlaySummary>()
                while (rs.next()) {
                    val rowServerId = rs.getString("server_id")
                    val sectionKey = rs.getString("library_section_key")
                    result[rowServerId to sectionKey] =
                        LibrarySectionPlaySummary(
                            sectionKey = sectionKey,
                            plays = rs.getLong("plays"),
                            durationSec = rs.getLong("duration_sec"),
                            lastStartedAtMs = rs.getLong("started_at_ms"),
                            lastRatingKey = rs.getString("rating_key"),
                            lastMediaType = rs.getString("media_type"),
                            lastTitle = rs.getString("title"),
                            lastGrandparentTitle = rs.getString("grandparent_title"),
                        )
                }
                result
            }.orEmpty()
        }
    }

    private fun Op<Boolean>.onServer(serverId: String?): Op<Boolean> =
        if (serverId != null) this and (PlaybackHistoryTable.serverId eq serverId) else this

    private fun buildFilterCondition(
        filter: HistoryFilter,
        includeSearchPredicate: Boolean,
        includeDecisionPredicate: Boolean,
        useSqliteFts5: Boolean,
    ): Op<Boolean> {
        val predicates = mutableListOf<Op<Boolean>>()
        filter.serverId?.let { predicates += PlaybackHistoryTable.serverId eq it }
        filter.userId?.let { predicates += PlaybackHistoryTable.userId eq it }
        filter.userIds?.takeIf { it.isNotEmpty() }?.let { predicates += PlaybackHistoryTable.userId inList it }
        filter.mediaType?.let { predicates += HistoryMediaDimTable.mediaType eq it }
        filter.librarySectionKey?.let { predicates += HistoryMediaDimTable.librarySectionKey eq it }
        if (includeDecisionPredicate) {
            filter.streamDecision?.let { predicates += buildStreamDecisionCondition(it) }
            filter.streamDecisions?.takeIf { it.isNotEmpty() }?.let { decisions ->
                predicates += decisions.map(::buildStreamDecisionCondition).reduce { acc, next -> acc or next }
            }
        }
        filter.fromMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs greaterEq it }
        filter.toMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs lessEq it }
        filter.ratingKeys?.takeIf { it.isNotEmpty() }?.let { keys ->
            predicates += buildRatingKeyInCondition(keys)
        }
        filter.grandparentRatingKeys?.takeIf { it.isNotEmpty() }?.let { grandparentKeys ->
            predicates +=
                buildGrandparentRatingKeyCondition(
                    serverId = filter.serverId,
                    grandparentKeys = grandparentKeys,
                    extraLeafKeys = filter.grandparentExtraRatingKeys,
                )
        }
        filter.librarySectionKeys?.let { predicates += HistoryMediaDimTable.librarySectionKey inList it }
        filter.mediaTypes?.let { predicates += HistoryMediaDimTable.mediaType inList it }
        filter.startedFromMs?.let { predicates += PlaybackHistoryTable.startedAtMs greaterEq it }
        filter.startedBeforeMs?.let { predicates += PlaybackHistoryTable.startedAtMs less it }
        if (includeSearchPredicate) {
            filter.q?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                predicates += buildMediaDimSearchCondition(queryText = raw, useSqliteFts5 = useSqliteFts5)
            }
        }

        return if (predicates.isEmpty()) {
            Op.TRUE
        } else {
            predicates.reduce { acc, next -> acc and next }
        }
    }

    private fun buildRatingKeyInCondition(keys: Set<String>): Op<Boolean> {
        val chunks = keys.chunked(QUERY_KEY_CHUNK_SIZE)
        return if (chunks.size == 1) {
            PlaybackHistoryTable.ratingKey inList chunks.first()
        } else {
            chunks.map<List<String>, Op<Boolean>> { PlaybackHistoryTable.ratingKey inList it }.reduce { acc, next -> acc or next }
        }
    }

    private fun buildGrandparentRatingKeyCondition(
        serverId: String?,
        grandparentKeys: Set<String>,
        extraLeafKeys: Set<String>?,
    ): Op<Boolean> {
        val directKeys =
            if (extraLeafKeys.isNullOrEmpty()) {
                grandparentKeys
            } else {
                LinkedHashSet<String>(grandparentKeys.size + extraLeafKeys.size).apply {
                    addAll(grandparentKeys)
                    addAll(extraLeafKeys)
                }
            }
        val directCondition = buildRatingKeyInCondition(directKeys)
        val gpKeyCondition =
            grandparentKeys
                .chunked(QUERY_KEY_CHUNK_SIZE)
                .map<List<String>, Op<Boolean>> { MediaItemsCacheTable.grandparentRatingKey inList it }
                .reduce { acc, next -> acc or next }
        val cachedLeafCondition =
            if (serverId != null) {
                PlaybackHistoryTable.ratingKey inSubQuery
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where { (MediaItemsCacheTable.serverId eq serverId) and gpKeyCondition }
            } else {
                exists(
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                                (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey) and
                                gpKeyCondition
                        },
                )
            }
        return directCondition or cachedLeafCondition
    }

    internal fun buildStreamDecisionCondition(decision: String): Op<Boolean> =
        when (decision.trim().lowercase()) {
            "direct_stream" -> {
                val videoCopiedOrNonTrackNull =
                    (
                        HistoryStreamProfileDimTable.videoDecision.isNotNull() and
                            (HistoryStreamProfileDimTable.videoDecision.lowerCase() inList DIRECT_STREAM_TRACK_FILTER_VALUES)
                    ) or
                        (
                            HistoryStreamProfileDimTable.videoDecision.isNull() and
                                (HistoryStreamProfileDimTable.mediaType.lowerCase() neq "track")
                        )
                val audioOnlyVideoDirectStream =
                    (HistoryStreamProfileDimTable.streamDecision eq "transcode") and
                        HistoryStreamProfileDimTable.audioDecision.isNotNull() and
                        (HistoryStreamProfileDimTable.audioDecision.lowerCase() eq "transcode") and
                        videoCopiedOrNonTrackNull
                (HistoryStreamProfileDimTable.streamDecision eq "direct_stream") or audioOnlyVideoDirectStream
            }
            "audio_transcode" ->
                (HistoryStreamProfileDimTable.streamDecision eq "transcode") and
                    (HistoryStreamProfileDimTable.mediaType.lowerCase() eq "track") and
                    (
                        HistoryStreamProfileDimTable.videoDecision.isNull() or
                            (HistoryStreamProfileDimTable.videoDecision.lowerCase() neq "transcode")
                    )
            "transcode" -> {
                val notVideoCopyAudioOnly =
                    HistoryStreamProfileDimTable.audioDecision.isNull() or
                        (HistoryStreamProfileDimTable.audioDecision.lowerCase() neq "transcode") or
                        (
                            HistoryStreamProfileDimTable.videoDecision.isNotNull() and
                                (HistoryStreamProfileDimTable.videoDecision.lowerCase() notInList DIRECT_STREAM_TRACK_FILTER_VALUES)
                        ) or
                        (
                            HistoryStreamProfileDimTable.videoDecision.isNull() and
                                (HistoryStreamProfileDimTable.mediaType.lowerCase() eq "track")
                        )
                (HistoryStreamProfileDimTable.streamDecision eq "transcode") and notVideoCopyAudioOnly
            }
            "hw_transcode" ->
                buildVideoTranscodeCondition() and (HistoryStreamProfileDimTable.hwTranscode eq true)
            "sw_transcode" ->
                buildVideoTranscodeCondition() and (HistoryStreamProfileDimTable.hwTranscode eq false)
            else -> HistoryStreamProfileDimTable.streamDecision eq decision
        }

    private fun buildVideoTranscodeCondition(): Op<Boolean> {
        val notAudioOnlyConversion =
            HistoryStreamProfileDimTable.audioDecision.isNull() or
                (HistoryStreamProfileDimTable.audioDecision.lowerCase() neq "transcode") or
                (
                    HistoryStreamProfileDimTable.videoDecision.isNotNull() and
                        (HistoryStreamProfileDimTable.videoDecision.lowerCase() notInList DIRECT_STREAM_TRACK_FILTER_VALUES)
                )
        val notAudioTrackOnly =
            (HistoryStreamProfileDimTable.mediaType.lowerCase() neq "track") or
                (
                    HistoryStreamProfileDimTable.videoDecision.isNotNull() and
                        (HistoryStreamProfileDimTable.videoDecision.lowerCase() eq "transcode")
                )
        return (HistoryStreamProfileDimTable.streamDecision eq "transcode") and notAudioOnlyConversion and notAudioTrackOnly
    }

}

private fun isUnfilteredFirstDescPage(
    condition: Op<Boolean>,
    activeCursor: HistoryCursor?,
    effectiveOffset: Int,
    safeLimit: Int,
    filter: HistoryFilter,
): Boolean {
    val isFirstDefaultSlice = condition == Op.TRUE && activeCursor == null && effectiveOffset == 0
    val isDescStoppedOrder =
        safeLimit > 0 &&
            filter.sortBy == HistorySortField.STOPPED_AT &&
            filter.sortDir == HistorySortDirection.DESC
    return isFirstDefaultSlice && isDescStoppedOrder
}

internal class PostFilteredPageCollector(
    private val safeLimit: Int,
    private val effectiveOffset: Int,
    private val supportsCursor: Boolean,
    private val activeCursor: HistoryCursor?,
    private val cursorMode: Boolean,
    private val sortDir: HistorySortDirection,
    private val includeTotal: Boolean,
) {
    private val pageItems = if (safeLimit > 0) ArrayList<PlaybackHistoryRecord>(safeLimit) else mutableListOf()
    private val endExclusive = effectiveOffset.toLong() + safeLimit.toLong()
    private var totalCount = 0L
    private var hasMore = false

    fun acceptAndCheckStop(record: PlaybackHistoryRecord): Boolean {
        val pastCursor = activeCursor == null || matchesCursor(record, activeCursor, sortDir)
        if (pastCursor && safeLimit > 0) {
            recordVisibleItem(record)
        }
        totalCount++
        return canStopEarly()
    }

    private fun recordVisibleItem(record: PlaybackHistoryRecord) {
        if (cursorMode) {
            if (pageItems.size < safeLimit) {
                pageItems += record
            } else {
                hasMore = true
            }
            return
        }
        if (totalCount >= effectiveOffset.toLong() && totalCount < endExclusive) {
            pageItems += record
        } else if (supportsCursor && totalCount == endExclusive) {
            hasMore = true
        }
    }

    private fun canStopEarly(): Boolean {
        if (includeTotal) return false
        if (cursorMode) return safeLimit == 0 || hasMore
        return hasMore || (!supportsCursor && totalCount >= endExclusive)
    }

    fun toHistoryPage(): HistoryPage {
        val nextCursor =
            if (supportsCursor && hasMore) {
                pageItems.lastOrNull()?.let { HistoryCursor(it.stoppedAtMs, it.id) }
            } else {
                null
            }
        return HistoryPage(
            items = pageItems,
            totalCount = if (includeTotal) totalCount else 0L,
            limit = safeLimit,
            offset = effectiveOffset,
            nextCursor = nextCursor,
        )
    }
}

private sealed interface KnownLatestStoppedAt {
    data object Unknown : KnownLatestStoppedAt

    data class Known(
        val stoppedAtMs: Long?,
    ) : KnownLatestStoppedAt
}

private fun isCountEligibleForRollups(filter: HistoryFilter): Boolean {
    val hasMediaOrTimeFilters =
        filter.mediaType != null ||
            !filter.mediaTypes.isNullOrEmpty() ||
            filter.librarySectionKey != null ||
            !filter.librarySectionKeys.isNullOrEmpty() ||
            filter.fromMs != null ||
            filter.toMs != null ||
            filter.startedFromMs != null ||
            filter.startedBeforeMs != null ||
            !filter.ratingKeys.isNullOrEmpty() ||
            !filter.grandparentRatingKeys.isNullOrEmpty() ||
            !filter.q.isNullOrBlank()
    val hasStreamOrDeviceFilters =
        filter.streamDecision != null ||
            !filter.streamDecisions.isNullOrEmpty() ||
            filter.transcodeCause != null ||
            !filter.transcodeCauses.isNullOrEmpty() ||
            filter.player != null ||
            !filter.players.isNullOrEmpty() ||
            filter.platform != null ||
            !filter.platforms.isNullOrEmpty()
    return !hasMediaOrTimeFilters && !hasStreamOrDeviceFilters
}

private fun resolveEffectiveRollupCountUserIds(filter: HistoryFilter): Set<String>? {
    val single = filter.userId
    val many = filter.userIds
    return when {
        single != null && many != null -> if (single in many) setOf(single) else emptySet()
        single != null -> setOf(single)
        else -> many
    }
}

private fun buildCursorCondition(
    cursor: HistoryCursor,
    sortDir: HistorySortDirection,
): Op<Boolean> =
    when (sortDir) {
        HistorySortDirection.DESC ->
            (PlaybackHistoryTable.stoppedAtMs lessEq cursor.stoppedAtMs) and
                (
                    (PlaybackHistoryTable.stoppedAtMs less cursor.stoppedAtMs) or
                        (PlaybackHistoryTable.id greater cursor.id)
                )
        HistorySortDirection.ASC ->
            (PlaybackHistoryTable.stoppedAtMs greaterEq cursor.stoppedAtMs) and
                (
                    (PlaybackHistoryTable.stoppedAtMs greater cursor.stoppedAtMs) or
                        (PlaybackHistoryTable.id greater cursor.id)
                )
    }

internal fun matchesCursor(
    record: PlaybackHistoryRecord,
    cursor: HistoryCursor,
    sortDir: HistorySortDirection,
): Boolean =
    when (sortDir) {
        HistorySortDirection.DESC ->
            record.stoppedAtMs < cursor.stoppedAtMs ||
                (record.stoppedAtMs == cursor.stoppedAtMs && record.id > cursor.id)
        HistorySortDirection.ASC ->
            record.stoppedAtMs > cursor.stoppedAtMs ||
                (record.stoppedAtMs == cursor.stoppedAtMs && record.id > cursor.id)
    }

private data class UserBreakdownDimAggregate(
    val serverId: String,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val librarySectionKey: String?,
    val playCount: Long,
    val watchDurationSec: Long,
)

private object NormalizedDevicePlayerExpression : ExpressionWithColumnType<String>() {
    override val columnType: IColumnType<String> = TextColumnType()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder.append(
            "LOWER(COALESCE(NULLIF(TRIM(history_device_dim.player_product), ''), " +
                "NULLIF(TRIM(history_device_dim.player_name), ''), 'Unknown'))",
        )
    }
}

private class ParsedPostFilters(
    val transcodeCauseSets: List<Set<TranscodeCause>>,
    val playerSets: List<Set<String>>,
    val platformSets: List<Set<String>>,
    val isImpossible: Boolean,
) {
    fun matchesPostFilter(
        record: PlaybackHistoryRecord,
        checkCauses: Boolean,
        checkPlatforms: Boolean,
    ): Boolean {
        if (checkCauses && transcodeCauseSets.isNotEmpty()) {
            val actual =
                if (!record.transcodeCauses.isNullOrBlank()) {
                    TranscodeCauseClassifier.parsePersistedCauses(record.transcodeCauses)
                } else {
                    TranscodeCauseClassifier.classify(record.streamTech, record.media.mediaType).causes
                }
            for (expected in transcodeCauseSets) {
                if (actual.none { it in expected }) return false
            }
        }
        if (checkPlatforms && platformSets.isNotEmpty()) {
            val actualPlatform =
                normalizePlatformKey(
                    playerPlatform = record.player.playerPlatform,
                    playerProduct = record.player.playerProduct,
                    playerName = record.player.playerName,
                ).lowercase()
            for (expected in platformSets) {
                if (actualPlatform !in expected) return false
            }
        }
        return true
    }

    companion object {
        fun from(filter: HistoryFilter): ParsedPostFilters {
            var impossible = false
            val causeSets = mutableListOf<Set<TranscodeCause>>()
            for (raw in listOfNotNull(filter.transcodeCause?.let(::listOf), filter.transcodeCauses)) {
                val trimmed = raw.mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
                if (trimmed.isEmpty()) continue
                val parsed = trimmed.mapNotNull { TranscodeCause.fromCode(it) }.toSet()
                if (parsed.isEmpty()) {
                    impossible = true
                } else {
                    causeSets += parsed
                }
            }
            val playerSets =
                listOfNotNull(filter.player?.let(::listOf), filter.players)
                    .map { raw -> raw.mapNotNull { it.trim().lowercase().takeIf { s -> s.isNotEmpty() } }.toSet() }
                    .filter { it.isNotEmpty() }
            val platformSets =
                listOfNotNull(filter.platform?.let(::listOf), filter.platforms)
                    .map { raw -> raw.mapNotNull { it.trim().lowercase().takeIf { s -> s.isNotEmpty() } }.toSet() }
                    .filter { it.isNotEmpty() }
            return ParsedPostFilters(
                transcodeCauseSets = causeSets,
                playerSets = playerSets,
                platformSets = platformSets,
                isImpossible = impossible,
            )
        }
    }
}

private fun buildProfileTranscodeCauseSqlCondition(causes: Set<TranscodeCause>): Op<Boolean> {
    val codes = causes.map { it.code }.distinct()
    val secondaryMatch =
        codes
            .map { causeCode ->
                val escaped = escapeLikePattern(causeCode)
                (HistoryStreamProfileDimTable.transcodeCauses eq causeCode) or
                    (HistoryStreamProfileDimTable.transcodeCauses like LikePattern("$escaped,%", escapeChar = '\\')) or
                    (HistoryStreamProfileDimTable.transcodeCauses like LikePattern("%,$escaped", escapeChar = '\\')) or
                    (HistoryStreamProfileDimTable.transcodeCauses like LikePattern("%,$escaped,%", escapeChar = '\\'))
            }.reduce { acc, next -> acc or next }
    val persistedMatch = (HistoryStreamProfileDimTable.primaryTranscodeCause inList codes) or secondaryMatch
    val causeMatch = HistoryStreamProfileDimTable.transcodeCauses.isNull() or persistedMatch
    return (HistoryStreamProfileDimTable.streamDecision.lowerCase() neq "direct_play") and
        (HistoryStreamProfileDimTable.streamDecision.lowerCase() neq "directplay") and
        causeMatch
}

private fun scanSummaryByMediaDimIdsJdbc(
    jdbc: Connection,
    mediaDimIds: List<Long>,
    serverId: String?,
    tenantScope: TenantScope,
    onRow: (String, String, Int, Double, Long, String?, EffectiveStreamDecision) -> Unit,
) {
    if (tenantScope.isFailClosedEmpty) return
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendLongInClause(clauses, params, "ph.media_dim_id", mediaDimIds)
    serverId?.let {
        clauses += "ph.server_id = ?"
        params += it
    }
    appendInClause(clauses, params, "ph.user_id", tenantScope.toUserIdsOrNull())
    val sql =
        """
        SELECT ph.id,
               ph.user_id,
               ph.watched_duration_sec,
               ph.completion_percent,
               ph.stopped_at_ms,
               s.media_type,
               s.stream_decision,
               s.video_decision,
               s.audio_decision,
               s.hw_transcode
        FROM playback_history ph
        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
        WHERE ${clauses.joinToString(" AND ")}
        ORDER BY ph.stopped_at_ms DESC, ph.id ASC
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = STATS_STREAM_FETCH_SIZE
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(6)
                onRow(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getInt(3),
                    rs.getDouble(4),
                    rs.getLong(5),
                    mediaType,
                    classifyStreamDecision(
                        streamDecision = rs.getString(7),
                        videoDecision = rs.getString(8),
                        audioDecision = rs.getString(9),
                        hwTranscode = rs.getBoolean(10),
                        mediaType = mediaType,
                    ),
                )
            }
        }
    }
}

private fun appendInClause(
    clauses: MutableList<String>,
    params: MutableList<Any>,
    column: String,
    values: Collection<String>?,
) {
    if (values.isNullOrEmpty()) return
    if (values.size == 1) {
        clauses += "$column = ?"
        params += values.first()
    } else {
        val sorted = values.sorted()
        clauses += "$column IN (${sorted.joinToString(",") { "?" }})"
        params.addAll(sorted)
    }
}

private fun appendLongInClause(
    clauses: MutableList<String>,
    params: MutableList<Any>,
    column: String,
    values: Collection<Long>,
) {
    if (values.isEmpty()) return
    if (values.size == 1) {
        clauses += "$column = ?"
        params += values.first()
    } else {
        clauses += "$column IN (${values.joinToString(",") { "?" }})"
        params.addAll(values)
    }
}

private fun ResultSet.toJoinedMediaPlayRow(colOffset: Int): MediaPlayRow =
    MediaPlayRow(
        userId = getString(colOffset + 1),
        mediaType = getString(colOffset + 2),
        ratingKey = getString(colOffset + 3),
        title = getString(colOffset + 4),
        grandparentTitle = getString(colOffset + 5),
        year = getNullableInt(colOffset + 6),
        thumbPath = getString(colOffset + 7),
        sectionKey = getString(colOffset + 8)?.takeIf { it.isNotBlank() } ?: getString(colOffset + 9),
        grandparentRatingKey = getString(colOffset + 10),
        watchedDurationSec = getInt(colOffset + 11),
        startedAtMs = getLong(colOffset + 12),
        stoppedAtMs = getLong(colOffset + 13),
    )
