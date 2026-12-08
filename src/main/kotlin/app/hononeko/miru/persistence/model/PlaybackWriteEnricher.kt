package app.hononeko.miru.persistence.model

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier

/**
 * Canonical write-time enrichment pipeline shared by both live session finalization
 * (`SessionStateEngine`) and bulk historical imports (`CanonicalHistoryImportPort`).
 *
 * Guarantees identical media-type normalization, external provider GUID normalization,
 * [PlayerPlatformNormalizer] resolution, [TranscodeCauseClassifier] classification, and
 * `enrichment_version` tracking across live-captured and imported plays before dimension and
 * Canonical Media Graph persistence (`HistoryDimensionStore` / `MediaGraphStore`).
 */
object PlaybackWriteEnricher {
    /** Monotonic enrichment schema version persisted in `stats_rollup_state.enrichment_version`. */
    const val CURRENT_ENRICHMENT_VERSION = 1

    fun enrich(
        record: PlaybackHistoryRecord,
        playerPlatformVersion: String? = null,
    ): PlaybackHistoryRecord {
        val normalizedMediaType = record.media.mediaType.trim().lowercase().ifEmpty { "unknown" }
        val normalizedMedia =
            record.media.copy(
                ratingKey = record.media.ratingKey.trim(),
                mediaType = normalizedMediaType,
                title = record.media.title.trim(),
                parentTitle = record.media.parentTitle?.trim()?.takeIf { it.isNotEmpty() },
                grandparentTitle = record.media.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() },
                thumbPath = record.media.thumbPath?.trim()?.takeIf { it.isNotEmpty() },
                librarySectionKey = record.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() },
                durationMs = record.media.durationMs.coerceAtLeast(0L),
                providerGuid = MediaProviderGuid.normalize(record.media.providerGuid),
                grandparentProviderGuid = MediaProviderGuid.normalize(record.media.grandparentProviderGuid),
            )
        val normalizedPlayerName = record.player.playerName?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedPlayerProduct = record.player.playerProduct?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedPlayer =
            record.player.copy(
                playerName = normalizedPlayerName,
                playerPlatform =
                    PlayerPlatformNormalizer.resolvePlatform(
                        platform = record.player.playerPlatform,
                        platformVersion = playerPlatformVersion,
                        product = normalizedPlayerProduct,
                        title = normalizedPlayerName,
                    ),
                playerProduct = normalizedPlayerProduct,
                playerMachineId = record.player.playerMachineId?.trim()?.takeIf { it.isNotEmpty() },
                ipAddress = record.player.ipAddress?.trim()?.takeIf { it.isNotEmpty() },
                location = record.player.location?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
            )
        val normalizedStreamTech =
            record.streamTech.copy(
                subtitleDecision = record.streamTech.subtitleDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
                subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(record.streamTech.subtitleCodec),
                serverTranscodeReasons =
                    TranscodeCauseClassifier.serializeServerTranscodeReasons(
                        TranscodeCauseClassifier.parseServerTranscodeReasons(record.streamTech.serverTranscodeReasons),
                    ),
            )
        val classification = TranscodeCauseClassifier.classify(normalizedStreamTech, normalizedMediaType)
        return record.copy(
            media = normalizedMedia,
            player = normalizedPlayer,
            streamTech = normalizedStreamTech,
            primaryTranscodeCause = classification.primaryCode,
            transcodeCauses = classification.serializedCauses,
        )
    }
}
