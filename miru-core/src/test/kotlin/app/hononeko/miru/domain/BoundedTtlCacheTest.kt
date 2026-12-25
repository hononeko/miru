package app.hononeko.miru.domain

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger

class BoundedTtlCacheTest :
    FunSpec({
        test("validates constructor and per-entry arguments") {
            shouldThrow<IllegalArgumentException> { BoundedTtlCache<String, String>(maxEntries = 0) }
            shouldThrow<IllegalArgumentException> { BoundedTtlCache<String, String>(maxEntries = 4, defaultTtlMs = -1L) }
            shouldThrow<IllegalArgumentException> { BoundedTtlCache<String, String>(maxEntries = 4, initialCapacity = 0) }

            val cache = BoundedTtlCache<String, String>(maxEntries = 4)
            shouldThrow<IllegalArgumentException> { cache.put("a", "1", ttlMs = -5L) }
            shouldThrow<IllegalArgumentException> { cache.putIfGeneration(0L, "a", "1", ttlMs = -5L) }
            shouldThrow<IllegalArgumentException> { cache.putAllIfGeneration(0L, mapOf("a" to "1"), ttlMs = -5L) }
            shouldThrow<IllegalArgumentException> { cache.computeIfAbsent("a", ttlMs = -5L) { "1" } }
        }

        test("evicts least-recently-used entry when capacity is exceeded") {
            val cache = BoundedTtlCache<String, Int>(maxEntries = 3)
            cache.put("a", 1)
            cache.put("b", 2)
            cache.put("c", 3)

            // Access "a" so "b" becomes the eldest entry.
            cache.get("a") shouldBe 1
            cache.put("d", 4)

            cache.size() shouldBe 3
            cache.get("b").shouldBeNull()
            cache.get("a") shouldBe 1
            cache.get("c") shouldBe 3
            cache.get("d") shouldBe 4
        }

        test("enforces default TTL and per-entry TTL overrides") {
            var nowMs = 1_000L
            val cache = BoundedTtlCache<String, String>(maxEntries = 8, defaultTtlMs = 5_000L, clock = { nowMs })

            cache.put("default", "v1")
            cache.put("short", "v2", ttlMs = 1_000L)
            cache.put("forever", "v3", ttlMs = null)

            nowMs = 1_999L
            cache.get("short") shouldBe "v2"

            nowMs = 2_000L
            cache.get("short").shouldBeNull()
            cache.get("default") shouldBe "v1"
            cache.get("forever") shouldBe "v3"

            nowMs = 6_000L
            cache.get("default").shouldBeNull()
            cache.get("forever") shouldBe "v3"
        }

        test("distinguishes cached null values from misses and expired entries") {
            var nowMs = 500L
            val cache = BoundedTtlCache<String, String?>(maxEntries = 4, defaultTtlMs = 1_000L, clock = { nowMs })

            cache.getEntry("missing").shouldBeNull()
            cache.put("nullable", null)

            val hit = cache.getEntry("nullable").shouldNotBeNull()
            hit.value.shouldBeNull()
            hit.cachedAtMs shouldBe 500L
            hit.expiresAtMs shouldBe 1_500L

            val removedHit = cache.removeEntry("nullable").shouldNotBeNull()
            removedHit.value.shouldBeNull()
            cache.getEntry("nullable").shouldBeNull()

            cache.put("expiring-null", null)
            nowMs = 1_500L
            cache.removeEntry("expiring-null").shouldBeNull()
        }

        test("getAll returns only unexpired entries and evicts expired ones") {
            var nowMs = 100L
            val cache = BoundedTtlCache<String, Int>(maxEntries = 10, defaultTtlMs = 500L, clock = { nowMs })

            cache.put("k1", 1, ttlMs = 200L)
            cache.put("k2", 2, ttlMs = 1_000L)
            cache.put("k3", 3, ttlMs = null)

            cache.getAll(emptyList()) shouldBe emptyMap()

            nowMs = 400L
            cache.getAll(listOf("k1", "k2", "k3", "missing")) shouldContainExactly mapOf("k2" to 2, "k3" to 3)
            cache.size() shouldBe 2
        }

        test("generation-guarded writes reject stale values after clear or invalidateKey") {
            val cache = BoundedTtlCache<String, String>(maxEntries = 8)
            val gen0 = cache.currentGeneration()
            cache.putIfGeneration(gen0, "a", "v1") shouldBe true
            cache.get("a") shouldBe "v1"

            cache.invalidateKey("a")
            cache.get("a").shouldBeNull()
            val gen1 = cache.currentGeneration()
            (gen1 > gen0) shouldBe true
            cache.putIfGeneration(gen0, "a", "stale") shouldBe false
            cache.get("a").shouldBeNull()

            cache.putAllIfGeneration(gen1, emptyMap()) shouldBe true
            cache.putAllIfGeneration(gen0, emptyMap()) shouldBe false
            cache.putAllIfGeneration(gen1, mapOf("b" to "v2", "c" to "v3")) shouldBe true
            cache.getAll(listOf("b", "c")) shouldContainExactly mapOf("b" to "v2", "c" to "v3")

            cache.clear()
            cache.size() shouldBe 0
            cache.putAllIfGeneration(gen1, mapOf("b" to "stale")) shouldBe false
            cache.size() shouldBe 0
        }

        test("computeIfAbsent caches computed value once and recomputes after TTL expiry") {
            var nowMs = 10_000L
            val computations = AtomicInteger(0)
            val cache = BoundedTtlCache<String, Int>(maxEntries = 4, defaultTtlMs = 1_000L, clock = { nowMs })

            cache.computeIfAbsent("x") { computations.incrementAndGet() } shouldBe 1
            cache.computeIfAbsent("x") { computations.incrementAndGet() } shouldBe 1
            computations.get() shouldBe 1

            nowMs = 11_000L
            cache.computeIfAbsent("x") { computations.incrementAndGet() } shouldBe 2
            computations.get() shouldBe 2
        }

        test("evictExpired removes only expired entries and remove returns null for expired entries") {
            var nowMs = 100L
            val cache = BoundedTtlCache<String, String>(maxEntries = 10, defaultTtlMs = 100L, clock = { nowMs })
            cache.put("a", "1", ttlMs = 50L)
            cache.put("b", "2", ttlMs = 500L)
            cache.put("c", "3", ttlMs = 50L)

            nowMs = 160L
            cache.remove("a").shouldBeNull()
            cache.evictExpired() shouldBe 1
            cache.size() shouldBe 1
            cache.remove("b") shouldBe "2"
            cache.size() shouldBe 0
        }

        test("remains bounded and thread-safe under concurrent reads, writes, and invalidations") {
            val cache = BoundedTtlCache<Int, Int>(maxEntries = 64, defaultTtlMs = 60_000L)
            coroutineScope {
                val jobs =
                    (0 until 16).map { worker ->
                        async(Dispatchers.Default) {
                            repeat(250) { step ->
                                val key = (worker * 31 + step) % 128
                                cache.put(key, step)
                                cache.get(key)
                                cache.computeIfAbsent(key + 1_000) { step }
                                if (step % 50 == 0) {
                                    cache.evictExpired()
                                }
                                if (step % 100 == 0) {
                                    cache.invalidateKey(key)
                                }
                            }
                        }
                    }
                jobs.awaitAll()
            }
            (cache.size() <= 64) shouldBe true
        }
    })
