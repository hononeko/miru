package app.hononeko.miru.persistence.model

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.normalizeTmdbPosterPath
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDownload
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSeasonProgress
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestStatus
import app.hononeko.miru.requests.CanonicalRequestTarget
import arrow.core.Either
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

private const val LEGACY_REQUEST_ID_MASK = 0x001F_FFFF_FFFF_FFFFL // 53-bit positive safe JS integer

/**
 * Provider-agnostic persisted row in `media_requests_cache` (MRU-324).
 */
data class MediaRequestCacheRecord(
    val id: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val externalRequestId: String,
    val requestStatus: CanonicalRequestStatus,
    val mediaStatus: CanonicalMediaAvailabilityStatus,
    val is4k: Boolean = false,
    val mediaType: CanonicalRequestMediaType,
    val title: String? = null,
    val year: Int? = null,
    val seasons: List<Int> = emptyList(),
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val ratingKey: String? = null,
    val ratingKey4k: String? = null,
    val jellyfinMediaId: String? = null,
    val jellyfinMediaId4k: String? = null,
    val mediaEntityId: Long? = null,
    val externalRequesterId: String? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterDisplayName: String? = null,
    val sourceOrigin: CanonicalRequestSourceOrigin = CanonicalRequestSourceOrigin.UNKNOWN,
    val mirroredProviderHint: String? = null,
    val mirroredExternalId: String? = null,
    val detail: MediaRequestDetailPayload = MediaRequestDetailPayload.EMPTY,
    val requestedAtMs: Long,
    val approvedAtMs: Long? = null,
    val availableAtMs: Long? = null,
    val updatedAtMs: Long? = null,
    val syncedAtMs: Long,
) {
    /**
     * All normalized mirror references declared by this request, combining the indexed top-level
     * mirror columns, explicit entries stored inside [detail], and fallback target external IDs
     * when a router plugin omits `integrationKind` (e.g., Silo routing through a Seerr plugin).
     */
    fun allMirrorRefs(): List<CanonicalMirrorRef> {
        val primary =
            CanonicalMirrorRef.of(
                providerHint = mirroredProviderHint,
                externalId = mirroredExternalId,
            )
        val targetFallbacks =
            detail.targets.mapNotNull { target ->
                val normalizedKind =
                    target.integrationKind?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
                val hint =
                    when {
                        normalizedKind == null -> null
                        normalizedKind in SEERR_PROVIDER_ALIASES -> "seerr"
                        else -> return@mapNotNull null
                    }
                CanonicalMirrorRef.of(providerHint = hint, externalId = target.externalId)
            }
        val combined =
            (listOfNotNull(primary) + detail.mirrorRefs + targetFallbacks).distinctBy {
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

    private companion object {
        val SEERR_PROVIDER_ALIASES = setOf("seerr", "overseerr", "jellyseerr")
    }

    /**
     * Backwards-compatible numeric request ID for legacy `/api/v1` DTO fields (`int64`).
     * Uses the parsed numeric [externalRequestId] when possible, otherwise a deterministic positive
     * 53-bit SHA-256 prefix safe for JSON/JavaScript numbers.
     */
    fun legacyNumericRequestId(): Long =
        externalRequestId.trim().toLongOrNull()?.takeIf { it > 0L }
            ?: deterministicLegacyRequestId(sourceType, sourceInstanceId, externalRequestId)
}

/**
 * Structured provider-agnostic payload persisted in `media_requests_cache.detail_json`.
 */
data class MediaRequestDetailPayload(
    val outcomeReason: String? = null,
    val targets: List<CanonicalRequestTarget> = emptyList(),
    val download: CanonicalRequestDownload? = null,
    val seasonProgress: List<CanonicalRequestSeasonProgress> = emptyList(),
    val mirrorRefs: List<CanonicalMirrorRef> = emptyList(),
    val posterPath: String? = null,
) {
    companion object {
        val EMPTY = MediaRequestDetailPayload()
    }
}

/**
 * Persisted runtime operational status for one canonical request source in `media_request_source_status`.
 */
data class MediaRequestSourceStatusRecord(
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val requestsEnabled: Boolean = true,
    val accessMode: CanonicalAccessMode = CanonicalAccessMode.UNAVAILABLE,
    val effectiveDecisions: Set<CanonicalRequestDecisionKind> = emptySet(),
    val needsApprovalCount: Int? = null,
    val inProgressCount: Int? = null,
    val failedCount: Int? = null,
    val doneCount: Int? = null,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
)

/**
 * Admin-managed per-source configuration persisted in `media_request_source_settings` (MRU-327).
 */
data class MediaRequestSourceSettingsRecord(
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val syncEnabled: Boolean = true,
    val allowTriage: Boolean = true,
    val showExternalUrlToViewers: Boolean = false,
    val baselineRequired: Boolean = false,
    val updatedAtMs: Long = 0L,
)

/**
 * Lightweight live library metadata hydrated from `media_entities` for `/requests` rows and
 * title/year backfilling with zero N+1 upstream calls.
 */
data class MediaRequestEntityMetadata(
    val entityId: Long,
    val title: String? = null,
    val year: Int? = null,
    val liveServerId: String? = null,
    val liveRatingKey: String? = null,
    val thumbPath: String? = null,
    val isAvailable: Boolean = false,
)

/**
 * Single deduplicated media request row returned for `MediaDetailsModal` provenance across all
 * canonical request providers (Silo, Seerr, etc.).
 */
data class MediaRequestProvenanceRecord(
    val id: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val serverId: String? = null,
    val externalRequestId: String,
    val legacyRequestId: Long,
    val requestStatus: CanonicalRequestStatus,
    val mediaStatus: CanonicalMediaAvailabilityStatus,
    val is4k: Boolean,
    val tmdbId: Long? = null,
    val requesterDisplayName: String? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requestedAtMs: Long,
    val availableAtMs: Long? = null,
    val mirroredSources: List<MediaRequestMirrorSourceRef> = emptyList(),
)

/**
 * Secondary mirrored source attached to a deduplicated request (e.g., Seerr mirrored from Silo).
 */
data class MediaRequestMirrorSourceRef(
    val sourceType: String,
    val sourceInstanceId: String,
    val externalRequestId: String,
    val externalUrl: String? = null,
)

/**
 * Resolved canonical media request context for a movie or TV title across all request sources.
 */
data class MediaRequestContextRecord(
    val mediaEntityId: Long? = null,
    val tmdbId: Long? = null,
    val requests: List<MediaRequestProvenanceRecord> = emptyList(),
) {
    companion object {
        val EMPTY = MediaRequestContextRecord()
    }
}

/**
 * Computes a deterministic positive 53-bit integer ID for non-numeric external request IDs
 * (such as UUIDs) to preserve backwards compatibility on legacy `int64` API fields.
 */
fun deterministicLegacyRequestId(
    sourceType: String,
    sourceInstanceId: String,
    externalRequestId: String,
): Long {
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = digest.digest("$sourceType:$sourceInstanceId:$externalRequestId".toByteArray(StandardCharsets.UTF_8))
    var acc = 0L
    for (i in 0 until 8) {
        acc = (acc shl 8) or (bytes[i].toLong() and 0xFFL)
    }
    return (acc and LEGACY_REQUEST_ID_MASK).coerceAtLeast(1L)
}

/**
 * JSON serialization helpers for `seasons_json`, `effective_decisions_json`, and `detail_json`.
 */
object MediaRequestJsonCodec {
    private val intListSerializer = ListSerializer(Int.serializer())
    private val stringListSerializer = ListSerializer(String.serializer())

    fun encodeSeasons(seasons: List<Int>): String =
        MiruJson.encodeToString(intListSerializer, seasons.filter { it >= 0 }.distinct())

    fun decodeSeasons(raw: String?): List<Int> {
        if (raw.isNullOrBlank()) return emptyList()
        return Either
            .catch { MiruJson.decodeFromString(intListSerializer, raw) }
            .fold(ifLeft = { emptyList() }, ifRight = { list -> list.filter { it >= 0 }.distinct() })
    }

    fun encodeDecisions(decisions: Set<CanonicalRequestDecisionKind>): String =
        MiruJson.encodeToString(
            stringListSerializer,
            decisions.map { it.wireValue }.sorted(),
        )

    fun decodeDecisions(raw: String?): Set<CanonicalRequestDecisionKind> {
        if (raw.isNullOrBlank()) return emptySet()
        return Either
            .catch { MiruJson.decodeFromString(stringListSerializer, raw) }
            .fold(
                ifLeft = { emptySet() },
                ifRight = { values ->
                    values
                        .mapNotNullTo(LinkedHashSet()) { wire ->
                            CanonicalRequestDecisionKind.entries.firstOrNull {
                                it.wireValue.equals(wire.trim(), ignoreCase = true)
                            }
                        }
                },
            )
    }

    fun encodeDetail(detail: MediaRequestDetailPayload): String {
        val dto =
            MediaRequestDetailJsonDto(
                outcomeReason = detail.outcomeReason,
                targets = detail.targets.map { it.toJsonDto() },
                download = detail.download?.toJsonDto(),
                seasonProgress = detail.seasonProgress.map { it.toJsonDto() },
                mirrorRefs = detail.mirrorRefs.map { it.toJsonDto() },
                posterPath = normalizeTmdbPosterPath(detail.posterPath),
            )
        return MiruJson.encodeToString(MediaRequestDetailJsonDto.serializer(), dto)
    }

    fun decodeDetail(raw: String?): MediaRequestDetailPayload {
        if (raw.isNullOrBlank() || raw.trim() == "{}") return MediaRequestDetailPayload.EMPTY
        return Either
            .catch { MiruJson.decodeFromString(MediaRequestDetailJsonDto.serializer(), raw) }
            .fold(
                ifLeft = { MediaRequestDetailPayload.EMPTY },
                ifRight = { dto ->
                    MediaRequestDetailPayload(
                        outcomeReason = dto.outcomeReason?.trim()?.takeIf(String::isNotEmpty),
                        targets = dto.targets.map { it.toCanonicalTarget() },
                        download = dto.download?.toCanonicalDownload(),
                        seasonProgress = dto.seasonProgress.map { it.toCanonicalSeasonProgress() },
                        mirrorRefs =
                            dto.mirrorRefs.mapNotNull { ref ->
                                CanonicalMirrorRef.of(
                                    providerHint = ref.providerHint,
                                    externalId = ref.externalId,
                                    rawExternalUrl = ref.externalUrl,
                                )
                            },
                        posterPath = normalizeTmdbPosterPath(dto.posterPath),
                    )
                },
            )
    }
}

@Serializable
private data class MediaRequestDownloadJsonDto(
    val phase: String = "downloading",
    val downloads: Int = 0,
    val percent: Int? = null,
    val bytesLeft: Long? = null,
    val bytesTotal: Long? = null,
    val estimatedCompletionAtMs: Long? = null,
    val updatedAtMs: Long? = null,
)

@Serializable
private data class MediaRequestTargetJsonDto(
    val id: String = "",
    val quality: String? = null,
    val isAnime: Boolean = false,
    val status: String = "unknown",
    val integrationKind: String? = null,
    val instanceName: String? = null,
    val routeName: String? = null,
    val externalId: String? = null,
    val externalStatus: String? = null,
    val lastError: String? = null,
    val download: MediaRequestDownloadJsonDto? = null,
)

@Serializable
private data class MediaRequestSeasonProgressJsonDto(
    val seasonNumber: Int = 0,
    val episodesAired: Int = 0,
    val episodesAvailable: Int = 0,
)

@Serializable
private data class MediaRequestMirrorRefJsonDto(
    val providerHint: String? = null,
    val externalId: String = "",
    val externalUrl: String? = null,
)

@Serializable
private data class MediaRequestDetailJsonDto(
    val outcomeReason: String? = null,
    val targets: List<MediaRequestTargetJsonDto> = emptyList(),
    val download: MediaRequestDownloadJsonDto? = null,
    val seasonProgress: List<MediaRequestSeasonProgressJsonDto> = emptyList(),
    val mirrorRefs: List<MediaRequestMirrorRefJsonDto> = emptyList(),
    val posterPath: String? = null,
)

private fun CanonicalRequestDownload.toJsonDto(): MediaRequestDownloadJsonDto =
    MediaRequestDownloadJsonDto(
        phase = phase,
        downloads = downloads,
        percent = percent,
        bytesLeft = bytesLeft,
        bytesTotal = bytesTotal,
        estimatedCompletionAtMs = estimatedCompletionAtMs,
        updatedAtMs = updatedAtMs,
    )

private fun MediaRequestDownloadJsonDto.toCanonicalDownload(): CanonicalRequestDownload =
    CanonicalRequestDownload(
        phase = phase,
        downloads = downloads,
        percent = percent,
        bytesLeft = bytesLeft,
        bytesTotal = bytesTotal,
        estimatedCompletionAtMs = estimatedCompletionAtMs,
        updatedAtMs = updatedAtMs,
    )

private fun CanonicalRequestTarget.toJsonDto(): MediaRequestTargetJsonDto =
    MediaRequestTargetJsonDto(
        id = id,
        quality = quality,
        isAnime = isAnime,
        status = status,
        integrationKind = integrationKind,
        instanceName = instanceName,
        routeName = routeName,
        externalId = externalId,
        externalStatus = externalStatus,
        lastError = lastError,
        download = download?.toJsonDto(),
    )

private fun MediaRequestTargetJsonDto.toCanonicalTarget(): CanonicalRequestTarget =
    CanonicalRequestTarget(
        id = id,
        quality = quality,
        isAnime = isAnime,
        status = status,
        integrationKind = integrationKind,
        instanceName = instanceName,
        routeName = routeName,
        externalId = externalId,
        externalStatus = externalStatus,
        lastError = lastError,
        download = download?.toCanonicalDownload(),
    )

private fun CanonicalRequestSeasonProgress.toJsonDto(): MediaRequestSeasonProgressJsonDto =
    MediaRequestSeasonProgressJsonDto(
        seasonNumber = seasonNumber,
        episodesAired = episodesAired,
        episodesAvailable = episodesAvailable,
    )

private fun MediaRequestSeasonProgressJsonDto.toCanonicalSeasonProgress(): CanonicalRequestSeasonProgress =
    CanonicalRequestSeasonProgress(
        seasonNumber = seasonNumber,
        episodesAired = episodesAired,
        episodesAvailable = episodesAvailable,
    )

private fun CanonicalMirrorRef.toJsonDto(): MediaRequestMirrorRefJsonDto =
    MediaRequestMirrorRefJsonDto(
        providerHint = providerHint,
        externalId = externalId,
        externalUrl = externalUrl,
    )

/**
 * Resolves the normalized `(sourceType, sourceInstanceId)` keys of configured request providers
 * whose Requests feature is currently enabled.
 *
 * External integrations (`serverId == null`, e.g. Seerr) rely authoritatively on [CanonicalRequestProvider.isEnabled]
 * so stale DB `media_request_source_settings` rows cannot override declarative env configs (MRU-369).
 * Media-server request sources (`serverId != null`, e.g. Silo) honor `media_request_source_settings.sync_enabled`
 * (defaulting to `true` when absent).
 */
fun activeRequestSourceKeys(
    providers: List<CanonicalRequestProvider>,
    sourceSettings: List<MediaRequestSourceSettingsRecord>,
): Set<Pair<String, String>> {
    if (providers.isEmpty()) return emptySet()
    val settingsByKey =
        sourceSettings.associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
    val active = LinkedHashSet<Pair<String, String>>(providers.size)
    for (provider in providers) {
        val key = provider.source.providerType.lowercase(Locale.ROOT) to provider.source.instanceId
        val enabled =
            if (provider.source.serverId != null) {
                provider.isEnabled && settingsByKey[key]?.syncEnabled != false
            } else {
                provider.isEnabled
            }
        if (enabled) {
            active += key
        }
    }
    return active
}

/**
 * Computes the effective count of enabled request sources across both media servers and external
 * integrations using [activeRequestSourceKeys].
 */
fun effectiveEnabledRequestSourceCount(
    availability: CanonicalSourceAvailability,
    providers: List<CanonicalRequestProvider>,
    sourceSettings: List<MediaRequestSourceSettingsRecord>,
): Int {
    if (availability.configuredSourceCount <= 0) return 0
    return activeRequestSourceKeys(providers, sourceSettings).size
}
