package app.hononeko.miru.domain

import java.util.Locale

private val DEFAULT_DIRECT_PLAY_VALUES = setOf("direct_play", "directplay")

private const val WEIGHT_CODECS = 2
private const val WEIGHT_DECISION = 2
private const val WEIGHT_ENRICHED_TECH = 2
private const val WEIGHT_GEOMETRY = 1
private const val WEIGHT_PLAYER = 1
private const val WEIGHT_ORIGIN = 1

/**
 * Provenance tier of a persisted or incoming playback history row (ADR-005 §2.1).
 */
enum class PlayProvenanceTier(
    val rank: Int,
) {
    /** Native point-in-time exports lacking stream telemetry (`plex-native:`, `jellyfin-native:`). */
    SPARSE_NATIVE(0),

    /** Rich external imports or full-telemetry native exports (`tautulli:`, `tracearr:`, `silo-native:`, etc.). */
    RICH_IMPORT(1),

    /** Live-tracked Miru playback sessions (`external_import_key == null`). */
    LIVE_MIRU(2),
}

/**
 * Pure telemetry-presence signals used by [PlayRichness] to score a play without relying on
 * synthesized duration, `viewOffsetMs`, or viewer pause behavior.
 */
data class PlayTelemetrySignals(
    val externalImportKey: String?,
    val hasCodec: Boolean = false,
    val hasExplicitDecision: Boolean = false,
    val hasEnrichedTech: Boolean = false,
    val hasResolutionOrChannels: Boolean = false,
    val hasPlayerIdentity: Boolean = false,
    val hasPlatformOrOrigin: Boolean = false,
) {
    companion object {
        @Suppress("LongParameterList")
        fun fromFields(
            externalImportKey: String?,
            streamDecision: String? = null,
            videoDecision: String? = null,
            audioDecision: String? = null,
            videoCodec: String? = null,
            audioCodec: String? = null,
            videoResolution: String? = null,
            audioChannels: Int? = null,
            container: String? = null,
            bandwidthKbps: Int? = null,
            primaryTranscodeCause: String? = null,
            playerProduct: String? = null,
            playerName: String? = null,
            playerPlatform: String? = null,
            ipAddress: String? = null,
            location: String? = null,
        ): PlayTelemetrySignals {
            val normalizedStream = streamDecision?.trim()?.lowercase(Locale.ROOT)
            val nonDefaultStreamDecision =
                !normalizedStream.isNullOrEmpty() && normalizedStream !in DEFAULT_DIRECT_PLAY_VALUES
            return PlayTelemetrySignals(
                externalImportKey = externalImportKey,
                hasCodec = !videoCodec.isNullOrBlank() || !audioCodec.isNullOrBlank(),
                hasExplicitDecision =
                    !videoDecision.isNullOrBlank() ||
                        !audioDecision.isNullOrBlank() ||
                        nonDefaultStreamDecision,
                hasEnrichedTech =
                    !primaryTranscodeCause.isNullOrBlank() ||
                        !container.isNullOrBlank() ||
                        (bandwidthKbps != null && bandwidthKbps > 0),
                hasResolutionOrChannels =
                    !videoResolution.isNullOrBlank() ||
                        (audioChannels != null && audioChannels > 0),
                hasPlayerIdentity = !playerProduct.isNullOrBlank() || !playerName.isNullOrBlank(),
                hasPlatformOrOrigin =
                    !playerPlatform.isNullOrBlank() ||
                        !ipAddress.isNullOrBlank() ||
                        !location.isNullOrBlank(),
            )
        }
    }
}

/** Evaluated provenance tier, coarse stream-telemetry band, and fine `0..9` telemetry score. */
data class PlayRichnessAssessment(
    val provenanceTier: PlayProvenanceTier,
    val hasStreamTelemetry: Boolean,
    val richnessScore: Int,
)

/** Minimal server metadata used as a deterministic tiebreaker in [PlayKeeperComparator]. */
data class ServerTieBreakMeta(
    val serverId: String,
    val connected: Boolean,
    val createdAtMs: Long,
)

/** Candidate projection evaluated by [PlayKeeperComparator] to choose a duplicate cluster's keeper. */
data class PlayKeeperCandidate(
    val id: String,
    val serverId: String,
    val startedAtMs: Long,
    val assessment: PlayRichnessAssessment,
)

/**
 * Pure, framework-free play provenance & telemetry richness evaluator (ADR-005 §2.1).
 */
object PlayRichness {
    const val INGESTION_SOURCE_LIVE: String = "live"

    /** External import key prefixes classified as sparse native plays (`PlayProvenanceTier.SPARSE_NATIVE`). */
    val SPARSE_NATIVE_KEY_PREFIXES: List<String> =
        listOf("plex-native:", "jellyfin-native:", "streamystats-inferred:")

    const val MAX_RICHNESS_SCORE: Int =
        WEIGHT_CODECS + WEIGHT_DECISION + WEIGHT_ENRICHED_TECH + WEIGHT_GEOMETRY + WEIGHT_PLAYER + WEIGHT_ORIGIN

    fun isSparseNativeImportKey(externalImportKey: String?): Boolean {
        val key = externalImportKey?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return SPARSE_NATIVE_KEY_PREFIXES.any { prefix -> key.startsWith(prefix) }
    }

