@file:OptIn(ExperimentalSerializationApi::class)

package app.hononeko.miru.importer.core

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

const val CANONICAL_IMPORT_SCHEMA_VERSION = 1
const val DEFAULT_CANONICAL_WATCHED_THRESHOLD_PERCENT = 85
const val DEFAULT_CANONICAL_BATCH_SIZE = 2_500
const val MAX_CANONICAL_IMPORT_WARNINGS = 50

private const val CONVERSION_RANK_DIRECT_PLAY = 0
private const val CONVERSION_RANK_DIRECT_STREAM = 1
private const val CONVERSION_RANK_AUDIO_TRANSCODE = 2
private const val CONVERSION_RANK_VIDEO_TRANSCODE = 3

private val DIRECT_PLAY_DECISIONS = setOf("direct_play", "directplay")
private val DIRECT_STREAM_DECISIONS = setOf("direct_stream", "directstream", "copy")
private val DIRECT_STREAM_TRACK_DECISIONS = DIRECT_PLAY_DECISIONS + DIRECT_STREAM_DECISIONS

/**
 * Versioned canonical streaming import record (NDJSON / in-process ACL contract).
 *
 * Completely decoupled from Miru's persistence models and analytics layer so external importers
 * translate strictly into source-neutral canonical records.
 */
@Serializable
@JsonClassDiscriminator("type")
sealed interface CanonicalImportRecord {
    /**
     * Required first record in every canonical import stream carrying schema version negotiation
     * metadata and optional source server context.
     */
    @Serializable
    @SerialName("manifest")
    data class Manifest(
        val schemaVersion: Int = CANONICAL_IMPORT_SCHEMA_VERSION,
        val source: String,
        val exportedAtMs: Long,
        val sourceVersion: String? = null,
        val sourceServerId: String? = null,
        val sourceServerName: String? = null,
        val sourceServerType: String? = null,
    ) : CanonicalImportRecord

    /** Canonical imported media-user profile emitted prior to or alongside plays. */
    @Serializable
    @SerialName("user")
    data class User(
        val externalUserId: String,
        val username: String,
        val friendlyName: String? = null,
        val email: String? = null,
        val thumbUrl: String? = null,
        val isAdmin: Boolean = false,
        val lastSeenAtMs: Long? = null,
    ) : CanonicalImportRecord

    /** Canonical playback history record produced by an external importer adapter. */
    @Serializable
    @SerialName("play")
    data class Play(
        /**
         * Native source play/session/chain identifier (e.g., Tautulli `reference_id`/`id`, Tracearr chain ID).
         * When null or blank, the import port derives a deterministic fallback SHA-256 idempotency key.
         */
        val sourcePlayId: String? = null,
        val userExternalId: String,
        val userName: String? = null,
        val media: CanonicalImportMedia,
        val player: CanonicalImportPlayer = CanonicalImportPlayer(),
        val streamTech: CanonicalImportStreamTech = CanonicalImportStreamTech(),
        val viewOffsetMs: Long = 0L,
        val watchedDurationSec: Int = 0,
        val pausedDurationSec: Int = 0,
        /** Optional completion percentage (0..100) reported directly by the source. */
        val reportedCompletionPercent: Double? = null,
        /** Explicit watched status reported by sources whose watched flag applies to all media types (e.g. Tracearr). */
        val reportedWatched: Boolean? = null,
        /** Source watched-status hint used for track offset/completion fallback (e.g. Tautulli `watched_status >= 1`). */
        val trackWatchedHint: Boolean = false,
        /** True when the upstream source marked an item played without a valid play timestamp (e.g. Jellyfin stock). */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val missingTimestamp: Boolean = false,
        /**
         * True when the source measured actual playback duration for this session (e.g. Silo's
         * `admin_playback_history`), enabling `minPlayDurationSeconds` filtering parity with live
         * session tracking. Point-in-time sources (Plex/Jellyfin) leave this `false`.
         */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val hasMeasuredDuration: Boolean = false,
        /**
         * True when the row was synthesized from coarse watched state rather than a real measured
         * playback session (e.g. Streamystats `isInferred = true`). Causes
         * [CanonicalImportKeyBuilder] to emit `"<source>-inferred:<serverId>:<id>"` so the play
         * stays `PlayProvenanceTier.SPARSE_NATIVE` and never upgrades or outranks measured plays.
         */
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        val isSynthesizedSparse: Boolean = false,
        val startedAtMs: Long,
        val stoppedAtMs: Long,
    ) : CanonicalImportRecord
}

