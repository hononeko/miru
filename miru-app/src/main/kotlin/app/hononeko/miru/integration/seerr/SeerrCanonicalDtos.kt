package app.hononeko.miru.integration.seerr

import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.normalizeTmdbPosterPath
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueTarget
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalMediaTitleInfo
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class SeerrRequestCountDto(
    val total: Int = 0,
    val movie: Int = 0,
    val tv: Int = 0,
    val pending: Int = 0,
    val approved: Int = 0,
    val declined: Int = 0,
    val processing: Int = 0,
    val available: Int = 0,
    val completed: Int = 0,
)

@Serializable
internal data class SeerrIssueCountDto(
    val total: Int = 0,
    val video: Int = 0,
    val audio: Int = 0,
    val subtitle: Int = 0,
    val others: Int = 0,
    val open: Int = 0,
    val closed: Int = 0,
)

@Serializable
internal data class SeerrIssueCommentDto(
    val id: Long = 0L,
    val message: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val user: SeerrRequestUserDto? = null,
)

@Serializable
internal data class SeerrIssueDto(
    val id: Long,
    val issueType: Int = 0,
    val status: Int = 1,
    val problemSeason: Int = 0,
    val problemEpisode: Int = 0,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val createdBy: SeerrRequestUserDto? = null,
    val media: SeerrRequestMediaDto? = null,
    val comments: List<SeerrIssueCommentDto> = emptyList(),
)

@Serializable
internal data class SeerrIssuesPageDto(
    val pageInfo: SeerrPageInfoDto? = null,
    val results: List<SeerrIssueDto> = emptyList(),
)

@Serializable
internal data class SeerrMediaDetailsDto(
    val title: String? = null,
    val originalTitle: String? = null,
    val name: String? = null,
    val originalName: String? = null,
    val releaseDate: String? = null,
    val firstAirDate: String? = null,
    val posterPath: String? = null,
)

private const val SEERR_YEAR_PREFIX_LENGTH = 4

internal fun SeerrMediaDetailsDto.toCanonicalTitleInfo(): CanonicalMediaTitleInfo? {
    val resolvedTitle =
        title.trimmedOrNull()
            ?: name.trimmedOrNull()
            ?: originalTitle.trimmedOrNull()
            ?: originalName.trimmedOrNull()
            ?: return null
    val rawDate = releaseDate.trimmedOrNull() ?: firstAirDate.trimmedOrNull()
    val resolvedYear =
        rawDate
            ?.take(SEERR_YEAR_PREFIX_LENGTH)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
    return CanonicalMediaTitleInfo(
        title = resolvedTitle,
        year = resolvedYear,
        posterPath = normalizeTmdbPosterPath(posterPath),
    )
}

private const val SEERR_REQ_PENDING = 1
private const val SEERR_REQ_APPROVED = 2
private const val SEERR_REQ_DECLINED = 3
private const val SEERR_REQ_FAILED = 4
private const val SEERR_REQ_COMPLETED = 5

private const val SEERR_MEDIA_PENDING = 2
private const val SEERR_MEDIA_PROCESSING = 3
private const val SEERR_MEDIA_PARTIALLY_AVAILABLE = 4
private const val SEERR_MEDIA_AVAILABLE = 5
private const val SEERR_MEDIA_DELETED = 6

private const val SEERR_ISSUE_TYPE_VIDEO = 1
private const val SEERR_ISSUE_TYPE_AUDIO = 2
private const val SEERR_ISSUE_TYPE_SUBTITLES = 3
private const val SEERR_ISSUE_TYPE_OTHER = 4
private const val SEERR_ISSUE_STATUS_RESOLVED = 2

