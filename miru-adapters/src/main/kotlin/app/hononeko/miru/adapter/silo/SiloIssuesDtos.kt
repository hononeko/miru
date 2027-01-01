package app.hononeko.miru.adapter.silo

import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.domain.IsoTimestampParser
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueClientObservations
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssuePlaybackContext
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueSubtitle
import app.hononeko.miru.issues.CanonicalIssueTarget
import app.hononeko.miru.issues.CanonicalIssueVersion
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class SiloAdminIssueCountsDto(
    val enabled: Boolean = true,
    val open: Int = 0,
    val resolved: Int = 0,
    val dismissed: Int = 0,
)

@Serializable
internal data class SiloAdminIssueUpdateBodyDto(
    val status: String,
    val note: String? = null,
)

@Serializable
internal data class SiloAdminIssueReplyBodyDto(
    val body: String,
    @SerialName("report_id") val reportId: String? = null,
)

@Serializable
internal data class SiloIssueTargetDto(
    val kind: String = "",
    @SerialName("content_id") val contentId: String = "",
    @SerialName("series_id") val seriesId: String? = null,
    val title: String? = null,
    val year: Int? = null,
    @SerialName("season_number") val seasonNumber: Int? = null,
    @SerialName("episode_number") val episodeNumber: Int? = null,
    @SerialName("episode_title") val episodeTitle: String? = null,
)

@Serializable
internal data class SiloIssueVersionDto(
    @SerialName("file_id") val fileId: String? = null,
    val label: String? = null,
    val edition: String? = null,
    val resolution: String? = null,
    @SerialName("video_codec") val videoCodec: String? = null,
    val hdr: Boolean? = null,
)

@Serializable
internal data class SiloAdminIssueTrackerDto(
    @SerialName("connection_id") val connectionId: String? = null,
    val state: String = "none",
    @SerialName("external_id") val externalId: String? = null,
    @SerialName("external_url") val externalUrl: String? = null,
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("synced_at") val syncedAt: String? = null,
)

