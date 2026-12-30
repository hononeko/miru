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
private const val IPV4_OCTET_COUNT = 4
private const val IPV4_MAX_OCTET = 255
private const val IPV4_PRIVATE_10 = 10
private const val IPV4_CGNAT_FIRST = 100
private const val IPV4_CGNAT_MIN_SECOND = 64
private const val IPV4_CGNAT_MAX_SECOND = 127
private const val IPV4_LOOPBACK_FIRST = 127
private const val IPV4_LINK_LOCAL_FIRST = 169
private const val IPV4_LINK_LOCAL_SECOND = 254
private const val IPV4_PRIVATE_172_FIRST = 172
private const val IPV4_PRIVATE_172_MIN_SECOND = 16
private const val IPV4_PRIVATE_172_MAX_SECOND = 31
private const val IPV4_PRIVATE_192_FIRST = 192
private const val IPV4_PRIVATE_192_SECOND = 168
private const val IPV6_HEXTET_COUNT = 8
private const val IPV6_MAX_HEXTET = 0xFFFF
private const val IPV6_MAX_GROUP_LENGTH = 4
private const val IPV6_MAPPED_PREFIX_ZEROS = 5
private const val IPV6_MAPPED_MARKER_INDEX = 5
private const val IPV6_MAPPED_HIGH_INDEX = 6
private const val IPV6_ULA_MIN = 0xFC00
private const val IPV6_ULA_MAX = 0xFDFF
private const val IPV6_LINK_LOCAL_MIN = 0xFE80
private const val IPV6_LINK_LOCAL_MAX = 0xFEBF
private const val BYTE_SHIFT = 8
private const val BYTE_MASK = 0xFF
private const val HEX_RADIX = 16
private val INTERNAL_HOST_SUFFIXES =
    listOf(".local", ".internal", ".lan", ".home", ".home.arpa", ".localdomain", ".svc", ".cluster.local")