@Serializable
data class CanonicalImportMedia(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val year: Int? = null,
    val thumbPath: String? = null,
    val librarySectionKey: String? = null,
    val durationMs: Long = 0L,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
    val grandparentProviderGuid: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val grandparentExternalGuids: List<String> = emptyList(),
)

@Serializable
data class CanonicalImportPlayer(
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val playerPlatformVersion: String? = null,
    val playerProduct: String? = null,
    val playerMachineId: String? = null,
    val ipAddress: String? = null,
    val location: String? = null,
)

@Serializable
data class CanonicalImportStreamTech(
    val streamDecision: String = "direct_play",
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean = false,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val videoResolution: String? = null,
    val bandwidthKbps: Int? = null,
    val transcodeVideoCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val container: String? = null,
    val transcodeContainer: String? = null,
    val subtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val transcodeVideoResolution: String? = null,
    val audioChannels: Int? = null,
    val transcodeAudioChannels: Int? = null,
    val hdrToneMapped: Boolean = false,
    val serverTranscodeReasons: List<String> = emptyList(),
)

/**
 * Selects the more converted [CanonicalImportStreamTech] segment when merging multi-row play groups
 * (e.g. Tautulli `reference_id` chains) so a transcode segment is never erased by a direct-play resume.
 * Ties go to [later], preserving optional enrichment fields from [earlier].
 */
fun moreConvertedCanonicalStreamTech(
    earlier: CanonicalImportStreamTech,
    later: CanonicalImportStreamTech,
): CanonicalImportStreamTech {
    val earlierRank = canonicalStreamConversionRank(earlier)
    val laterRank = canonicalStreamConversionRank(later)
    return when {
        earlierRank > laterRank -> earlier
        laterRank > earlierRank -> later
        else ->
            later.copy(
                subtitleCodec = later.subtitleCodec ?: earlier.subtitleCodec,
                transcodeVideoResolution = later.transcodeVideoResolution ?: earlier.transcodeVideoResolution,
                audioChannels = later.audioChannels ?: earlier.audioChannels,
                transcodeAudioChannels = later.transcodeAudioChannels ?: earlier.transcodeAudioChannels,
                hdrToneMapped = later.hdrToneMapped || earlier.hdrToneMapped,
                serverTranscodeReasons = later.serverTranscodeReasons.ifEmpty { earlier.serverTranscodeReasons },
            )
    }
}

private fun canonicalStreamConversionRank(tech: CanonicalImportStreamTech): Int {
    val normStream = tech.streamDecision.trim().lowercase()
    if (normStream in DIRECT_PLAY_DECISIONS) return CONVERSION_RANK_DIRECT_PLAY
    if (normStream in DIRECT_STREAM_DECISIONS) return CONVERSION_RANK_DIRECT_STREAM
    val normVideo = tech.videoDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val normAudio = tech.audioDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    return when {
        normVideo == "transcode" -> CONVERSION_RANK_VIDEO_TRANSCODE
        normAudio == "transcode" && (normVideo == null || normVideo in DIRECT_STREAM_TRACK_DECISIONS) ->
            CONVERSION_RANK_AUDIO_TRANSCODE
        else -> CONVERSION_RANK_VIDEO_TRANSCODE
    }
}

/** Persistence-free descriptor of a configured Miru media server target for import mapping. */
data class CanonicalImportTargetServer(
    val id: String,
    val name: String,
    val serverType: String,
    val machineId: String,
)

/** Request to create a placeholder Miru media server when importing into an unconfigured target. */
data class CanonicalPlaceholderServerRequest(
    val name: String,
    val serverType: String,
    val machineId: String,
    val baseUrl: String,
)

/** Persistence-free summary of an existing Miru user used for source identity reconciliation. */
data class CanonicalExistingUserHint(
    val externalUserId: String,
    val username: String,
    val isAdmin: Boolean,
)

