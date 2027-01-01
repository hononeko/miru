package app.hononeko.miru.persistence.model

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueClientObservations
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssuePlaybackContext
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueSubtitle
import app.hononeko.miru.issues.CanonicalIssueVersion
import arrow.core.Either
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * Provider-agnostic persisted row in `reported_issues_cache` (MRU-296).
 */
data class ReportedIssueCacheRecord(
    val id: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val externalIssueId: String,
    val revision: String? = null,
    val status: CanonicalIssueStatus,
    val category: CanonicalIssueCategory,
    val mediaType: CanonicalMediaType,
    val title: String? = null,
    val episodeTitle: String? = null,
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val imdbId: String? = null,
    val sourceContentId: String? = null,
    val sourceSeriesId: String? = null,
    val mediaEntityId: Long? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val reporterDisplayName: String? = null,
    val reportCount: Int = 1,
    val summaryText: String? = null,
    val resolutionNote: String? = null,
    val mirroredProviderHint: String? = null,
    val mirroredExternalId: String? = null,
    val mirroredExternalUrl: String? = null,
    val playbackSessionId: String? = null,
    val detail: ReportedIssueDetailPayload = ReportedIssueDetailPayload.EMPTY,
    val reportedAtMs: Long,
    val updatedAtMs: Long,
    val resolvedAtMs: Long? = null,
    val firstSeenAtMs: Long,
    val syncedAtMs: Long,
    val filingRef: String? = null,
    val statusGeneration: Long = 0L,
    val trackerManaged: Boolean = false,
) {
    /**
     * All normalized mirror references declared by this issue, combining the top-level mirror
     * columns and any explicit references persisted in [detail].
     */
    fun allMirrorRefs(): List<CanonicalMirrorRef> {
        val primary =
            CanonicalMirrorRef.of(
                providerHint = mirroredProviderHint,
                externalId = mirroredExternalId,
                rawExternalUrl = mirroredExternalUrl,
            )
        val combined =
            (listOfNotNull(primary) + detail.mirrorRefs).distinctBy {
                it.providerHint?.lowercase(Locale.ROOT).orEmpty() to it.externalId
            }
        val hintedExternalIds =
            combined
                .asSequence()
                .filter { !it.providerHint.isNullOrBlank() }
                .map { it.externalId }
                .toHashSet()
        return combined.filter { !it.providerHint.isNullOrBlank() || it.externalId !in hintedExternalIds }
    }

    val hasCachedDetail: Boolean
        get() =
            detail.detailFetched ||
                detail.reports.isNotEmpty() ||
                detail.activity.isNotEmpty() ||
                detail.files.isNotEmpty() ||
                detail.folderPaths.isNotEmpty()
}

/**
 * Structured provider-agnostic payload persisted in `reported_issues_cache.detail_json`.
 */
data class ReportedIssueDetailPayload(
    val detailFetched: Boolean = false,
    val version: CanonicalIssueVersion? = null,
    val reports: List<CanonicalIssueReport> = emptyList(),
    val activity: List<CanonicalIssueActivity> = emptyList(),
    val files: List<CanonicalIssueFile> = emptyList(),
    val folderPaths: List<String> = emptyList(),
    val mirrorRefs: List<CanonicalMirrorRef> = emptyList(),
    val externalReporterId: String? = null,
) {
    companion object {
        val EMPTY = ReportedIssueDetailPayload()
    }
}

/**
 * Persisted runtime status and counts for one canonical issue source in
 * `reported_issue_source_status`.
 */
data class ReportedIssueSourceStatusRecord(
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val reportingEnabled: Boolean = false,
    val accessMode: CanonicalAccessMode = CanonicalAccessMode.UNAVAILABLE,
    val effectiveDecisions: Set<CanonicalIssueDecisionKind> = emptySet(),
    val openCount: Int? = null,
    val resolvedCount: Int? = null,
    val dismissedCount: Int? = null,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
)

/**
 * State of a tracked `issue_tracker.v1` `filing_ref` idempotency entry.
 */
enum class ReportedIssueTrackerFilingState(
    val wireValue: String,
) {
    FILED("filed"),
    SETTLED("settled"),
    ;

    companion object {
        fun parse(raw: String?): ReportedIssueTrackerFilingState =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "settled" -> SETTLED
                else -> FILED
            }
    }
}