internal fun SeerrRequestDto.toCanonicalMediaRequest(): CanonicalMediaRequest? {
    val resolvedMediaType =
        CanonicalRequestMediaType.parse(type)
            ?: CanonicalRequestMediaType.parse(media?.mediaType)
            ?: return null

    val effectiveMediaStatus =
        mapCanonicalSeerrMediaStatus(
            if (is4k) (media?.status4k ?: 1) else (media?.status ?: 1),
        )
    val rawStatus = mapCanonicalSeerrRequestStatus(status)
    val canonicalStatus =
        if (
            rawStatus == CanonicalRequestStatus.APPROVED &&
            effectiveMediaStatus == CanonicalMediaAvailabilityStatus.AVAILABLE
        ) {
            CanonicalRequestStatus.COMPLETED
        } else {
            rawStatus
        }
    val requestedAtMs =
        parseSeerrTimestampMs(createdAt)
            ?: parseSeerrTimestampMs(updatedAt)
            ?: 0L
    val updatedAtMs = parseSeerrTimestampMs(updatedAt)
    val availableAtMs =
        when (effectiveMediaStatus) {
            CanonicalMediaAvailabilityStatus.AVAILABLE,
            CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE,
            -> parseSeerrTimestampMs(media?.mediaAddedAt) ?: parseSeerrTimestampMs(media?.updatedAt)
            else -> null
        }

    return CanonicalMediaRequest(
        externalId = id.toString(),
        status = canonicalStatus,
        mediaStatus = effectiveMediaStatus,
        mediaType = resolvedMediaType,
        is4k = is4k,
        title = null,
        year = null,
        seasons = seasons.mapNotNull { it.seasonNumber?.takeIf { n -> n >= 0 } }.distinct(),
        externalIds =
            CanonicalExternalIds(
                tmdbId = media?.tmdbId?.takeIf { it > 0L },
                tvdbId = media?.tvdbId?.takeIf { it > 0L },
                ratingKey = media?.ratingKey.trimmedOrNull(),
                ratingKey4k = media?.ratingKey4k.trimmedOrNull(),
                jellyfinMediaId = media?.jellyfinMediaId.trimmedOrNull(),
                jellyfinMediaId4k = media?.jellyfinMediaId4k.trimmedOrNull(),
            ),
        requester = requestedBy.toCanonicalActorRef(),
        sourceOrigin = CanonicalRequestSourceOrigin.UNKNOWN,
        requestedAtMs = requestedAtMs,
        approvedAtMs = null,
        availableAtMs = availableAtMs,
        updatedAtMs = updatedAtMs,
    )
}

internal fun SeerrIssueDto.toCanonicalMediaIssue(): CanonicalMediaIssue {
    val resolvedStatus =
        if (status == SEERR_ISSUE_STATUS_RESOLVED) {
            CanonicalIssueStatus.RESOLVED
        } else {
            CanonicalIssueStatus.OPEN
        }
    val resolvedCategory =
        when (issueType) {
            SEERR_ISSUE_TYPE_VIDEO -> CanonicalIssueCategory.VIDEO
            SEERR_ISSUE_TYPE_AUDIO -> CanonicalIssueCategory.AUDIO
            SEERR_ISSUE_TYPE_SUBTITLES -> CanonicalIssueCategory.SUBTITLES
            SEERR_ISSUE_TYPE_OTHER -> CanonicalIssueCategory.OTHER
            else -> CanonicalIssueCategory.OTHER
        }
    val seasonNum = problemSeason.takeIf { it > 0 }
    val episodeNum = problemEpisode.takeIf { it > 0 }
    val targetMediaType =
        when {
            episodeNum != null -> CanonicalMediaType.EPISODE
            seasonNum != null -> CanonicalMediaType.SEASON
            else -> CanonicalMediaType.parse(media?.mediaType)
        }
    val createdMs = parseSeerrTimestampMs(createdAt) ?: 0L
    val updatedMs = parseSeerrTimestampMs(updatedAt) ?: createdMs
    val summary = comments.firstOrNull()?.message.trimmedOrNull()

    return CanonicalMediaIssue(
        externalId = id.toString(),
        revision = null,
        status = resolvedStatus,
        category = resolvedCategory,
        target =
            CanonicalIssueTarget(
                mediaType = targetMediaType,
                title = null,
                episodeTitle = null,
                year = null,
                seasonNumber = seasonNum,
                episodeNumber = episodeNum,
                externalIds =
                    CanonicalExternalIds(
                        tmdbId = media?.tmdbId?.takeIf { it > 0L },
                        tvdbId = media?.tvdbId?.takeIf { it > 0L },
                        ratingKey = media?.ratingKey.trimmedOrNull(),
                        ratingKey4k = media?.ratingKey4k.trimmedOrNull(),
                        jellyfinMediaId = media?.jellyfinMediaId.trimmedOrNull(),
                        jellyfinMediaId4k = media?.jellyfinMediaId4k.trimmedOrNull(),
                    ),
            ),
        version = null,
        reporter = createdBy.toCanonicalActorRef(),
        reportCount = 1,
        summaryText = summary,
        resolutionNote = null,
        mirrorRef = null,
        createdAtMs = createdMs,
        updatedAtMs = updatedMs,
        resolvedAtMs = if (resolvedStatus == CanonicalIssueStatus.RESOLVED) updatedMs.takeIf { it > 0L } else null,
    )
}

