package app.hononeko.miru.requests

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalIds
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import java.util.Locale

/** Canonical outbound decision actions supported across request providers. */
enum class CanonicalRequestDecisionKind(
    val wireValue: String,
) {
    APPROVE("approve"),
    DECLINE("decline"),
    RETRY("retry"),
    CANCEL("cancel"),
}

/** Canonical lifecycle status of a media request across Silo, Seerr, and future request providers. */
enum class CanonicalRequestStatus(
    val wireValue: String,
) {
    PENDING("pending"),
    APPROVED("approved"),
    QUEUED("queued"),
    DOWNLOADING("downloading"),
    COMPLETED("completed"),
    DECLINED("declined"),
    CANCELLED("cancelled"),
    FAILED("failed"),
    UNKNOWN("unknown"),
    ;

    fun toQueueView(): CanonicalRequestQueueView =
        when (this) {
            PENDING -> CanonicalRequestQueueView.NEEDS_APPROVAL
            APPROVED, QUEUED, DOWNLOADING -> CanonicalRequestQueueView.IN_PROGRESS
            FAILED -> CanonicalRequestQueueView.FAILED
            COMPLETED, DECLINED, CANCELLED, UNKNOWN -> CanonicalRequestQueueView.DONE
        }

    companion object {
        fun parse(raw: String?): CanonicalRequestStatus =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "pending" -> PENDING
                "approved" -> APPROVED
                "queued" -> QUEUED
                "downloading" -> DOWNLOADING
                "completed" -> COMPLETED
                "declined" -> DECLINED
                "cancelled", "canceled" -> CANCELLED
                "failed" -> FAILED
                else -> UNKNOWN
            }
    }
}

/** High-level administrative queue bucket corresponding to the next admin action. */
enum class CanonicalRequestQueueView(
    val wireValue: String,
) {
    NEEDS_APPROVAL("needs_approval"),
    IN_PROGRESS("in_progress"),
    FAILED("failed"),
    DONE("done"),
}

/** Canonical library availability status associated with a requested title. */
enum class CanonicalMediaAvailabilityStatus(
    val wireValue: String,
) {
    UNKNOWN("unknown"),
    PENDING("pending"),
    PROCESSING("processing"),
    PARTIALLY_AVAILABLE("partially_available"),
    AVAILABLE("available"),
    DELETED("deleted"),
    ;

    companion object {
        fun parse(raw: String?): CanonicalMediaAvailabilityStatus =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "pending" -> PENDING
                "processing" -> PROCESSING
                "partially_available" -> PARTIALLY_AVAILABLE
                "available" -> AVAILABLE
                "deleted" -> DELETED
                else -> UNKNOWN
            }
    }
}

/** Origin of a media request (direct user action vs. automatic watchlist sync). */
enum class CanonicalRequestSourceOrigin(
    val wireValue: String,
) {
    DIRECT("direct"),
    WATCHLIST("watchlist"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun parse(raw: String?): CanonicalRequestSourceOrigin =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "direct" -> DIRECT
                "watchlist" -> WATCHLIST
                else -> UNKNOWN
            }
    }
}

/**
 * Immutable protocol-level capabilities of a [CanonicalRequestProvider].
 *
 * Runtime key-scope or feature-toggle restrictions (such as Silo `admin:monitor:read` or a disabled
 * request queue) are reported separately via [CanonicalRequestSourceStatus.accessMode] and
 * [CanonicalRequestSourceStatus.effectiveDecisions].
 */
data class CanonicalRequestCapabilities(
    val supportsQueueRead: Boolean = true,
    val supportsCounts: Boolean = true,
    val supportsEvents: Boolean = false,
    val supportedDecisions: Set<CanonicalRequestDecisionKind> = emptySet(),
    val supportsDeclineReason: Boolean = false,
    val supportsCancelReason: Boolean = false,
)

/**
 * Runtime status and counts discovered from a [CanonicalRequestProvider.fetchStatus] call.
 *
 * Count buckets are nullable so providers whose upstream count endpoints omit a bucket or return
 * overlapping totals (e.g. Seerr `failed` and overlapping `available`/`completed`) never fabricate
 * or double-count metrics.
 */
data class CanonicalRequestSourceStatus(
    val enabled: Boolean,
    val accessMode: CanonicalAccessMode,
    val effectiveDecisions: Set<CanonicalRequestDecisionKind> = emptySet(),
    val needsApproval: Int? = null,
    val inProgress: Int? = null,
    val failed: Int? = null,
    val done: Int? = null,
    val total: Int? = null,
)

