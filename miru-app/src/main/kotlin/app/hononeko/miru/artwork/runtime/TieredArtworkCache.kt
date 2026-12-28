package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.resolveArtworkDiskCacheDir
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheMetricsListener
import app.hononeko.miru.artwork.ArtworkCacheStore
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.ArtworkCacheTierStats
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork

private const val MILLIS_PER_SECOND = 1_000L

/**
 * Coordinates Miru's L1 in-memory [BoundedArtworkCache] with an optional pluggable L2
 * [ArtworkCacheStore] (e.g., [DiskArtworkCache]), reporting bounded-cardinality tier telemetry.
 */
class TieredArtworkCache(
    val l1: BoundedArtworkCache = BoundedArtworkCache(),
    val l2: ArtworkCacheStore? = null,
    @Volatile var metricsListener: ArtworkCacheMetricsListener? = null,
) : AutoCloseable {
    sealed interface LookupOutcome {
        data class Hit(
            val artwork: CachedArtwork,
        ) : LookupOutcome

        data object NegativeHit : LookupOutcome

        data object Miss : LookupOutcome
    }

    /**
     * Fast synchronous L1-only check used on hot paths before target resolution.
     * Does not record misses so callers can continue to L2/upstream without double-counting.
     */
    fun getL1Only(key: String): LookupOutcome {
        l1.get(key)?.let { hit ->
            metricsListener?.onLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.HIT)
            return LookupOutcome.Hit(hit)
        }
        if (l1.isNegativeCached(key)) {
            metricsListener?.onLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.NEGATIVE_HIT)
            return LookupOutcome.NegativeHit
        }
        return LookupOutcome.Miss
    }

    /**
     * Side-effect-free L1 lookup used when probing candidate keys in multi-server fast paths.
     * Callers must invoke [recordL1Hit] only if the returned hit is actually served.
     */
    internal fun peekL1Only(key: String): LookupOutcome {
        l1.get(key)?.let { hit ->
            return LookupOutcome.Hit(hit)
        }
        if (l1.isNegativeCached(key)) {
            return LookupOutcome.NegativeHit
        }
        return LookupOutcome.Miss
    }

    internal fun recordL1Hit() {
        metricsListener?.onLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.HIT)
    }

    /**
     * Full tiered lookup: checks L1 positive -> L1 negative -> L2 store (promoting hits into L1).
     */
    suspend fun get(key: String): LookupOutcome {
        l1.get(key)?.let { hit ->
            metricsListener?.onLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.HIT)
            return LookupOutcome.Hit(hit)
        }
        if (l1.isNegativeCached(key)) {
            metricsListener?.onLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.NEGATIVE_HIT)
            return LookupOutcome.NegativeHit
        }
        metricsListener?.onLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.MISS)

        val secondary = l2 ?: return LookupOutcome.Miss
        val fromL2 = secondary.get(key)
        return if (fromL2 != null) {
            metricsListener?.onLookup(ArtworkCacheTier.L2, ArtworkCacheLookupResult.HIT)
            val promoted = l1.putCached(key = key, entry = fromL2)
            LookupOutcome.Hit(promoted)
        } else {
            metricsListener?.onLookup(ArtworkCacheTier.L2, ArtworkCacheLookupResult.MISS)
            LookupOutcome.Miss
        }
    }

    suspend fun put(
        key: String,
        bytes: ByteArray,
        contentType: String,
    ): CachedArtwork {
        val cached = l1.put(key = key, bytes = bytes, contentType = contentType)
        l2?.put(key = key, entry = cached)
        return cached
    }

    fun putNegative(key: String) {
        l1.putNegative(key)
    }

    fun statsFor(tier: ArtworkCacheTier): ArtworkCacheTierStats =
        when (tier) {
            ArtworkCacheTier.L1 -> ArtworkCacheTierStats(bytes = l1.sizeBytes(), entries = l1.entryCount())
            ArtworkCacheTier.L2 ->
                ArtworkCacheTierStats(
                    bytes = l2?.sizeBytes() ?: 0L,
                    entries = l2?.entryCount() ?: 0,
                )
        }

    suspend fun clear() {
        l1.clear()
        l2?.clear()
    }

    override fun close() {
        l2?.close()
    }

    companion object {
        fun fromConfig(
            appConfig: AppConfig,
            metricsListener: ArtworkCacheMetricsListener? = null,
        ): TieredArtworkCache {
            val cfg = appConfig.artworkCache
            val l1 =
                BoundedArtworkCache(
                    maxBytes = BoundedArtworkCache.megabytes(cfg.maxMegabytes),
                    ttlMs = cfg.ttlSeconds * MILLIS_PER_SECOND,
                    negativeTtlMs = cfg.negativeTtlSeconds * MILLIS_PER_SECOND,
                )
            val diskDir = resolveArtworkDiskCacheDir(appConfig)
            val l2 =
                diskDir?.let { dir ->
                    DiskArtworkCache.open(
                        rootDir = dir,
                        maxBytes = BoundedArtworkCache.megabytes(cfg.diskMaxMegabytes),
                        ttlMs = cfg.diskTtlSeconds * MILLIS_PER_SECOND,
                        onError = {
                            metricsListener?.onLookup(ArtworkCacheTier.L2, ArtworkCacheLookupResult.ERROR)
                        },
                    )
                }
            return TieredArtworkCache(l1 = l1, l2 = l2, metricsListener = metricsListener)
        }
    }
}
