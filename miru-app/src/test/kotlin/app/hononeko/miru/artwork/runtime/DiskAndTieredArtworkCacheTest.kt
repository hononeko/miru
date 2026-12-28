package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.ArtworkCacheConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.resolveArtworkDiskCacheDir
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork

class DiskAndTieredArtworkCacheTest :
    FunSpec({
        fun sampleEntry(
            payload: ByteArray = "webp-bytes-1234567890".toByteArray(),
            contentType: String = "image/webp",
            etag: String = "\"0123456789abcdef0123456789abcdef\"",
            nowMs: Long = 1_000_000L,
            ttlMs: Long = 60_000L,
        ): CachedArtwork =
            CachedArtwork(
                bytes = payload,
                contentType = contentType,
                etag = etag,
                cachedAtMs = nowMs,
                expiresAtMs = nowMs + ttlMs,
            )

        test("DiskArtworkCache stores, retrieves, persists across restart, and sweeps orphans and expired files") {
            val tempDir = Files.createTempDirectory("miru-disk-art-cache-")
            val clockMs = AtomicLong(1_000_000L)
            try {
                val cache1 =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 10_000L,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    val entryA = sampleEntry("alpha-payload".toByteArray(), nowMs = clockMs.get())
                    val entryB = sampleEntry("beta-payload".toByteArray(), contentType = "image/jpeg", nowMs = clockMs.get())
                    cache1.put("k:a", entryA)
                    clockMs.addAndGet(5_000L)
                    cache1.put("k:b", entryB)

                    cache1.entryCount() shouldBe 2
                    cache1.get("k:a")?.bytes shouldBe "alpha-payload".toByteArray()
                    cache1.get("k:b")?.contentType shouldBe "image/jpeg"
                } finally {
                    cache1.close()
                }

                // Leave an orphaned .tmp file and a corrupt .mac file behind before restart
                val orphanTmp = tempDir.resolve("ab").resolve("orphan.tmp")
                Files.createDirectories(orphanTmp.parent)
                Files.writeString(orphanTmp, "partial")
                val corruptMac = tempDir.resolve("ab").resolve("deadbeef.mac")
                Files.writeString(corruptMac, "not-a-valid-envelope")

                // Advance clock so k:a is expired (1_000_000 + 10_000 = 1_010_000) while k:b is still valid (1_015_000)
                clockMs.set(1_012_000L)
                val cache2 =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 10_000L,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    cache2.awaitHydration()
                    Files.exists(orphanTmp) shouldBe false
                    Files.exists(corruptMac) shouldBe false
                    cache2.entryCount() shouldBe 1
                    cache2.get("k:a").shouldBeNull()
                    cache2.get("k:b")?.bytes shouldBe "beta-payload".toByteArray()

                    // Advance past k:b expiry -> get returns null and removes from index
                    clockMs.set(1_020_000L)
                    cache2.get("k:b").shouldBeNull()
                    cache2.entryCount() shouldBe 0
                    cache2.sizeBytes() shouldBe 0L
                } finally {
                    cache2.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache enforces byte cap with LRU eviction, async unlink, and startup trim") {
            val tempDir = Files.createTempDirectory("miru-disk-evict-")
            val clockMs = AtomicLong(1_000_000L)
            try {
                // Each 500B payload + ~68B envelope = ~568B; cap of 1250B holds at most 2 entries
                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1_250L,
                            ttlMs = 60_000L,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    cache.put("k:1", sampleEntry(ByteArray(500) { 1 }, nowMs = clockMs.get()))
                    cache.put("k:2", sampleEntry(ByteArray(500) { 2 }, nowMs = clockMs.get()))
                    // Touch k:1 so k:2 becomes the eldest
                    cache.get("k:1").shouldNotBeNull()
                    cache.put("k:3", sampleEntry(ByteArray(500) { 3 }, nowMs = clockMs.get()))

                    cache.entryCount() shouldBe 2
                    cache.sizeBytes() shouldBeLessThanOrEqual 1_250L
                    cache.get("k:2").shouldBeNull()
                    cache.get("k:1").shouldNotBeNull()
                    cache.get("k:3").shouldNotBeNull()

                    // Wait for async deletion of k:2's file
                    eventually(2.seconds) {
                        val remainingFiles =
                            Files
                                .walk(tempDir, 2)
                                .use { stream -> stream.filter { it.fileName.toString().endsWith(".mac") }.count() }
                        remainingFiles shouldBe 2L
                    }
                } finally {
                    cache.close()
                }

                // Make k:1 older on disk so startup trim to 700B keeps only the newer k:3
                val hash1 = BoundedArtworkCache.sha256Hex("k:1")
                val file1 = tempDir.resolve(hash1.substring(0, 2)).resolve("$hash1.mac")
                Files.setLastModifiedTime(file1, FileTime.fromMillis(1_000L))

                val trimmed =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 700L,
                            ttlMs = 60_000L,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    trimmed.awaitHydration()
                    trimmed.entryCount() shouldBe 1
                    trimmed.get("k:1").shouldBeNull()
                    trimmed.get("k:3").shouldNotBeNull()

                    trimmed.clear()
                    trimmed.entryCount() shouldBe 0
                    trimmed.sizeBytes() shouldBe 0L
                } finally {
                    trimmed.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache fails open on corrupt file, disabled maxBytes=0, and invalid envelopes") {
            val tempDir = Files.createTempDirectory("miru-disk-corrupt-")
            val errors = AtomicInteger(0)
            try {
                DiskArtworkCache.open(rootDir = tempDir, maxBytes = 0L).shouldBeNull()

                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 64 * 1024L,
                            ttlMs = 60_000L,
                            maxEntryBytes = 1024L,
                            onError = { errors.incrementAndGet() },
                        ).shouldNotBeNull()
                try {
                    cache.awaitHydration()
                    // Oversized entry is ignored cleanly
                    cache.put("big", sampleEntry(ByteArray(2048)))
                    cache.entryCount() shouldBe 0

                    // Corrupt an indexed file in place -> get returns null, removes entry, invokes onError
                    cache.put("corrupt-me", sampleEntry("good".toByteArray()))
                    val hash = BoundedArtworkCache.sha256Hex("corrupt-me")
                    val file = tempDir.resolve(hash.substring(0, 2)).resolve("$hash.mac")
                    Files.write(file, byteArrayOf(0, 1, 2, 3, 4))

                    cache.get("corrupt-me").shouldBeNull()
                    errors.get() shouldBe 1
                    cache.entryCount() shouldBe 0
                    Files.exists(file) shouldBe false
                } finally {
                    cache.close()
                }

                // Direct decodeEnvelope malformed inputs
                DiskArtworkCache.decodeEnvelope(byteArrayOf(1, 2, 3)).shouldBeNull()
                DiskArtworkCache.decodeEnvelope(ByteArray(40) { 0 }).shouldBeNull()
                // Valid magic + version + expiresAt + zero ctLen -> null
                val zeroCt =
                    java.nio.ByteBuffer
                        .allocate(24)
                        .put("MRAC".toByteArray(Charsets.US_ASCII))
                        .put(1.toByte())
                        .putLong(Long.MAX_VALUE)
                        .putShort(0)
                        .array()
                DiskArtworkCache.decodeEnvelope(zeroCt).shouldBeNull()
                // Valid ctLen=10 + truncated buffer -> null
                val truncCt =
                    java.nio.ByteBuffer
                        .allocate(18)
                        .put("MRAC".toByteArray(Charsets.US_ASCII))
                        .put(1.toByte())
                        .putLong(Long.MAX_VALUE)
                        .putShort(10)
                        .put("img".toByteArray())
                        .array()
                DiskArtworkCache.decodeEnvelope(truncCt).shouldBeNull()
                // Valid ctLen=9 ("image/png") + etagLen=20 truncated -> null
                val truncEtag =
                    java.nio.ByteBuffer
                        .allocate(30)
                        .put("MRAC".toByteArray(Charsets.US_ASCII))
                        .put(1.toByte())
                        .putLong(Long.MAX_VALUE)
                        .putShort(9)
                        .put("image/png".toByteArray())
                        .putShort(20)
                        .array()
                DiskArtworkCache.decodeEnvelope(truncEtag).shouldBeNull()

                // Zero maxBytes returns null (disk cache disabled)
                DiskArtworkCache.open(rootDir = tempDir.resolve("zero"), maxBytes = 0L).shouldBeNull()
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("BoundedArtworkCache negative cache expires after TTL, bounds entries, and never shadows live hits") {
            val clockMs = AtomicLong(10_000L)
            val l1 =
                BoundedArtworkCache(
                    maxBytes = 1024L,
                    ttlMs = 60_000L,
                    negativeTtlMs = 5_000L,
                    maxNegativeEntries = 2,
                    clock = clockMs::get,
                )

            l1.isNegativeCached("missing-1") shouldBe false
            l1.putNegative("missing-1")
            l1.putNegative("missing-2")
            l1.isNegativeCached("missing-1") shouldBe true
            l1.negativeEntryCount() shouldBe 2

            // Adding a 3rd evicts eldest (missing-2, since missing-1 was just touched)
            l1.putNegative("missing-3")
            l1.isNegativeCached("missing-2") shouldBe false
            l1.isNegativeCached("missing-1") shouldBe true
            l1.isNegativeCached("missing-3") shouldBe true

            // Positive put clears negative marker and cannot be shadowed by putNegative
            l1.put("missing-1", "img".toByteArray(), "image/webp")
            l1.isNegativeCached("missing-1") shouldBe false
            l1.putNegative("missing-1")
            l1.isNegativeCached("missing-1") shouldBe false
            l1.get("missing-1").shouldNotBeNull()

            // Advance past negative TTL
            clockMs.addAndGet(5_001L)
            l1.isNegativeCached("missing-3") shouldBe false
            l1.clear()
            l1.negativeEntryCount() shouldBe 0

            // Disabled negative cache when negativeTtlMs == 0
            val noNeg = BoundedArtworkCache(negativeTtlMs = 0L)
            noNeg.putNegative("x")
            noNeg.isNegativeCached("x") shouldBe false
        }

        test("TieredArtworkCache promotes L2 hits into L1, respects negative hits, and reports tier metrics") {
            val tempDir = Files.createTempDirectory("miru-tiered-art-")
            val clockMs = AtomicLong(100_000L)
            val events = mutableListOf<Pair<ArtworkCacheTier, ArtworkCacheLookupResult>>()
            try {
                val l1 = BoundedArtworkCache(maxBytes = 1024 * 1024L, ttlMs = 10_000L, negativeTtlMs = 5_000L, clock = clockMs::get)
                val l2 = DiskArtworkCache.open(rootDir = tempDir, maxBytes = 1024 * 1024L, ttlMs = 60_000L, clock = clockMs::get)!!
                val tiered =
                    TieredArtworkCache(
                        l1 = l1,
                        l2 = l2,
                        metricsListener = { tier, result -> events += tier to result },
                    )
                try {
                    // Cold miss hits both L1 and L2
                    tiered.get("k:poster") shouldBe TieredArtworkCache.LookupOutcome.Miss
                    events shouldBe
                        listOf(
                            ArtworkCacheTier.L1 to ArtworkCacheLookupResult.MISS,
                            ArtworkCacheTier.L2 to ArtworkCacheLookupResult.MISS,
                        )
                    events.clear()

                    // Populate both tiers, then wipe L1 to simulate cold RAM after restart
                    tiered.put("k:poster", "webp-poster".toByteArray(), "image/webp")
                    tiered.statsFor(ArtworkCacheTier.L1).entries shouldBe 1
                    tiered.statsFor(ArtworkCacheTier.L2).entries shouldBe 1
                    l1.clear()
                    tiered.statsFor(ArtworkCacheTier.L1).entries shouldBe 0

                    // Next lookup misses L1, hits L2, and promotes back to L1 with L1's shorter TTL
                    val promoted = tiered.get("k:poster")
                    promoted shouldBe
                        TieredArtworkCache.LookupOutcome.Hit(
                            l1.get("k:poster").shouldNotBeNull(),
                        )
                    events shouldBe
                        listOf(
                            ArtworkCacheTier.L1 to ArtworkCacheLookupResult.MISS,
                            ArtworkCacheTier.L2 to ArtworkCacheLookupResult.HIT,
                        )
                    tiered.statsFor(ArtworkCacheTier.L1).entries shouldBe 1
                    events.clear()

                    // Subsequent lookup hits L1 directly
                    tiered.get("k:poster")
                    events shouldBe listOf(ArtworkCacheTier.L1 to ArtworkCacheLookupResult.HIT)
                    events.clear()

                    // Negative cache hit short-circuits without touching L2
                    tiered.putNegative("k:404")
                    tiered.get("k:404") shouldBe TieredArtworkCache.LookupOutcome.NegativeHit
                    events shouldBe listOf(ArtworkCacheTier.L1 to ArtworkCacheLookupResult.NEGATIVE_HIT)
                } finally {
                    tiered.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("resolveArtworkDiskCacheDir respects diskMaxMb=0, explicit dir, SQLite parent, and tmpfs guard") {
            val tempRoot = Files.createTempDirectory("miru-resolve-disk-")
            try {
                fun appConfig(
                    db: DatabaseConfig,
                    artwork: ArtworkCacheConfig = ArtworkCacheConfig(),
                ): AppConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = db,
                        session = SessionConfig(),
                        auth = AuthConfig(),
                        artworkCache = artwork,
                    )

                // Disabled when diskMaxMegabytes == 0
                resolveArtworkDiskCacheDir(
                    appConfig(
                        db = DatabaseConfig.Sqlite(tempRoot.resolve("miru.db").toString()),
                        artwork = ArtworkCacheConfig(diskMaxMegabytes = 0),
                    ),
                ).shouldBeNull()

                // Explicit dir wins even when mounted on tmpfs
                val explicit = tempRoot.resolve("custom-cache")
                resolveArtworkDiskCacheDir(
                    appConfig(
                        db = DatabaseConfig.Postgres("jdbc:postgresql://pg/miru", "miru", "pw"),
                        artwork = ArtworkCacheConfig(diskDir = explicit.toString()),
                    ),
                    fileStoreTypeResolver = { "tmpfs" },
                ) shouldBe explicit.toAbsolutePath().normalize()

                // File-backed SQLite resolves under <sqliteParent>/cache/artwork
                val sqliteDir = tempRoot.resolve("sqlite-data")
                Files.createDirectories(sqliteDir)
                resolveArtworkDiskCacheDir(
                    appConfig(db = DatabaseConfig.Sqlite(sqliteDir.resolve("miru.db").toString())),
                    fileStoreTypeResolver = { "ext4" },
                ) shouldBe sqliteDir.resolve("cache").resolve("artwork").toAbsolutePath().normalize()

                // PostgreSQL prefers non-tmpfs defaultDataDir/cache/artwork with owner-only permissions
                val pgDataDir = tempRoot.resolve("pg-data")
                Files.createDirectories(pgDataDir)
                val pgCacheDir =
                    resolveArtworkDiskCacheDir(
                        appConfig(db = DatabaseConfig.Postgres("jdbc:postgresql://pg/miru", "miru", "pw")),
                        fileStoreTypeResolver = { "ext4" },
                        defaultDataDir = pgDataDir,
                    )
                pgCacheDir shouldBe pgDataDir.resolve("cache").resolve("artwork").toAbsolutePath().normalize()
                if (pgCacheDir != null && pgCacheDir.fileSystem.supportedFileAttributeViews().contains("posix")) {
                    Files.getPosixFilePermissions(pgCacheDir) shouldBe PosixFilePermissions.fromString("rwx------")
                }

                // PostgreSQL refuses auto-defaulting when defaultDataDir is not writable (never falls back to java.io.tmpdir)
                val blockedDataPath = tempRoot.resolve("blocked-data-file")
                Files.writeString(blockedDataPath, "not-a-directory")
                resolveArtworkDiskCacheDir(
                    appConfig(db = DatabaseConfig.Postgres("jdbc:postgresql://pg/miru", "miru", "pw")),
                    fileStoreTypeResolver = { "ext4" },
                    defaultDataDir = blockedDataPath,
                ).shouldBeNull()

                // PostgreSQL refuses auto-defaulting when every candidate is tmpfs
                resolveArtworkDiskCacheDir(
                    appConfig(db = DatabaseConfig.Postgres("jdbc:postgresql://pg/miru", "miru", "pw")),
                    fileStoreTypeResolver = { "tmpfs" },
                    defaultDataDir = pgDataDir,
                ).shouldBeNull()

                // DiskArtworkCache creates root dir, shard dirs, and cache files with owner-only POSIX perms
                val permsRoot = tempRoot.resolve("posix-perms-cache")
                val disk =
                    DiskArtworkCache
                        .open(
                            rootDir = permsRoot,
                            maxBytes = 1024 * 1024,
                            ttlMs = 60_000L,
                            clock = { 1_000_000L },
                        ).shouldNotBeNull()
                try {
                    disk.put("media:srv-1:42:thumb:w=320", sampleEntry())
                    if (permsRoot.fileSystem.supportedFileAttributeViews().contains("posix")) {
                        Files.getPosixFilePermissions(permsRoot) shouldBe PosixFilePermissions.fromString("rwx------")
                        val macFile =
                            Files.walk(permsRoot).use { stream ->
                                stream.filter { it.fileName.toString().endsWith(".mac") }.findFirst().orElse(null)
                            }.shouldNotBeNull()
                        Files.getPosixFilePermissions(macFile.parent) shouldBe PosixFilePermissions.fromString("rwx------")
                        Files.getPosixFilePermissions(macFile) shouldBe PosixFilePermissions.fromString("rw-------")
                    }
                } finally {
                    disk.close()
                }

                // TieredArtworkCache.fromConfig safely tolerates startup I/O errors during DiskArtworkCache.open
                val brokenShardDir = tempRoot.resolve("tiered-startup-io-err")
                val unreadableShard = brokenShardDir.resolve("ab")
                Files.createDirectories(unreadableShard)
                if (unreadableShard.fileSystem.supportedFileAttributeViews().contains("posix")) {
                    Files.setPosixFilePermissions(unreadableShard, PosixFilePermissions.fromString("---------"))
                    try {
                        val tiered =
                            TieredArtworkCache.fromConfig(
                                appConfig(
                                    db = DatabaseConfig.Sqlite(tempRoot.resolve("miru.db").toString()),
                                    artwork = ArtworkCacheConfig(diskDir = brokenShardDir.toString()),
                                ),
                            )
                        try {
                            tiered.l2.shouldNotBeNull()
                            (tiered.l2 as DiskArtworkCache).awaitHydration()
                        } finally {
                            tiered.close()
                        }
                    } finally {
                        Files.setPosixFilePermissions(unreadableShard, PosixFilePermissions.fromString("rwx------"))
                    }
                }
            } finally {
                tempRoot.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache hydrates asynchronously and probes disk directly on get() while not yet hydrated") {
            val tempDir = Files.createTempDirectory("miru-disk-async-hydrate-")
            val clockMs = AtomicLong(1_000_000L)
            val errors = AtomicInteger(0)
            try {
                // Seed disk files using an initial cache instance
                val seeder =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 20_000L,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    seeder.put("k:probed-valid", sampleEntry("probed-valid-bytes".toByteArray(), nowMs = clockMs.get()))
                    seeder.put("k:hydrated-only", sampleEntry("hydrated-only-bytes".toByteArray(), nowMs = clockMs.get()))
                    seeder.put("k:will-expire", sampleEntry("expired-bytes".toByteArray(), nowMs = clockMs.get()))
                } finally {
                    seeder.close()
                }

                // Write a corrupt .mac file, an oversized .mac file, and an orphan .tmp file
                fun pathForKey(key: String): java.nio.file.Path {
                    val hash = BoundedArtworkCache.sha256Hex(key)
                    return tempDir.resolve(hash.substring(0, 2)).resolve("$hash.mac")
                }
                val corruptPath = pathForKey("k:corrupt")
                Files.createDirectories(corruptPath.parent)
                Files.write(corruptPath, byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))

                val oversizedPath = pathForKey("k:oversized")
                Files.createDirectories(oversizedPath.parent)
                Files.write(oversizedPath, ByteArray(2_048) { 0x55 })

                val orphanTmp = tempDir.resolve("ff").resolve("stale.tmp")
                Files.createDirectories(orphanTmp.parent)
                Files.writeString(orphanTmp, "partial-tmp")

                // Rewrite k:will-expire with an already-expired timestamp relative to clock = 1_010_000
                val expiredPath = pathForKey("k:will-expire")
                Files.write(
                    expiredPath,
                    DiskArtworkCache.encodeEnvelope(
                        sampleEntry("expired-bytes".toByteArray(), nowMs = 900_000L, ttlMs = 10_000L),
                    ),
                )
                clockMs.set(1_010_000L)

                // Dispatcher that holds the background hydration task until released, while running get/put immediately
                val hydrationHeld = AtomicBoolean(true)
                val heldHydrationTasks = CopyOnWriteArrayList<Pair<CoroutineContext, Runnable>>()
                val gatingDispatcher =
                    object : CoroutineDispatcher() {
                        override fun dispatch(
                            context: CoroutineContext,
                            block: Runnable,
                        ) {
                            if (hydrationHeld.get() && context[CoroutineName]?.name == "miru-artwork-disk-hydrate") {
                                heldHydrationTasks += context to block
                            } else {
                                Dispatchers.IO.dispatch(context, block)
                            }
                        }

                        fun releaseHydration() {
                            hydrationHeld.set(false)
                            for ((ctx, task) in heldHydrationTasks) {
                                Dispatchers.IO.dispatch(ctx, task)
                            }
                            heldHydrationTasks.clear()
                        }
                    }

                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 60_000L,
                            maxEntryBytes = 1_024L,
                            ioDispatcher = gatingDispatcher,
                            clock = clockMs::get,
                            onError = { errors.incrementAndGet() },
                        ).shouldNotBeNull()
                try {
                    // Hydration has NOT run yet
                    cache.isHydrated.shouldBeFalse()
                    cache.entryCount() shouldBe 0

                    // 1. Direct on-disk fallback while !hydrated serves valid file and populates index
                    val probed = cache.get("k:probed-valid").shouldNotBeNull()
                    probed.bytes shouldBe "probed-valid-bytes".toByteArray()
                    cache.entryCount() shouldBe 1

                    // 2. Probing expired file deletes it and returns null
                    cache.get("k:will-expire").shouldBeNull()
                    Files.exists(expiredPath) shouldBe false

                    // 3. Probing corrupt file deletes it, reports error, and returns null
                    cache.get("k:corrupt").shouldBeNull()
                    Files.exists(corruptPath) shouldBe false
                    errors.get() shouldBe 1

                    // 4. Probing oversized file deletes it and returns null
                    cache.get("k:oversized").shouldBeNull()
                    Files.exists(oversizedPath) shouldBe false

                    // 5. Probing nonexistent key returns null cleanly
                    cache.get("k:does-not-exist").shouldBeNull()

                    // 6. Live put while !hydrated coexists with hydration merge
                    cache.put("k:live-put", sampleEntry("live-put-bytes".toByteArray(), nowMs = clockMs.get()))
                    cache.entryCount() shouldBe 2

                    // Now release background hydration and await completion
                    gatingDispatcher.releaseHydration()
                    cache.awaitHydration()

                    cache.isHydrated.shouldBeTrue()
                    Files.exists(orphanTmp) shouldBe false
                    // 3 distinct entries: k:probed-valid, k:live-put, k:hydrated-only (no duplicates or expired/corrupt re-adds)
                    cache.entryCount() shouldBe 3
                    cache.get("k:hydrated-only")?.bytes shouldBe "hydrated-only-bytes".toByteArray()
                    cache.get("k:probed-valid")?.bytes shouldBe "probed-valid-bytes".toByteArray()
                    cache.get("k:live-put")?.bytes shouldBe "live-put-bytes".toByteArray()
                } finally {
                    cache.close()
                }

                // Clear while !hydrated cancels hydration, sweeps disk files, and leaves cache empty
                val heldAgain = AtomicBoolean(true)
                val pausedDispatcher =
                    object : CoroutineDispatcher() {
                        override fun dispatch(
                            context: CoroutineContext,
                            block: Runnable,
                        ) {
                            if (heldAgain.get() && context[CoroutineName]?.name == "miru-artwork-disk-hydrate") {
                                // Intentionally hold until clear() cancels it
                            } else {
                                Dispatchers.IO.dispatch(context, block)
                            }
                        }
                    }
                val cacheForClear =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 60_000L,
                            ioDispatcher = pausedDispatcher,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                val orphanClearTmp = tempDir.resolve("cd").resolve("stale-clear.tmp")
                Files.createDirectories(orphanClearTmp.parent)
                Files.writeString(orphanClearTmp, "partial-clear")
                try {
                    cacheForClear.isHydrated.shouldBeFalse()
                    cacheForClear.clear()
                    cacheForClear.isHydrated.shouldBeTrue()
                    Files.exists(orphanClearTmp) shouldBe false
                    cacheForClear.entryCount() shouldBe 0
                    cacheForClear.sizeBytes() shouldBe 0L
                    cacheForClear.get("k:hydrated-only").shouldBeNull()
                } finally {
                    cacheForClear.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache hydration preserves active tmp files, in-flight puts, and live indexed files while sweeping orphans") {
            val tempDir = Files.createTempDirectory("miru-disk-hydrate-race-")
            val clockMs = AtomicLong(1_000_000L)
            val errors = AtomicInteger(0)
            try {
                fun pathForKey(key: String): java.nio.file.Path {
                    val hash = BoundedArtworkCache.sha256Hex(key)
                    return tempDir.resolve(hash.substring(0, 2)).resolve("$hash.mac")
                }

                // Seed pre-existing orphans and an expired file that a live put will overwrite
                val orphanTmp = tempDir.resolve("ab").resolve("orphan.tmp")
                Files.createDirectories(orphanTmp.parent)
                Files.writeString(orphanTmp, "orphan-partial")

                val orphanCorruptMac = tempDir.resolve("ab").resolve("deadbeef.mac")
                Files.writeString(orphanCorruptMac, "corrupt-orphan")

                val replacingPath = pathForKey("k:replacing-expired")
                Files.createDirectories(replacingPath.parent)
                Files.write(
                    replacingPath,
                    DiskArtworkCache.encodeEnvelope(
                        sampleEntry("old-expired".toByteArray(), nowMs = 500_000L, ttlMs = 1_000L),
                    ),
                )

                val hydrationHeld = AtomicBoolean(true)
                val hydrationDone = CountDownLatch(1)
                val heldTasks = CopyOnWriteArrayList<Pair<CoroutineContext, Runnable>>()
                val gatingDispatcher =
                    object : CoroutineDispatcher() {
                        override fun dispatch(
                            context: CoroutineContext,
                            block: Runnable,
                        ) {
                            if (hydrationHeld.get() && context[CoroutineName]?.name == "miru-artwork-disk-hydrate") {
                                heldTasks +=
                                    context to
                                    Runnable {
                                        try {
                                            block.run()
                                        } finally {
                                            hydrationDone.countDown()
                                        }
                                    }
                            } else {
                                Dispatchers.IO.dispatch(context, block)
                            }
                        }

                        fun releaseHydration() {
                            hydrationHeld.set(false)
                            for ((ctx, task) in heldTasks) {
                                Dispatchers.IO.dispatch(ctx, task)
                            }
                            heldTasks.clear()
                        }
                    }

                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 60_000L,
                            ioDispatcher = gatingDispatcher,
                            clock = clockMs::get,
                            onError = { errors.incrementAndGet() },
                        ).shouldNotBeNull()
                try {
                    cache.isHydrated.shouldBeFalse()

                    // Write and index a live entry, then corrupt its file in place before hydration runs
                    cache.put("k:indexed-corrupt", sampleEntry("good".toByteArray(), nowMs = clockMs.get()))
                    val indexedCorruptPath = pathForKey("k:indexed-corrupt")
                    Files.write(indexedCorruptPath, byteArrayOf(0, 1, 2, 3, 4))

                    // Pause inside writeAtomically right after writing .tmp, run hydration to completion, verify nothing live is deleted
                    val hookRan = AtomicBoolean(false)
                    val tmpExistedAfterHydration = AtomicBoolean(false)
                    val replacingExistedAfterHydration = AtomicBoolean(false)
                    val indexedCorruptExistedAfterHydration = AtomicBoolean(false)
                    val orphanTmpRemoved = AtomicBoolean(false)
                    val orphanCorruptRemoved = AtomicBoolean(false)
                    val hydrationCompletedInHook = AtomicBoolean(false)

                    cache.onTempFileWritten = { tmpPath ->
                        hookRan.set(true)
                        tmpPath.toFile().exists() shouldBe true
                        gatingDispatcher.releaseHydration()
                        hydrationCompletedInHook.set(hydrationDone.await(5, TimeUnit.SECONDS))
                        orphanTmpRemoved.set(!Files.exists(orphanTmp))
                        orphanCorruptRemoved.set(!Files.exists(orphanCorruptMac))
                        tmpExistedAfterHydration.set(Files.exists(tmpPath))
                        replacingExistedAfterHydration.set(Files.exists(replacingPath))
                        indexedCorruptExistedAfterHydration.set(Files.exists(indexedCorruptPath))
                    }

                    cache.put("k:replacing-expired", sampleEntry("fresh-replacement".toByteArray(), nowMs = clockMs.get()))
                    cache.awaitHydration()

                    hookRan.get().shouldBeTrue()
                    hydrationCompletedInHook.get().shouldBeTrue()
                    orphanTmpRemoved.get().shouldBeTrue()
                    orphanCorruptRemoved.get().shouldBeTrue()
                    tmpExistedAfterHydration.get().shouldBeTrue()
                    replacingExistedAfterHydration.get().shouldBeTrue()
                    indexedCorruptExistedAfterHydration.get().shouldBeTrue()
                    cache.isHydrated.shouldBeTrue()
                    cache.entryCount() shouldBe 2
                    cache.get("k:replacing-expired")?.bytes shouldBe "fresh-replacement".toByteArray()

                    // Live corrupt entry must still be detected and reported by get(), never silently deleted by hydration
                    cache.get("k:indexed-corrupt").shouldBeNull()
                    errors.get() shouldBe 1
                    cache.entryCount() shouldBe 1
                    Files.exists(indexedCorruptPath) shouldBe false
                } finally {
                    cache.onTempFileWritten = null
                    cache.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache handles concurrent put() during active startup hydration without losing entries") {
            repeat(10) { iteration ->
                val tempDir = Files.createTempDirectory("miru-disk-hydrate-stress-$iteration-")
                val clockMs = AtomicLong(1_000_000L)
                try {
                    // Seed orphan files so hydration actively walks and deletes while puts write .tmp files
                    repeat(20) { idx ->
                        val shard = tempDir.resolve(idx.toString(16).padStart(2, '0'))
                        Files.createDirectories(shard)
                        Files.writeString(shard.resolve("orphan-$idx.tmp"), "stale")
                    }

                    val cache =
                        DiskArtworkCache
                            .open(
                                rootDir = tempDir,
                                maxBytes = 4L * 1024L * 1024L,
                                ttlMs = 60_000L,
                                clock = clockMs::get,
                            ).shouldNotBeNull()
                    try {
                        val totalEntries = 20
                        coroutineScope {
                            (0 until totalEntries)
                                .map { idx ->
                                    async(Dispatchers.IO) {
                                        cache.put("k:$idx", sampleEntry("payload-$idx".toByteArray(), nowMs = clockMs.get()))
                                    }
                                }.awaitAll()
                        }
                        cache.awaitHydration()
                        cache.entryCount() shouldBe totalEntries
                        repeat(totalEntries) { idx ->
                            cache.get("k:$idx")?.bytes shouldBe "payload-$idx".toByteArray()
                        }
                    } finally {
                        cache.close()
                    }
                } finally {
                    tempDir.toFile().deleteRecursively()
                }
            }
        }

        test("DiskArtworkCache min-expiry PriorityQueue evicts expired entries in O(log N) and compacts tombstones") {
            val tempDir = Files.createTempDirectory("miru-disk-heap-")
            val clockMs = AtomicLong(1_000_000L)
            try {
                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 10_000L,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    cache.awaitHydration()

                    // Insert 4 entries with staggered expiries: k1@+10s, k2@+12s, k3@+18s, k4@+20s
                    cache.put("k:1", sampleEntry("v1".toByteArray()))
                    clockMs.set(1_002_000L)
                    cache.put("k:2", sampleEntry("v2".toByteArray()))
                    clockMs.set(1_008_000L)
                    cache.put("k:3", sampleEntry("v3".toByteArray()))
                    clockMs.set(1_010_000L)
                    cache.put("k:4", sampleEntry("v4".toByteArray()))

                    // k:1 expired at 1_010_000 -> evicted during k:4's put; k:2, k:3, k:4 live
                    cache.entryCount() shouldBe 3
                    cache.get("k:1").shouldBeNull()
                    cache.get("k:2").shouldNotBeNull()

                    // Repeatedly overwrite k:2, k:3, k:4 -> tombstones trigger bounded compaction (heap <= 2 * live)
                    repeat(20) { i ->
                        clockMs.addAndGet(10L)
                        cache.put("k:2", sampleEntry("v2-$i".toByteArray()))
                        cache.put("k:3", sampleEntry("v3-$i".toByteArray()))
                        cache.put("k:4", sampleEntry("v4-$i".toByteArray()))
                        cache.expiryQueueSize() shouldBeLessThanOrEqual (cache.entryCount() * 2)
                    }
                    cache.entryCount() shouldBe 3

                    // Advance past all expiries -> next put evicts all 3 old entries and leaves only k:5
                    clockMs.addAndGet(50_000L)
                    cache.put("k:5", sampleEntry("v5".toByteArray()))
                    cache.entryCount() shouldBe 1
                    cache.expiryQueueSize() shouldBe 1
                    cache.get("k:2").shouldBeNull()
                    cache.get("k:3").shouldBeNull()
                    cache.get("k:4").shouldBeNull()
                    cache.get("k:5")?.bytes shouldBe "v5".toByteArray()

                    // Expire last entry via get() -> heap cleared to 0
                    clockMs.addAndGet(20_000L)
                    cache.get("k:5").shouldBeNull()
                    cache.entryCount() shouldBe 0
                    cache.expiryQueueSize() shouldBe 0
                } finally {
                    cache.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache encodeEnvelope and decodeEnvelope round-trip cleanly without mutating decoded payload") {
            val originalPayload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x42)
            val entry =
                CachedArtwork(
                    bytes = originalPayload,
                    contentType = "image/webp",
                    etag = "\"abcdef0123456789abcdef0123456789\"",
                    cachedAtMs = 1_700_000_000_000L,
                    expiresAtMs = 1_700_086_400_000L,
                )
            val encoded = DiskArtworkCache.encodeEnvelope(entry)
            val decoded = DiskArtworkCache.decodeEnvelope(encoded).shouldNotBeNull()
            decoded shouldBe entry

            // Mutating raw envelope buffer after decode must not corrupt decoded payload
            encoded.fill(0)
            decoded.bytes shouldBe originalPayload

            // Valid magic ("MAC\x01") with malformed field lengths / zero payload returns null
            val validMagicZeroCt =
                java.nio.ByteBuffer
                    .allocate(28)
                    .put(byteArrayOf('M'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), 1))
                    .putLong(1_000L)
                    .putLong(2_000L)
                    .putShort(0)
                    .putShort(1)
                    .put(byteArrayOf(1, 2, 3, 4))
                    .array()
            DiskArtworkCache.decodeEnvelope(validMagicZeroCt).shouldBeNull()

            val validMagicZeroEtag =
                java.nio.ByteBuffer
                    .allocate(34)
                    .put(byteArrayOf('M'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), 1))
                    .putLong(1_000L)
                    .putLong(2_000L)
                    .putShort(9)
                    .put("image/png".toByteArray())
                    .putShort(0)
                    .put(byteArrayOf(1))
                    .array()
            DiskArtworkCache.decodeEnvelope(validMagicZeroEtag).shouldBeNull()

            val validMagicEmptyPayload =
                java.nio.ByteBuffer
                    .allocate(36)
                    .put(byteArrayOf('M'.code.toByte(), 'A'.code.toByte(), 'C'.code.toByte(), 1))
                    .putLong(1_000L)
                    .putLong(2_000L)
                    .putShort(9)
                    .put("image/png".toByteArray())
                    .putShort(3)
                    .put("\"a\"".toByteArray())
                    .array()
            DiskArtworkCache.decodeEnvelope(validMagicEmptyPayload).shouldBeNull()
        }

        test("DiskArtworkCache scheduleDelete never unlinks a re-inserted file for the same key") {
            val tempDir = Files.createTempDirectory("miru-disk-sched-del-")
            val clockMs = AtomicLong(1_000_000L)
            val holdEvict = AtomicBoolean(true)
            val evictScheduled = CountDownLatch(1)
            val evictCompleted = CountDownLatch(1)
            val heldEvictTasks = CopyOnWriteArrayList<Pair<CoroutineContext, Runnable>>()
            val gatingDispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        if (holdEvict.get() && context[CoroutineName]?.name == "miru-artwork-disk-evict") {
                            heldEvictTasks +=
                                context to
                                Runnable {
                                    try {
                                        block.run()
                                    } finally {
                                        evictCompleted.countDown()
                                    }
                                }
                            evictScheduled.countDown()
                        } else {
                            Dispatchers.IO.dispatch(context, block)
                        }
                    }

                    fun releaseEvict() {
                        holdEvict.set(false)
                        for ((ctx, task) in heldEvictTasks) {
                            Dispatchers.IO.dispatch(ctx, task)
                        }
                        heldEvictTasks.clear()
                    }
                }
            try {
                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 10_000L,
                            ioDispatcher = gatingDispatcher,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    cache.awaitHydration()
                    cache.put("k:reinsert", sampleEntry("v1".toByteArray(), nowMs = clockMs.get()))
                    val hash = BoundedArtworkCache.sha256Hex("k:reinsert")
                    val filePath = tempDir.resolve(hash.substring(0, 2)).resolve("$hash.mac")

                    // Expire k:reinsert so get() schedules async deletion
                    clockMs.addAndGet(15_000L)
                    cache.get("k:reinsert").shouldBeNull()
                    evictScheduled.await(5, TimeUnit.SECONDS).shouldBeTrue()

                    // Re-put the same key before the async delete task executes
                    cache.put("k:reinsert", sampleEntry("v2-live".toByteArray(), nowMs = clockMs.get()))

                    // Release async delete task -> must skip unlinking live re-inserted file
                    gatingDispatcher.releaseEvict()
                    evictCompleted.await(5, TimeUnit.SECONDS).shouldBeTrue()

                    Files.exists(filePath).shouldBeTrue()
                    cache.entryCount() shouldBe 1
                    cache.get("k:reinsert")?.bytes shouldBe "v2-live".toByteArray()
                } finally {
                    cache.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache stale get() on corrupt file never removes or unlinks a newer put() entry") {
            val tempDir = Files.createTempDirectory("miru-disk-stale-get-")
            val clockMs = AtomicLong(1_000_000L)
            val errors = AtomicInteger(0)
            try {
                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 60_000L,
                            clock = clockMs::get,
                            onError = { errors.incrementAndGet() },
                        ).shouldNotBeNull()
                try {
                    cache.awaitHydration()
                    cache.put("k:race", sampleEntry("old-good".toByteArray(), nowMs = clockMs.get()))
                    val hash = BoundedArtworkCache.sha256Hex("k:race")
                    val filePath = tempDir.resolve(hash.substring(0, 2)).resolve("$hash.mac")
                    // Corrupt file so the in-flight get() tries to remove+unlink
                    Files.write(filePath, byteArrayOf(0, 1, 2, 3, 4))

                    val readPaused = CountDownLatch(1)
                    val releaseRead = CountDownLatch(1)
                    cache.onAfterReadIndexedFile = { path ->
                        if (path == filePath) {
                            readPaused.countDown()
                            releaseRead.await(5, TimeUnit.SECONDS)
                        }
                    }

                    val staleGetResult =
                        coroutineScope {
                            val staleGet = async(Dispatchers.IO) { cache.get("k:race") }
                            readPaused.await(5, TimeUnit.SECONDS).shouldBeTrue()
                            // Newer put() replaces the corrupt entry while stale get() is paused
                            cache.onAfterReadIndexedFile = null
                            cache.put("k:race", sampleEntry("new-valid".toByteArray(), nowMs = clockMs.get()))
                            releaseRead.countDown()
                            staleGet.await()
                        }

                    staleGetResult.shouldBeNull()
                    errors.get() shouldBe 0
                    Files.exists(filePath).shouldBeTrue()
                    cache.entryCount() shouldBe 1
                    cache.get("k:race")?.bytes shouldBe "new-valid".toByteArray()
                } finally {
                    cache.onAfterReadIndexedFile = null
                    cache.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        test("DiskArtworkCache put() racing clear() never survives clear() and serializes same-key writes") {
            val tempDir = Files.createTempDirectory("miru-disk-put-clear-")
            val clockMs = AtomicLong(1_000_000L)
            try {
                val cache =
                    DiskArtworkCache
                        .open(
                            rootDir = tempDir,
                            maxBytes = 1024L * 1024L,
                            ttlMs = 60_000L,
                            clock = clockMs::get,
                        ).shouldNotBeNull()
                try {
                    cache.awaitHydration()
                    val hash = BoundedArtworkCache.sha256Hex("k:pre-clear")
                    val filePath = tempDir.resolve(hash.substring(0, 2)).resolve("$hash.mac")

                    val tmpWritten = CountDownLatch(1)
                    val releaseWrite = CountDownLatch(1)
                    cache.onTempFileWritten = {
                        tmpWritten.countDown()
                        releaseWrite.await(5, TimeUnit.SECONDS)
                    }

                    coroutineScope {
                        val preClearPut =
                            async(Dispatchers.IO) {
                                cache.put("k:pre-clear", sampleEntry("stale-pre-clear".toByteArray(), nowMs = clockMs.get()))
                            }
                        tmpWritten.await(5, TimeUnit.SECONDS).shouldBeTrue()
                        cache.clear()
                        releaseWrite.countDown()
                        preClearPut.await()
                    }

                    cache.entryCount() shouldBe 0
                    cache.sizeBytes() shouldBe 0L
                    cache.get("k:pre-clear").shouldBeNull()
                    Files.exists(filePath).shouldBeFalse()

                    // Same-key concurrent puts serialize file writes and index metadata in matching order
                    val sameHash = BoundedArtworkCache.sha256Hex("k:same")
                    val samePath = tempDir.resolve(sameHash.substring(0, 2)).resolve("$sameHash.mac")
                    val firstEntered = CountDownLatch(1)
                    val releaseFirst = CountDownLatch(1)
                    val hookCalls = AtomicInteger(0)
                    cache.onTempFileWritten = {
                        if (hookCalls.incrementAndGet() == 1) {
                            firstEntered.countDown()
                            releaseFirst.await(5, TimeUnit.SECONDS)
                        }
                    }

                    val secondPayload = "second-much-longer-payload-bytes".toByteArray()
                    coroutineScope {
                        val firstPut =
                            async(Dispatchers.IO) {
                                cache.put("k:same", sampleEntry("short".toByteArray(), nowMs = clockMs.get()))
                            }
                        firstEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
                        val secondPut =
                            async(Dispatchers.IO) {
                                cache.put("k:same", sampleEntry(secondPayload, nowMs = clockMs.get()))
                            }
                        releaseFirst.countDown()
                        firstPut.await()
                        secondPut.await()
                    }

                    cache.entryCount() shouldBe 1
                    cache.sizeBytes() shouldBe Files.size(samePath)
                    cache.get("k:same")?.bytes shouldBe secondPayload
                } finally {
                    cache.onTempFileWritten = null
                    cache.close()
                }
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }
    })