private val TV_FAMILY_MEDIA_TYPES =
    setOf(
        CanonicalMediaType.SHOW,
        CanonicalMediaType.SEASON,
        CanonicalMediaType.EPISODE,
    )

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
     * Verifies media identity compatibility before allowing a cross-source mirror correlation merge.
     *
     * Treats TV hierarchy types (`show`, `season`, `episode`) as one compatible family (with
     * non-contradictory season/episode numbers) and uses URL origin matching as a positive signal
     * rather than a hard veto when internal vs. browser-facing base URLs differ.
     */
    fun isMediaIdentityCompatible(
        a: ReportedIssueCacheRecord,
        b: ReportedIssueCacheRecord,
        mirroredExternalUrl: String? = null,
        candidateExternalBaseUrl: String? = null,
    ): Boolean {
        if (!areMediaTypesCompatible(a, b)) return false

        val originMatch = evaluateUrlOriginMatch(mirroredExternalUrl, candidateExternalBaseUrl)
        if (originMatch == false && isExplicitPublicOriginConflict(mirroredExternalUrl, candidateExternalBaseUrl)) {
            return false
        }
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

    private fun areMediaTypesCompatible(
        a: ReportedIssueCacheRecord,
        b: ReportedIssueCacheRecord,
    ): Boolean {
        if (a.mediaType == b.mediaType) {
            return areSeasonEpisodeCompatible(a, b)
        }
        if (a.mediaType in TV_FAMILY_MEDIA_TYPES && b.mediaType in TV_FAMILY_MEDIA_TYPES) {
            return areSeasonEpisodeCompatible(a, b)
        }
        return false
    }

    private fun areSeasonEpisodeCompatible(
        a: ReportedIssueCacheRecord,
        b: ReportedIssueCacheRecord,
    ): Boolean {
        if (a.seasonNumber != null && b.seasonNumber != null && a.seasonNumber != b.seasonNumber) {
            return false
        }
        if (a.episodeNumber != null && b.episodeNumber != null && a.episodeNumber != b.episodeNumber) {
            return false
        }
        return true
    }

    private fun isExplicitPublicOriginConflict(
        mirroredExternalUrl: String?,
        candidateExternalBaseUrl: String?,
    ): Boolean {
        val mirrorHost = extractNormalizedHost(mirroredExternalUrl) ?: return false
        val candidateHost = extractNormalizedHost(candidateExternalBaseUrl) ?: return false
        if (isInternalOrPrivateHost(mirrorHost) || isInternalOrPrivateHost(candidateHost)) {
            return false
        }
        return true
    }

    private fun extractNormalizedHost(rawUrl: String?): String? {
        val validated = CanonicalExternalUrl.normalizeDeepLinkUrl(rawUrl) ?: return null
        val uri = Either.catch { URI(validated) }.getOrNull() ?: return null
        return uri.host?.trim()?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]")?.takeIf(String::isNotEmpty)
    }

    private fun isInternalOrPrivateHost(host: String): Boolean {
        if ('.' !in host && ':' !in host) return true // single-label Docker/K8s service name or localhost
        if (':' in host) return isPrivateIpv6(host)
        if (host.all { it.isDigit() || it == '.' }) return isPrivateIpv4(host)
        return INTERNAL_HOST_SUFFIXES.any { suffix -> host.endsWith(suffix) }
    }

    private fun isPrivateIpv4(host: String): Boolean {
        val octets = parseIpv4Octets(host) ?: return false
        return isPrivateIpv4Octets(octets[0], octets[1])
    }

    private fun parseIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != IPV4_OCTET_COUNT) return null
        val octets = IntArray(IPV4_OCTET_COUNT)
        for (i in parts.indices) {
            val value = parts[i].toIntOrNull()?.takeIf { it in 0..IPV4_MAX_OCTET } ?: return null
            octets[i] = value
        }
        return octets
    }

    private fun isPrivateIpv4Octets(
        first: Int,
        second: Int,
    ): Boolean =
        when {
            first == 0 -> true
            first == IPV4_PRIVATE_10 -> true
            first == IPV4_LOOPBACK_FIRST -> true
            first == IPV4_CGNAT_FIRST && second in IPV4_CGNAT_MIN_SECOND..IPV4_CGNAT_MAX_SECOND -> true
            first == IPV4_LINK_LOCAL_FIRST && second == IPV4_LINK_LOCAL_SECOND -> true
            first == IPV4_PRIVATE_172_FIRST && second in IPV4_PRIVATE_172_MIN_SECOND..IPV4_PRIVATE_172_MAX_SECOND -> true
            first == IPV4_PRIVATE_192_FIRST && second == IPV4_PRIVATE_192_SECOND -> true
            else -> false
        }

    private fun isPrivateIpv6(rawHost: String): Boolean {
        val hextets = parseIpv6Hextets(rawHost) ?: return false
        val first = hextets[0]
        val isAllZeroPrefix = (0 until IPV6_HEXTET_COUNT - 1).all { hextets[it] == 0 }
        val isMappedIpv4 =
            (0 until IPV6_MAPPED_PREFIX_ZEROS).all { hextets[it] == 0 } &&
                hextets[IPV6_MAPPED_MARKER_INDEX] == IPV6_MAX_HEXTET
        return when {
            isAllZeroPrefix && (hextets[IPV6_HEXTET_COUNT - 1] == 0 || hextets[IPV6_HEXTET_COUNT - 1] == 1) -> true
            first in IPV6_ULA_MIN..IPV6_ULA_MAX -> true
            first in IPV6_LINK_LOCAL_MIN..IPV6_LINK_LOCAL_MAX -> true
            isMappedIpv4 -> {
                val mappedHigh = hextets[IPV6_MAPPED_HIGH_INDEX]
                isPrivateIpv4Octets((mappedHigh ushr BYTE_SHIFT) and BYTE_MASK, mappedHigh and BYTE_MASK)
            }
            else -> false
        }
    }

    private fun parseIpv6Hextets(rawHost: String): IntArray? {
        val stripped = rawHost.substringBefore('%').lowercase(Locale.ROOT)
        val normalized = normalizeEmbeddedIpv4(stripped) ?: return null
        val halves = normalized.split("::")
        if (halves.size > 2) return null
        val left = parseHexGroups(halves[0]) ?: return null
        if (halves.size == 1) {
            return if (left.size == IPV6_HEXTET_COUNT) left.toIntArray() else null
        }
        val right = parseHexGroups(halves[1]) ?: return null
        val fillZeros = IPV6_HEXTET_COUNT - left.size - right.size
        if (fillZeros < 1) return null
        val out = IntArray(IPV6_HEXTET_COUNT)
        left.forEachIndexed { idx, value -> out[idx] = value }
        right.forEachIndexed { idx, value -> out[left.size + fillZeros + idx] = value }
        return out
    }

    private fun normalizeEmbeddedIpv4(host: String): String? {
        if ('.' !in host) return host
        val lastColon = host.lastIndexOf(':')
        if (lastColon < 0) return null
        val octets = parseIpv4Octets(host.substring(lastColon + 1)) ?: return null
        val high = ((octets[0] shl BYTE_SHIFT) or octets[1]).toString(HEX_RADIX)
        val low = ((octets[2] shl BYTE_SHIFT) or octets[3]).toString(HEX_RADIX)
        return "${host.substring(0, lastColon + 1)}$high:$low"
    }

    private fun parseHexGroups(segment: String): List<Int>? {
        if (segment.isEmpty()) return emptyList()
        val parts = segment.split(':')
        val parsed = ArrayList<Int>(parts.size)
        for (part in parts) {
            if (part.isEmpty() || part.length > IPV6_MAX_GROUP_LENGTH) return null
            val value = part.toIntOrNull(HEX_RADIX)?.takeIf { it in 0..IPV6_MAX_HEXTET } ?: return null
            parsed += value
        }
        return parsed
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