/**
 * Persisted `issue_tracker.v1` filing_ref idempotency / settlement fence row in
 * `reported_issue_tracker_filings`.
 */
data class ReportedIssueTrackerFilingRecord(
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val filingRef: String,
    val issueId: String? = null,
    val siloIssueId: String? = null,
    val state: ReportedIssueTrackerFilingState,
    val settledAtMs: Long? = null,
    val createdAtMs: Long,
)

/**
 * Atomic outcome of attempting to file a tracker issue under a `(sourceType, sourceInstanceId, filingRef)`
 * settlement fence.
 */
sealed interface TrackerFilingAttemptResult {
    data class Created(
        val issue: ReportedIssueCacheRecord,
        val filing: ReportedIssueTrackerFilingRecord,
    ) : TrackerFilingAttemptResult

    data class Existing(
        val issue: ReportedIssueCacheRecord,
        val filing: ReportedIssueTrackerFilingRecord,
    ) : TrackerFilingAttemptResult

    data class Settled(
        val filing: ReportedIssueTrackerFilingRecord,
    ) : TrackerFilingAttemptResult
}

/**
 * Atomic outcome of `FindIssue(filingRef, siloIssueId)` checking or establishing a `SETTLED` fence.
 */
sealed interface TrackerFindAttemptResult {
    data class Found(
        val issue: ReportedIssueCacheRecord,
        val filing: ReportedIssueTrackerFilingRecord,
    ) : TrackerFindAttemptResult

    data class NotFound(
        val filing: ReportedIssueTrackerFilingRecord,
    ) : TrackerFindAttemptResult
}

/**
 * Atomic outcome of `applyTrackerStatusGeneration`, capturing the pre-lock [previousStatus] and
 * whether [applied] actually mutated the persisted row so callers never rely on unlocked pre-reads.
 */
data class TrackerStatusMutationResult(
    val record: ReportedIssueCacheRecord,
    val previousStatus: CanonicalIssueStatus,
    val applied: Boolean,
)

/**
 * Atomic outcome of a locked admin triage status decision (`resolve`, `dismiss`, `reopen`) on a
 * tracker-managed reported issue.
 */
sealed interface AdminTrackerStatusDecisionOutcome {
    data object NotFound : AdminTrackerStatusDecisionOutcome

    data object NotTrackerManaged : AdminTrackerStatusDecisionOutcome

    data class InvalidTransition(
        val currentStatus: CanonicalIssueStatus,
    ) : AdminTrackerStatusDecisionOutcome

    data class Applied(
        val previousStatus: CanonicalIssueStatus,
        val record: ReportedIssueCacheRecord,
    ) : AdminTrackerStatusDecisionOutcome
}

/**
 * Direction of a relayed comment row in `reported_issue_tracker_messages`.
 */
enum class ReportedIssueTrackerMessageDirection(
    val wireValue: String,
) {
    INBOUND("inbound"),
    OUTBOUND("outbound"),
    ;

    companion object {
        fun parse(raw: String?): ReportedIssueTrackerMessageDirection =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "outbound" -> OUTBOUND
                else -> INBOUND
            }
    }
}

/**
 * Ordered relayed comment row in `reported_issue_tracker_messages` backing
 * `IssueTrackerMessages.PostMessage` and cursor-based `GetMessages` (MRU-380).
 */
data class ReportedIssueTrackerMessageRecord(
    val cursorId: Long = 0L,
    val externalMessageId: String,
    val issueId: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val direction: ReportedIssueTrackerMessageDirection,
    val siloMessageId: String? = null,
    val siloSeq: Long? = null,
    val authorRole: String,
    val authorLabel: String? = null,
    val body: String,
    val reporterVisible: Boolean = true,
    val createdAtMs: Long,
)

/**
 * Admin-managed per-source configuration persisted in `reported_issue_source_settings`.
 */
data class ReportedIssueSourceSettingsRecord(
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val enabled: Boolean = true,
    val baselineRequired: Boolean = false,
    val updatedAtMs: Long = 0L,
)

/**
 * Resolves the normalized `(sourceType, sourceInstanceId)` keys of configured issue providers
 * whose Reported Issues feature is currently enabled locally and not marked disabled upstream.
 *
 * External integrations (`serverId == null`, e.g. Seerr) rely authoritatively on
 * [CanonicalIssueProvider.isEnabled]; media-server sources (`serverId != null`, e.g. Silo) honor
 * `reported_issue_source_settings.enabled` (defaulting to `true` when absent).
 */
