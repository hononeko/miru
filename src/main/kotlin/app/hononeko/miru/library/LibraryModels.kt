package app.hononeko.miru.library

import app.hononeko.miru.domain.MediaCodecNormalizer
import kotlinx.serialization.Serializable

@Serializable
data class LibraryAggregates(
    val byResolution: Map<String, Int> = emptyMap(),
    val byVideoCodec: Map<String, Int> = emptyMap(),
    val byAudioCodec: Map<String, Int> = emptyMap(),
)

@Serializable
enum class LibrarySyncMode {
    FAST,
    DEEP,
}

@Serializable
data class LibrarySyncSummary(
    val mode: LibrarySyncMode,
    val syncedSections: Int,
    val failedSections: Int = 0,
    val totalItemsSynced: Int,
    val snapshotsCreated: Int,
    val prunedItems: Int,
    val syncedAtMs: Long,
)

object LibraryNormalizer {
    fun normalizeResolution(raw: String?): String = MediaCodecNormalizer.normalizeResolution(raw)

    fun normalizeCodec(raw: String?): String = MediaCodecNormalizer.normalizeCodec(raw)
}
