package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.analytics.http.HistoryDetailResponse
import app.hononeko.miru.analytics.http.HistoryFilterOptionsResponse
import app.hononeko.miru.analytics.http.HistoryListResponse
import app.hononeko.miru.analytics.http.toHistoryDetailResponse
import app.hononeko.miru.analytics.http.toHistoryItemDto
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.HistoryCursor
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.MediaUserIdentityCache
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.time.OffsetDateTime

private const val DEFAULT_PAGE_SIZE = 50
private const val MAX_PAGE_SIZE = 100
private const val MAX_MULTI_FILTER_VALUES = 50
private val VALID_MEDIA_TYPES = setOf("movie", "episode", "track", "clip", "live_tv")
private val VALID_DECISIONS = setOf("direct_play", "direct_stream", "audio_transcode", "transcode")

data class HistoryQueryParams(
    val serverId: String? = null,
    val userId: String? = null,
    val userIds: List<String> = emptyList(),
    val mediaType: String? = null,
    val mediaTypes: List<String> = emptyList(),
    val libraryId: String? = null,
    val decision: String? = null,
    val decisions: List<String> = emptyList(),
    val from: String? = null,
    val to: String? = null,
    val q: String? = null,
    val transcodeCause: String? = null,
    val transcodeCauses: List<String> = emptyList(),
    val player: String? = null,
    val players: List<String> = emptyList(),
    val platform: String? = null,
    val platforms: List<String> = emptyList(),
    val sortBy: String? = null,
    val sortDir: String? = null,
    val page: Int = 1,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val pageRaw: String? = null,
    val pageSizeRaw: String? = null,
    val cursor: String? = null,
    val includeTotal: Boolean = true,
    val includeTotalRaw: String? = null,
)

private data class ValidatedHistoryQuery(
    val serverId: String?,
    val userIds: Set<String>,
    val mediaTypes: Set<String>,
    val librarySectionKey: String?,
    val streamDecisions: Set<String>,
    val fromMs: Long?,
    val toMs: Long?,
    val q: String?,
    val transcodeCauses: Set<String>,
    val players: Set<String>,
    val platforms: Set<String>,
    val sortBy: HistorySortField,
    val sortDir: HistorySortDirection,
    val page: Int,
    val pageSize: Int,
    val offset: Int,
    val cursor: HistoryCursor?,
    val includeTotal: Boolean,
)