fun activeIssueSourceKeys(
    providers: List<CanonicalIssueProvider>,
    sourceSettings: List<ReportedIssueSourceSettingsRecord>,
    sourceStatuses: List<ReportedIssueSourceStatusRecord> = emptyList(),
): Set<Pair<String, String>> {
    if (providers.isEmpty()) return emptySet()
    val settingsByKey =
        sourceSettings.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
    val statusByKey =
        sourceStatuses.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
    val active = LinkedHashSet<Pair<String, String>>(providers.size)
    for (provider in providers) {
        val key = provider.source.providerType.lowercase(Locale.ROOT) to provider.source.instanceId
        val localEnabled =
            if (provider.source.serverId != null) {
                provider.isEnabled && settingsByKey[key]?.enabled != false
            } else {
                provider.isEnabled
            }
        val status = statusByKey[key]
        val upstreamDisabled =
            status != null && (status.accessMode == CanonicalAccessMode.DISABLED || !status.reportingEnabled)
        if (localEnabled && !upstreamDisabled) {
            active += key
        }
    }
    return active
}

/**
 * Resolves locally enabled issue source keys (ignoring transient upstream status) for sync
 * scheduling and config UI visibility.
 */
fun locallyEnabledIssueSourceKeys(
    providers: List<CanonicalIssueProvider>,
    sourceSettings: List<ReportedIssueSourceSettingsRecord>,
): Set<Pair<String, String>> = activeIssueSourceKeys(providers, sourceSettings, emptyList())

/**
 * Lightweight live library metadata hydrated from `media_entities` for reported issues views.
 */
data class ReportedIssueEntityMetadata(
    val entityId: Long,
    val title: String? = null,
    val year: Int? = null,
    val liveServerId: String? = null,
    val liveRatingKey: String? = null,
    val thumbPath: String? = null,
    val isAvailable: Boolean = false,
)

/**
 * Input criteria for resolving open reported issues associated with a media item or its parent show.
 */
data class ReportedIssueMediaLookupInput(
    val mediaType: CanonicalMediaType,
    val serverId: String? = null,
    val rootRatingKey: String? = null,
    val itemRatingKey: String,
    val liveTmdbId: Long? = null,
    val liveTvdbId: Long? = null,
    val liveImdbId: String? = null,
    val showTitleFallback: String? = null,
    val limit: Int = DEFAULT_LIMIT,
    val activeSources: Set<Pair<String, String>>? = null,
    val trackerOnlySources: Set<Pair<String, String>> = emptySet(),
    val includeNonOpen: Boolean = false,
) {
    companion object {
        const val DEFAULT_LIMIT = 20
    }
}

/**
 * Playback history row correlated to a reported issue via exact `playback_session_id` match
 * and/or reporter + `media_entity_id` within the bounded pre-report window.
 */
data class ReportedIssueCorrelatedPlayRecord(
    val id: String,
    val serverId: String,
    val userId: String,
    val username: String? = null,
    val displayName: String? = null,
    val alias: String? = null,
    val accountDisplayName: String? = null,
    val userDeactivated: Boolean = false,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val durationMs: Long,
    val viewOffsetMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean = false,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val videoResolution: String? = null,
    val bandwidthKbps: Int? = null,
    val transcodeVideoCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val container: String? = null,
    val transcodeContainer: String? = null,
    val subtitleDecision: String? = null,
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val playerProduct: String? = null,
    val playerMachineId: String? = null,
    val ipAddress: String? = null,
    val location: String? = null,
    val matchedBySessionId: Boolean = false,
)

/**
 * JSON serialization helpers for `reported_issues_cache.detail_json`.
 */
object ReportedIssueJsonCodec {
    fun encodeDetail(detail: ReportedIssueDetailPayload): String {
        val dto =
            ReportedIssueDetailJsonDto(
                detailFetched = detail.detailFetched,
                version = detail.version?.toJsonDto(),
                reports = detail.reports.map { it.toJsonDto() },
                activity = detail.activity.map { it.toJsonDto() },
                files = detail.files.map { it.toJsonDto() },
                folderPaths = detail.folderPaths.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct(),
                mirrorRefs = detail.mirrorRefs.map { it.toJsonDto() },
                externalReporterId = detail.externalReporterId?.trim()?.takeIf(String::isNotEmpty),
            )
        return MiruJson.encodeToString(ReportedIssueDetailJsonDto.serializer(), dto)
    }

