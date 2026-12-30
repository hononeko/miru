package app.hononeko.miru.persistence.model

import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.normalizeTmdbPosterPath
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestStatus
import java.util.Locale

/**
 * One deduplicated logical media request combining a primary [MediaRequestCacheRecord] with any
 * verified cross-source mirrored partner rows (e.g., Silo request routed to Seerr).
 */
data class DeduplicatedMediaRequest(
    val primary: MediaRequestCacheRecord,
    val mirroredPartners: List<MediaRequestCacheRecord> = emptyList(),
) {
    /**
     * Merged view of [primary] enriched with non-null metadata from [mirroredPartners]
     * (such as missing title, year, media entity ID, external IDs, rating keys, requester link, or
     * availability timestamp) without losing the primary record's owning source identity.
     */
    val merged: MediaRequestCacheRecord
        get() {
            if (mirroredPartners.isEmpty()) return primary
            var acc = primary
            for (partner in mirroredPartners) {
                val mergedPosterPath =
                    normalizeTmdbPosterPath(acc.detail.posterPath)
                        ?: normalizeTmdbPosterPath(partner.detail.posterPath)
                val mergedDetail =
                    if (mergedPosterPath != acc.detail.posterPath) {
                        acc.detail.copy(posterPath = mergedPosterPath)
                    } else {
                        acc.detail
                    }
                val mergedMediaStatus =
                    if (acc.requestStatus !in TERMINAL_NEGATIVE_REQUEST_STATUSES) {
                        strongerMediaAvailability(acc.mediaStatus, partner.mediaStatus)
                    } else {
                        acc.mediaStatus
                    }
                acc =
                    acc.copy(
                        mediaStatus = mergedMediaStatus,
                        title = acc.title ?: partner.title,
                        year = acc.year ?: partner.year,
                        seasons = if (acc.seasons.isNotEmpty()) acc.seasons else partner.seasons,
                        tmdbId = acc.tmdbId ?: partner.tmdbId,
                        tvdbId = acc.tvdbId ?: partner.tvdbId,
                        ratingKey = acc.ratingKey ?: partner.ratingKey,
                        ratingKey4k = acc.ratingKey4k ?: partner.ratingKey4k,
                        jellyfinMediaId = acc.jellyfinMediaId ?: partner.jellyfinMediaId,
                        jellyfinMediaId4k = acc.jellyfinMediaId4k ?: partner.jellyfinMediaId4k,
                        mediaEntityId = acc.mediaEntityId ?: partner.mediaEntityId,
                        miruUserId = acc.miruUserId ?: partner.miruUserId,
                        miruAccountId = acc.miruAccountId ?: partner.miruAccountId,
                        requesterDisplayName = acc.requesterDisplayName ?: partner.requesterDisplayName,
                        detail = mergedDetail,
                        availableAtMs = acc.availableAtMs ?: partner.availableAtMs,
                        approvedAtMs = acc.approvedAtMs ?: partner.approvedAtMs,
                        updatedAtMs =
                            when {
                                acc.updatedAtMs == null -> partner.updatedAtMs
                                partner.updatedAtMs == null -> acc.updatedAtMs
                                else -> maxOf(acc.updatedAtMs, partner.updatedAtMs)
                            },
                    )
            }
            return acc
        }
}

/**
 * Pure, deterministic cross-source mirror deduplicator shared across queue views, KPI counts,
 * Request Funnel, Zombie Requests, Personal Requests, and MediaDetails provenance (MRU-324).
 *
 * Merges a mirroring record (`origin`) with a target record (`candidate`) ONLY when:
 * 1. `origin` declares a [app.hononeko.miru.canonical.CanonicalMirrorRef] whose `externalId` matches
 *    `candidate.externalRequestId` (and, when `providerHint` is present, matches
 *    `candidate.sourceType` case-insensitively), and the two records come from different source
 *    instances, AND
 * 2. Media identity is strictly compatible ([isMediaIdentityCompatible]): same [CanonicalRequestMediaType],
 *    at least one positive identity match (`mediaEntityId`, `tmdbId`, or `tvdbId`), and zero
 *    conflicting identity values (preventing false merges across unrelated instances that happen to
 *    share numeric request IDs).
 */
