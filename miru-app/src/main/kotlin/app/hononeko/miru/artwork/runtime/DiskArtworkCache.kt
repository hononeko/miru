package app.hononeko.miru.artwork.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.artwork.ArtworkCacheStore
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork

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
 * indexing (~120 bytes per entry), asynchronous eviction unlinks, and fail-open I/O handling.
 *
 * Construct via [open] so directory initialization, orphan cleanup, and startup indexing complete
 * safely before serving requests.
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
    private data class DiskEntryMeta(
        val path: Path,
        val sizeBytes: Long,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val index = LinkedHashMap<String, DiskEntryMeta>(INITIAL_INDEX_CAPACITY, INDEX_LOAD_FACTOR, true)
    private var currentBytes: Long = 0L
    private val lastErrorLogMs = AtomicLong(0L)
    private val cleanupScope = CoroutineScope(SupervisorJob() + ioDispatcher + CoroutineName("miru-artwork-disk-evict"))

    override suspend fun get(key: String): CachedArtwork? {
        if (maxBytes <= 0L) return null
        val hash = BoundedArtworkCache.sha256Hex(key)
        val now = clock()
        val entryPath =
            synchronized(lock) {
                val meta = index[hash] ?: return null
                if (now >= meta.expiresAtMs) {
                    index.remove(hash)
                    currentBytes -= meta.sizeBytes
                    scheduleDelete(listOf(meta.path))
                    return null
                }
                meta.path
            }

        return withContext(ioDispatcher) {
            try {
                val raw = Files.readAllBytes(entryPath)
                val decoded = decodeEnvelope(raw)
                if (decoded == null || now >= decoded.expiresAtMs) {
                    removeFromIndexAndDelete(hash, entryPath)
                    if (decoded == null) {
                        recordIoError("Corrupt artwork cache envelope removed", null)
                    }
                    null
                } else {
                    decoded
                }
            } catch (_: NoSuchFileException) {
                removeFromIndexOnly(hash)
                null
            } catch (e: IOException) {
                recordIoError("Failed reading artwork cache file", e)
                null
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

        val written =
            withContext(ioDispatcher) {
                writeAtomically(targetPath, encoded)
            }
        if (!written) return

        val evictedPaths =
            synchronized(lock) {
                index.remove(hash)?.let { prev -> currentBytes -= prev.sizeBytes }
                val toDelete = mutableListOf<Path>()
                evictExpiredLocked(now, toDelete)
                val iterator = index.entries.iterator()
                while (iterator.hasNext() && currentBytes + fileSize > maxBytes) {
                    val eldest = iterator.next()
                    iterator.remove()
                    currentBytes -= eldest.value.sizeBytes
                    if (eldest.value.path != targetPath) {
                        toDelete.add(eldest.value.path)
                    }
                }
                index[hash] = DiskEntryMeta(path = targetPath, sizeBytes = fileSize, expiresAtMs = diskEntry.expiresAtMs)
                currentBytes += fileSize
                toDelete
            }

        if (evictedPaths.isNotEmpty()) {
            scheduleDelete(evictedPaths)
        }
    }

    override fun sizeBytes(): Long = synchronized(lock) { currentBytes }

    override fun entryCount(): Int = synchronized(lock) { index.size }

    override suspend fun clear() {
        val pathsToDelete =
            synchronized(lock) {
                val paths = index.values.map { it.path }
                index.clear()
                currentBytes = 0L
                paths
            }
        withContext(ioDispatcher) {
            for (path in pathsToDelete) {
                deleteQuietly(path)
            }
        }
    }

    override fun close() {
        cleanupScope.cancel()
    }

    private fun initializeFromDisk() {
        createOwnerOnlyDirectories(rootDir)

        val now = clock()
        val discovered = mutableListOf<Triple<String, DiskEntryMeta, Long>>()

        try {
            Files.walk(rootDir, WALK_MAX_DEPTH).use { stream ->
                val iterator = stream.iterator()
                while (iterator.hasNext()) {
                    val path = iterator.next()
                    if (path == rootDir) continue
                    val fileName = path.fileName?.toString() ?: continue
                    if (fileName.endsWith(TEMP_FILE_SUFFIX)) {
                        deleteQuietly(path)
                        continue
                    }
                    if (!fileName.endsWith(CACHE_FILE_EXTENSION)) continue
                    val attrs =
                        try {
                            Files.readAttributes(path, BasicFileAttributes::class.java)
                        } catch (_: IOException) {
                            continue
                        }
                    if (!attrs.isRegularFile) continue

                    val hash = fileName.removeSuffix(CACHE_FILE_EXTENSION)
                    val expiresAtMs = readHeaderExpiryMs(path)
                    if (expiresAtMs == null || now >= expiresAtMs || attrs.size() > maxEntryBytes) {
                        deleteQuietly(path)
                        continue
                    }
                    discovered +=
                        Triple(
                            hash,
                            DiskEntryMeta(path = path, sizeBytes = attrs.size(), expiresAtMs = expiresAtMs),
                            attrs.lastModifiedTime().toMillis(),
                        )
                }
            }
        } catch (e: IOException) {
            recordIoError("Startup scan of artwork disk cache failed", e)
        } catch (e: UncheckedIOException) {
            recordIoError("Startup scan of artwork disk cache failed", e.cause ?: e)
        }

        // Insert oldest first so LinkedHashMap access-order preserves approximate LRU across restarts.
        discovered.sortBy { it.third }

        val excessPaths = mutableListOf<Path>()
        synchronized(lock) {
            for ((hash, meta, _) in discovered) {
                index[hash] = meta
                currentBytes += meta.sizeBytes
            }
            val iterator = index.entries.iterator()
            while (iterator.hasNext() && currentBytes > maxBytes) {
                val eldest = iterator.next()
                iterator.remove()
                currentBytes -= eldest.value.sizeBytes
                excessPaths.add(eldest.value.path)
            }
        }
        for (path in excessPaths) {
            deleteQuietly(path)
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
            tmpPath = targetPath.resolveSibling("${targetPath.fileName}.${UUID.randomUUID()}$TEMP_FILE_SUFFIX")
            writeOwnerOnlyFile(tmpPath, data)
            try {
                Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (e: IOException) {
            tmpPath?.let(::deleteQuietly)
            recordIoError("Failed writing artwork cache file", e)
            false
        }
    }

    private fun evictExpiredLocked(
        nowMs: Long,
        toDelete: MutableList<Path>,
    ) {
        val iterator = index.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs >= entry.value.expiresAtMs) {
                iterator.remove()
                currentBytes -= entry.value.sizeBytes
                toDelete.add(entry.value.path)
            }
        }
    }

    private fun removeFromIndexOnly(hash: String) {
        synchronized(lock) {
            index.remove(hash)?.let { prev -> currentBytes -= prev.sizeBytes }
        }
    }

    private fun removeFromIndexAndDelete(
        hash: String,
        path: Path,
    ) {
        synchronized(lock) {
            val prev = index[hash]
            if (prev != null && prev.path == path) {
                index.remove(hash)
                currentBytes -= prev.sizeBytes
            }
        }
        deleteQuietly(path)
    }

    private fun scheduleDelete(paths: List<Path>) {
        if (paths.isEmpty()) return
        cleanupScope.launch {
            for (path in paths) {
                deleteQuietly(path)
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
         * Opens and initializes a [DiskArtworkCache] at [rootDir], performing startup orphan cleanup
         * and LRU indexing. Returns `null` (fail-open) if [maxBytes] <= 0 or the directory cannot be
         * created/written.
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
                val created =
                    DiskArtworkCache(
                        rootDir = rootDir.toAbsolutePath().normalize(),
                        maxBytes = maxBytes,
                        ttlMs = ttlMs,
                        maxEntryBytes = maxEntryBytes,
                        ioDispatcher = ioDispatcher,
                        clock = clock,
                        onError = onError,
                    )
                cache = created
                created.initializeFromDisk()
                logger.info(
                    "Artwork disk cache initialized at {} ({} entries, {} bytes, cap={} bytes)",
                    created.rootDir,
                    created.entryCount(),
                    created.sizeBytes(),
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
            buf.position(ENVELOPE_MAGIC.size)
            val cachedAtMs = buf.long
            val expiresAtMs = buf.long
            val ctLen = buf.short.toInt() and 0xFFFF
            if (ctLen == 0 || ctLen > MAX_HEADER_FIELD_BYTES || buf.remaining() < ctLen + 2) return null
            val ctBytes = ByteArray(ctLen)
            buf.get(ctBytes)
            val etagLen = buf.short.toInt() and 0xFFFF
            if (etagLen == 0 || etagLen > MAX_HEADER_FIELD_BYTES || buf.remaining() < etagLen + 1) return null
            val etagBytes = ByteArray(etagLen)
            buf.get(etagBytes)
            val payload = ByteArray(buf.remaining())
            buf.get(payload)
            return CachedArtwork(
                bytes = payload,
                contentType = String(ctBytes, StandardCharsets.UTF_8),
                etag = String(etagBytes, StandardCharsets.UTF_8),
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