    fun decodeDetail(raw: String?): ReportedIssueDetailPayload {
        if (raw.isNullOrBlank() || raw.trim() == "{}") return ReportedIssueDetailPayload.EMPTY
        return Either
            .catch { MiruJson.decodeFromString(ReportedIssueDetailJsonDto.serializer(), raw) }
            .fold(
                ifLeft = { ReportedIssueDetailPayload.EMPTY },
                ifRight = { dto ->
                    ReportedIssueDetailPayload(
                        detailFetched = dto.detailFetched,
                        version = dto.version?.toCanonicalVersion(),
                        reports = dto.reports.map { it.toCanonicalReport() },
                        activity = dto.activity.map { it.toCanonicalActivity() },
                        files = dto.files.map { it.toCanonicalFile() },
                        folderPaths = dto.folderPaths.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct(),
                        mirrorRefs =
                            dto.mirrorRefs.mapNotNull { ref ->
                                CanonicalMirrorRef.of(
                                    providerHint = ref.providerHint,
                                    externalId = ref.externalId,
                                    rawExternalUrl = ref.externalUrl,
                                )
                            },
                        externalReporterId = dto.externalReporterId?.trim()?.takeIf(String::isNotEmpty),
                    )
                },
            )
    }

    fun encodeDecisions(decisions: Set<CanonicalIssueDecisionKind>): String =
        MiruJson.encodeToString(
            ListSerializer(String.serializer()),
            decisions.map { it.wireValue }.sorted(),
        )

    fun decodeDecisions(raw: String?): Set<CanonicalIssueDecisionKind> {
        if (raw.isNullOrBlank() || raw.trim() == "[]") return emptySet()
        return Either
            .catch { MiruJson.decodeFromString(ListSerializer(String.serializer()), raw) }
            .fold(
                ifLeft = { emptySet() },
                ifRight = { values ->
                    values
                        .mapNotNull { wire ->
                            CanonicalIssueDecisionKind.entries.firstOrNull {
                                it.wireValue.equals(wire.trim(), ignoreCase = true)
                            }
                        }.toSet()
                },
            )
    }
}

@Serializable
private data class IssueVersionJsonDto(
    val fileId: String? = null,
    val label: String? = null,
    val edition: String? = null,
    val resolution: String? = null,
    val videoCodec: String? = null,
    val hdr: Boolean? = null,
)

@Serializable
private data class IssueSubtitleJsonDto(
    val trackId: String? = null,
    val language: String? = null,
    val codec: String? = null,
    val format: String? = null,
    val source: String? = null,
    val delivery: String? = null,
    val forced: Boolean? = null,
    val hearingImpaired: Boolean? = null,
)

@Serializable
private data class IssuePlaybackContextJsonDto(
    val playbackSessionId: String? = null,
    val ended: Boolean? = null,
    val playMethod: String? = null,
    val clientName: String? = null,
    val clientVersion: String? = null,
    val clientBuild: String? = null,
    val devicePlatform: String? = null,
    val adaptationReasons: List<String> = emptyList(),
    val targetResolution: String? = null,
    val targetVideoCodec: String? = null,
    val targetAudioCodec: String? = null,
    val targetBitrateKbps: Int? = null,
    val outputContainer: String? = null,
    val outputProtocol: String? = null,
    val hardwareAccel: String? = null,
    val toneMapMode: String? = null,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val endReason: String? = null,
    val subtitle: IssueSubtitleJsonDto? = null,
)

@Serializable
private data class IssueClientObservationsJsonDto(
    val decodeEngine: String? = null,
    val droppedFrames: Long? = null,
    val subtitleDelayMs: Long? = null,
)

@Serializable
private data class IssueActorJsonDto(
    val externalUserId: String? = null,
    val externalProfileId: String? = null,
    val plexId: String? = null,
    val jellyfinUserId: String? = null,
    val email: String? = null,
    val displayName: String? = null,
)

