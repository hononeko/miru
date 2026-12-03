package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.http.HistoryDetailResponse
import app.hononeko.miru.analytics.http.HistoryListResponse
import app.hononeko.miru.analytics.http.toHistoryDetailResponse
import app.hononeko.miru.analytics.http.toHistoryItemDto
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.time.OffsetDateTime

private const val DEFAULT_PAGE_SIZE = 50
private const val MAX_PAGE_SIZE = 100
private val VALID_MEDIA_TYPES = setOf("movie", "episode", "track", "clip", "live_tv")
private val VALID_DECISIONS = setOf("direct_play", "direct_stream", "audio_transcode", "transcode")

data class HistoryQueryParams(
    val serverId: String? = null,
    val userId: String? = null,
    val mediaType: String? = null,
    val libraryId: String? = null,
    val decision: String? = null,
    val from: String? = null,
    val to: String? = null,
    val q: String? = null,
    val transcodeCause: String? = null,
    val player: String? = null,
    val platform: String? = null,
    val sortBy: String? = null,
    val sortDir: String? = null,
    val page: Int = 1,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val pageRaw: String? = null,
    val pageSizeRaw: String? = null,
)

private data class ValidatedHistoryQuery(
    val serverId: String?,
    val userId: String?,
    val mediaType: String?,
    val librarySectionKey: String?,
    val streamDecision: String?,
    val fromMs: Long?,
    val toMs: Long?,
    val q: String?,
    val transcodeCause: String?,
    val player: String?,
    val platform: String?,
    val sortBy: HistorySortField,
    val sortDir: HistorySortDirection,
    val page: Int,
    val pageSize: Int,
    val offset: Int,
)

class HistoryQueryService(
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val userRepository: UserRepository,
    private val mediaServerRepository: MediaServerRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val libraryRepository: LibraryRepository? = null,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
) {
    suspend fun queryHistory(
        principal: MiruPrincipal,
        params: HistoryQueryParams,
    ): Either<MiruError, HistoryListResponse> =
        either {
            val validated = validateHistoryQuery(params).bind()
            if (validated.userId != null) {
                ViewerIdentityResolver.requireTargetViewerAccess(principal, validated.userId).bind()
            }

            transactionRunner
                .withReadTransaction("history_query") {
                    val scopedUserIds =
                        if (validated.userId != null) {
                            ViewerIdentityResolver.resolveScopedFilterUserIds(authAccountRepository, validated.userId).bind()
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
                            mediaType = validated.mediaType,
                            librarySectionKey = validated.librarySectionKey,
                            streamDecision = validated.streamDecision,
                            fromMs = validated.fromMs,
                            toMs = validated.toMs,
                            q = validated.q,
                            transcodeCause = validated.transcodeCause,
                            player = validated.player,
                            platform = validated.platform,
                            sortBy = validated.sortBy,
                            sortDir = validated.sortDir,
                            limit = validated.pageSize,
                            offset = validated.offset,
                        )

                    val resultPage = playbackHistoryRepository.query(filter).bind()
                    val usersById = resolveUsers(resultPage.items.map { it.userId }.distinct()).bind()
                    val serversById = loadServersById()
                    val mediaAvailability =
                        resolveMediaAvailability(
                            resultPage.items.mapTo(HashSet(resultPage.items.size)) { it.serverId to it.media.ratingKey },
                        )

                    val totalPages =
                        if (resultPage.totalCount == 0L) {
                            0
                        } else {
                            ((resultPage.totalCount + validated.pageSize - 1L) / validated.pageSize).toInt()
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
                        totalCount = resultPage.totalCount,
                        totalPages = totalPages,
                    )
                }.bind()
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
                        playbackHistoryRepository.findById(trimmedId).bind()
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

            val mediaType =
                params.mediaType?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.also {
                    if (it !in VALID_MEDIA_TYPES) {
                        fieldErrors["mediaType"] = "Must be one of: ${VALID_MEDIA_TYPES.joinToString(", ")}"
                    }
                }

            val decision =
                params.decision?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.also {
                    if (it !in VALID_DECISIONS) {
                        fieldErrors["decision"] = "Must be one of: ${VALID_DECISIONS.joinToString(", ")}"
                    }
                }

            val transcodeCause =
                params.transcodeCause?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.also {
                    if (it !in TranscodeCause.validCodes) {
                        fieldErrors["transcodeCause"] = "Must be one of: ${TranscodeCause.validCodes.joinToString(", ")}"
                    }
                }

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

            val offsetLong =
                if ("page" !in fieldErrors && "pageSize" !in fieldErrors) {
                    (page.toLong() - 1L) * pageSize.toLong()
                } else {
                    0L
                }
            if (offsetLong > Int.MAX_VALUE) {
                fieldErrors["page"] = "Page offset exceeds supported range"
            }

            ensure(fieldErrors.isEmpty()) {
                MiruError.ValidationError("Invalid history query parameters", fieldErrors)
            }

            ValidatedHistoryQuery(
                serverId = normalizeOptionalId(params.serverId),
                userId = params.userId?.trim()?.takeIf { it.isNotEmpty() },
                mediaType = mediaType,
                librarySectionKey = params.libraryId?.trim()?.takeIf { it.isNotEmpty() },
                streamDecision = decision,
                fromMs = fromMs,
                toMs = toMs,
                q = params.q?.trim()?.takeIf { it.isNotEmpty() },
                transcodeCause = transcodeCause,
                player = params.player?.trim()?.takeIf { it.isNotEmpty() },
                platform = params.platform?.trim()?.takeIf { it.isNotEmpty() },
                sortBy = sortBy,
                sortDir = sortDir,
                page = page,
                pageSize = pageSize,
                offset = offsetLong.toInt(),
            )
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
