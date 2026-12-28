@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.TenantScope
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.escapeLikePattern
import app.hononeko.miru.persistence.exposedReadQuery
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
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.model.classify
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_STATE_ID
import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_VERSION
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.MonthlyDecisionRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Coalesce
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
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
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

private const val QUERY_KEY_CHUNK_SIZE = 500
private const val RECENT_USERS_UNION_CHUNK_SIZE = 100
private const val STATS_STREAM_FETCH_SIZE = 500
private const val MAX_DIM_IN_LIST_SIZE = 2_000
private val DIRECT_STREAM_TRACK_FILTER_VALUES = listOf("direct_play", "directplay", "direct_stream", "directstream", "copy")

/**
 * Exposed implementation of [HistoryReadRepository] backed strictly by [readDatabase]
 * (`exposedReadQuery`, SQLite `PRAGMA query_only = ON` read pool / PostgreSQL read pool).
 * Delegates [ImportHistoryQueryRepository] operations to [ExposedImportHistoryQueryRepository] and
 * media/summary scans to [ExposedHistoryMediaQueries].
 */
class ExposedHistoryReadRepository internal constructor(
    private val readDatabase: Database,
    private val dimensionStore: HistoryDimensionStore,
    private val importQueryRepository: ExposedImportHistoryQueryRepository,
    private val mediaQueries: ExposedHistoryMediaQueries,
) : HistoryReadRepository,
    ImportHistoryQueryRepository by importQueryRepository {
    constructor(
        readDatabase: Database,
        dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    ) : this(
        readDatabase = readDatabase,
        dimensionStore = dimensionStore,
        importQueryRepository = ExposedImportHistoryQueryRepository(readDatabase),
        mediaQueries = ExposedHistoryMediaQueries(readDatabase, dimensionStore),
    )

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
            val useSqliteFts5 = SqlDialectOps.forDatabase(readDatabase).supportsFts5TrigramSearch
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

    override suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        mediaQueries.forEachMediaPlay(serverId, mediaTypes, fromMs, userIds, onRow)

    override suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String?,
        itemRatingKey: String?,
        grandparentTitle: String?,
        mediaTypes: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        mediaQueries.forEachWatchTimePlay(serverId, userId, itemRatingKey, grandparentTitle, mediaTypes, onRow)

    override suspend fun summarizeByUser(
        userIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>> =
        mediaQueries.summarizeByUser(userIds, serverId)

    override suspend fun summarizeByRatingKey(
        ratingKey: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> =
        mediaQueries.summarizeByRatingKey(ratingKey, tenantScope, serverId)

    override suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> =
        mediaQueries.summarizeSeriesByTitle(seriesTitle, tenantScope, serverId)

    override suspend fun summarizeAndListRecent(
        criteria: MediaPlayMatchCriteria,
        tenantScope: TenantScope,
        serverId: String?,
        recentLimit: Int,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> =
        mediaQueries.summarizeAndListRecent(criteria, tenantScope, serverId, recentLimit)

    override suspend fun summarizeMediaDetailedStats(
        criteria: MediaPlayMatchCriteria,
        windowDays: List<Int>,
        nowMs: Long,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaItemDetailedStatsRecord> =
        mediaQueries.summarizeMediaDetailedStats(criteria, windowDays, nowMs, tenantScope, serverId)

    override suspend fun findLatestByRatingKey(
        ratingKey: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> =
        mediaQueries.findLatestByRatingKey(ratingKey, tenantScope, serverId)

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
                when {
                    userIds.size == 1 -> (PlaybackHistoryTable.userId eq userIds.single()).onServer(serverId)
                    userIds.size <= RECENT_USERS_UNION_CHUNK_SIZE ->
                        // Single UNION ALL subquery lets both SQLite and PostgreSQL probe idx_playback_history_user_stopped
                        // per profile and fetch the winning rows in 1 SQL round trip.
                        buildRecentByUsersUnionCondition(userIds.sorted(), serverId, safeLimit)
                    else -> {
                        val candidateIds = fetchRecentCandidateIdsByUserChunks(userIds.sorted(), serverId, safeLimit)
                        if (candidateIds.isEmpty()) return@exposedReadQuery emptyList()
                        PlaybackHistoryTable.id inList candidateIds
                    }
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

    private fun buildRecentByUsersUnionCondition(
        userIds: List<String>,
        serverId: String?,
        safeLimit: Int,
    ): Op<Boolean> =
        object : Op<Boolean>() {
            override fun toQueryBuilder(queryBuilder: QueryBuilder) {
                queryBuilder.append("playback_history.id IN (")
                appendRecentByUsersUnionBranches(queryBuilder, userIds, serverId, safeLimit)
                queryBuilder.append(")")
            }
        }

    private fun appendRecentByUsersUnionBranches(
        queryBuilder: QueryBuilder,
        userIds: List<String>,
        serverId: String?,
        safeLimit: Int,
    ) {
        userIds.forEachIndexed { idx, userId ->
            if (idx > 0) queryBuilder.append(" UNION ALL ")
            queryBuilder.append("SELECT id FROM (SELECT id FROM playback_history WHERE user_id = ")
            queryBuilder.registerArgument(TextColumnType(), userId)
            if (serverId != null) {
                queryBuilder.append(" AND server_id = ")
                queryBuilder.registerArgument(TextColumnType(), serverId)
            }
            queryBuilder.append(" ORDER BY stopped_at_ms DESC, id ASC LIMIT ")
            queryBuilder.registerArgument(IntegerColumnType(), safeLimit)
            queryBuilder.append(") AS u")
            queryBuilder.append(idx.toString())
        }
    }

    private fun org.jetbrains.exposed.v1.jdbc.JdbcTransaction.fetchRecentCandidateIdsByUserChunks(
        sortedUserIds: List<String>,
        serverId: String?,
        safeLimit: Int,
    ): List<String> {
        val candidateIds = ArrayList<String>()
        for (chunk in sortedUserIds.chunked(RECENT_USERS_UNION_CHUNK_SIZE)) {
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size * 3 + 1)
            val branches =
                chunk.mapIndexed { idx, userId ->
                    args += TextColumnType() to userId
                    if (serverId != null) {
                        args += TextColumnType() to serverId
                    }
                    args += IntegerColumnType() to safeLimit
                    val serverPredicate = if (serverId != null) " AND server_id = ?" else ""
                    """
                    SELECT id, stopped_at_ms FROM (
                        SELECT id, stopped_at_ms FROM playback_history
                        WHERE user_id = ?$serverPredicate
                        ORDER BY stopped_at_ms DESC, id ASC
                        LIMIT ?
                    ) AS u$idx
                    """.trimIndent()
                }
            args += IntegerColumnType() to safeLimit
            val sql =
                """
                SELECT id FROM (
                    ${branches.joinToString("\nUNION ALL\n")}
                ) AS chunk_top
                ORDER BY stopped_at_ms DESC, id ASC
                LIMIT ?
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    candidateIds += rs.getString(1)
                }
            }
        }
        return candidateIds
    }

    override suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>> =
        mediaQueries.summarizeUserPlaybackBreakdown(userIds, serverId)

    override suspend fun summarizeByLibrarySection(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, LibrarySectionPlaySummary>> =
        mediaQueries.summarizeByLibrarySection(serverId)

    override suspend fun summarizeByLibrarySections(
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, LibrarySectionPlaySummary>> =
        mediaQueries.summarizeByLibrarySections(tenantScope, serverId)

    internal fun buildAlbumPredicate(criteria: MediaPlayMatchCriteria.Album): Op<Boolean>? =
        mediaQueries.buildAlbumPredicate(criteria)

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
                    this += grandparentKeys
                    this += extraLeafKeys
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