@Serializable
private data class IssueReportJsonDto(
    val id: String = "",
    val reporter: IssueActorJsonDto = IssueActorJsonDto(),
    val description: String = "",
    val positionMs: Long? = null,
    val playbackContext: IssuePlaybackContextJsonDto? = null,
    val clientObservations: IssueClientObservationsJsonDto? = null,
    val createdAtMs: Long = 0L,
)

@Serializable
private data class IssueActivityJsonDto(
    val id: String = "",
    val kind: String = "comment",
    val audience: String? = null,
    val authorRole: String? = null,
    val authorName: String? = null,
    val body: String = "",
    val statusFrom: String? = null,
    val statusTo: String? = null,
    val reportId: String? = null,
    val createdAtMs: Long = 0L,
)

@Serializable
private data class IssueFileJsonDto(
    val fileId: String = "",
    val filePath: String = "",
    val libraryName: String? = null,
    val label: String? = null,
    val edition: String? = null,
    val resolution: String? = null,
    val hdr: Boolean = false,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val container: String? = null,
    val fileSizeBytes: Long? = null,
    val present: Boolean = true,
)

@Serializable
private data class IssueMirrorRefJsonDto(
    val providerHint: String? = null,
    val externalId: String = "",
    val externalUrl: String? = null,
)

@Serializable
private data class ReportedIssueDetailJsonDto(
    val detailFetched: Boolean = false,
    val version: IssueVersionJsonDto? = null,
    val reports: List<IssueReportJsonDto> = emptyList(),
    val activity: List<IssueActivityJsonDto> = emptyList(),
    val files: List<IssueFileJsonDto> = emptyList(),
    val folderPaths: List<String> = emptyList(),
    val mirrorRefs: List<IssueMirrorRefJsonDto> = emptyList(),
    val externalReporterId: String? = null,
)

private fun CanonicalIssueVersion.toJsonDto(): IssueVersionJsonDto =
    IssueVersionJsonDto(
        fileId = fileId,
        label = label,
        edition = edition,
        resolution = resolution,
        videoCodec = videoCodec,
        hdr = hdr,
    )

private fun IssueVersionJsonDto.toCanonicalVersion(): CanonicalIssueVersion =
    CanonicalIssueVersion(
        fileId = fileId,
        label = label,
        edition = edition,
        resolution = resolution,
        videoCodec = videoCodec,
        hdr = hdr,
    )

private fun CanonicalIssueSubtitle.toJsonDto(): IssueSubtitleJsonDto =
    IssueSubtitleJsonDto(
        trackId = trackId,
        language = language,
        codec = codec,
        format = format,
        source = source,
        delivery = delivery,
        forced = forced,
        hearingImpaired = hearingImpaired,
    )

private fun IssueSubtitleJsonDto.toCanonicalSubtitle(): CanonicalIssueSubtitle =
    CanonicalIssueSubtitle(
        trackId = trackId,
        language = language,
        codec = codec,
        format = format,
        source = source,
        delivery = delivery,
        forced = forced,
        hearingImpaired = hearingImpaired,
    )

private fun CanonicalIssuePlaybackContext.toJsonDto(): IssuePlaybackContextJsonDto =
    IssuePlaybackContextJsonDto(
        playbackSessionId = playbackSessionId,
        ended = ended,
        playMethod = playMethod,
        clientName = clientName,
        clientVersion = clientVersion,
        clientBuild = clientBuild,
        devicePlatform = devicePlatform,
        adaptationReasons = adaptationReasons,
        targetResolution = targetResolution,
        targetVideoCodec = targetVideoCodec,
        targetAudioCodec = targetAudioCodec,
        targetBitrateKbps = targetBitrateKbps,
        outputContainer = outputContainer,
        outputProtocol = outputProtocol,
        hardwareAccel = hardwareAccel,
        toneMapMode = toneMapMode,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        endReason = endReason,
        subtitle = subtitle?.toJsonDto(),
    )