@Suppress("LongParameterList")
class HistoryQueryService(
    private val historyReadRepository: HistoryReadRepository,
    private val analyticsQueryRepository: AnalyticsQueryRepository,
    private val userRepository: UserRepository,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val libraryRepository: LibraryRepository? = null,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val identityCache: MediaUserIdentityCache? = null,
    private val analyticsTelemetry: AnalyticsQueryTelemetry? = null,
) {
    suspend fun queryHistory(
        principal: MiruPrincipal,
        params: HistoryQueryParams,
    ): Either<MiruError, HistoryListResponse> {
        val runQuery: suspend () -> Either<MiruError, HistoryListResponse> = {
            queryHistoryInternal(principal, params)
        }
        return analyticsTelemetry?.measure("history", "page", runQuery) ?: runQuery()
    }

    private suspend fun queryHistoryInternal(
        principal: MiruPrincipal,
        params: HistoryQueryParams,
    ): Either<MiruError, HistoryListResponse> =
        either {
            val validated = validateHistoryQuery(params).bind()
            for (requestedUserId in validated.userIds) {
                ViewerIdentityResolver.requireTargetViewerAccess(principal, requestedUserId).bind()
            }

            transactionRunner
                .withReadTransaction("history_query") {
                    val scopedUserIds =
                        if (validated.userIds.isNotEmpty()) {
                            ViewerIdentityResolver
                                .resolveScopedFilterUserIdsBatch(authAccountRepository, validated.userIds)
                                .bind()
                        } else if (!principal.isAdmin()) {
                            principal.linkedMediaUserIds
                        } else {
                            null
                        }

                    val filter =
                        HistoryFilter(
                            serverId = validated.serverId,
                            userId = null,
                            userIds = scopedUserIds,
                            mediaTypes = validated.mediaTypes.takeIf { it.isNotEmpty() },
                            librarySectionKey = validated.librarySectionKey,
                            streamDecisions = validated.streamDecisions.takeIf { it.isNotEmpty() },
                            fromMs = validated.fromMs,
                            toMs = validated.toMs,
                            q = validated.q,
                            transcodeCauses = validated.transcodeCauses.takeIf { it.isNotEmpty() },
                            players = validated.players.takeIf { it.isNotEmpty() },
                            platforms = validated.platforms.takeIf { it.isNotEmpty() },
                            sortBy = validated.sortBy,
                            sortDir = validated.sortDir,
                            limit = validated.pageSize,
                            offset = validated.offset,
                            cursor = validated.cursor,
                            includeTotal = validated.includeTotal,
                        )

                    val resultPage = historyReadRepository.query(filter).bind()
                    val usersById = resolveUsers(resultPage.items.map { it.userId }.distinct()).bind()
                    val serversById = loadServersById()
                    val mediaAvailability =
                        resolveMediaAvailability(
                            resultPage.items.mapTo(HashSet(resultPage.items.size)) { it.serverId to it.media.ratingKey },
                        )

                    val totalCount = if (validated.includeTotal) resultPage.totalCount else null
                    val totalPages =
                        totalCount?.let { count ->
                            if (count == 0L) {
                                0
                            } else {
                                ((count + validated.pageSize - 1L) / validated.pageSize).toInt()
                            }
                        }

                    HistoryListResponse(
                        items =
                            resultPage.items.map { item ->
                                item.toHistoryItemDto(
                                    user = usersById[item.userId],
                                    server = serversById[item.serverId],
                                    mediaAvailable = mediaAvailability[item.serverId to item.media.ratingKey],
                                )
                            },
                        page = validated.page,
                        pageSize = validated.pageSize,
                        totalCount = totalCount,
                        totalPages = totalPages,
                        nextCursor = resultPage.nextCursor?.encode(),
                    )
                }.bind()
        }

    suspend fun getFilterOptions(
        principal: MiruPrincipal,
        serverId: String? = null,
    ): Either<MiruError, HistoryFilterOptionsResponse> =
        either {
            val normalizedServerId = normalizeOptionalId(serverId)
            val scopedUserIds = if (principal.isAdmin()) null else principal.linkedMediaUserIds
            if (scopedUserIds != null && scopedUserIds.isEmpty()) {
                return@either HistoryFilterOptionsResponse(players = emptyList(), platforms = emptyList())
            }
            val dimensions =
                analyticsQueryRepository
                    .aggregateDailyDimensionStats(
                        serverId = normalizedServerId,
                        userIds = scopedUserIds,
                        fromMs = null,
                        toMs = null,
                        includeLibraries = false,
                        includeClients = true,
                        includePlayerPlatforms = false,
                    ).bind()
            val comparator =
                compareByDescending<Map.Entry<String, app.hononeko.miru.persistence.model.DimensionCountDuration>> {
                    it.value.playCount
                }.thenByDescending { it.value.watchDurationSec }
                    .thenBy { it.key }
            val players =
                dimensions.clients.entries
                    .sortedWith(comparator)
                    .mapNotNull { entry -> entry.key.trim().takeIf { it.isNotEmpty() && it != "Unknown" } }
                    .distinct()
            val platforms =
                dimensions.platforms.entries
                    .sortedWith(comparator)
                    .mapNotNull { entry -> entry.key.trim().takeIf { it.isNotEmpty() && it != "Unknown" } }
                    .distinct()
            HistoryFilterOptionsResponse(players = players, platforms = platforms)
        }

    suspend fun getHistoryDetail(
        principal: MiruPrincipal,
        id: String,
    ): Either<MiruError, HistoryDetailResponse> =
        either {
            val trimmedId = id.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError("Invalid history record id", mapOf("id" to "Must not be blank"))
            }
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                raise(MiruError.Forbidden("Access to playback history is forbidden"))
            }

            transactionRunner
                .withReadTransaction("history_detail") {
                    val record =
                        historyReadRepository.findById(trimmedId).bind()
                            ?: raise(MiruError.NotFound(resource = "Playback history", id = trimmedId))

                    principal.requireMediaUserAccess(record.userId).bind()
                    val user = resolveUsers(listOf(record.userId)).bind()[record.userId]
                    val server = mediaServerRepository?.findById(record.serverId)?.getOrNull()
                    val mediaAvailable =
                        resolveMediaAvailability(setOf(record.serverId to record.media.ratingKey))[
                            record.serverId to record.media.ratingKey,
                        ]
                    record.toHistoryDetailResponse(user = user, server = server, mediaAvailable = mediaAvailable)
                }.bind()
        }

    private suspend fun loadServersById(): Map<String, MediaServerRecord> =
        mediaServerRepository
            ?.findAll()
            ?.getOrNull()
            .orEmpty()
            .associateBy { it.id }

    private suspend fun resolveMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Map<Pair<String?, String>, Boolean> {
        if (keys.isEmpty()) return emptyMap()
        return libraryRepository?.findMediaAvailability(keys)?.getOrNull().orEmpty()
    }

    private suspend fun resolveUsers(userIds: List<String>): Either<MiruError, Map<String, UserRecord>> =
        either {
            if (userIds.isEmpty()) return@either emptyMap()
            val identities =
                ViewerIdentityResolver
                    .resolveMediaUserIdentities(
                        userRepository = userRepository,
                        authAccountRepository = authAccountRepository,
                        mediaUserIds = userIds,
                        identityCache = identityCache,
                    ).bind()
            identities.mapNotNull { (uid, identity) ->
                identity.user?.let { user ->
                    val shown = user.withShownName(identity.displayName)
                    // Only users whose user page is hidden (unlinked & deactivated) carry userDeactivated=true.
                    uid to if (identity.accountId != null && shown.isDeactivated) shown.copy(deactivatedAtMs = null) else shown
                }
            }.toMap()
        }

    private fun validateHistoryQuery(params: HistoryQueryParams): Either<MiruError.ValidationError, ValidatedHistoryQuery> =
        either {
            val fieldErrors = linkedMapOf<String, String>()

            val page = parsePositiveInt(params.pageRaw, params.page, "page", fieldErrors)
            if ("page" !in fieldErrors && page < 1) {
                fieldErrors["page"] = "Must be >= 1"
            }

            val pageSize = parsePositiveInt(params.pageSizeRaw, params.pageSize, "pageSize", fieldErrors)
            if ("pageSize" !in fieldErrors && pageSize !in 1..MAX_PAGE_SIZE) {
                fieldErrors["pageSize"] = "Must be between 1 and $MAX_PAGE_SIZE"
            }

            val userIds =
                parseMultiStringFilter(
                    single = params.userId,
                    many = params.userIds,
                    field = "userId",
                    caseInsensitiveDedupe = false,
                    fieldErrors = fieldErrors,
                )
            val mediaTypes =
                parseMultiEnumFilter(
                    single = params.mediaType,
                    many = params.mediaTypes,
                    field = "mediaType",
                    allowedValues = VALID_MEDIA_TYPES,
                    fieldErrors = fieldErrors,
                )
            val decisions =
                parseMultiEnumFilter(
                    single = params.decision,
                    many = params.decisions,
                    field = "decision",
                    allowedValues = VALID_DECISIONS,
                    fieldErrors = fieldErrors,
                )
            val transcodeCauses =
                parseMultiEnumFilter(
                    single = params.transcodeCause,
                    many = params.transcodeCauses,
                    field = "transcodeCause",
                    allowedValues = TranscodeCause.validCodes,
                    fieldErrors = fieldErrors,
                )
            val players =
                parseMultiStringFilter(
                    single = params.player,
                    many = params.players,
                    field = "player",
                    caseInsensitiveDedupe = true,
                    fieldErrors = fieldErrors,
                )
            val platforms =
                parseMultiStringFilter(
                    single = params.platform,
                    many = params.platforms,
                    field = "platform",
                    caseInsensitiveDedupe = true,
                    fieldErrors = fieldErrors,
                )

            val fromMs = parseInstantMs(params.from, "from", fieldErrors)
            val toMs = parseInstantMs(params.to, "to", fieldErrors)
            if (fromMs != null && toMs != null && fromMs > toMs) {
                fieldErrors["to"] = "Must be greater than or equal to 'from'"
            }

            val sortBy =
                params.sortBy?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    parseSortField(raw).also { parsed ->
                        if (parsed == null) {
                            fieldErrors["sortBy"] =
                                "Must be one of: stopped_at, started_at, watched_duration, completion_percent, title"
                        }
                    }
                } ?: HistorySortField.STOPPED_AT

            val sortDir =
                params.sortDir?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    parseSortDirection(raw).also { parsed ->
                        if (parsed == null) {
                            fieldErrors["sortDir"] = "Must be one of: asc, desc"
                        }
                    }
                } ?: HistorySortDirection.DESC

            val cursor = parseCursor(params, sortBy, fieldErrors)

            val offsetLong =
                if (cursor == null && "page" !in fieldErrors && "pageSize" !in fieldErrors) {
                    (page.toLong() - 1L) * pageSize.toLong()
                } else {
                    0L
                }
            if (offsetLong > Int.MAX_VALUE) {
                fieldErrors["page"] = "Page offset exceeds supported range"
            }

            val includeTotal = parseIncludeTotal(params.includeTotalRaw, params.includeTotal, fieldErrors)

            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError("Invalid history query parameters", fieldErrors)
            }

            ValidatedHistoryQuery(
                serverId = normalizeOptionalId(params.serverId),
                userIds = userIds,
                mediaTypes = mediaTypes,
                librarySectionKey = params.libraryId?.trim()?.takeIf { it.isNotEmpty() },
                streamDecisions = decisions,
                fromMs = fromMs,
                toMs = toMs,
                q = params.q?.trim()?.takeIf { it.isNotEmpty() },
                transcodeCauses = transcodeCauses,
                players = players,
                platforms = platforms,
                sortBy = sortBy,
                sortDir = sortDir,
                page = if (cursor != null) 1 else page,
                pageSize = pageSize,
                offset = offsetLong.toInt(),
                cursor = cursor,
                includeTotal = includeTotal,
            )
        }

    private fun parseMultiEnumFilter(
        single: String?,
        many: List<String>,
        field: String,
        allowedValues: Set<String>,
        fieldErrors: MutableMap<String, String>,
    ): Set<String> {
        val raw = buildRawFilterValues(single, many)
        if (raw.size > MAX_MULTI_FILTER_VALUES) {
            fieldErrors[field] = "Must contain at most $MAX_MULTI_FILTER_VALUES values"
            return emptySet()
        }
        val normalized = raw.mapTo(LinkedHashSet()) { it.lowercase() }
        if (normalized.any { it !in allowedValues }) {
            fieldErrors[field] = "Must be one of: ${allowedValues.joinToString(", ")}"
            return emptySet()
        }
        return normalized
    }

    private fun parseMultiStringFilter(
        single: String?,
        many: List<String>,
        field: String,
        caseInsensitiveDedupe: Boolean,
        fieldErrors: MutableMap<String, String>,
    ): Set<String> {
        val raw = buildRawFilterValues(single, many)
        if (raw.size > MAX_MULTI_FILTER_VALUES) {
            fieldErrors[field] = "Must contain at most $MAX_MULTI_FILTER_VALUES values"
            return emptySet()
        }
        if (!caseInsensitiveDedupe) return raw.toCollection(LinkedHashSet())
        val seen = HashSet<String>(raw.size)
        val out = LinkedHashSet<String>(raw.size)
        for (value in raw) {
            if (seen.add(value.lowercase())) {
                out += value
            }
        }
        return out
    }

    private fun buildRawFilterValues(
        single: String?,
        many: List<String>,
    ): List<String> =
        buildList(many.size + if (single != null) 1 else 0) {
            single?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            for (item in many) {
                item.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }

    private fun parseCursor(
        params: HistoryQueryParams,
        sortBy: HistorySortField,
        fieldErrors: MutableMap<String, String>,
    ): HistoryCursor? {
        val raw = params.cursor?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val decoded = HistoryCursor.decode(raw)
        if (decoded == null) {
            fieldErrors["cursor"] = "Invalid cursor"
            return null
        }
        val hasExplicitPage = !params.pageRaw.isNullOrBlank() || params.page != 1
        if (hasExplicitPage) {
            fieldErrors["cursor"] = "Cannot combine 'cursor' with 'page'"
            return null
        }
        if ("sortBy" !in fieldErrors && sortBy != HistorySortField.STOPPED_AT) {
            fieldErrors["cursor"] = "Cursor pagination is only supported when sortBy is stopped_at"
            return null
        }
        return decoded
    }

    private fun parseIncludeTotal(
        raw: String?,
        defaultValue: Boolean,
        fieldErrors: MutableMap<String, String>,
    ): Boolean {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultValue
        return when (trimmed.lowercase()) {
            "true" -> true
            "false" -> false
            else -> {
                fieldErrors["includeTotal"] = "Must be a boolean (true or false)"
                defaultValue
            }
        }
    }

    private fun parsePositiveInt(
        raw: String?,
        fallback: Int,
        field: String,
        fieldErrors: MutableMap<String, String>,
    ): Int {
        if (raw == null) return fallback
        val parsed = raw.trim().toIntOrNull()
        if (parsed == null) {
            fieldErrors[field] = "Must be an integer"
            return fallback
        }
        return parsed
    }

    private fun parseInstantMs(
        raw: String?,
        field: String,
        fieldErrors: MutableMap<String, String>,
    ): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrElse {
            fieldErrors[field] = "Must be a valid ISO-8601 timestamp"
            null
        }
    }

    private fun parseSortField(raw: String): HistorySortField? =
        when (raw.lowercase()) {
            "stopped_at", "stoppedat" -> HistorySortField.STOPPED_AT
            "started_at", "startedat" -> HistorySortField.STARTED_AT
            "watched_duration", "watchedduration" -> HistorySortField.WATCHED_DURATION
            "completion_percent", "completionpercent" -> HistorySortField.COMPLETION_PERCENT
            "title" -> HistorySortField.TITLE
            else -> null
        }

    private fun parseSortDirection(raw: String): HistorySortDirection? =
        when (raw.lowercase()) {
            "asc" -> HistorySortDirection.ASC
            "desc" -> HistorySortDirection.DESC
            else -> null
        }
}
