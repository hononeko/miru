package app.hononeko.miru.integration

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Canonical status of a media request fetched from an external request manager (e.g. Seerr,
 * Overseerr, or Jellyseerr).
 */
enum class ExternalRequestStatus(
    val wireValue: String,
) {
    PENDING("pending"),
    APPROVED("approved"),
    DECLINED("declined"),
    FAILED("failed"),
    COMPLETED("completed"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun parse(raw: String?): ExternalRequestStatus =
            when (raw?.trim()?.lowercase()) {
                "pending" -> PENDING
                "approved" -> APPROVED
                "declined" -> DECLINED
                "failed" -> FAILED
                "completed" -> COMPLETED
                else -> UNKNOWN
            }
    }
}

/**
 * Canonical media availability state reported by an external request manager.
 */
enum class ExternalMediaAvailabilityStatus(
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
        fun parse(raw: String?): ExternalMediaAvailabilityStatus =
            when (raw?.trim()?.lowercase()) {
                "pending" -> PENDING
                "processing" -> PROCESSING
                "partially_available" -> PARTIALLY_AVAILABLE
                "available" -> AVAILABLE
                "deleted" -> DELETED
                else -> UNKNOWN
            }
    }
}

/**
 * Canonical media type of a requested title, paired with Miru's Canonical Media Graph `media_type`.
 */
enum class ExternalMediaType(
    val wireValue: String,
    val miruMediaType: String,
) {
    MOVIE(wireValue = "movie", miruMediaType = "movie"),
    TV(wireValue = "tv", miruMediaType = "show"),
    ;

    companion object {
        fun parse(raw: String?): ExternalMediaType? =
            when (raw?.trim()?.lowercase()) {
                "movie" -> MOVIE
                "tv", "show" -> TV
                else -> null
            }
    }
}

/**
 * Canonical requester identity attributes returned by an external request manager.
 */
data class ExternalMediaRequester(
    val externalUserId: Long? = null,
    val plexId: String? = null,
    val jellyfinUserId: String? = null,
    val email: String? = null,
    val displayName: String? = null,
)

/**
 * Provider-agnostic media request record translated across the Anti-Corruption Layer (ADR-003).
 */
data class ExternalMediaRequest(
    val requestId: Long,
    val status: ExternalRequestStatus,
    val mediaStatus: ExternalMediaAvailabilityStatus,
    val is4k: Boolean,
    val mediaType: ExternalMediaType,
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val ratingKey: String? = null,
    val ratingKey4k: String? = null,
    val jellyfinMediaId: String? = null,
    val jellyfinMediaId4k: String? = null,
    val requester: ExternalMediaRequester = ExternalMediaRequester(),
    val requestedAtMs: Long,
    val availableAtMs: Long? = null,
    val updatedAtMs: Long? = null,
)

/**
 * Paginated response returned by [MediaRequestClientPort.fetchRequestsPage].
 */
data class ExternalMediaRequestPage(
    val page: Int,
    val totalPages: Int,
    val totalResults: Int,
    val results: List<ExternalMediaRequest>,
)

/**
 * Pure outbound capability port for external media request managers (Seerr / Overseerr /
 * Jellyseerr) under Miru's outbound integrations edge (ADR-003).
 */
interface MediaRequestClientPort {
    suspend fun testConnection(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, ExternalIntegrationTestResult>

    suspend fun fetchRequestsPage(
        baseUrl: String,
        apiKey: String,
        take: Int = DEFAULT_PAGE_SIZE,
        skip: Int = 0,
    ): Either<MiruError, ExternalMediaRequestPage>

    companion object {
        const val DEFAULT_PAGE_SIZE = 100
    }
}