/** Persistence-free cached media metadata hint used to enrich imported plays from `media_items_cache`. */
data class CanonicalMediaCacheHint(
    val ratingKey: String,
    val sectionKey: String,
    val durationMs: Long? = null,
    val year: Int? = null,
    val thumbPath: String? = null,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
    val grandparentProviderGuid: String? = null,
    val grandparentExternalGuids: List<String> = emptyList(),
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
)

/** Per-user breakdown returned by [CanonicalImportResult] for dry-run and final import verification. */
data class CanonicalImportUserSummary(
    val userId: String,
    val externalUserId: String,
    val username: String,
    val linkedAccountId: String? = null,
    val playsRead: Int = 0,
    val playsImported: Int = 0,
    val playsUpgraded: Int = 0,
    val playsSkippedExactDuplicate: Int = 0,
    val playsSkippedSemanticDuplicate: Int = 0,
    val playsSkippedMissingTimestamp: Int = 0,
    val playsSkippedExcludedLibrary: Int = 0,
    val playsSkippedShort: Int = 0,
    val playsSkippedUnsupportedMedia: Int = 0,
    val malformedPlays: Int = 0,
)

/** Execution options for [CanonicalHistoryImportPort]. */
data class CanonicalImportOptions(
    val serverId: String,
    val dryRun: Boolean = false,
    val watchedThresholdPercent: Int = DEFAULT_CANONICAL_WATCHED_THRESHOLD_PERCENT,
    /**
     * Minimum watched duration in seconds required for plays with [CanonicalImportRecord.Play.hasMeasuredDuration]
     * set to `true` (matching live tracking's `MIN_PLAY_DURATION_SECONDS`). `0` disables short-play filtering.
     */
    val minPlayDurationSeconds: Int = 0,
    val batchSize: Int = DEFAULT_CANONICAL_BATCH_SIZE,
    val legacyKeyResolver: LegacyImportKeyResolver? = null,
    /** Whether to upgrade matching same-server sparse native plays in place with richer telemetry (ADR-005). */
    val upgradeSparsePlays: Boolean = false,
    /** Whether to enable Tier-2 semantic cross-server and live-play deduplication (ADR-004). */
    val deduplicateCrossServer: Boolean = false,
    /**
     * Whether Tier-2 semantic deduplication also deduplicates overlapping plays emitted within
     * the same import stream (`true` for native media-server history exports; `false` for
     * Tautulli/Tracearr where distinct rows inside the source DB should only be checked against
     * plays already stored in Miru).
     */
    val deduplicateWithinImport: Boolean = true,
    /** Time-window tolerance in milliseconds for Tier-2 semantic deduplication. */
    val semanticDedupToleranceMs: Long = DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS,
    /** Optional lower bound (epoch ms) narrowing preloaded existing plays for semantic deduplication. */
    val semanticDedupSinceMs: Long? = null,
    /** Library section keys to exclude from import (matching `server_excluded_libraries`). */
    val excludedSectionKeys: Set<String> = emptySet(),
    /** Whether the port should trigger post-import invalidation when plays are committed. */
    val invalidateAfterImport: Boolean = true,
    /** Optional per-batch flush callback for progress tracking and logging. */
    val onBatchFlushed: (BatchFlushDelta) -> Unit = {},
)

/** Outcome returned by [CanonicalHistoryImportPort] after ingesting a canonical import stream. */
data class CanonicalImportResult(
    val serverId: String,
    val dryRun: Boolean,
    val source: String,
    val usersDiscovered: Int,
    val usersUpserted: Int,
    val playsRead: Int,
    val playsImported: Int,
    val playsSkippedDuplicate: Int,
    val malformedPlays: Int,
    val warnings: List<String>,
    val playsUpgraded: Int = 0,
    val playsSkippedExactDuplicate: Int = playsSkippedDuplicate,
    val playsSkippedSemanticDuplicate: Int = 0,
    val playsSkippedMissingTimestamp: Int = 0,
    val playsSkippedExcludedLibrary: Int = 0,
    val playsSkippedShort: Int = 0,
    val playsSkippedUnsupportedMedia: Int = 0,
    val userSummaries: List<CanonicalImportUserSummary> = emptyList(),
)