object MediaRequestDeduplicator {
    fun deduplicate(records: List<MediaRequestCacheRecord>): List<DeduplicatedMediaRequest> {
        if (records.size <= 1) {
            return records.map { DeduplicatedMediaRequest(primary = it) }
        }

        val byProviderAndExternalId = HashMap<Pair<String, String>, MutableList<MediaRequestCacheRecord>>(records.size)
        val byExternalId = HashMap<String, MutableList<MediaRequestCacheRecord>>(records.size)
        for (record in records) {
            val externalId = record.externalRequestId.trim()
            val key = record.sourceType.trim().lowercase(Locale.ROOT) to externalId
            byProviderAndExternalId.getOrPut(key) { mutableListOf() } += record
            byExternalId.getOrPut(externalId) { mutableListOf() } += record
        }

        val absorbedIds = HashSet<String>()
        val partnersByPrimaryId = LinkedHashMap<String, MutableList<MediaRequestCacheRecord>>()

        // Process records that declare mirror references deterministically (oldest/richest first)
        val mirrorDeclarers =
            records
                .filter { it.allMirrorRefs().isNotEmpty() }
                .sortedWith(
                    compareBy<MediaRequestCacheRecord>(
                        { it.sourceType.lowercase(Locale.ROOT) },
                        { it.sourceInstanceId },
                        { it.externalRequestId },
                        { it.id },
                    ),
                )

        for (origin in mirrorDeclarers) {
            if (origin.id in absorbedIds) continue
            for (ref in origin.allMirrorRefs()) {
                val hint = ref.providerHint?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
                val targetExternalId = ref.externalId.trim().takeIf(String::isNotEmpty) ?: continue
                val candidates =
                    if (hint != null) {
                        byProviderAndExternalId[hint to targetExternalId].orEmpty()
                    } else {
                        byExternalId[targetExternalId].orEmpty()
                    }
                val matched =
                    candidates
                        .filter { candidate ->
                            candidate.id != origin.id &&
                                candidate.id !in absorbedIds &&
                                !(
                                    candidate.sourceType.equals(origin.sourceType, ignoreCase = true) &&
                                        candidate.sourceInstanceId == origin.sourceInstanceId
                                ) &&
                                isMediaIdentityCompatible(origin, candidate)
                        }.minWithOrNull(
                            compareBy<MediaRequestCacheRecord>(
                                { it.sourceInstanceId },
                                { it.id },
                            ),
                        )
                if (matched != null) {
                    absorbedIds += matched.id
                    partnersByPrimaryId.getOrPut(origin.id) { mutableListOf() } += matched
                }
            }
        }

        return records
            .filterNot { it.id in absorbedIds }
            .map { primary ->
                DeduplicatedMediaRequest(
                    primary = primary,
                    mirroredPartners = partnersByPrimaryId[primary.id].orEmpty(),
                )
            }
    }

    /**
     * Verifies media identity compatibility between two request records before allowing a mirror
     * correlation merge. Requires matching [CanonicalRequestMediaType], at least one positive match
     * on `mediaEntityId`, `tmdbId`, or `tvdbId`, and zero contradictory IDs.
     */
    fun isMediaIdentityCompatible(
        a: MediaRequestCacheRecord,
        b: MediaRequestCacheRecord,
    ): Boolean {
        if (a.mediaType != b.mediaType) return false

        var hasPositiveMatch = false

        if (a.mediaEntityId != null && b.mediaEntityId != null) {
            if (a.mediaEntityId != b.mediaEntityId) return false
            hasPositiveMatch = true
        }
        if (a.tmdbId != null && b.tmdbId != null) {
            if (a.tmdbId != b.tmdbId) return false
            hasPositiveMatch = true
        }
        if (a.tvdbId != null && b.tvdbId != null) {
            if (a.tvdbId != b.tvdbId) return false
            hasPositiveMatch = true
        }

        return hasPositiveMatch
    }
}

private val TERMINAL_NEGATIVE_REQUEST_STATUSES =
    setOf(
        CanonicalRequestStatus.DECLINED,
        CanonicalRequestStatus.CANCELLED,
        CanonicalRequestStatus.FAILED,
    )

private fun mediaAvailabilityRank(status: CanonicalMediaAvailabilityStatus): Int =
    when (status) {
        CanonicalMediaAvailabilityStatus.UNKNOWN,
        CanonicalMediaAvailabilityStatus.DELETED,
        -> 0
        CanonicalMediaAvailabilityStatus.PENDING -> 1
        CanonicalMediaAvailabilityStatus.PROCESSING -> 2
        CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE -> 3
        CanonicalMediaAvailabilityStatus.AVAILABLE -> 4
    }

private fun strongerMediaAvailability(
    a: CanonicalMediaAvailabilityStatus,
    b: CanonicalMediaAvailabilityStatus,
): CanonicalMediaAvailabilityStatus = if (mediaAvailabilityRank(b) > mediaAvailabilityRank(a)) b else a
