package app.hononeko.miru.artwork


/**
 * Tier identifier used for artwork cache telemetry and metrics labels.
 */
enum class ArtworkCacheTier(
    val label: String,
) {
    L1("l1"),
    L2("l2"),
}

/**
 * Bounded-cardinality lookup outcomes reported for Prometheus telemetry.
 */
enum class ArtworkCacheLookupResult(
    val label: String,
) {
    HIT("hit"),
    MISS("miss"),
    NEGATIVE_HIT("negative_hit"),
    ERROR("error"),
}

/**
 * Observer callback invoked by [TieredArtworkCache] on cache lookups.
 */
fun interface ArtworkCacheMetricsListener {
    fun onLookup(
        tier: ArtworkCacheTier,
        result: ArtworkCacheLookupResult,
    )
}

/**
 * Snapshot of current cache occupancy for a single tier.
 */
data class ArtworkCacheTierStats(
    val bytes: Long,
    val entries: Int,
)

/**
 * Pluggable L2 persistence/storage backend for compressed artwork payloads.
 *
 * Implementations must be thread-safe, fail-open (returning `null` / ignoring write failures
 * instead of failing caller requests), and enforce their own byte/TTL bounds.
 */
interface ArtworkCacheStore : AutoCloseable {
    suspend fun get(key: String): CachedArtwork?

    suspend fun put(
        key: String,
        entry: CachedArtwork,
    )

    fun sizeBytes(): Long

    fun entryCount(): Int

    suspend fun clear()

    override fun close() {}
}
