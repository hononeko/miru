package app.hononeko.miru.persistence.model

import app.hononeko.miru.integration.ExternalMediaType

/**
 * Date range presets for Seerr Request-to-Play Funnel analytics (MRU-167).
 */
enum class RequestFunnelRange(
    val wireValue: String,
    val days: Int?,
) {
    DAYS_30("30d", 30),
    DAYS_90("90d", 90),
    DAYS_365("365d", 365),
    ALL("all", null),
    ;

    companion object {
        fun parse(raw: String?): RequestFunnelRange? =
            when (raw?.trim()?.lowercase()) {
                "30d" -> DAYS_30
                "90d" -> DAYS_90
                "365d" -> DAYS_365
                "all" -> ALL
                else -> null
            }
    }
}

/**
 * Sort orders for the Request-to-Play requester leaderboard (`GET /api/v1/stats/request-funnel/requesters`).
 */
enum class RequestFunnelRequesterSort(
    val wireValue: String,
) {
    REQUESTS_DESC("requests_desc"),
    REQUESTS_ASC("requests_asc"),
    REQUESTER_WATCH_RATE_DESC("requester_watch_rate_desc"),
    REQUESTER_WATCH_RATE_ASC("requester_watch_rate_asc"),
    OVERALL_WATCH_RATE_DESC("overall_watch_rate_desc"),
    OVERALL_WATCH_RATE_ASC("overall_watch_rate_asc"),
    MEDIAN_TIME_ASC("median_time_asc"),
    MEDIAN_TIME_DESC("median_time_desc"),
    SIZE_DESC("size_desc"),
    SIZE_ASC("size_asc"),
    ;

    companion object {
        fun parse(raw: String?): RequestFunnelRequesterSort? =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() }
    }
}

/**
 * Canonical buckets partitioning 100% of available requests by time from availability to first play.
 */
enum class TimeToFirstPlayBucketKey(
    val wireValue: String,
    val label: String,
) {
    UNDER_24H("under_24h", "< 24h"),
    ONE_TO_7D("1_to_7d", "1–7d"),
    EIGHT_TO_30D("8_to_30d", "8–30d"),
    OVER_30D("over_30d", "30d+"),
    NEVER_WATCHED("never_watched", "Never watched"),
}

/**
 * Persistence filter for Request-to-Play Funnel analytics queries.
 */
data class RequestFunnelFilter(
    val fromMs: Long? = null,
    val serverId: String? = null,
    val mediaType: ExternalMediaType? = null,
    val activeSources: Set<Pair<String, String>>? = null,
)

/**
 * Strictly monotonic stage counts (`requested >= available >= started >= completed`).
 */
data class RequestFunnelStagesRecord(
    val requestedCount: Int,
    val availableCount: Int,
    val startedByAnyoneCount: Int,
    val completedByAnyoneCount: Int,
    val startedByRequesterCount: Int,
    val completedByRequesterCount: Int,
) {
    companion object {
        val EMPTY =
            RequestFunnelStagesRecord(
                requestedCount = 0,
                availableCount = 0,
                startedByAnyoneCount = 0,
                completedByAnyoneCount = 0,
                startedByRequesterCount = 0,
                completedByRequesterCount = 0,
            )
    }
}

/**
 * Count and share of available requests in a single time-to-first-play bucket.
 */
data class TimeToFirstPlayBucketRecord(
    val key: TimeToFirstPlayBucketKey,
    val count: Int,
    val sharePercent: Double?,
)

/**
 * Aggregated funnel & time-to-first-play stats for a single canonical requester.
 */
data class RequestFunnelRequesterRecord(
    val requesterKey: String,
    val requesterDisplayName: String? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean,
    val totalRequests: Int,
    val availableCount: Int,
    val watchedByRequesterCount: Int,
    val completedByRequesterCount: Int,
    val watchedByAnyoneCount: Int,
    val completedByAnyoneCount: Int,
    val unwatchedCount: Int,
    val medianTimeToFirstPlaySec: Long? = null,
    val requesterMedianTimeToFirstPlaySec: Long? = null,
    val totalRequestedBytes: Long = 0L,
)

/**
 * Complete Request-to-Play funnel aggregation record across both overall and per-requester views.
 */
data class RequestFunnelReportRecord(
    val stages: RequestFunnelStagesRecord,
    val totalRequestedBytes: Long,
    val medianTimeToFirstPlaySec: Long? = null,
    val p90TimeToFirstPlaySec: Long? = null,
    val requesterMedianTimeToFirstPlaySec: Long? = null,
    val requesterP90TimeToFirstPlaySec: Long? = null,
    val timeToFirstPlayBuckets: List<TimeToFirstPlayBucketRecord>,
    val requesterTimeToFirstPlayBuckets: List<TimeToFirstPlayBucketRecord>,
    val requesters: List<RequestFunnelRequesterRecord>,
) {
    companion object {
        val EMPTY_BUCKETS: List<TimeToFirstPlayBucketRecord> =
            TimeToFirstPlayBucketKey.entries.map { key ->
                TimeToFirstPlayBucketRecord(key = key, count = 0, sharePercent = null)
            }

        val EMPTY =
            RequestFunnelReportRecord(
                stages = RequestFunnelStagesRecord.EMPTY,
                totalRequestedBytes = 0L,
                medianTimeToFirstPlaySec = null,
                p90TimeToFirstPlaySec = null,
                requesterMedianTimeToFirstPlaySec = null,
                requesterP90TimeToFirstPlaySec = null,
                timeToFirstPlayBuckets = EMPTY_BUCKETS,
                requesterTimeToFirstPlayBuckets = EMPTY_BUCKETS,
                requesters = emptyList(),
            )
    }
}

/**
 * Strictly personal filter for the authenticated viewer's `/profile` request follow-through card (MRU-266).
 */
data class PersonalRequestFunnelFilter(
    val accountId: String,
    val linkedMediaUserIds: Set<String>,
    val fromMs: Long? = null,
    val activeSources: Set<Pair<String, String>>? = null,
)

/**
 * Available Seerr request belonging to the viewer that they have not yet started watching.
 */
data class PersonalWaitingRequestRecord(
    val requestId: Long,
    val canonicalId: String? = null,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val externalRequestId: String? = null,
    val mediaType: ExternalMediaType,
    val is4k: Boolean,
    val serverId: String,
    val ratingKey: String,
    val sectionKey: String? = null,
    val title: String,
    val year: Int? = null,
    val thumbPath: String? = null,
    val requestedAtMs: Long,
    val availableAtMs: Long,
)

/**
 * Personal Request-to-Play follow-through aggregation scoped exclusively to one viewer's own requests and plays.
 */
data class PersonalRequestFunnelReportRecord(
    val hasAnyRequests: Boolean,
    val requestedCount: Int,
    val availableCount: Int,
    val watchedByYouCount: Int,
    val completedByYouCount: Int,
    val unwatchedAvailableCount: Int,
    val medianTimeToFirstPlaySec: Long? = null,
    val waitingCandidates: List<PersonalWaitingRequestRecord> = emptyList(),
) {
    companion object {
        val EMPTY =
            PersonalRequestFunnelReportRecord(
                hasAnyRequests = false,
                requestedCount = 0,
                availableCount = 0,
                watchedByYouCount = 0,
                completedByYouCount = 0,
                unwatchedAvailableCount = 0,
                medianTimeToFirstPlaySec = null,
                waitingCandidates = emptyList(),
            )
    }
}
