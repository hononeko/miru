package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

private const val MAX_STATS_WINDOWS = 20
private const val MAX_STATS_DAYS = 36_500
private val DEFAULT_STATS_DAYS = listOf(1, 7, 30, 0)

/**
 * Computes rolling-window and per-user playback statistics for a resolved media item
 * (live or archived), enforcing RBAC visibility via [MediaDetailsQueryService].
 */
class MediaItemStatsService(
    private val mediaDetailsQueryService: MediaDetailsQueryService,
    private val playbackHistoryRepository: HistoryReadRepository,
    private val userRepository: UserRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun getMediaStats(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        daysRaw: String? = null,
    ): Either<MiruError, MediaStatsResult> =
        either {
            val windowDays = parseStatsDays(daysRaw).bind()
            val detailsResult =
                mediaDetailsQueryService
                    .getMediaDetails(
                        principal = principal,
                        ratingKey = ratingKey,
                        serverId = serverId,
                    ).bind()
            val matchCriteria =
                when (detailsResult) {
                    is MediaDetailsResult.Live ->
                        buildLiveMediaMatchCriteria(details = detailsResult.details, fallbackRatingKey = ratingKey)
                    is MediaDetailsResult.Archived ->
                        buildArchivedResultMatchCriteria(archived = detailsResult, fallbackRatingKey = ratingKey)
                }
            val serverRecord =
                when (detailsResult) {
                    is MediaDetailsResult.Live -> detailsResult.server
                    is MediaDetailsResult.Archived -> detailsResult.server
                }
            val detailedStats =
                playbackHistoryRepository
                    .summarizeMediaDetailedStats(
                        criteria = matchCriteria,
                        windowDays = windowDays,
                        nowMs = clock(),
                        tenantScope = principal.tenantScope(),
                        serverId = detailsResult.serverId,
                    ).bind()

            val identities =
                if (userRepository != null && detailedStats.users.isNotEmpty()) {
                    ViewerIdentityResolver
                        .resolveMediaUserIdentities(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            mediaUserIds = detailedStats.users.map { it.userId }.distinct(),
                        ).bind()
                } else {
                    emptyMap()
                }

            val userEntries =
                detailedStats.users.map { stat ->
                    val identity = identities[stat.userId]
                    val user = identity?.user
                    val shown = user?.withShownName(identity.displayName)
                    val deactivated =
                        if (identity?.accountId != null) {
                            false
                        } else {
                            shown?.isDeactivated == true
                        }
                    MediaStatsUserEntry(
                        userId = stat.userId,
                        externalUserId = user?.externalUserId,
                        username = user?.username,
                        displayName = shown?.shownName ?: identity?.displayName,
                        avatarUrl = identity?.avatarUrl,
                        userDeactivated = deactivated,
                        totalPlays = stat.totalPlays,
                        totalWatchDurationSec = stat.totalWatchDurationSec,
                        lastWatchedAtMs = stat.lastWatchedAtMs,
                    )
                }

            MediaStatsResult(
                serverId = detailsResult.serverId,
                server = serverRecord,
                ratingKey = detailsResult.ratingKey,
                mediaType = detailsResult.mediaType,
                title = detailsResult.title,
                windows =
                    detailedStats.windows.map { window ->
                        MediaStatsWindowEntry(
                            days = window.days,
                            totalPlays = window.totalPlays,
                            totalWatchDurationSec = window.totalWatchDurationSec,
                        )
                    },
                users = userEntries,
                removedFromServer = detailsResult.removedFromServer,
            )
        }

    private fun parseStatsDays(daysRaw: String?): Either<MiruError.ValidationError, List<Int>> =
        either {
            val trimmed = daysRaw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either DEFAULT_STATS_DAYS
            val parts = trimmed.split(',')
            ensure(parts.size <= MAX_STATS_WINDOWS) {
                MiruError.ValidationError(
                    message = "Invalid days parameter",
                    fieldErrors = mapOf("days" to "must contain at most $MAX_STATS_WINDOWS window values"),
                )
            }
            val parsed =
                parts.map { raw ->
                    val value = raw.trim().toIntOrNull()
                    ensure(value != null && value in 0..MAX_STATS_DAYS) {
                        MiruError.ValidationError(
                            message = "Invalid days parameter",
                            fieldErrors = mapOf("days" to "each window must be an integer between 0 and $MAX_STATS_DAYS"),
                        )
                    }
                    value
                }
            parsed.distinct()
        }
}
