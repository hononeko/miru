package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.PlayerPlatformNormalizer
import java.security.MessageDigest
import java.util.Locale
import app.hononeko.miru.domain.PlayKeeperCandidate
import app.hononeko.miru.domain.PlayKeeperComparator
import app.hononeko.miru.domain.PlayRichness
import app.hononeko.miru.domain.PlayRichnessAssessment
import app.hononeko.miru.domain.ServerTieBreakMeta

private const val CLUSTER_ID_HEX_LENGTH = 16
private const val HEX_MASK = 0xFF
private const val HEX_SHIFT = 4
private const val HEX_LOW_MASK = 0x0F
private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/**
 * Compact play candidate fed into [DuplicateClusterer] for pairwise clique clustering (ADR-005 §4.1).
 */
data class ClusterablePlay(
    val id: String,
    val serverId: String,
    val userId: String,
    val mediaEntityId: Long,
    val mediaType: String,
    val title: String,
    val parentIndex: Int?,
    val mediaIndex: Int?,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val watchedDurationSec: Int,
    val assessment: PlayRichnessAssessment,
    val externalImportKey: String? = null,
    val playerPlatform: String? = null,
) {
    val window: SemanticPlayWindow
        get() = SemanticPlayWindow(startedAtMs = startedAtMs, stoppedAtMs = stoppedAtMs)

    fun toKeeperCandidate(): PlayKeeperCandidate =
        PlayKeeperCandidate(
            id = id,
            serverId = serverId,
            startedAtMs = startedAtMs,
            assessment = assessment,
        )
}

/** Valid pairwise duplicate clique with a deterministic [keeper] and 1+ [losers]. */
data class DuplicateCluster(
    val clusterId: String,
    val keeper: ClusterablePlay,
    val losers: List<ClusterablePlay>,
) {
    val watchDurationSecToRemove: Long
        get() = losers.sumOf { it.watchedDurationSec.coerceAtLeast(0).toLong() }
}

/** Non-clique transitive chain of 3+ overlapping plays flagged for safety and never auto-deleted. */
data class AmbiguousDuplicateCluster(
    val plays: List<ClusterablePlay>,
)

/** Outcome of clustering a single `(canonicalViewer, mediaEntityId)` bucket. */
data class DuplicateClusterResult(
    val clusters: List<DuplicateCluster>,
    val ambiguousClusters: List<AmbiguousDuplicateCluster>,
)

/**
 * Pure pairwise clique duplicate clusterer backed by [SemanticDeduplicator] and [PlayKeeperComparator]
 * (ADR-005 §4.1).
 *
 * Connected components where every pair `(u, v)` satisfies [SemanticDeduplicator.isMatch] (and episode
 * compatibility) produce a deterministic [DuplicateCluster]. Non-clique 3+ chains are routed to
 * [DuplicateClusterResult.ambiguousClusters] so chained rewatches are never auto-deleted.
 */
object DuplicateClusterer {
    private data class IndexedPlay(
        val play: ClusterablePlay,
        val keys: SemanticPlayMediaKeys,
        val effectiveStartMs: Long,
        val effectiveStopMs: Long,
        val ingestionSource: String,
        val normalizedPlatform: String?,
    )

    fun clusterEntityPlays(
        plays: List<ClusterablePlay>,
        includeSameServer: Boolean = false,
        preferredServerId: String? = null,
        serverMetaById: Map<String, ServerTieBreakMeta> = emptyMap(),
        toleranceMs: Long = DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS,
        minIntervalSpanMs: Long = DEFAULT_MIN_INTERVAL_SPAN_MS,
    ): DuplicateClusterResult {
        if (plays.size < 2) {
            return DuplicateClusterResult(emptyList(), emptyList())
        }

        val indexed =
            plays
                .map { play ->
                    val w = play.window
                    IndexedPlay(
                        play = play,
                        keys =
                            SemanticDeduplicator.buildMediaKeys(
                                mediaEntityId = play.mediaEntityId,
                                mediaType = play.mediaType,
                                parentIndex = play.parentIndex,
                                mediaIndex = play.mediaIndex,
                                title = play.title,
                            ),
                        effectiveStartMs = w.effectiveStartMs,
                        effectiveStopMs = w.effectiveStopMs,
                        ingestionSource = PlayRichness.classifyIngestionSource(play.externalImportKey),
                        normalizedPlatform = normalizePlatform(play.playerPlatform),
                    )
                }.sortedWith(
                    compareBy<IndexedPlay> { it.effectiveStartMs }
                        .thenBy { it.effectiveStopMs }
                        .thenBy { it.play.id },
                )

        val n = indexed.size
        val safeToleranceMs = toleranceMs.coerceAtLeast(0L)
        val safeMinSpanMs = minIntervalSpanMs.coerceAtLeast(1L)
        val adjacency = Array(n) { ArrayList<Int>() }

        // Build adjacency list using a sweep bound over sorted effectiveStartMs
        for (i in 0 until n) {
            val a = indexed[i]
            val maxPossibleBStart = a.effectiveStopMs + safeToleranceMs
            var j = i + 1
            while (j < n && indexed[j].effectiveStartMs <= maxPossibleBStart) {
                val b = indexed[j]
                if (canComparePair(a, b, includeSameServer) &&
                    playsMatch(a, b, safeToleranceMs, safeMinSpanMs)
                ) {
                    adjacency[i] += j
                    adjacency[j] += i
                }
                j++
            }
        }

        val visited = BooleanArray(n)
        val comparator = PlayKeeperComparator(preferredServerId = preferredServerId, serverMetaById = serverMetaById)
        val clusters = ArrayList<DuplicateCluster>()
        val ambiguous = ArrayList<AmbiguousDuplicateCluster>()

        for (startIdx in 0 until n) {
            if (visited[startIdx] || adjacency[startIdx].isEmpty()) continue
            val componentIndices = collectComponent(startIdx, adjacency, visited)
            if (componentIndices.size < 2) continue

            val componentPlays = componentIndices.map { indexed[it].play }
            if (!includeSameServer && componentPlays.mapTo(HashSet()) { it.serverId }.size < 2) {
                continue
            }

            if (isClique(componentIndices, adjacency)) {
                val keeper =
                    componentPlays
                        .minWith(compareBy(comparator) { it.toKeeperCandidate() })
                val losers =
                    componentPlays
                        .filter { it.id != keeper.id }
                        .sortedWith(compareBy<ClusterablePlay> { it.startedAtMs }.thenBy { it.id })
                clusters +=
                    DuplicateCluster(
                        clusterId = deterministicClusterId(componentPlays),
                        keeper = keeper,
                        losers = losers,
                    )
            } else {
                ambiguous +=
                    AmbiguousDuplicateCluster(
                        plays = componentPlays.sortedWith(compareBy<ClusterablePlay> { it.startedAtMs }.thenBy { it.id }),
                    )
            }
        }

        return DuplicateClusterResult(
            clusters = clusters.sortedWith(compareBy<DuplicateCluster> { it.keeper.startedAtMs }.thenBy { it.clusterId }),
            ambiguousClusters = ambiguous,
        )
    }

