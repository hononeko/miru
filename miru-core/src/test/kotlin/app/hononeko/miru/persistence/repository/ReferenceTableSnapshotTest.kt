package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ReferenceTableSnapshotTest :
    FunSpec({
        test("coalesces concurrent loads via single-flight when cache is inactive without persisting across sequential calls") {
            runTest {
                val active = AtomicBoolean(false)
                val loads = AtomicInteger()
                val gate = CompletableDeferred<Unit>()
                val snapshot =
                    ReferenceTableSnapshot(isCacheActive = active::get) {
                        val n = loads.incrementAndGet()
                        if (n == 1) gate.await()
                        Either.Right(listOf("row-$n"))
                    }

                // 8 concurrent follower requests share ONE load
                val callers = (1..8).map { async { snapshot.rows() } }
                testScheduler.runCurrent()
                loads.get() shouldBe 1
                gate.complete(Unit)

                callers.awaitAll().forEach { it.shouldBeRight() shouldContainExactly listOf("row-1") }
                loads.get() shouldBe 1
                snapshot.toString() shouldBe "ReferenceTableSnapshot(loaded=no)"

                // Sequential follower request does NOT read stale cached rows — triggers fresh load
                snapshot.rows().shouldBeRight() shouldContainExactly listOf("row-2")
                loads.get() shouldBe 2
            }
        }

        test("active cache serves from memory, reloads on invalidate, and ignores stale in-flight load after invalidate") {
            runTest {
                val loads = AtomicInteger()
                val firstLoadStarted = CompletableDeferred<Unit>()
                val releaseFirstLoad = CompletableDeferred<Unit>()
                val snapshot =
                    ReferenceTableSnapshot(isCacheActive = { true }) {
                        val n = loads.incrementAndGet()
                        if (n == 1) {
                            firstLoadStarted.complete(Unit)
                            releaseFirstLoad.await()
                            Either.Right(listOf("stale-secret-token"))
                        } else {
                            Either.Right(listOf("fresh-$n"))
                        }
                    }

                val firstCaller = async { snapshot.rows() }
                testScheduler.runCurrent()
                firstLoadStarted.await()

                // Write invalidates while load #1 is still in flight; caller #2 starts load #2 immediately
                snapshot.invalidate()
                snapshot.rows().shouldBeRight() shouldContainExactly listOf("fresh-2")
                loads.get() shouldBe 2

                // Load #1 finishes late -> must NOT overwrite load #2 in cache
                releaseFirstLoad.complete(Unit)
                firstCaller.await().shouldBeRight() shouldContainExactly listOf("stale-secret-token")

                // Subsequent reads still see fresh-2 without reloading
                snapshot.rows().shouldBeRight() shouldContainExactly listOf("fresh-2")
                loads.get() shouldBe 2
                snapshot.toString() shouldNotContain "fresh-2"
                snapshot.toString() shouldBe "ReferenceTableSnapshot(loaded=1)"
            }
        }

        test("waiting caller takes over when leader load is cancelled and shares persistence errors without caching") {
            runTest {
                val active = AtomicBoolean(false)
                val loads = AtomicInteger()
                val leaderGate = CompletableDeferred<Unit>()
                val snapshot =
                    ReferenceTableSnapshot(isCacheActive = active::get) {
                        val n = loads.incrementAndGet()
                        when (n) {
                            1 -> {
                                leaderGate.await()
                                Either.Right(listOf("never"))
                            }
                            2 -> Either.Right(listOf("taken-over"))
                            else -> Either.Left(MiruError.PersistenceError("ref", "db down"))
                        }
                    }

                val leader = async { snapshot.rows() }
                testScheduler.runCurrent()
                val waiter = async { snapshot.rows() }
                testScheduler.runCurrent()

                leader.cancel()
                waiter.await().shouldBeRight() shouldContainExactly listOf("taken-over")
                loads.get() shouldBe 2

                // Error is propagated and never cached
                active.set(true)
                snapshot.rows().shouldBeLeft()
                snapshot.toString() shouldBe "ReferenceTableSnapshot(loaded=no)"
            }
        }
    })
