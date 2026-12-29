package app.hononeko.miru.persistence.model

import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssueReport
import arrow.core.Either
import java.net.URI
import java.util.Locale

private const val DEFAULT_HTTP_PORT = 80
private const val DEFAULT_HTTPS_PORT = 443

/**
 * One deduplicated logical reported issue combining a primary [ReportedIssueCacheRecord] with any
 * verified cross-source mirrored partner rows (e.g., Silo issue mirrored to Seerr).
 */
data class DeduplicatedReportedIssue(
    val primary: ReportedIssueCacheRecord,
    val mirroredPartners: List<ReportedIssueCacheRecord> = emptyList(),
) {
    /**
     * Owning member that carries `playbackSessionId` so exact session correlation uses that
     * member's `sourceType` and `serverId` even when [primary] is a mirror partner without one.
     */
    val playbackSessionOwner: ReportedIssueCacheRecord?
        get() = allMembers().firstOrNull { !it.playbackSessionId.isNullOrBlank() }

    /**
     * Merged view combining non-null metadata and rich diagnostic detail (reports, activity,
     * files, folder paths, version) across [primary] and [mirroredPartners] while preserving
     * [primary]'s owning source identity.
     */
    val merged: ReportedIssueCacheRecord
        get() {
            if (mirroredPartners.isEmpty()) return primary
            var acc = primary
            for (partner in mirroredPartners) {
                val mergedDetail = mergeDetails(acc.detail, partner.detail)
                acc =
                    acc.copy(
                        serverId = acc.serverId ?: partner.serverId,
                        title = acc.title ?: partner.title,
                        episodeTitle = acc.episodeTitle ?: partner.episodeTitle,
                        year = acc.year ?: partner.year,
                        seasonNumber = acc.seasonNumber ?: partner.seasonNumber,
                        episodeNumber = acc.episodeNumber ?: partner.episodeNumber,
                        tmdbId = acc.tmdbId ?: partner.tmdbId,
                        tvdbId = acc.tvdbId ?: partner.tvdbId,
                        imdbId = acc.imdbId ?: partner.imdbId,
                        sourceContentId = acc.sourceContentId ?: partner.sourceContentId,
                        sourceSeriesId = acc.sourceSeriesId ?: partner.sourceSeriesId,
                        mediaEntityId = acc.mediaEntityId ?: partner.mediaEntityId,
                        miruUserId = acc.miruUserId ?: partner.miruUserId,
                        miruAccountId = acc.miruAccountId ?: partner.miruAccountId,
                        reporterDisplayName = acc.reporterDisplayName ?: partner.reporterDisplayName,
                        reportCount = maxOf(acc.reportCount, partner.reportCount),
                        summaryText = acc.summaryText ?: partner.summaryText,
                        resolutionNote = acc.resolutionNote ?: partner.resolutionNote,
                        playbackSessionId = acc.playbackSessionId ?: partner.playbackSessionId,
                        detail = mergedDetail,
                        reportedAtMs = minOf(acc.reportedAtMs, partner.reportedAtMs),
                        updatedAtMs = maxOf(acc.updatedAtMs, partner.updatedAtMs),
                        resolvedAtMs = acc.resolvedAtMs ?: partner.resolvedAtMs,
                        firstSeenAtMs = minOf(acc.firstSeenAtMs, partner.firstSeenAtMs),
                        syncedAtMs = maxOf(acc.syncedAtMs, partner.syncedAtMs),
                    )
            }
            return acc
        }

    fun allMembers(): List<ReportedIssueCacheRecord> =
        buildList(1 + mirroredPartners.size) {
            add(primary)
            addAll(mirroredPartners)
        }

    private fun mergeDetails(
        base: ReportedIssueDetailPayload,
        partner: ReportedIssueDetailPayload,
    ): ReportedIssueDetailPayload {
        val reports = mergeReports(base.reports, partner.reports)
        val activity = mergeActivity(base.activity, partner.activity)
        val files = mergeFiles(base.files, partner.files)
        val folderPaths = (base.folderPaths + partner.folderPaths).mapNotNull { it.trim().takeIf(String::isNotEmpty) }.distinct()
        val mirrorRefs =
            (base.mirrorRefs + partner.mirrorRefs).distinctBy {
                it.providerHint?.lowercase(Locale.ROOT).orEmpty() to it.externalId
            }
        return ReportedIssueDetailPayload(
            detailFetched = base.detailFetched || partner.detailFetched,
            version = base.version ?: partner.version,
            reports = reports,
            activity = activity,
            files = files,
            folderPaths = folderPaths,
            mirrorRefs = mirrorRefs,
            externalReporterId = base.externalReporterId ?: partner.externalReporterId,
        )
    }

    private fun mergeReports(
        base: List<CanonicalIssueReport>,
        partner: List<CanonicalIssueReport>,
    ): List<CanonicalIssueReport> =
        (base + partner)
            .distinctBy { Triple(it.id, it.createdAtMs, it.description) }
            .sortedWith(compareBy<CanonicalIssueReport>({ it.createdAtMs }, { it.id }))

    private fun mergeActivity(
        base: List<CanonicalIssueActivity>,
        partner: List<CanonicalIssueActivity>,
    ): List<CanonicalIssueActivity> =
        (base + partner)
            .distinctBy { Triple(it.id, it.createdAtMs, it.body) }
            .sortedWith(compareBy<CanonicalIssueActivity>({ it.createdAtMs }, { it.id }))

    private fun mergeFiles(
        base: List<CanonicalIssueFile>,
        partner: List<CanonicalIssueFile>,
    ): List<CanonicalIssueFile> =
        (base + partner).distinctBy { it.fileId.ifBlank { it.filePath } }
}

