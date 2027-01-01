package app.hononeko.miru.issues

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalMirrorRef
import java.util.Locale

/** Canonical outbound triage decisions supported by future issue write-back flows. */
enum class CanonicalIssueDecisionKind(
    val wireValue: String,
) {
    RESOLVE("resolve"),
    REOPEN("reopen"),
    DISMISS("dismiss"),
    REPLY("reply"),
}

/** Canonical status of a reported media issue. */
enum class CanonicalIssueStatus(
    val wireValue: String,
) {
    OPEN("open"),
    RESOLVED("resolved"),
    DISMISSED("dismissed"),
    ;

    companion object {
        fun parse(raw: String?): CanonicalIssueStatus =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "resolved", "closed" -> RESOLVED
                "dismissed" -> DISMISSED
                else -> OPEN
            }
    }
}

/** Canonical category of a reported media issue. */
enum class CanonicalIssueCategory(
    val wireValue: String,
) {
    VIDEO("video"),
    AUDIO("audio"),
    SUBTITLES("subtitles"),
    METADATA("metadata"),
    VERSION("version"),
    OTHER("other"),
    ;

    companion object {
        fun parse(raw: String?): CanonicalIssueCategory =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "video" -> VIDEO
                "audio" -> AUDIO
                "subtitles", "subtitle" -> SUBTITLES
                "metadata" -> METADATA
                "version" -> VERSION
                else -> OTHER
            }
    }
}

/**
 * Immutable protocol-level capabilities of a [CanonicalIssueProvider].
 *
 * Runtime key-scope or feature-toggle restrictions (such as Silo `admin:monitor:read` degrading to
 * [CanonicalAccessMode.COUNTS_ONLY]) are reported via [CanonicalIssueSourceStatus].
 */
data class CanonicalIssueCapabilities(
    val supportsQueueRead: Boolean = true,
    val supportsCounts: Boolean = true,
    val supportsDetail: Boolean = true,
    val supportsPlaybackDiagnostics: Boolean = false,
    val supportsFileInventory: Boolean = false,
    val supportedDecisions: Set<CanonicalIssueDecisionKind> = emptySet(),
)

/**
 * Runtime status and counts discovered from a [CanonicalIssueProvider.fetchStatus] call.
 *
 * [dismissed] is nullable because providers such as Seerr only distinguish open and resolved issues.
 */
data class CanonicalIssueSourceStatus(
    val enabled: Boolean,
    val accessMode: CanonicalAccessMode,
    val effectiveDecisions: Set<CanonicalIssueDecisionKind> = emptySet(),
    val open: Int? = null,
    val resolved: Int? = null,
    val dismissed: Int? = null,
)

/** Target title/episode metadata for a reported media issue. */
data class CanonicalIssueTarget(
    val mediaType: CanonicalMediaType,
    val title: String? = null,
    val episodeTitle: String? = null,
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val externalIds: CanonicalExternalIds = CanonicalExternalIds(),
)

/** Reported media file version/edition details (when the issue targets a specific file version). */
data class CanonicalIssueVersion(
    val fileId: String? = null,
    val label: String? = null,
    val edition: String? = null,
    val resolution: String? = null,
    val videoCodec: String? = null,
    val hdr: Boolean? = null,
)

/** Active subtitle track snapshot captured when a playback issue was reported. */
data class CanonicalIssueSubtitle(
    val trackId: String? = null,
    val language: String? = null,
    val codec: String? = null,
    val format: String? = null,
    val source: String? = null,
    val delivery: String? = null,
    val forced: Boolean? = null,
    val hearingImpaired: Boolean? = null,
)

/**
 * Server-side playback session diagnostics attached to a report.
 *
 * [playbackSessionId] enables direct correlation against Miru's `playback_history` (e.g. Silo's
 * `silo-native:<serverId>:<sessionId>` session correlation).
 */
data class CanonicalIssuePlaybackContext(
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
    val subtitle: CanonicalIssueSubtitle? = null,
)

/** Client-reported diagnostic metrics captured at the time of an issue report. */
data class CanonicalIssueClientObservations(
    val decodeEngine: String? = null,
    val droppedFrames: Long? = null,
    val subtitleDelayMs: Long? = null,
)

