package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import arrow.core.Either
import org.slf4j.LoggerFactory

/**
 * Filters out live streams belonging to admin-excluded library sections before they reach
 * [SessionStateEngine], preventing them from appearing in active sessions, SSE, guardrails,
 * webhooks, or `playback_history`.
 *
 * Fast path: when a server has zero excluded libraries, snapshots pass straight through with zero
 * cache lookups or upstream calls.
 *
 * For servers whose session endpoints omit `librarySectionId` (e.g. Jellyfin, Silo), missing
 * section keys are resolved via a bounded LRU cache -> `media_items_cache` ->
 * `adapter.fetchMediaSectionKey(ratingKey)` and attached to `snapshot.media.librarySectionId`.
 */
class ExcludedLibrarySessionFilter(
    private val delegate: ActiveSessionsSink,
    private val serverIdProvider: suspend () -> Either<MiruError, String>,
    private val excludedSectionsProvider: suspend (String) -> Set<String>,
    private val adapter: MediaServerAdapter,
    private val libraryRepository: LibraryAccessRepository? = null,
    clock: () -> Long = System::currentTimeMillis,
    cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
) : ActiveSessionsSink {
    private val logger = LoggerFactory.getLogger(ExcludedLibrarySessionFilter::class.java)
    private val sectionCache =
        BoundedTtlCache<String, String?>(
            maxEntries = maxCacheEntries,
            defaultTtlMs = cacheTtlMs,
            clock = clock,
            initialCapacity = INITIAL_CACHE_CAPACITY,
        )

    fun clearCache() {
        sectionCache.clear()
    }

    override suspend fun onSnapshots(
        snapshots: List<ActiveStreamSnapshot>,
        trigger: ReconcileTrigger,
        stopped: Set<StoppedPlayback>,
    ) {
        if (snapshots.isEmpty()) {
            delegate.onSnapshots(snapshots, trigger, stopped)
            return
        }
        val serverId = serverIdProvider().getOrNull()
        if (serverId.isNullOrBlank()) {
            delegate.onSnapshots(snapshots, trigger, stopped)
            return
        }
        val excludedKeys = excludedSectionsProvider(serverId)
        if (excludedKeys.isEmpty()) {
            delegate.onSnapshots(snapshots, trigger, stopped)
            return
        }

        val filtered = ArrayList<ActiveStreamSnapshot>(snapshots.size)
        for (snapshot in snapshots) {
            val resolvedSectionKey = resolveSectionKey(serverId, snapshot)
            if (resolvedSectionKey != null && resolvedSectionKey in excludedKeys) {
                continue
            }
            val enriched =
                if (resolvedSectionKey != null && snapshot.media.librarySectionId.isNullOrBlank()) {
                    snapshot.copy(media = snapshot.media.copy(librarySectionId = resolvedSectionKey))
                } else {
                    snapshot
                }
            filtered += enriched
        }
        delegate.onSnapshots(filtered, trigger, stopped)
    }

    override suspend fun tryApplyPlayingEvent(event: MediaServerEvent.PlayingEvent): Boolean =
        delegate.tryApplyPlayingEvent(event)

    internal suspend fun resolveSectionKeyForRatingKey(
        serverId: String,
        ratingKey: String,
    ): String? {
        val normalizedKey = ratingKey.trim()
        if (normalizedKey.isEmpty()) return null
        val cacheKey = "$serverId:$normalizedKey"
        sectionCache.getEntry(cacheKey)?.let { return it.value }

        val fromDb =
            libraryRepository
                ?.findSectionKeyForRatingKey(serverId, normalizedKey)
                ?.getOrNull()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        if (fromDb != null) {
            sectionCache.put(cacheKey, fromDb)
            return fromDb
        }

        val detailsCapability = adapter.mediaDetails ?: return null
        val fetched =
            detailsCapability.fetchMediaSectionKey(normalizedKey).fold(
                ifLeft = { error ->
                    logger.debug(
                        "Could not resolve library section for ratingKey={} on serverId={}: {}",
                        normalizedKey,
                        serverId,
                        error.message,
                    )
                    return null
                },
                ifRight = { raw -> raw?.trim()?.takeIf { it.isNotEmpty() } },
            )
        sectionCache.put(cacheKey, fetched)
        return fetched
    }

    private suspend fun resolveSectionKey(
        serverId: String,
        snapshot: ActiveStreamSnapshot,
    ): String? {
        val direct = snapshot.media.librarySectionId?.trim()?.takeIf { it.isNotEmpty() }
        if (direct != null) {
            return direct
        }
        return resolveSectionKeyForRatingKey(serverId, snapshot.media.ratingKey)
    }

    companion object {
        const val DEFAULT_MAX_CACHE_ENTRIES = 2_048
        const val DEFAULT_CACHE_TTL_MS = 15L * 60L * 1_000L
        private const val INITIAL_CACHE_CAPACITY = 64
    }
}