/**
 * Pure, deterministic cross-source mirror correlator shared across queue views, KPI counts,
 * detail sheets, notifications, and media-details summaries (MRU-296).
 *
 * Merges a mirroring record (`origin`) with a target record (`candidate`) ONLY when:
 * 1. `origin` declares a mirror reference whose `externalId` matches `candidate.externalIssueId`
 *    (and whose `providerHint`, if present, matches `candidate.sourceType` case-insensitively),
 *    and the two records come from different `(sourceType, sourceInstanceId)` instances; AND
 * 2. Media identity is strictly compatible ([isMediaIdentityCompatible]): same [CanonicalMediaType],
 *    zero conflicting IDs among `mediaEntityId`, `tmdbId`, `tvdbId`, `imdbId`, no conflicting mirror
 *    URL origin when both `mirroredExternalUrl` and `candidateExternalBaseUrl` are available, AND
 *    at least one positive identity match (`mediaEntityId`, `tmdbId`, `tvdbId`, `imdbId`) OR a
 *    matching validated mirror URL origin.
 */
object ReportedIssueDeduplicator {
    fun deduplicate(
        records: List<ReportedIssueCacheRecord>,
        sourceExternalBaseUrls: Map<Pair<String, String>, String> = emptyMap(),
    ): List<DeduplicatedReportedIssue> {
        if (records.size <= 1) {
            return records.map { DeduplicatedReportedIssue(primary = it) }
        }

        val normalizedBaseUrls =
            sourceExternalBaseUrls.entries.associate { (key, rawUrl) ->
                (key.first.trim().lowercase(Locale.ROOT) to key.second) to CanonicalExternalUrl.normalizeBaseUrl(rawUrl)
            }

        val byProviderAndExternalId = HashMap<Pair<String, String>, MutableList<ReportedIssueCacheRecord>>(records.size)
        val byExternalId = HashMap<String, MutableList<ReportedIssueCacheRecord>>(records.size)
        for (record in records) {
            val externalId = record.externalIssueId.trim()
            val key = record.sourceType.trim().lowercase(Locale.ROOT) to externalId
            byProviderAndExternalId.getOrPut(key) { mutableListOf() } += record
            byExternalId.getOrPut(externalId) { mutableListOf() } += record
        }

        val absorbedIds = HashSet<String>()
        val partnersByPrimaryId = LinkedHashMap<String, MutableList<ReportedIssueCacheRecord>>()

        val mirrorDeclarers =
            records
                .filter { it.allMirrorRefs().isNotEmpty() }
                .sortedWith(
                    compareBy<ReportedIssueCacheRecord>(
                        { it.sourceType.lowercase(Locale.ROOT) },
                        { it.sourceInstanceId },
                        { it.externalIssueId },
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
                            if (candidate.id == origin.id || candidate.id in absorbedIds) return@filter false
                            if (
                                candidate.sourceType.equals(origin.sourceType, ignoreCase = true) &&
                                candidate.sourceInstanceId == origin.sourceInstanceId
                            ) {
                                return@filter false
                            }
                            val candidateBaseUrl =
                                normalizedBaseUrls[candidate.sourceType.trim().lowercase(Locale.ROOT) to candidate.sourceInstanceId]
                            isMediaIdentityCompatible(
                                a = origin,
                                b = candidate,
                                mirroredExternalUrl = ref.externalUrl,
                                candidateExternalBaseUrl = candidateBaseUrl,
                            )
                        }.minWithOrNull(
                            compareBy<ReportedIssueCacheRecord>(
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
                DeduplicatedReportedIssue(
                    primary = primary,
                    mirroredPartners = partnersByPrimaryId[primary.id].orEmpty(),
                )
            }
    }

    /**
     * Verifies strict media identity and optional mirror-origin compatibility before allowing a
     * cross-source mirror correlation merge.
     */
    fun isMediaIdentityCompatible(
        a: ReportedIssueCacheRecord,
        b: ReportedIssueCacheRecord,
        mirroredExternalUrl: String? = null,
        candidateExternalBaseUrl: String? = null,
    ): Boolean {
        if (a.mediaType != b.mediaType) return false

        val originMatch = evaluateUrlOriginMatch(mirroredExternalUrl, candidateExternalBaseUrl)
        if (originMatch == false) return false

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
        val aImdb = a.imdbId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
        val bImdb = b.imdbId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
        if (aImdb != null && bImdb != null) {
            if (aImdb != bImdb) return false
            hasPositiveMatch = true
        }

        return hasPositiveMatch || originMatch == true
    }

    private fun evaluateUrlOriginMatch(
        mirroredExternalUrl: String?,
        candidateExternalBaseUrl: String?,
    ): Boolean? {
        val mirrorOrigin = extractNormalizedOrigin(mirroredExternalUrl) ?: return null
        val candidateOrigin = extractNormalizedOrigin(candidateExternalBaseUrl) ?: return null
        return mirrorOrigin == candidateOrigin
    }

    private fun extractNormalizedOrigin(rawUrl: String?): String? {
        val validated = CanonicalExternalUrl.normalizeDeepLinkUrl(rawUrl) ?: return null
        val uri = Either.catch { URI(validated) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val effectivePort =
            when {
                uri.port > 0 -> uri.port
                scheme == "https" -> DEFAULT_HTTPS_PORT
                else -> DEFAULT_HTTP_PORT
            }
        return "$scheme://$host:$effectivePort"
    }
}
