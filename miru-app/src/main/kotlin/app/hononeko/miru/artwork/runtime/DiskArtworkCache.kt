package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.artwork.ArtworkCacheStore
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

private const val DEFAULT_DISK_MAX_BYTES = 128L * 1024 * 1024
private const val DEFAULT_DISK_TTL_MS = 7L * 24 * 60 * 60 * 1000
private const val DEFAULT_DISK_MAX_ENTRY_BYTES = 8L * 1024 * 1024
private const val ENVELOPE_HEADER_PREFIX_BYTES = 4 + 8 + 8 + 2 // magic + cachedAt + expiresAt + ctLen
private const val ENVELOPE_MIN_BYTES = ENVELOPE_HEADER_PREFIX_BYTES + 2 + 1 // + etagLen + >=1 byte payload
private const val MAX_HEADER_FIELD_BYTES = 256
private const val SHARD_PREFIX_LENGTH = 2
private const val CACHE_FILE_EXTENSION = ".mac"
private const val TEMP_FILE_SUFFIX = ".tmp"
private const val ERROR_LOG_THROTTLE_MS = 60_000L
private const val INITIAL_INDEX_CAPACITY = 256
private const val INDEX_LOAD_FACTOR = 0.75f
private const val WALK_MAX_DEPTH = 2
private const val EXPIRY_HEAP_COMPACT_FACTOR = 2
private const val UNSIGNED_SHORT_MASK = 0xFFFF

private val ENVELOPE_MAGIC = byteArrayOf('M'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), 1)
private val OWNER_DIR_PERMS = PosixFilePermissions.fromString("rwx------")
private val OWNER_FILE_PERMS = PosixFilePermissions.fromString("rw-------")
private val OWNER_DIR_ATTR = PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMS)
private val OWNER_FILE_ATTR = PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMS)
private val CREATE_NEW_WRITE_OPTIONS = setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)

/**
 * Bounded local disk LRU artwork cache implementing [ArtworkCacheStore].
 *
 * Stores compressed artwork blobs in 256-bucket SHA-256 sharded flat files (`<ab>/<sha256>.mac`)
 * with atomic `.tmp` -> rename writes, owner-only permissions, compact in-memory LRU metadata
 * indexing (~120 bytes per entry), O(1)-peek min-expiry heap expiration with bounded tombstone
 * compaction, asynchronous startup hydration with direct on-disk fallback until hydrated,
 * asynchronous eviction unlinks, and fail-open I/O handling.
 *
 * Construct via [open] so root directory validation completes synchronously and background
 * hydration starts cleanly on a lifecycle-managed scope.
 */
