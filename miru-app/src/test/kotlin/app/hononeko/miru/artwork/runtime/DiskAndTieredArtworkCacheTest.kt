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
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    })
