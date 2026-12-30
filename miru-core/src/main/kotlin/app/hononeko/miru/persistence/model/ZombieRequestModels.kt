package app.hononeko.miru.persistence.model

import app.hononeko.miru.integration.ExternalMediaType

/**
 * Detection scope for Seerr zombie request hygiene queries (MRU-165).
 *
 * - [ANYONE]: flags available requested items with zero plays across all users since the request window.
 * - [REQUESTER]: flags available requested items with zero plays by the requesting person (across
 *   linked Miru account profiles), even if other users watched the title.
 */
enum class ZombieRequestScope(
    val wireValue: String,
) {
    ANYONE("anyone"),
    REQUESTER("requester"),
    ;

    companion object {
        fun parse(raw: String?): ZombieRequestScope? =
            when (raw?.trim()?.lowercase()) {
                "anyone" -> ANYONE
                "requester" -> REQUESTER
                else -> null
            }
    }
}

/**
 * Sort order for zombie request query results.
 */
enum class ZombieRequestSort(
    val wireValue: String,
) {
    SIZE_DESC("size_desc"),
    SIZE_ASC("size_asc"),
    AGE_DESC("age_desc"),
    AGE_ASC("age_asc"),
    ;

    companion object {
        fun parse(raw: String?): ZombieRequestSort? =
            when (raw?.trim()?.lowercase()) {
                "size_desc" -> SIZE_DESC
                "size_asc" -> SIZE_ASC
                "age_desc" -> AGE_DESC
                "age_asc" -> AGE_ASC
                else -> null
            }
    }
}

/**
 * Persistence filter for cross-referencing `media_requests_cache`, `media_items_cache`,
 * the Canonical Media Graph (`media_entities` / `media_entity_keys`), and `playback_history`.
 */
data class ZombieRequestFilter(
    val unwatchedCutoffMs: Long,
    val scope: ZombieRequestScope = ZombieRequestScope.ANYONE,
    val serverId: String? = null,
    val requesterId: String? = null,
    val mediaType: ExternalMediaType? = null,
    val sort: ZombieRequestSort = ZombieRequestSort.SIZE_DESC,
    val limit: Int = 50,
    val offset: Int = 0,
    val activeSources: Set<Pair<String, String>>? = null,
)

/**
 * Single zombie request row resolved to its live media footprint and play counts.
 */
data class ZombieRequestItemRecord(
    val requestId: Long,
    val canonicalId: String? = null,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val externalRequestId: String? = null,
    val mediaEntityId: Long,
    val mediaType: ExternalMediaType,
    val is4k: Boolean,
    val tmdbId: Long? = null,
    val title: String,
    val year: Int? = null,
    val serverId: String,
    val ratingKey: String,
    val thumbPath: String? = null,
    val fileSizeBytes: Long? = null,
    val videoResolution: String? = null,
    val episodeCount: Int? = null,
    val requesterKey: String,
    val requesterDisplayName: String? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean,
    val requestedAtMs: Long,
    val availableAtMs: Long,
    val totalPlayCount: Long,
    val requesterPlayCount: Long,
)

/**
 * Aggregated zombie request totals for a single canonical requester.
 */
data class ZombieRequesterBreakdownRecord(
    val requesterKey: String,
    val requesterDisplayName: String? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean,
    val zombieCount: Int,
    val totalReclaimableBytes: Long,
)

/**
 * Paginated zombie request report with full-match KPI totals and per-requester breakdown.
 */
data class ZombieRequestReportRecord(
    val items: List<ZombieRequestItemRecord>,
    val totalZombieCount: Int,
    val totalReclaimableBytes: Long,
    val requesterBreakdown: List<ZombieRequesterBreakdownRecord>,
) {
    companion object {
        val EMPTY =
            ZombieRequestReportRecord(
                items = emptyList(),
                totalZombieCount = 0,
                totalReclaimableBytes = 0L,
                requesterBreakdown = emptyList(),
            )
    }
}