/** Live download progress reported by an upstream request provider (when available). */
data class CanonicalRequestDownload(
    val phase: String,
    val downloads: Int = 0,
    val percent: Int? = null,
    val bytesLeft: Long? = null,
    val bytesTotal: Long? = null,
    val estimatedCompletionAtMs: Long? = null,
    val updatedAtMs: Long? = null,
)

/** Per-quality-tier routing target for a media request (e.g. 1080p vs. 4K Radarr/Sonarr/Seerr). */
data class CanonicalRequestTarget(
    val id: String,
    val quality: String? = null,
    val isAnime: Boolean = false,
    val status: String,
    val integrationKind: String? = null,
    val instanceName: String? = null,
    val routeName: String? = null,
    val externalId: String? = null,
    val externalStatus: String? = null,
    val lastError: String? = null,
    val download: CanonicalRequestDownload? = null,
)

/** Per-season library availability progress for a TV/series request. */
data class CanonicalRequestSeasonProgress(
    val seasonNumber: Int,
    val episodesAired: Int,
    val episodesAvailable: Int,
)

/** One timeline/audit event in a media request's history. */
data class CanonicalRequestEvent(
    val id: String,
    val type: String,
    val actorUserId: String? = null,
    val actorUsername: String? = null,
    val message: String? = null,
    val createdAtMs: Long,
)

/**
 * Provider-agnostic media request record normalized across the Anti-Corruption Layer.
 *
 * [title] and [year] are nullable because some providers (such as Seerr) omit them on request list
 * payloads; downstream Miru services resolve missing titles from `media_entities` without N+1 calls.
 */
data class CanonicalMediaRequest(
    val externalId: String,
    val status: CanonicalRequestStatus,
    val mediaStatus: CanonicalMediaAvailabilityStatus,
    val mediaType: CanonicalRequestMediaType,
    val is4k: Boolean = false,
    val title: String? = null,
    val year: Int? = null,
    val seasons: List<Int> = emptyList(),
    val seasonProgress: List<CanonicalRequestSeasonProgress> = emptyList(),
    val externalIds: CanonicalExternalIds = CanonicalExternalIds(),
    val requester: CanonicalActorRef? = null,
    val sourceOrigin: CanonicalRequestSourceOrigin = CanonicalRequestSourceOrigin.UNKNOWN,
    val outcomeReason: String? = null,
    val targets: List<CanonicalRequestTarget> = emptyList(),
    val download: CanonicalRequestDownload? = null,
    val mirrorRefs: List<CanonicalMirrorRef> = emptyList(),
    val requestedAtMs: Long,
    val approvedAtMs: Long? = null,
    val availableAtMs: Long? = null,
    val updatedAtMs: Long? = null,
)

/**
 * Typed outbound triage decision dispatched via [CanonicalRequestProvider.applyDecision].
 */
sealed interface CanonicalRequestDecision {
    val externalRequestId: String
    val kind: CanonicalRequestDecisionKind

    data class Approve(
        override val externalRequestId: String,
    ) : CanonicalRequestDecision {
        override val kind: CanonicalRequestDecisionKind = CanonicalRequestDecisionKind.APPROVE
    }

    data class Decline(
        override val externalRequestId: String,
        val reason: String? = null,
    ) : CanonicalRequestDecision {
        override val kind: CanonicalRequestDecisionKind = CanonicalRequestDecisionKind.DECLINE
    }

    data class Retry(
        override val externalRequestId: String,
    ) : CanonicalRequestDecision {
        override val kind: CanonicalRequestDecisionKind = CanonicalRequestDecisionKind.RETRY
    }

    data class Cancel(
        override val externalRequestId: String,
        val reason: String? = null,
    ) : CanonicalRequestDecision {
        override val kind: CanonicalRequestDecisionKind = CanonicalRequestDecisionKind.CANCEL
    }
}

/**
 * Result of dispatching a [CanonicalRequestDecision] to an upstream provider.
 *
 * Providers that transition a request in place (e.g., Silo `POST /cancel`, Seerr `POST /approve`)
 * return [Updated]; providers whose action permanently deletes the upstream record (e.g., Seerr
 * `DELETE /api/v1/request/{id}` returning HTTP 204) return [Removed].
 */
sealed interface CanonicalRequestDecisionOutcome {
    data class Updated(
        val request: CanonicalMediaRequest,
    ) : CanonicalRequestDecisionOutcome

    data object Removed : CanonicalRequestDecisionOutcome
}

/**
 * Lightweight title/year/poster metadata returned by [CanonicalRequestProvider.fetchMediaTitleInfo]
 * when a provider's list endpoint omits fields for items not yet present in `media_entities`.
 */
data class CanonicalMediaTitleInfo(
    val title: String,
    val year: Int? = null,
    val posterPath: String? = null,
)