    private fun canComparePair(
        a: IndexedPlay,
        b: IndexedPlay,
        includeSameServer: Boolean,
    ): Boolean {
        if (a.play.serverId != b.play.serverId) return true
        if (!includeSameServer) return false
        // Same-server reconciliation targets cross-source overlaps (e.g. Live Miru vs Tautulli/native
        // import), never two real sessions from the same tracker (e.g. Live Miru device handoff from
        // iOS to Android TV). Conflicting known platforms on the same server are also distinct sessions.
        if (a.ingestionSource == b.ingestionSource) return false
        val platA = a.normalizedPlatform
        val platB = b.normalizedPlatform
        return platA == null || platB == null || platA == platB
    }

    private fun normalizePlatform(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.equals("unknown", ignoreCase = true)) return null
        val canonical = PlayerPlatformNormalizer.resolvePlatform(platform = trimmed) ?: trimmed
        val lowered = canonical.trim().lowercase(Locale.ROOT)
        return lowered.takeIf { it.isNotEmpty() && it != "unknown" }
    }

    private fun playsMatch(
        a: IndexedPlay,
        b: IndexedPlay,
        toleranceMs: Long,
        minIntervalSpanMs: Long,
    ): Boolean {
        if (!mediaKeysCompatible(a.keys, b.keys)) return false
        val isTrack = a.keys.primary.isTrack || b.keys.primary.isTrack
        val effectiveTol = SemanticDeduplicator.effectiveToleranceFor(toleranceMs, isTrack)
        return SemanticDeduplicator.isMatchRaw(
            aStart = a.effectiveStartMs,
            aStop = a.effectiveStopMs,
            bStart = b.effectiveStartMs,
            bStop = b.effectiveStopMs,
            toleranceMs = effectiveTol,
            minIntervalSpanMs = minIntervalSpanMs,
        )
    }

    private fun mediaKeysCompatible(
        a: SemanticPlayMediaKeys,
        b: SemanticPlayMediaKeys,
    ): Boolean {
        if (a.primary.mediaEntityId != b.primary.mediaEntityId) return false
        return when {
            a.hasEpisodeIndices && b.hasEpisodeIndices -> a.primary == b.primary
            a.hasEpisodeIndices && !b.hasEpisodeIndices ->
                b.primary.episodeDiscriminator.startsWith("epTitle:") && a.titleKey == b.primary
            !a.hasEpisodeIndices && b.hasEpisodeIndices ->
                a.primary.episodeDiscriminator.startsWith("epTitle:") && b.titleKey == a.primary
            else -> a.primary == b.primary
        }
    }

    private fun collectComponent(
        startIdx: Int,
        adjacency: Array<ArrayList<Int>>,
        visited: BooleanArray,
    ): List<Int> {
        val queue = ArrayDeque<Int>()
        val result = ArrayList<Int>()
        visited[startIdx] = true
        queue.addLast(startIdx)
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            result += u
            for (v in adjacency[u]) {
                if (!visited[v]) {
                    visited[v] = true
                    queue.addLast(v)
                }
            }
        }
        return result
    }

    private fun isClique(
        component: List<Int>,
        adjacency: Array<ArrayList<Int>>,
    ): Boolean {
        val requiredDegree = component.size - 1
        return component.all { idx -> adjacency[idx].size == requiredDegree }
    }

    private fun deterministicClusterId(plays: List<ClusterablePlay>): String {
        val payload = plays.map { it.id }.sorted().joinToString("\u001F")
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        val hex = CharArray(CLUSTER_ID_HEX_LENGTH)
        for (i in 0 until CLUSTER_ID_HEX_LENGTH / 2) {
            val v = digest[i].toInt() and HEX_MASK
            hex[i * 2] = HEX_DIGITS[v ushr HEX_SHIFT]
            hex[i * 2 + 1] = HEX_DIGITS[v and HEX_LOW_MASK]
        }
        return "dup-${String(hex)}"
    }
}