internal fun SeerrIssueDto.toCanonicalMediaIssueDetail(): CanonicalMediaIssueDetail {
    val issue = toCanonicalMediaIssue()
    val activities =
        comments.mapNotNull { comment ->
            val body = comment.message.trimmedOrNull() ?: return@mapNotNull null
            val commentId = comment.id.takeIf { it > 0L }?.toString() ?: return@mapNotNull null
            val actor = comment.user.toCanonicalActorRef()
            val isReporter =
                comment.user?.id != null &&
                    createdBy?.id != null &&
                    comment.user.id == createdBy.id
            CanonicalIssueActivity(
                id = commentId,
                kind = "comment",
                audience = null,
                authorRole = if (isReporter) "reporter" else null,
                authorName = actor?.displayName,
                body = body,
                createdAtMs = parseSeerrTimestampMs(comment.createdAt) ?: issue.createdAtMs,
            )
        }
    return CanonicalMediaIssueDetail(
        issue = issue,
        reports = emptyList(),
        activity = activities,
        files = emptyList(),
        folderPaths = emptyList(),
    )
}

private fun mapCanonicalSeerrRequestStatus(code: Int): CanonicalRequestStatus =
    when (code) {
        SEERR_REQ_PENDING -> CanonicalRequestStatus.PENDING
        SEERR_REQ_APPROVED -> CanonicalRequestStatus.APPROVED
        SEERR_REQ_DECLINED -> CanonicalRequestStatus.DECLINED
        SEERR_REQ_FAILED -> CanonicalRequestStatus.FAILED
        SEERR_REQ_COMPLETED -> CanonicalRequestStatus.COMPLETED
        else -> CanonicalRequestStatus.UNKNOWN
    }

private fun mapCanonicalSeerrMediaStatus(code: Int): CanonicalMediaAvailabilityStatus =
    when (code) {
        SEERR_MEDIA_PENDING -> CanonicalMediaAvailabilityStatus.PENDING
        SEERR_MEDIA_PROCESSING -> CanonicalMediaAvailabilityStatus.PROCESSING
        SEERR_MEDIA_PARTIALLY_AVAILABLE -> CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
        SEERR_MEDIA_AVAILABLE -> CanonicalMediaAvailabilityStatus.AVAILABLE
        SEERR_MEDIA_DELETED -> CanonicalMediaAvailabilityStatus.DELETED
        else -> CanonicalMediaAvailabilityStatus.UNKNOWN
    }

private fun SeerrRequestUserDto?.toCanonicalActorRef(): CanonicalActorRef? {
    if (this == null) return null
    val resolvedDisplayName =
        displayName.trimmedOrNull()
            ?: username.trimmedOrNull()
            ?: plexUsername.trimmedOrNull()
            ?: jellyfinUsername.trimmedOrNull()
            ?: email.trimmedOrNull()
    val actor =
        CanonicalActorRef(
            externalUserId = id?.toString(),
            plexId = plexId.toNormalizedString(),
            jellyfinUserId = jellyfinUserId.trimmedOrNull(),
            email = email.trimmedOrNull(),
            displayName = resolvedDisplayName,
        )
    return actor.takeUnless { it.isEmpty }
}

private fun JsonPrimitive?.toNormalizedString(): String? =
    if (this == null || this is JsonNull) {
        null
    } else {
        content.trimmedOrNull()
    }

private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)
