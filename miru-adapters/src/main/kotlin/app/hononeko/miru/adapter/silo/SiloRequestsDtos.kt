package app.hononeko.miru.adapter.silo

import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.IsoTimestampParser
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalRequestDownload
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestSeasonProgress
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.requests.CanonicalRequestTarget
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Locale

private val SILO_4K_QUALITIES = setOf("4k", "2160p", "uhd")
private val SILO_SEERR_INTEGRATION_KINDS = setOf("seerr", "overseerr", "jellyseerr")
private val SILO_NON_MIRROR_INTEGRATION_KINDS = setOf("radarr", "sonarr", "lidarr", "readarr", "whisparr")

@Serializable
internal data class SiloAdminRequestCountsDto(
    @SerialName("requests_enabled") val requestsEnabled: Boolean = true,
    @SerialName("needs_approval") val needsApproval: Int = 0,
    @SerialName("in_progress") val inProgress: Int = 0,
    val failed: Int = 0,
    val done: Int = 0,
)

@Serializable
internal data class SiloRequestDownloadDto(
    val phase: String = "downloading",
    val downloads: Int = 0,
    val percent: Int? = null,
    @SerialName("bytes_left") val bytesLeft: Long? = null,
    @SerialName("bytes_total") val bytesTotal: Long? = null,
    @SerialName("estimated_completion_at") val estimatedCompletionAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class SiloRequestTargetDto(
    val id: String = "",
    @SerialName("request_id") val requestId: String = "",
    val quality: String? = null,
    @SerialName("is_anime") val isAnime: Boolean = false,
    val status: String = "",
    @SerialName("integration_kind") val integrationKind: String? = null,
    @SerialName("integration_id") val integrationId: String? = null,
    @SerialName("instance_name") val instanceName: String? = null,
    @SerialName("route_name") val routeName: String? = null,
    @SerialName("external_id") val externalId: String? = null,
    @SerialName("external_status") val externalStatus: String? = null,
    @SerialName("last_error") val lastError: String? = null,
    val download: SiloRequestDownloadDto? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class SiloRequestSeasonProgressDto(
    @SerialName("season_number") val seasonNumber: Int = 0,
    @SerialName("episodes_aired") val episodesAired: Int = 0,
    @SerialName("episodes_available") val episodesAvailable: Int = 0,
)

@Serializable
internal data class SiloMediaRequestDto(
    val id: String = "",
    val provider: String? = null,
    @SerialName("media_type") val mediaType: String = "",
    @SerialName("tmdb_id") val tmdbId: Long? = null,
    @SerialName("tvdb_id") val tvdbId: Long? = null,
    @SerialName("imdb_id") val imdbId: String? = null,
    @SerialName("library_content_id") val libraryContentId: String? = null,
    val title: String? = null,
    val year: Int? = null,
    val status: String? = null,
    val outcome: String? = null,
    @SerialName("outcome_reason") val outcomeReason: String? = null,
    val state: String? = null,
    val seasons: List<Int>? = null,
    @SerialName("season_progress") val seasonProgress: List<SiloRequestSeasonProgressDto>? = null,
    val source: String? = null,
    @SerialName("is_anime") val isAnime: Boolean = false,
    @SerialName("requested_by_user_id") val requestedByUserId: String? = null,
    @SerialName("requested_by_profile_id") val requestedByProfileId: String? = null,
    @SerialName("requested_by_app") val requestedByApp: String? = null,
    @SerialName("integration_kind") val integrationKind: String? = null,
    @SerialName("external_id") val externalId: String? = null,
    val targets: List<SiloRequestTargetDto>? = null,
    val download: SiloRequestDownloadDto? = null,
    @SerialName("approved_at") val approvedAt: String? = null,
    @SerialName("completed_at") val completedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class SiloMediaRequestCollectionDto(
    val items: List<SiloMediaRequestDto>? = null,
    val page: SiloPageInfoDto? = null,
)

@Serializable
internal data class SiloAdminRequestEventDto(
    val id: String = "",
    val type: String = "",
    @SerialName("actor_user_id") val actorUserId: String? = null,
    @SerialName("actor_username") val actorUsername: String? = null,
    val message: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
)

@Serializable
internal data class SiloAdminRequestEventCollectionDto(
    val items: List<SiloAdminRequestEventDto>? = null,
    val page: SiloPageInfoDto? = null,
)

@Serializable
internal data class SiloAdminRequestActionBodyDto(
    val reason: String? = null,
)

internal fun SiloMediaRequestDto.toCanonicalMediaRequest(): CanonicalMediaRequest? {
    val trimmedId = id.trim().takeIf(String::isNotEmpty) ?: return null
    val resolvedMediaType = CanonicalRequestMediaType.parse(mediaType) ?: return null
    val normalizedStatus = mapSiloRequestStatus(status = status.orEmpty(), outcome = outcome.orEmpty())
    val normalizedMediaStatus = mapSiloMediaAvailability(state = state.orEmpty(), status = normalizedStatus)
    val mappedTargets = targets.orEmpty().map { it.toCanonicalTarget() }
    val is4k =
        mappedTargets.any { target ->
            target.quality?.trim()?.lowercase(Locale.ROOT) in SILO_4K_QUALITIES
        }
    val targetMirrorRefs =
        mappedTargets.mapNotNull { target ->
            resolveSiloMirrorRef(
                integrationKind = target.integrationKind,
                externalId = target.externalId,
            )
        }
    val topLevelMirrorRef =
        resolveSiloMirrorRef(
            integrationKind = integrationKind,
            externalId = externalId,
        )
    val mirrorRefs = (targetMirrorRefs + listOfNotNull(topLevelMirrorRef)).distinct()

    val requester =
        CanonicalActorRef(
            externalUserId = requestedByUserId.trimmedOrNull(),
            externalProfileId = requestedByProfileId.trimmedOrNull(),
        ).takeUnless { it.isEmpty }

    val requestedAtMs = IsoTimestampParser.parseEpochMillis(createdAt) ?: 0L
    val approvedAtMs = IsoTimestampParser.parseEpochMillis(approvedAt)
    val completedAtMs = IsoTimestampParser.parseEpochMillis(completedAt)
    val updatedAtMs = IsoTimestampParser.parseEpochMillis(updatedAt)
    val availableAtMs =
        when (normalizedMediaStatus) {
            CanonicalMediaAvailabilityStatus.AVAILABLE,
            CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE,
            -> completedAtMs ?: updatedAtMs
            else -> null
        }

    return CanonicalMediaRequest(
        externalId = trimmedId,
        status = normalizedStatus,
        mediaStatus = normalizedMediaStatus,
        mediaType = resolvedMediaType,
        is4k = is4k,
        title = title.trimmedOrNull(),
        year = year?.takeIf { it > 0 },
        seasons = seasons.orEmpty().filter { it >= 0 }.distinct(),
        seasonProgress =
            seasonProgress.orEmpty().map { sp ->
                CanonicalRequestSeasonProgress(
                    seasonNumber = sp.seasonNumber,
                    episodesAired = sp.episodesAired.coerceAtLeast(0),
                    episodesAvailable = sp.episodesAvailable.coerceAtLeast(0),
                )
            },
        externalIds =
            CanonicalExternalIds(
                tmdbId = tmdbId?.takeIf { it > 0L },
                tvdbId = tvdbId?.takeIf { it > 0L },
                imdbId = imdbId.trimmedOrNull(),
                contentId = libraryContentId.trimmedOrNull(),
            ),
        requester = requester,
        sourceOrigin = CanonicalRequestSourceOrigin.parse(source),
        outcomeReason = outcomeReason.trimmedOrNull(),
        targets = mappedTargets,
        download = download?.toCanonicalDownload(),
        mirrorRefs = mirrorRefs,
        requestedAtMs = requestedAtMs,
        approvedAtMs = approvedAtMs,
        availableAtMs = availableAtMs,
        updatedAtMs = updatedAtMs,
    )
}

internal fun SiloAdminRequestEventDto.toCanonicalEvent(): CanonicalRequestEvent? {
    val trimmedId = id.trim().takeIf(String::isNotEmpty) ?: return null
    val trimmedType = type.trim().takeIf(String::isNotEmpty) ?: return null
    return CanonicalRequestEvent(
        id = trimmedId,
        type = trimmedType,
        actorUserId = actorUserId.trimmedOrNull(),
        actorUsername = actorUsername.trimmedOrNull(),
        message = message.trimmedOrNull(),
        createdAtMs = IsoTimestampParser.parseEpochMillis(createdAt) ?: 0L,
    )
}

private fun SiloRequestDownloadDto.toCanonicalDownload(): CanonicalRequestDownload =
    CanonicalRequestDownload(
        phase = phase.trim().ifEmpty { "downloading" },
        downloads = downloads.coerceAtLeast(0),
        percent = percent?.coerceIn(0, 100),
        bytesLeft = bytesLeft?.coerceAtLeast(0L),
        bytesTotal = bytesTotal?.takeIf { it > 0L },
        estimatedCompletionAtMs = IsoTimestampParser.parseEpochMillis(estimatedCompletionAt),
        updatedAtMs = IsoTimestampParser.parseEpochMillis(updatedAt),
    )

private fun SiloRequestTargetDto.toCanonicalTarget(): CanonicalRequestTarget =
    CanonicalRequestTarget(
        id = id.trim(),
        quality = quality.trimmedOrNull(),
        isAnime = isAnime,
        status = status.trim().ifEmpty { "unknown" },
        integrationKind = integrationKind.trimmedOrNull(),
        instanceName = instanceName.trimmedOrNull(),
        routeName = routeName.trimmedOrNull(),
        externalId = externalId.trimmedOrNull(),
        externalStatus = externalStatus.trimmedOrNull(),
        lastError = lastError.trimmedOrNull(),
        download = download?.toCanonicalDownload(),
    )

private fun mapSiloRequestStatus(
    status: String,
    outcome: String,
): CanonicalRequestStatus =
    when (outcome.trim().lowercase(Locale.ROOT)) {
        "declined" -> CanonicalRequestStatus.DECLINED
        "cancelled", "canceled" -> CanonicalRequestStatus.CANCELLED
        "failed" -> CanonicalRequestStatus.FAILED
        else -> CanonicalRequestStatus.parse(status)
    }

private fun mapSiloMediaAvailability(
    state: String,
    status: CanonicalRequestStatus,
): CanonicalMediaAvailabilityStatus =
    when (state.trim().lowercase(Locale.ROOT)) {
        "available" -> CanonicalMediaAvailabilityStatus.AVAILABLE
        "partially_available" -> CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
        "processing", "approved" -> CanonicalMediaAvailabilityStatus.PROCESSING
        "pending" -> CanonicalMediaAvailabilityStatus.PENDING
        else ->
            when (status) {
                CanonicalRequestStatus.COMPLETED -> CanonicalMediaAvailabilityStatus.AVAILABLE
                CanonicalRequestStatus.APPROVED,
                CanonicalRequestStatus.QUEUED,
                CanonicalRequestStatus.DOWNLOADING,
                -> CanonicalMediaAvailabilityStatus.PROCESSING
                CanonicalRequestStatus.PENDING -> CanonicalMediaAvailabilityStatus.PENDING
                else -> CanonicalMediaAvailabilityStatus.UNKNOWN
            }
    }

private fun resolveSiloMirrorRef(
    integrationKind: String?,
    externalId: String?,
): CanonicalMirrorRef? {
    val normalizedKind = integrationKind?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
    val providerHint =
        when {
            normalizedKind == null -> null
            normalizedKind in SILO_SEERR_INTEGRATION_KINDS -> "seerr"
            normalizedKind in SILO_NON_MIRROR_INTEGRATION_KINDS -> return null
            else -> normalizedKind
        }
    return CanonicalMirrorRef.of(
        providerHint = providerHint,
        externalId = externalId,
        rawExternalUrl = null,
    )
}

private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)