/** Individual user report attached to a canonical media issue. */
data class CanonicalIssueReport(
    val id: String,
    val reporter: CanonicalActorRef,
    val description: String,
    val positionMs: Long? = null,
    val playbackContext: CanonicalIssuePlaybackContext? = null,
    val clientObservations: CanonicalIssueClientObservations? = null,
    val createdAtMs: Long,
)

/** Unified timeline/comment entry across Silo activity and Seerr issue comments. */
data class CanonicalIssueActivity(
    val id: String,
    val kind: String,
    val audience: String? = null,
    val authorRole: String? = null,
    val authorName: String? = null,
    val body: String,
    val statusFrom: String? = null,
    val statusTo: String? = null,
    val reportId: String? = null,
    val createdAtMs: Long,
)

/** Media file inventory entry backing a reported issue. */
data class CanonicalIssueFile(
    val fileId: String,
    val filePath: String,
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

/**
 * Provider-agnostic reported media issue normalized across the Anti-Corruption Layer.
 *
 * [reporter] is nullable on list items because Silo's `/api/v2/admin/issues` list omits reporter
 * details until [CanonicalIssueProvider.fetchIssueDetail] is called.
 */
data class CanonicalMediaIssue(
    val externalId: String,
    val revision: String? = null,
    val status: CanonicalIssueStatus,
    val category: CanonicalIssueCategory,
    val target: CanonicalIssueTarget,
    val version: CanonicalIssueVersion? = null,
    val reporter: CanonicalActorRef? = null,
    val reportCount: Int = 1,
    val summaryText: String? = null,
    val resolutionNote: String? = null,
    val mirrorRef: CanonicalMirrorRef? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val resolvedAtMs: Long? = null,
)

/** Detailed issue payload including individual reports, playback diagnostics, timeline, and files. */
data class CanonicalMediaIssueDetail(
    val issue: CanonicalMediaIssue,
    val reports: List<CanonicalIssueReport> = emptyList(),
    val activity: List<CanonicalIssueActivity> = emptyList(),
    val files: List<CanonicalIssueFile> = emptyList(),
    val folderPaths: List<String> = emptyList(),
)

/**
 * Typed outbound triage decision dispatched via [CanonicalIssueProvider.applyDecision].
 *
 * Supports optimistic concurrency via opaque [expectedRevision] (e.g. Silo `ETag` / `If-Match`).
 */
sealed interface CanonicalIssueDecision {
    val externalIssueId: String
    val kind: CanonicalIssueDecisionKind

    data class Resolve(
        override val externalIssueId: String,
        val note: String? = null,
        val expectedRevision: String? = null,
    ) : CanonicalIssueDecision {
        override val kind: CanonicalIssueDecisionKind = CanonicalIssueDecisionKind.RESOLVE
    }

    data class Reopen(
        override val externalIssueId: String,
        val expectedRevision: String? = null,
    ) : CanonicalIssueDecision {
        override val kind: CanonicalIssueDecisionKind = CanonicalIssueDecisionKind.REOPEN
    }

    data class Dismiss(
        override val externalIssueId: String,
        val note: String? = null,
        val expectedRevision: String? = null,
    ) : CanonicalIssueDecision {
        override val kind: CanonicalIssueDecisionKind = CanonicalIssueDecisionKind.DISMISS
    }

    data class Reply(
        override val externalIssueId: String,
        val message: String,
        val targetReportId: String? = null,
        val reporterVisible: Boolean = true,
    ) : CanonicalIssueDecision {
        override val kind: CanonicalIssueDecisionKind = CanonicalIssueDecisionKind.REPLY
    }
}

/**
 * Typed outcome of an outbound [CanonicalIssueProvider.applyDecision] call.
 */
sealed interface CanonicalIssueDecisionOutcome {
    /** Status mutation (`resolve`, `dismiss`, `reopen`) succeeded and returned the updated issue. */
    data class Updated(
        val issue: CanonicalMediaIssue,
    ) : CanonicalIssueDecisionOutcome

    /** Comment/reply mutation (`reply`) succeeded and returned the created timeline entry. */
    data class Replied(
        val activity: CanonicalIssueActivity,
    ) : CanonicalIssueDecisionOutcome
}