class DiskArtworkCache private constructor(
    private val rootDir: Path,
    private val maxBytes: Long,
    private val ttlMs: Long,
    private val maxEntryBytes: Long,
    private val ioDispatcher: CoroutineDispatcher,
    private val clock: () -> Long,
    private val onError: (() -> Unit)?,
) : ArtworkCacheStore {
    private class ExpiryNode(
        val hash: String,
        val expiresAtMs: Long,
        var active: Boolean = true,
    ) : Comparable<ExpiryNode> {
        override fun compareTo(other: ExpiryNode): Int = expiresAtMs.compareTo(other.expiresAtMs)
    }

    private class HashLock {
        val mutex = ReentrantLock()
        var waiters: Int = 0
    }

    private class DiskEntryMeta(
        val path: Path,
        val sizeBytes: Long,
        val expiresAtMs: Long,
        val expiryNode: ExpiryNode,
        val version: Long,
    )

    private data class DiscoveredFile(
        val hash: String,
        val path: Path,
        val sizeBytes: Long,
        val expiresAtMs: Long,
        val lastModifiedMs: Long,
    )

    private val lock = Any()
    private val index = LinkedHashMap<String, DiskEntryMeta>(INITIAL_INDEX_CAPACITY, INDEX_LOAD_FACTOR, true)
    private var expiryQueue = PriorityQueue<ExpiryNode>(INITIAL_INDEX_CAPACITY)
    private var currentBytes: Long = 0L
    private var clearGeneration: Long = 0L
    private var nextEntryVersion: Long = 0L
    private val removedBeforeHydration = HashSet<String>()
    private val inFlightWrites = HashMap<String, Int>()
    private val hashLocks = HashMap<String, HashLock>()
    private val activeTempFiles: MutableSet<Path> = ConcurrentHashMap.newKeySet()
    private val lastErrorLogMs = AtomicLong(0L)
    private val backgroundScope =
        CoroutineScope(SupervisorJob() + ioDispatcher + CoroutineName("miru-artwork-disk-cache"))

    @Volatile
    private var hydrated: Boolean = false

    @Volatile
    private var hydrationJob: Job? = null

    @Volatile
    internal var onTempFileWritten: ((Path) -> Unit)? = null

    @Volatile
    internal var onAfterReadIndexedFile: ((Path) -> Unit)? = null

    internal val isHydrated: Boolean
        get() = hydrated

    internal suspend fun awaitHydration() {
        hydrationJob?.join()
    }

    internal fun expiryQueueSize(): Int = synchronized(lock) { expiryQueue.size }

    override suspend fun get(key: String): CachedArtwork? {
        if (maxBytes <= 0L) return null
        val hash = BoundedArtworkCache.sha256Hex(key)
        val now = clock()
        var fallbackProbe = false
        var startGeneration = 0L
        var expectedMeta: DiskEntryMeta? = null
        val entryPath =
            synchronized(lock) {
                val meta = index[hash]
                if (meta != null) {
                    if (now >= meta.expiresAtMs) {
                        index.remove(hash)
                        meta.expiryNode.active = false
                        currentBytes -= meta.sizeBytes
                        if (!hydrated) {
                            removedBeforeHydration.add(hash)
                        }
                        compactExpiryQueueIfNeededLocked()
                        scheduleDelete(listOf(meta.path))
                        return null
                    }
                    expectedMeta = meta
                    meta.path
                } else if (!hydrated) {
                    fallbackProbe = true
                    startGeneration = clearGeneration
                    resolveFilePath(hash)
                } else {
                    return null
                }
            }

        return withContext(ioDispatcher) {
            if (fallbackProbe) {
                probeUnindexedFileOnDisk(
                    hash = hash,
                    probePath = entryPath,
                    now = now,
                    startGeneration = startGeneration,
                )
            } else {
                readIndexedFileOnDisk(hash = hash, expectedMeta = requireNotNull(expectedMeta), now = now)
            }
        }
    }

    override suspend fun put(
        key: String,
        entry: CachedArtwork,
    ) {
        if (maxBytes <= 0L) return
        val now = clock()
        val diskEntry =
            entry.copy(
                cachedAtMs = now,
                expiresAtMs = now + ttlMs,
            )
        val encoded = encodeEnvelope(diskEntry)
        val fileSize = encoded.size.toLong()
        if (fileSize > maxEntryBytes || fileSize > maxBytes) return

        val hash = BoundedArtworkCache.sha256Hex(key)
        val targetPath = resolveFilePath(hash)

        val evictedPaths =
            withContext(ioDispatcher) {
                withHashLock(hash) {
                    val startGeneration =
                        synchronized(lock) {
                            inFlightWrites[hash] = (inFlightWrites[hash] ?: 0) + 1
                            clearGeneration
                        }
                    var released = false
                    try {
                        val written = writeAtomically(targetPath, encoded)
                        if (!written) return@withHashLock emptyList()

                        val (toDelete, deleteSelf) =
                            synchronized(lock) {
                                released = true
                                releaseInFlightWriteLocked(hash)
                                if (clearGeneration != startGeneration) {
                                    return@synchronized emptyList<Path>() to !isLiveOrInFlightLocked(hash)
                                }
                                index.remove(hash)?.let { prev ->
                                    prev.expiryNode.active = false
                                    currentBytes -= prev.sizeBytes
                                }
                                if (!hydrated) {
                                    removedBeforeHydration.remove(hash)
                                }
                                val evicted = mutableListOf<Path>()
                                evictExpiredLocked(now, evicted)
                                evictLruLocked(incomingBytes = fileSize, excludePath = targetPath, toDelete = evicted)
                                val node = ExpiryNode(hash = hash, expiresAtMs = diskEntry.expiresAtMs)
                                index[hash] =
                                    DiskEntryMeta(
                                        path = targetPath,
                                        sizeBytes = fileSize,
                                        expiresAtMs = diskEntry.expiresAtMs,
                                        expiryNode = node,
                                        version = ++nextEntryVersion,
                                    )
                                expiryQueue.add(node)
                                currentBytes += fileSize
                                compactExpiryQueueIfNeededLocked()
                                evicted to false
                            }
                        if (deleteSelf) {
                            deleteQuietly(targetPath)
                        }
                        toDelete
                    } finally {
                        if (!released) {
                            synchronized(lock) {
                                releaseInFlightWriteLocked(hash)
                            }
                        }
                    }
                }
            }

        if (evictedPaths.isNotEmpty()) {
            scheduleDelete(evictedPaths)
        }
    }

    override fun sizeBytes(): Long = synchronized(lock) { currentBytes }

    override fun entryCount(): Int = synchronized(lock) { index.size }

    override suspend fun clear() {
        val wasHydrated: Boolean
        val pathsToDelete =
            synchronized(lock) {
                wasHydrated = hydrated
                clearGeneration++
                val paths = index.values.map { it.path }
                index.clear()
                expiryQueue.clear()
                removedBeforeHydration.clear()
                currentBytes = 0L
                hydrated = true
                paths
            }
        hydrationJob?.cancel()
        withContext(ioDispatcher) {
            for (path in pathsToDelete) {
                deleteCacheFileIfIdle(path)
            }
            if (!wasHydrated) {
                deleteAllCacheFilesOnDisk()
            }
        }
    }

    override fun close() {
        backgroundScope.cancel()
    }

    private fun startAsyncHydration() {
        val startGen = synchronized(lock) { clearGeneration }
        hydrationJob =
            backgroundScope.launch(CoroutineName("miru-artwork-disk-hydrate")) {
                hydrateFromDisk(startGen)
            }
    }

    private suspend fun hydrateFromDisk(startGeneration: Long) {
        val discovered = scanDiskFilesForHydration(clock())
        currentCoroutineContext().ensureActive()
        // Insert oldest first so LinkedHashMap access-order preserves approximate LRU across restarts.
        discovered.sortBy { it.lastModifiedMs }

        val excessPaths = mergeHydratedFiles(discovered = discovered, startGeneration = startGeneration)
        for (path in excessPaths) {
            currentCoroutineContext().ensureActive()
            deleteCacheFileIfIdle(path)
        }
        logger.info(
            "Artwork disk cache hydrated at {} ({} entries, {} bytes, cap={} bytes)",
            rootDir,
            entryCount(),
            sizeBytes(),
            maxBytes,
        )
    }

    private suspend fun scanDiskFilesForHydration(now: Long): MutableList<DiscoveredFile> {
        val discovered = mutableListOf<DiscoveredFile>()
        try {
            Files.walk(rootDir, WALK_MAX_DEPTH).use { stream ->
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    currentCoroutineContext().ensureActive()
                    inspectStartupPath(path = iterator.next(), now = now)?.let { discovered += it }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            recordIoError("Startup scan of artwork disk cache failed", e)
        } catch (e: UncheckedIOException) {
            recordIoError("Startup scan of artwork disk cache failed", e.cause ?: e)
        }
        return discovered
    }

    private fun inspectStartupPath(
        path: Path,
        now: Long,
    ): DiscoveredFile? {
        if (path == rootDir) return null
        val fileName = path.fileName?.toString() ?: return null
        if (fileName.endsWith(TEMP_FILE_SUFFIX)) {
            if (path !in activeTempFiles) {
                deleteQuietly(path)
            }
            return null
        }
        if (!fileName.endsWith(CACHE_FILE_EXTENSION)) return null
        val hash = fileName.removeSuffix(CACHE_FILE_EXTENSION)
        if (isLiveOrInFlight(hash)) return null
        val attrs =
            try {
                Files.readAttributes(path, BasicFileAttributes::class.java)
            } catch (_: IOException) {
                return null
            }
        if (!attrs.isRegularFile) return null

        val expiresAtMs = readHeaderExpiryMs(path)
        val sizeBytes = attrs.size()
        if (isInvalidStartupFile(expiresAtMs = expiresAtMs, now = now, sizeBytes = sizeBytes)) {
            deleteIfNotLiveOrInFlight(hash, path)
            return null
        }
        return DiscoveredFile(
            hash = hash,
            path = path,
            sizeBytes = sizeBytes,
            expiresAtMs = requireNotNull(expiresAtMs),
            lastModifiedMs = attrs.lastModifiedTime().toMillis(),
        )
    }

    private fun isInvalidStartupFile(
        expiresAtMs: Long?,
        now: Long,
        sizeBytes: Long,
    ): Boolean = expiresAtMs == null || now >= expiresAtMs || sizeBytes > minOf(maxEntryBytes, maxBytes)

    private fun mergeHydratedFiles(
        discovered: List<DiscoveredFile>,
        startGeneration: Long,
    ): List<Path> {
        val excessPaths = mutableListOf<Path>()
        synchronized(lock) {
            if (clearGeneration != startGeneration) {
                removedBeforeHydration.clear()
                hydrated = true
                return emptyList()
            }
            val liveEntries =
                if (index.isNotEmpty()) {
                    ArrayList<Map.Entry<String, DiskEntryMeta>>(index.entries)
                } else {
                    emptyList()
                }
            val liveHashes = liveEntries.mapTo(HashSet(liveEntries.size)) { it.key }
            if (liveEntries.isNotEmpty()) {
                index.clear()
            }

            val mergeNow = clock()
            for (file in discovered) {
                if (file.hash in liveHashes || file.hash in removedBeforeHydration || isLiveOrInFlightLocked(file.hash)) {
                    continue
                }
                if (mergeNow >= file.expiresAtMs) {
                    excessPaths.add(file.path)
                    continue
                }
                val node = ExpiryNode(hash = file.hash, expiresAtMs = file.expiresAtMs)
                index[file.hash] =
                    DiskEntryMeta(
                        path = file.path,
                        sizeBytes = file.sizeBytes,
                        expiresAtMs = file.expiresAtMs,
                        expiryNode = node,
                        version = ++nextEntryVersion,
                    )
                expiryQueue.add(node)
                currentBytes += file.sizeBytes
            }
            for (entry in liveEntries) {
                index[entry.key] = entry.value
            }

            evictLruLocked(incomingBytes = 0L, excludePath = null, toDelete = excessPaths)
            compactExpiryQueueIfNeededLocked()
            removedBeforeHydration.clear()
            hydrated = true
        }
        return excessPaths
    }

    private fun readIndexedFileOnDisk(
        hash: String,
        expectedMeta: DiskEntryMeta,
        now: Long,
    ): CachedArtwork? =
        try {
            val raw = Files.readAllBytes(expectedMeta.path)
            val decoded = decodeEnvelope(raw)
            onAfterReadIndexedFile?.invoke(expectedMeta.path)
            if (decoded == null || now >= decoded.expiresAtMs) {
                val removed = removeFromIndexAndDelete(hash, expectedMeta)
                if (removed && decoded == null) {
                    recordIoError("Corrupt artwork cache envelope removed", null)
                }
                null
            } else {
                decoded
            }
        } catch (_: NoSuchFileException) {
            removeFromIndexOnly(hash, expectedMeta)
            null
        } catch (e: IOException) {
            recordIoError("Failed reading artwork cache file", e)
            null
        }

    private fun probeUnindexedFileOnDisk(
        hash: String,
        probePath: Path,
        now: Long,
        startGeneration: Long,
    ): CachedArtwork? =
        try {
            val fileSize = Files.size(probePath)
            if (fileSize > maxEntryBytes || fileSize > maxBytes) {
                deleteIfNotLiveOrInFlight(hash, probePath, markRemovedIfUnhydrated = true)
                null
            } else {
                val raw = Files.readAllBytes(probePath)
                val decoded = decodeEnvelope(raw)
                if (decoded == null || now >= decoded.expiresAtMs) {
                    val deleted = deleteIfNotLiveOrInFlight(hash, probePath, markRemovedIfUnhydrated = true)
                    if (deleted && decoded == null) {
                        recordIoError("Corrupt artwork cache envelope removed", null)
                    }
                    null
                } else {
                    insertProbedEntry(
                        hash = hash,
                        path = probePath,
                        sizeBytes = raw.size.toLong(),
                        expiresAtMs = decoded.expiresAtMs,
                        now = now,
                        startGeneration = startGeneration,
                    )
                    decoded
                }
            }
        } catch (_: NoSuchFileException) {
            null
        } catch (e: IOException) {
            recordIoError("Failed reading artwork cache file", e)
            null
        }

    private fun insertProbedEntry(
        hash: String,
        path: Path,
        sizeBytes: Long,
        expiresAtMs: Long,
        now: Long,
        startGeneration: Long,
    ) {
        val evictedPaths =
            withHashLock(hash) {
                synchronized(lock) {
                    if (clearGeneration != startGeneration || isLiveOrInFlightLocked(hash)) {
                        return@withHashLock emptyList()
                    }
                    val toDelete = mutableListOf<Path>()
                    evictExpiredLocked(now, toDelete)
                    evictLruLocked(incomingBytes = sizeBytes, excludePath = path, toDelete = toDelete)
                    val node = ExpiryNode(hash = hash, expiresAtMs = expiresAtMs)
                    index[hash] =
                        DiskEntryMeta(
                            path = path,
                            sizeBytes = sizeBytes,
                            expiresAtMs = expiresAtMs,
                            expiryNode = node,
                            version = ++nextEntryVersion,
                        )
                    expiryQueue.add(node)
                    currentBytes += sizeBytes
                    compactExpiryQueueIfNeededLocked()
                    toDelete
                }
            }
        if (evictedPaths.isNotEmpty()) {
            scheduleDelete(evictedPaths)
        }
    }

    private fun releaseInFlightWriteLocked(hash: String) {
        val count = inFlightWrites[hash] ?: return
        if (count <= 1) {
            inFlightWrites.remove(hash)
        } else {
            inFlightWrites[hash] = count - 1
        }
    }

    private fun isLiveOrInFlightLocked(hash: String): Boolean = index.containsKey(hash) || hash in inFlightWrites

    private fun isLiveOrInFlight(hash: String): Boolean = synchronized(lock) { isLiveOrInFlightLocked(hash) }

    private inline fun <T> withHashLock(
        hash: String,
        block: () -> T,
    ): T {
        val entry =
            synchronized(lock) {
                hashLocks.getOrPut(hash) { HashLock() }.also { it.waiters++ }
            }
        entry.mutex.lock()
        try {
            return block()
        } finally {
            entry.mutex.unlock()
            synchronized(lock) {
                entry.waiters--
                if (entry.waiters == 0) {
                    hashLocks.remove(hash, entry)
                }
            }
        }
    }

    private fun deleteIfNotLiveOrInFlight(
        hash: String,
        path: Path,
        markRemovedIfUnhydrated: Boolean = false,
    ): Boolean {
        if (isLiveOrInFlight(hash)) return false
        return withHashLock(hash) {
            val canDelete =
                synchronized(lock) {
                    if (isLiveOrInFlightLocked(hash)) {
                        false
                    } else {
                        if (markRemovedIfUnhydrated && !hydrated) {
                            removedBeforeHydration.add(hash)
                        }
                        true
                    }
                }
            if (canDelete) {
                deleteQuietly(path)
            }
            canDelete
        }
    }

    private fun deleteCacheFileIfIdle(path: Path) {
        val fileName = path.fileName?.toString() ?: return
        if (fileName.endsWith(CACHE_FILE_EXTENSION)) {
            deleteIfNotLiveOrInFlight(fileName.removeSuffix(CACHE_FILE_EXTENSION), path)
        } else if (fileName.endsWith(TEMP_FILE_SUFFIX) && path !in activeTempFiles) {
            deleteQuietly(path)
        }
    }

    private fun deleteAllCacheFilesOnDisk() {
        try {
            Files.walk(rootDir, WALK_MAX_DEPTH).use { stream ->
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (path == rootDir) continue
                    deleteCacheFileIfIdle(path)
                }
            }
        } catch (_: IOException) {
            // Best-effort clear on disk
        } catch (_: UncheckedIOException) {
            // Best-effort clear on disk
        }
    }

    private fun resolveFilePath(hash: String): Path {
        val shard = hash.substring(0, SHARD_PREFIX_LENGTH)
        return rootDir.resolve(shard).resolve("$hash$CACHE_FILE_EXTENSION")
    }

    private fun writeAtomically(
        targetPath: Path,
        data: ByteArray,
    ): Boolean {
        var tmpPath: Path? = null
        return try {
            val parent = targetPath.parent
            if (parent != null && !Files.exists(parent)) {
                createOwnerOnlyDirectories(parent)
            }
            val candidate = targetPath.resolveSibling("${targetPath.fileName}.${UUID.randomUUID()}$TEMP_FILE_SUFFIX")
            activeTempFiles.add(candidate)
            tmpPath = candidate
            writeOwnerOnlyFile(candidate, data)
            onTempFileWritten?.invoke(candidate)
            try {
                Files.move(candidate, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(candidate, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (e: IOException) {
            tmpPath?.let(::deleteQuietly)
            recordIoError("Failed writing artwork cache file", e)
            false
        } finally {
            tmpPath?.let(activeTempFiles::remove)
        }
    }

    private fun evictExpiredLocked(
        nowMs: Long,
        toDelete: MutableList<Path>,
    ) {
        while (true) {
            val head = expiryQueue.peek() ?: break
            if (!head.active) {
                expiryQueue.poll()
                continue
            }
            if (nowMs < head.expiresAtMs) {
                break
            }
            expiryQueue.poll()
            head.active = false
            val removed = index.remove(head.hash)
            if (removed != null) {
                currentBytes -= removed.sizeBytes
                toDelete.add(removed.path)
            }
        }
    }

    private fun evictLruLocked(
        incomingBytes: Long,
        excludePath: Path?,
        toDelete: MutableList<Path>,
    ) {
        val iterator = index.entries.iterator()
        while (iterator.hasNext() && currentBytes + incomingBytes > maxBytes) {
            val eldest = iterator.next()
            iterator.remove()
            eldest.value.expiryNode.active = false
            currentBytes -= eldest.value.sizeBytes
            if (eldest.value.path != excludePath) {
                toDelete.add(eldest.value.path)
            }
        }
    }

    private fun compactExpiryQueueIfNeededLocked() {
        val liveCount = index.size
        if (liveCount == 0) {
            expiryQueue.clear()
            return
        }
        if (expiryQueue.size > liveCount * EXPIRY_HEAP_COMPACT_FACTOR) {
            val liveNodes = ArrayList<ExpiryNode>(liveCount)
            for (meta in index.values) {
                liveNodes.add(meta.expiryNode)
            }
            expiryQueue = PriorityQueue(liveNodes)
        }
    }

    private fun removeFromIndexOnly(
        hash: String,
        expectedMeta: DiskEntryMeta,
    ) {
        synchronized(lock) {
            val prev = index[hash]
            if (prev != null && prev.version == expectedMeta.version) {
                index.remove(hash)
                prev.expiryNode.active = false
                currentBytes -= prev.sizeBytes
                if (!hydrated) {
                    removedBeforeHydration.add(hash)
                }
                compactExpiryQueueIfNeededLocked()
            }
        }
    }

    private fun removeFromIndexAndDelete(
        hash: String,
        expectedMeta: DiskEntryMeta,
    ): Boolean =
        withHashLock(hash) {
            val shouldDelete =
                synchronized(lock) {
                    val prev = index[hash]
                    if (prev != null && prev.version == expectedMeta.version) {
                        index.remove(hash)
                        prev.expiryNode.active = false
                        currentBytes -= prev.sizeBytes
                        if (!hydrated) {
                            removedBeforeHydration.add(hash)
                        }
                        compactExpiryQueueIfNeededLocked()
                        hash !in inFlightWrites
                    } else {
                        false
                    }
                }
            if (shouldDelete) {
                deleteQuietly(expectedMeta.path)
            }
            shouldDelete
        }

    private fun scheduleDelete(paths: List<Path>) {
        if (paths.isEmpty()) return
        backgroundScope.launch(CoroutineName("miru-artwork-disk-evict")) {
            for (path in paths) {
                deleteCacheFileIfIdle(path)
            }
        }
    }

    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (_: IOException) {
            // Best-effort cleanup; startup sweep will catch any stragglers.
        }
    }

    private fun recordIoError(
        message: String,
        cause: Throwable?,
    ) {
        onError?.invoke()
        val now = clock()
        val prev = lastErrorLogMs.get()
        if (now - prev >= ERROR_LOG_THROTTLE_MS && lastErrorLogMs.compareAndSet(prev, now)) {
            if (cause != null) {
                logger.warn("{}: {}", message, cause.message)
            } else {
                logger.warn("{}", message)
            }
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(DiskArtworkCache::class.java)

        /**
         * Opens a [DiskArtworkCache] at [rootDir], synchronously ensuring the root directory exists
         * and starting asynchronous background hydration for orphan cleanup and LRU indexing.
         * Returns `null` (fail-open) if [maxBytes] <= 0 or the directory cannot be created/written.
         */
        fun open(
            rootDir: Path,
            maxBytes: Long = DEFAULT_DISK_MAX_BYTES,
            ttlMs: Long = DEFAULT_DISK_TTL_MS,
            maxEntryBytes: Long = DEFAULT_DISK_MAX_ENTRY_BYTES,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            clock: () -> Long = System::currentTimeMillis,
            onError: (() -> Unit)? = null,
        ): DiskArtworkCache? {
            if (maxBytes <= 0L) return null
            require(ttlMs > 0L) { "ttlMs must be > 0" }
            require(maxEntryBytes > 0L) { "maxEntryBytes must be > 0" }

            var cache: DiskArtworkCache? = null
            return try {
                val normalizedRoot = rootDir.toAbsolutePath().normalize()
                createOwnerOnlyDirectories(normalizedRoot)
                val created =
                    DiskArtworkCache(
                        rootDir = normalizedRoot,
                        maxBytes = maxBytes,
                        ttlMs = ttlMs,
                        maxEntryBytes = maxEntryBytes,
                        ioDispatcher = ioDispatcher,
                        clock = clock,
                        onError = onError,
                    )
                cache = created
                created.startAsyncHydration()
                logger.info(
                    "Artwork disk cache opened at {} (cap={} bytes; background hydration started)",
                    created.rootDir,
                    maxBytes,
                )
                created
            } catch (e: CancellationException) {
                cache?.close()
                throw e
            } catch (e: Exception) {
                cache?.close()
                logger.warn("Artwork disk cache disabled (failed to initialize {}): {}", rootDir, e.message)
                null
            }
        }

        internal fun encodeEnvelope(entry: CachedArtwork): ByteArray {
            val ctBytes = entry.contentType.toByteArray(StandardCharsets.UTF_8)
            val etagBytes = entry.etag.toByteArray(StandardCharsets.UTF_8)
            require(ctBytes.size <= MAX_HEADER_FIELD_BYTES) { "contentType exceeds max envelope field size" }
            require(etagBytes.size <= MAX_HEADER_FIELD_BYTES) { "etag exceeds max envelope field size" }
            val totalLen = ENVELOPE_HEADER_PREFIX_BYTES + ctBytes.size + 2 + etagBytes.size + entry.bytes.size
            val buf = ByteBuffer.allocate(totalLen)
            buf.put(ENVELOPE_MAGIC)
            buf.putLong(entry.cachedAtMs)
            buf.putLong(entry.expiresAtMs)
            buf.putShort(ctBytes.size.toShort())
            buf.put(ctBytes)
            buf.putShort(etagBytes.size.toShort())
            buf.put(etagBytes)
            buf.put(entry.bytes)
            return buf.array()
        }

        internal fun decodeEnvelope(raw: ByteArray): CachedArtwork? {
            if (raw.size < ENVELOPE_MIN_BYTES) return null
            for (i in ENVELOPE_MAGIC.indices) {
                if (raw[i] != ENVELOPE_MAGIC[i]) return null
            }
            val buf = ByteBuffer.wrap(raw)
            var offset = ENVELOPE_MAGIC.size
            val cachedAtMs = buf.getLong(offset)
            offset += Long.SIZE_BYTES
            val expiresAtMs = buf.getLong(offset)
            offset += Long.SIZE_BYTES
            val ctLen = buf.getShort(offset).toInt() and UNSIGNED_SHORT_MASK
            offset += Short.SIZE_BYTES
            if (ctLen == 0 || ctLen > MAX_HEADER_FIELD_BYTES || raw.size - offset < ctLen + Short.SIZE_BYTES) {
                return null
            }
            val contentType = String(raw, offset, ctLen, StandardCharsets.UTF_8)
            offset += ctLen
            val etagLen = buf.getShort(offset).toInt() and UNSIGNED_SHORT_MASK
            offset += Short.SIZE_BYTES
            if (etagLen == 0 || etagLen > MAX_HEADER_FIELD_BYTES || raw.size - offset < etagLen + 1) {
                return null
            }
            val etag = String(raw, offset, etagLen, StandardCharsets.UTF_8)
            offset += etagLen
            val payload = raw.copyOfRange(offset, raw.size)
            return CachedArtwork(
                bytes = payload,
                contentType = contentType,
                etag = etag,
                cachedAtMs = cachedAtMs,
                expiresAtMs = expiresAtMs,
            )
        }

        private fun readHeaderExpiryMs(path: Path): Long? =
            try {
                val header = ByteBuffer.allocate(ENVELOPE_HEADER_PREFIX_BYTES)
                FileChannel.open(path, StandardOpenOption.READ).use { channel ->
                    while (header.hasRemaining()) {
                        if (channel.read(header) < 0) return null
                    }
                }
                header.flip()
                for (expected in ENVELOPE_MAGIC) {
                    if (header.get() != expected) return null
                }
                header.long // cachedAtMs
                header.long // expiresAtMs
            } catch (_: IOException) {
                null
            }

        private fun createOwnerOnlyDirectories(dir: Path) {
            try {
                Files.createDirectories(dir, OWNER_DIR_ATTR)
            } catch (_: UnsupportedOperationException) {
                Files.createDirectories(dir)
            }
            applyPosixPermissionsBestEffort(dir, OWNER_DIR_PERMS)
        }

        private fun writeOwnerOnlyFile(
            path: Path,
            data: ByteArray,
        ) {
            try {
                Files.newByteChannel(path, CREATE_NEW_WRITE_OPTIONS, OWNER_FILE_ATTR).use { channel ->
                    val buffer = ByteBuffer.wrap(data)
                    while (buffer.hasRemaining()) {
                        channel.write(buffer)
                    }
                }
            } catch (_: UnsupportedOperationException) {
                Files.write(path, data, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                applyPosixPermissionsBestEffort(path, OWNER_FILE_PERMS)
            }
        }

        private fun applyPosixPermissionsBestEffort(
            path: Path,
            perms: Set<java.nio.file.attribute.PosixFilePermission>,
        ) {
            try {
                Files.setPosixFilePermissions(path, perms)
            } catch (_: UnsupportedOperationException) {
                // Non-POSIX filesystem
            } catch (_: IOException) {
                // Best-effort
            }
        }
    }
}
