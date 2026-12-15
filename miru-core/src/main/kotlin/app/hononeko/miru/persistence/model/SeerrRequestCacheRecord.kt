package app.hononeko.miru.persistence.model

import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus

/**
 * Persisted row in `seerr_requests_cache`, normalized for SQLite & PostgreSQL query parity
 * across request hygiene and Request-to-Play funnel analytics (ADR-003 / MRU-263).
 */
data class SeerrRequestCacheRecord(
    val requestId: Long,
    val requestStatus: ExternalRequestStatus,
    val mediaStatus: ExternalMediaAvailabilityStatus,
    val is4k: Boolean,
    val mediaType: ExternalMediaType,
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val ratingKey: String? = null,
    val ratingKey4k: String? = null,
    val jellyfinMediaId: String? = null,
    val jellyfinMediaId4k: String? = null,
    val mediaEntityId: Long? = null,
    val seerrUserId: Long? = null,
    val requesterPlexId: String? = null,
    val requesterJellyfinUserId: String? = null,
    val requesterEmail: String? = null,
    val requesterDisplayName: String? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requestedAtMs: Long,
    val availableAtMs: Long? = null,
    val syncedAtMs: Long,
)