@Serializable
internal data class SiloAdminIssueDto(
    val etag: String? = null,
    val id: String = "",
    val status: String = "open",
    val category: String = "other",
    val target: SiloIssueTargetDto = SiloIssueTargetDto(),
    val version: SiloIssueVersionDto? = null,
    @SerialName("resolution_note") val resolutionNote: String? = null,
    @SerialName("resolved_by_user_id") val resolvedByUserId: String? = null,
    @SerialName("resolved_at") val resolvedAt: String? = null,
    @SerialName("report_count") val reportCount: Int = 0,
    @SerialName("latest_description") val latestDescription: String? = null,
    val tracker: SiloAdminIssueTrackerDto? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class SiloAdminIssueCollectionDto(
    val items: List<SiloAdminIssueDto> = emptyList(),
    val page: SiloPageInfoDto? = null,
)

@Serializable
internal data class SiloIssueClientObservationsDto(
    @SerialName("decode_engine") val decodeEngine: String? = null,
    @SerialName("dropped_frames") val droppedFrames: Long? = null,
    @SerialName("subtitle_delay_ms") val subtitleDelayMs: Long? = null,
)

@Serializable
internal data class SiloAdminIssuePlaybackDto(
    @SerialName("session_id") val sessionId: String? = null,
    val ended: Boolean? = null,
    @SerialName("play_method") val playMethod: String? = null,
    @SerialName("client_name") val clientName: String? = null,
    @SerialName("client_version") val clientVersion: String? = null,
    @SerialName("client_build") val clientBuild: String? = null,
    @SerialName("device_platform") val devicePlatform: String? = null,
    @SerialName("adaptation_reasons") val adaptationReasons: List<String> = emptyList(),
    @SerialName("target_resolution") val targetResolution: String? = null,
    @SerialName("target_video_codec") val targetVideoCodec: String? = null,
    @SerialName("target_audio_codec") val targetAudioCodec: String? = null,
    @SerialName("target_bitrate_kbps") val targetBitrateKbps: Int? = null,
    @SerialName("output_container") val outputContainer: String? = null,
    @SerialName("output_protocol") val outputProtocol: String? = null,
    @SerialName("hardware_accel") val hardwareAccel: String? = null,
    @SerialName("tone_map_mode") val toneMapMode: String? = null,
    @SerialName("video_decision") val videoDecision: String? = null,
    @SerialName("audio_decision") val audioDecision: String? = null,
    @SerialName("end_reason") val endReason: String? = null,
    val subtitle: SiloSessionSubtitleDto? = null,
)

@Serializable
internal data class SiloAdminIssueReportDto(
    val id: String = "",
    @SerialName("user_id") val userId: String? = null,
    @SerialName("profile_id") val profileId: String? = null,
    @SerialName("reporter_name") val reporterName: String? = null,
    val description: String = "",
    @SerialName("position_ms") val positionMs: Long? = null,
    @SerialName("playback_context") val playbackContext: SiloAdminIssuePlaybackDto? = null,
    @SerialName("client_observations") val clientObservations: SiloIssueClientObservationsDto? = null,
    @SerialName("created_at") val createdAt: String? = null,
)

@Serializable
internal data class SiloAdminIssueActivityDto(
    val id: String = "",
    val kind: String = "comment",
    val audience: String? = null,
    @SerialName("report_id") val reportId: String? = null,
    val author: String? = null,
    @SerialName("author_name") val authorName: String? = null,
    val body: String = "",
    @SerialName("status_from") val statusFrom: String? = null,
    @SerialName("status_to") val statusTo: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
)

@Serializable
internal data class SiloAdminIssueFileDto(
    @SerialName("file_id") val fileId: String = "",
    @SerialName("file_path") val filePath: String = "",
    @SerialName("library_name") val libraryName: String? = null,
    val label: String? = null,
    val edition: String? = null,
    val resolution: String? = null,
    val hdr: Boolean = false,
    @SerialName("video_codec") val videoCodec: String? = null,
    @SerialName("audio_codec") val audioCodec: String? = null,
    val container: String? = null,
    @SerialName("file_size") val fileSize: Long? = null,
    val present: Boolean = true,
)

@Serializable
internal data class SiloAdminIssueDetailDto(
    val etag: String? = null,
    val id: String = "",
    val status: String = "open",
    val category: String = "other",
    val target: SiloIssueTargetDto = SiloIssueTargetDto(),
    val version: SiloIssueVersionDto? = null,
    @SerialName("resolution_note") val resolutionNote: String? = null,
    @SerialName("resolved_by_user_id") val resolvedByUserId: String? = null,
    @SerialName("resolved_at") val resolvedAt: String? = null,
    @SerialName("report_count") val reportCount: Int = 0,
    @SerialName("latest_description") val latestDescription: String? = null,
    val tracker: SiloAdminIssueTrackerDto? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("provider_ids") val providerIds: Map<String, String> = emptyMap(),
    @SerialName("episode_provider_ids") val episodeProviderIds: Map<String, String> = emptyMap(),
    val reports: List<SiloAdminIssueReportDto> = emptyList(),
    val activity: List<SiloAdminIssueActivityDto> = emptyList(),
    val files: List<SiloAdminIssueFileDto> = emptyList(),
    @SerialName("folder_paths") val folderPaths: List<String> = emptyList(),
)

internal fun SiloAdminIssueDto.toCanonicalIssue(): CanonicalMediaIssue? {
    val trimmedId = id.trim().takeIf(String::isNotEmpty) ?: return null
    val createdMs = IsoTimestampParser.parseEpochMillis(createdAt) ?: 0L
    val updatedMs = IsoTimestampParser.parseEpochMillis(updatedAt) ?: createdMs
    return CanonicalMediaIssue(
        externalId = trimmedId,
        revision = etag.trimmedOrNull(),
        status = CanonicalIssueStatus.parse(status),
        category = CanonicalIssueCategory.parse(category),
        target = target.toCanonicalTarget(providerIds = emptyMap()),
        version = version?.toCanonicalVersion(),
        reporter = null,
        reportCount = reportCount.coerceAtLeast(0),
        summaryText = latestDescription.trimmedOrNull(),
        resolutionNote = resolutionNote.trimmedOrNull(),
        mirrorRef = tracker?.toCanonicalMirrorRef(),
        createdAtMs = createdMs,
        updatedAtMs = updatedMs,
        resolvedAtMs = IsoTimestampParser.parseEpochMillis(resolvedAt),
    )
}

internal fun SiloAdminIssueDetailDto.toCanonicalIssueDetail(): CanonicalMediaIssueDetail? {
    val trimmedId = id.trim().takeIf(String::isNotEmpty) ?: return null
    val mappedReports = reports.mapNotNull { it.toCanonicalReport() }
    val primaryReporter = mappedReports.firstOrNull()?.reporter?.takeUnless { it.isEmpty }
    val createdMs = IsoTimestampParser.parseEpochMillis(createdAt) ?: 0L
    val updatedMs = IsoTimestampParser.parseEpochMillis(updatedAt) ?: createdMs

    val issue =
        CanonicalMediaIssue(
            externalId = trimmedId,
            revision = etag.trimmedOrNull(),
            status = CanonicalIssueStatus.parse(status),
            category = CanonicalIssueCategory.parse(category),
            target = target.toCanonicalTarget(providerIds = providerIds, episodeProviderIds = episodeProviderIds),
            version = version?.toCanonicalVersion(),
            reporter = primaryReporter,
            reportCount = reportCount.coerceAtLeast(mappedReports.size),
            summaryText =
                latestDescription.trimmedOrNull()
                    ?: mappedReports.lastOrNull { it.description.isNotBlank() }?.description,
            resolutionNote = resolutionNote.trimmedOrNull(),
            mirrorRef = tracker?.toCanonicalMirrorRef(),
            createdAtMs = createdMs,
            updatedAtMs = updatedMs,
            resolvedAtMs = IsoTimestampParser.parseEpochMillis(resolvedAt),
        )

    return CanonicalMediaIssueDetail(
        issue = issue,
        reports = mappedReports,
        activity = activity.mapNotNull { it.toCanonicalActivity() },
        files = files.mapNotNull { it.toCanonicalFile() },
        folderPaths = folderPaths.mapNotNull { it.trimmedOrNull() }.distinct(),
    )
}

private fun SiloIssueTargetDto.toCanonicalTarget(
    providerIds: Map<String, String>,
    episodeProviderIds: Map<String, String> = emptyMap(),
): CanonicalIssueTarget {
    val tmdbId =
        providerIds["tmdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            ?: episodeProviderIds["tmdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
    val tvdbId =
        providerIds["tvdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            ?: episodeProviderIds["tvdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
    val imdbId =
        providerIds["imdb"].trimmedOrNull()
            ?: episodeProviderIds["imdb"].trimmedOrNull()

    return CanonicalIssueTarget(
        mediaType = CanonicalMediaType.parse(kind),
        title = title.trimmedOrNull(),
        episodeTitle = episodeTitle.trimmedOrNull(),
        year = year?.takeIf { it > 0 },
        seasonNumber = seasonNumber?.takeIf { it >= 0 },
        episodeNumber = episodeNumber?.takeIf { it >= 0 },
        externalIds =
            CanonicalExternalIds(
                tmdbId = tmdbId,
                tvdbId = tvdbId,
                imdbId = imdbId,
                contentId = contentId.trimmedOrNull(),
                seriesId = seriesId.trimmedOrNull(),
            ),
    )
}

private fun SiloIssueVersionDto.toCanonicalVersion(): CanonicalIssueVersion =
    CanonicalIssueVersion(
        fileId = fileId.trimmedOrNull(),
        label = label.trimmedOrNull(),
        edition = edition.trimmedOrNull(),
        resolution = resolution.trimmedOrNull(),
        videoCodec = videoCodec.trimmedOrNull(),
        hdr = hdr,
    )

private fun SiloAdminIssueTrackerDto.toCanonicalMirrorRef(): CanonicalMirrorRef? {
    if (!state.equals("sent", ignoreCase = true)) return null
    return CanonicalMirrorRef.of(
        providerHint = null,
        externalId = externalId,
        rawExternalUrl = externalUrl,
    )
}

private fun SiloAdminIssueReportDto.toCanonicalReport(): CanonicalIssueReport? {
    val trimmedId = id.trim().takeIf(String::isNotEmpty) ?: return null
    val reporter =
        CanonicalActorRef(
            externalUserId = userId.trimmedOrNull(),
            externalProfileId = profileId.trimmedOrNull(),
            displayName = reporterName.trimmedOrNull(),
        )
    return CanonicalIssueReport(
        id = trimmedId,
        reporter = reporter,
        description = description.trim(),
        positionMs = positionMs?.takeIf { it >= 0L },
        playbackContext = playbackContext?.toCanonicalPlaybackContext(),
        clientObservations = clientObservations?.toCanonicalClientObservations(),
        createdAtMs = IsoTimestampParser.parseEpochMillis(createdAt) ?: 0L,
    )
}

private fun SiloAdminIssuePlaybackDto.toCanonicalPlaybackContext(): CanonicalIssuePlaybackContext =
    CanonicalIssuePlaybackContext(
        playbackSessionId = sessionId.trimmedOrNull(),
        ended = ended,
        playMethod = playMethod.trimmedOrNull(),
        clientName = clientName.trimmedOrNull(),
        clientVersion = clientVersion.trimmedOrNull(),
        clientBuild = clientBuild.trimmedOrNull(),
        devicePlatform = devicePlatform.trimmedOrNull(),
        adaptationReasons = adaptationReasons.mapNotNull { it.trimmedOrNull() },
        targetResolution = targetResolution.trimmedOrNull(),
        targetVideoCodec = targetVideoCodec.trimmedOrNull(),
        targetAudioCodec = targetAudioCodec.trimmedOrNull(),
        targetBitrateKbps = targetBitrateKbps?.takeIf { it > 0 },
        outputContainer = outputContainer.trimmedOrNull(),
        outputProtocol = outputProtocol.trimmedOrNull(),
        hardwareAccel = hardwareAccel.trimmedOrNull(),
        toneMapMode = toneMapMode.trimmedOrNull(),
        videoDecision = videoDecision.trimmedOrNull(),
        audioDecision = audioDecision.trimmedOrNull(),
        endReason = endReason.trimmedOrNull(),
        subtitle =
            subtitle?.let { sub ->
                CanonicalIssueSubtitle(
                    trackId = sub.trackId.trimmedOrNull(),
                    language = sub.language.trimmedOrNull(),
                    codec = sub.codec.trimmedOrNull(),
                    format = sub.format.trimmedOrNull(),
                    source = sub.source.trimmedOrNull(),
                    delivery = sub.delivery.trimmedOrNull(),
                    forced = sub.forced,
                    hearingImpaired = sub.hearingImpaired,
                )
            },
    )

private fun SiloIssueClientObservationsDto.toCanonicalClientObservations(): CanonicalIssueClientObservations =
    CanonicalIssueClientObservations(
        decodeEngine = decodeEngine.trimmedOrNull(),
        droppedFrames = droppedFrames?.takeIf { it >= 0L },
        subtitleDelayMs = subtitleDelayMs,
    )

internal fun SiloAdminIssueActivityDto.toCanonicalActivity(): CanonicalIssueActivity? {
    val trimmedId = id.trim().takeIf(String::isNotEmpty) ?: return null
    return CanonicalIssueActivity(
        id = trimmedId,
        kind = kind.trim().ifEmpty { "comment" },
        audience = audience.trimmedOrNull(),
        authorRole = author.trimmedOrNull(),
        authorName = authorName.trimmedOrNull(),
        body = body.trim(),
        statusFrom = statusFrom.trimmedOrNull(),
        statusTo = statusTo.trimmedOrNull(),
        reportId = reportId.trimmedOrNull(),
        createdAtMs = IsoTimestampParser.parseEpochMillis(createdAt) ?: 0L,
    )
}

private fun SiloAdminIssueFileDto.toCanonicalFile(): CanonicalIssueFile? {
    val trimmedFileId = fileId.trim().takeIf(String::isNotEmpty) ?: return null
    val trimmedPath = filePath.trim().takeIf(String::isNotEmpty) ?: return null
    return CanonicalIssueFile(
        fileId = trimmedFileId,
        filePath = trimmedPath,
        libraryName = libraryName.trimmedOrNull(),
        label = label.trimmedOrNull(),
        edition = edition.trimmedOrNull(),
        resolution = resolution.trimmedOrNull(),
        hdr = hdr,
        videoCodec = videoCodec.trimmedOrNull(),
        audioCodec = audioCodec.trimmedOrNull(),
        container = container.trimmedOrNull(),
        fileSizeBytes = fileSize?.takeIf { it >= 0L },
        present = present,
    )
}

private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)