private fun IssuePlaybackContextJsonDto.toCanonicalPlaybackContext(): CanonicalIssuePlaybackContext =
    CanonicalIssuePlaybackContext(
        playbackSessionId = playbackSessionId,
        ended = ended,
        playMethod = playMethod,
        clientName = clientName,
        clientVersion = clientVersion,
        clientBuild = clientBuild,
        devicePlatform = devicePlatform,
        adaptationReasons = adaptationReasons,
        targetResolution = targetResolution,
        targetVideoCodec = targetVideoCodec,
        targetAudioCodec = targetAudioCodec,
        targetBitrateKbps = targetBitrateKbps,
        outputContainer = outputContainer,
        outputProtocol = outputProtocol,
        hardwareAccel = hardwareAccel,
        toneMapMode = toneMapMode,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        endReason = endReason,
        subtitle = subtitle?.toCanonicalSubtitle(),
    )

private fun CanonicalIssueClientObservations.toJsonDto(): IssueClientObservationsJsonDto =
    IssueClientObservationsJsonDto(
        decodeEngine = decodeEngine,
        droppedFrames = droppedFrames,
        subtitleDelayMs = subtitleDelayMs,
    )

private fun IssueClientObservationsJsonDto.toCanonicalClientObservations(): CanonicalIssueClientObservations =
    CanonicalIssueClientObservations(
        decodeEngine = decodeEngine,
        droppedFrames = droppedFrames,
        subtitleDelayMs = subtitleDelayMs,
    )

private fun CanonicalIssueReport.toJsonDto(): IssueReportJsonDto =
    IssueReportJsonDto(
        id = id,
        reporter =
            IssueActorJsonDto(
                externalUserId = reporter.externalUserId,
                externalProfileId = reporter.externalProfileId,
                plexId = reporter.plexId,
                jellyfinUserId = reporter.jellyfinUserId,
                email = reporter.email,
                displayName = reporter.displayName,
            ),
        description = description,
        positionMs = positionMs,
        playbackContext = playbackContext?.toJsonDto(),
        clientObservations = clientObservations?.toJsonDto(),
        createdAtMs = createdAtMs,
    )

private fun IssueReportJsonDto.toCanonicalReport(): CanonicalIssueReport =
    CanonicalIssueReport(
        id = id,
        reporter =
            CanonicalActorRef(
                externalUserId = reporter.externalUserId,
                externalProfileId = reporter.externalProfileId,
                plexId = reporter.plexId,
                jellyfinUserId = reporter.jellyfinUserId,
                email = reporter.email,
                displayName = reporter.displayName,
            ),
        description = description,
        positionMs = positionMs,
        playbackContext = playbackContext?.toCanonicalPlaybackContext(),
        clientObservations = clientObservations?.toCanonicalClientObservations(),
        createdAtMs = createdAtMs,
    )

private fun CanonicalIssueActivity.toJsonDto(): IssueActivityJsonDto =
    IssueActivityJsonDto(
        id = id,
        kind = kind,
        audience = audience,
        authorRole = authorRole,
        authorName = authorName,
        body = body,
        statusFrom = statusFrom,
        statusTo = statusTo,
        reportId = reportId,
        createdAtMs = createdAtMs,
    )

private fun IssueActivityJsonDto.toCanonicalActivity(): CanonicalIssueActivity =
    CanonicalIssueActivity(
        id = id,
        kind = kind,
        audience = audience,
        authorRole = authorRole,
        authorName = authorName,
        body = body,
        statusFrom = statusFrom,
        statusTo = statusTo,
        reportId = reportId,
        createdAtMs = createdAtMs,
    )

private fun CanonicalIssueFile.toJsonDto(): IssueFileJsonDto =
    IssueFileJsonDto(
        fileId = fileId,
        filePath = filePath,
        libraryName = libraryName,
        label = label,
        edition = edition,
        resolution = resolution,
        hdr = hdr,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        container = container,
        fileSizeBytes = fileSizeBytes,
        present = present,
    )

private fun IssueFileJsonDto.toCanonicalFile(): CanonicalIssueFile =
    CanonicalIssueFile(
        fileId = fileId,
        filePath = filePath,
        libraryName = libraryName,
        label = label,
        edition = edition,
        resolution = resolution,
        hdr = hdr,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        container = container,
        fileSizeBytes = fileSizeBytes,
        present = present,
    )

private fun CanonicalMirrorRef.toJsonDto(): IssueMirrorRefJsonDto =
    IssueMirrorRefJsonDto(
        providerHint = providerHint,
        externalId = externalId,
        externalUrl = CanonicalExternalUrl.normalizeDeepLinkUrl(externalUrl),
    )