    /**
     * Classifies the ingestion source prefix of a history row (`"live"` when [externalImportKey] is
     * null/blank, otherwise the lowercased prefix before `:`, e.g. `"tautulli"`, `"tracearr"`,
     * `"plex-native"`, `"jellyfin-native"`, `"silo-native"`).
     */
    fun classifyIngestionSource(externalImportKey: String?): String {
        val key = externalImportKey?.trim()?.takeIf { it.isNotEmpty() } ?: return INGESTION_SOURCE_LIVE
        val colonIdx = key.indexOf(':')
        val prefix = if (colonIdx > 0) key.substring(0, colonIdx) else key
        return prefix.lowercase(Locale.ROOT)
    }

    fun classifyProvenanceTier(externalImportKey: String?): PlayProvenanceTier =
        when {
            externalImportKey.isNullOrBlank() -> PlayProvenanceTier.LIVE_MIRU
            isSparseNativeImportKey(externalImportKey) -> PlayProvenanceTier.SPARSE_NATIVE
            else -> PlayProvenanceTier.RICH_IMPORT
        }

    fun assess(signals: PlayTelemetrySignals): PlayRichnessAssessment {
        val tier = classifyProvenanceTier(signals.externalImportKey)
        var score = 0
        if (signals.hasCodec) score += WEIGHT_CODECS
        if (signals.hasExplicitDecision) score += WEIGHT_DECISION
        if (signals.hasEnrichedTech) score += WEIGHT_ENRICHED_TECH
        if (signals.hasResolutionOrChannels) score += WEIGHT_GEOMETRY
        if (signals.hasPlayerIdentity) score += WEIGHT_PLAYER
        if (signals.hasPlatformOrOrigin) score += WEIGHT_ORIGIN

        val hasStreamTelemetry =
            tier != PlayProvenanceTier.SPARSE_NATIVE &&
                (signals.hasCodec || signals.hasExplicitDecision || signals.hasEnrichedTech)
        return PlayRichnessAssessment(
            provenanceTier = tier,
            hasStreamTelemetry = hasStreamTelemetry,
            richnessScore = score,
        )
    }

    /**
     * Returns `true` when an incoming play on the **same server and user** is eligible to upgrade an
     * existing sparse native play (`plex-native:`, `jellyfin-native:`, or `streamystats-inferred:`)
     * in place.
     *
     * Any non-sparse import (`tautulli:`, `tracearr:`, etc.) or live play carries real measured
     * timestamps and duration rather than a single synthesized point-in-time scrobble, so upgrades
     * are accepted without a brittle score-inversion gate.
     */
    fun canUpgrade(
        existingServerId: String,
        existingUserId: String,
        existingExternalImportKey: String?,
        incomingServerId: String,
        incomingUserId: String,
        incomingExternalImportKey: String?,
    ): Boolean =
        existingServerId == incomingServerId &&
            existingUserId == incomingUserId &&
            isSparseNativeImportKey(existingExternalImportKey) &&
            classifyProvenanceTier(incomingExternalImportKey).rank > PlayProvenanceTier.SPARSE_NATIVE.rank
}

/**
 * Deterministic comparator placing the **best keeper first** (`minWith(comparator)` picks the keeper):
 * 1. Non-sparse provenance over `SPARSE_NATIVE`
 * 2. Coarse stream telemetry band (`hasStreamTelemetry == true` over `false`)
 * 3. Optional admin-specified [preferredServerId]
 * 4. Higher [PlayProvenanceTier.rank] (`LIVE_MIRU > RICH_IMPORT > SPARSE_NATIVE`)
 * 5. Higher fine `richnessScore` (`0..9`)
 * 6. Connected (non-placeholder) server over offline placeholder server
 * 7. Older server (`createdAtMs ASC`), then earlier `startedAtMs ASC`, then `id ASC`
 */
class PlayKeeperComparator(
    preferredServerId: String? = null,
    private val serverMetaById: Map<String, ServerTieBreakMeta> = emptyMap(),
) : Comparator<PlayKeeperCandidate> {
    private val normalizedPreferredServerId: String? = preferredServerId?.trim()?.takeIf { it.isNotEmpty() }

    override fun compare(
        a: PlayKeeperCandidate,
        b: PlayKeeperCandidate,
    ): Int {
        compareBooleanDesc(
            a.assessment.provenanceTier != PlayProvenanceTier.SPARSE_NATIVE,
            b.assessment.provenanceTier != PlayProvenanceTier.SPARSE_NATIVE,
        ).let { if (it != 0) return it }

        compareBooleanDesc(a.assessment.hasStreamTelemetry, b.assessment.hasStreamTelemetry)
            .let { if (it != 0) return it }

        if (normalizedPreferredServerId != null) {
            compareBooleanDesc(a.serverId == normalizedPreferredServerId, b.serverId == normalizedPreferredServerId)
                .let { if (it != 0) return it }
        }

        b.assessment.provenanceTier.rank.compareTo(a.assessment.provenanceTier.rank)
            .let { if (it != 0) return it }

        b.assessment.richnessScore.compareTo(a.assessment.richnessScore)
            .let { if (it != 0) return it }

        val metaA = serverMetaById[a.serverId]
        val metaB = serverMetaById[b.serverId]
        compareBooleanDesc(metaA?.connected == true, metaB?.connected == true)
            .let { if (it != 0) return it }

        (metaA?.createdAtMs ?: Long.MAX_VALUE).compareTo(metaB?.createdAtMs ?: Long.MAX_VALUE)
            .let { if (it != 0) return it }

        a.startedAtMs.compareTo(b.startedAtMs).let { if (it != 0) return it }
        return a.id.compareTo(b.id)
    }

    private fun compareBooleanDesc(
        a: Boolean,
        b: Boolean,
    ): Int =
        when {
            a == b -> 0
            a -> -1
            else -> 1
        }
}
