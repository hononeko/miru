package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibraryBundleMemberRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.port.PostCommitCoroutineContext
import app.hononeko.miru.persistence.port.PostCommitHookRegistry
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

        test("bypasses cache and single-flight inside active write transaction without poisoning snapshot") {
            val table = AtomicReference(listOf("committed"))
            val loads = AtomicInteger()
            val snapshot =
                ReferenceTableSnapshot(isCacheActive = { true }) {
                    loads.incrementAndGet()
                    Either.Right(table.get())
                }

            val writeTxRegistry =
                object : PostCommitHookRegistry {
                    override val isReadOnly: Boolean = false

                    override fun addPostCommitHook(action: () -> Unit) = Unit
                }
            val readTxRegistry =
                object : PostCommitHookRegistry {
                    override val isReadOnly: Boolean = true

                    override fun addPostCommitHook(action: () -> Unit) = Unit
                }

            // Cold read inside an active write TX sees uncommitted phantom row and MUST NOT populate cache
            table.set(listOf("uncommitted-phantom"))
            withContext(PostCommitCoroutineContext(writeTxRegistry)) {
                snapshot.rows().shouldBeRight() shouldContainExactly listOf("uncommitted-phantom")
            }
            snapshot.toString() shouldBe "ReferenceTableSnapshot(loaded=no)"

            // Rollback restores committed state; subsequent outside-TX read loads committed row cleanly
            table.set(listOf("committed"))
            snapshot.rows().shouldBeRight() shouldContainExactly listOf("committed")
            loads.get() shouldBe 2

            // Read-only TX still hits warm cache
            withContext(PostCommitCoroutineContext(readTxRegistry)) {
                snapshot.rows().shouldBeRight() shouldContainExactly listOf("committed")
            }
            loads.get() shouldBe 2

            // Warm cache bypassed inside active write TX so caller sees its own uncommitted write
            table.set(listOf("committed", "uncommitted-ryow"))
            withContext(PostCommitCoroutineContext(writeTxRegistry)) {
                snapshot.rows().shouldBeRight() shouldContainExactly listOf("committed", "uncommitted-ryow")
            }
            loads.get() shouldBe 3

            // Outside caller still sees committed snapshot (uncommitted write was not stored)
            snapshot.rows().shouldBeRight() shouldContainExactly listOf("committed")
            loads.get() shouldBe 3
        }

        test("CachingLibraryBundleRepository invalidates on success, persistence errors, and exceptions, but not domain errors") {
            val delegate = mockk<LibraryBundleRepository>()
            val member = LibraryBundleMemberRefRecord("srv-1", "1")
            val memberRecord = LibraryBundleMemberRecord("b-1", "srv-1", "1", 10L)
            val bundle = LibraryBundleRecord("b-1", "Movies", "movie", listOf(memberRecord), 10L, 10L)

            coEvery { delegate.findAll() } returns listOf(bundle).right()
            coEvery { delegate.create("b-ok", "Movies", "movie", listOf(member), 10L) } returns bundle.right()
            coEvery { delegate.create("b-conflict", "Movies", "movie", listOf(member), 10L) } returns
                MiruError.Conflict("duplicate").left()
            coEvery { delegate.create("b-db-err", "Movies", "movie", listOf(member), 10L) } returns
                MiruError.PersistenceError("create", "db error").left()
            coEvery { delegate.create("b-throw", "Movies", "movie", listOf(member), 10L) } throws
                IllegalStateException("create boom")
            coEvery { delegate.update("b-ok", "Movies 2", "movie", listOf(member), 20L) } returns bundle.right()
            coEvery { delegate.update("b-missing", "Movies 2", "movie", listOf(member), 20L) } returns
                MiruError.NotFound("bundle", "b-missing").left()
            coEvery { delegate.update("b-db-err", "Movies 2", "movie", listOf(member), 20L) } returns
                MiruError.PersistenceError("update", "db error").left()
            coEvery { delegate.update("b-throw", "Movies 2", "movie", listOf(member), 20L) } throws
                IllegalStateException("update boom")
            coEvery { delegate.delete("b-ok") } returns true.right()
            coEvery { delegate.delete("b-db-err") } returns MiruError.PersistenceError("delete", "db error").left()
            coEvery { delegate.delete("b-throw") } throws IllegalStateException("delete boom")

            val repo = CachingLibraryBundleRepository(delegate)
            repo.findAll().shouldBeRight() shouldContainExactly listOf(bundle)
            repo.findById("b-1").shouldBeRight() shouldBe bundle
            coVerify(exactly = 1) { delegate.findAll() }

            // Domain errors (Conflict / NotFound) do NOT invalidate snapshot
            val gen0 = repo.snapshotGeneration()
            repo.create("b-conflict", "Movies", "movie", listOf(member), 10L).shouldBeLeft()
            repo.update("b-missing", "Movies 2", "movie", listOf(member), 20L).shouldBeLeft()
            repo.snapshotGeneration() shouldBe gen0

            // Success, PersistenceError, and thrown exceptions all invalidate
            repo.create("b-ok", "Movies", "movie", listOf(member), 10L).shouldBeRight()
            repo.snapshotGeneration() shouldBe gen0 + 1
            repo.create("b-db-err", "Movies", "movie", listOf(member), 10L).shouldBeLeft()
            repo.snapshotGeneration() shouldBe gen0 + 2
            shouldThrow<IllegalStateException> { repo.create("b-throw", "Movies", "movie", listOf(member), 10L) }
            repo.snapshotGeneration() shouldBe gen0 + 3

            repo.update("b-ok", "Movies 2", "movie", listOf(member), 20L).shouldBeRight()
            repo.snapshotGeneration() shouldBe gen0 + 4
            repo.update("b-db-err", "Movies 2", "movie", listOf(member), 20L).shouldBeLeft()
            repo.snapshotGeneration() shouldBe gen0 + 5
            shouldThrow<IllegalStateException> { repo.update("b-throw", "Movies 2", "movie", listOf(member), 20L) }
            repo.snapshotGeneration() shouldBe gen0 + 6

            repo.delete("b-ok").shouldBeRight() shouldBe true
            repo.snapshotGeneration() shouldBe gen0 + 7
            repo.delete("b-db-err").shouldBeLeft()
            repo.snapshotGeneration() shouldBe gen0 + 8
            shouldThrow<IllegalStateException> { repo.delete("b-throw") }
            repo.snapshotGeneration() shouldBe gen0 + 9
        }

        test("propagates thrown exceptions to coalesced waiters without a retry storm and recovers cleanly") {
            runTest {
                val loads = AtomicInteger(0)
                val gate = CompletableDeferred<Unit>()
                val snapshot =
                    ReferenceTableSnapshot(isCacheActive = { true }) {
                        val n = loads.incrementAndGet()
                        if (n == 1) {
                            gate.await()
                            throw IllegalStateException("snapshot load boom")
                        }
                        Either.Right(listOf("recovered"))
                    }

                val leader = async { runCatching { snapshot.rows() } }
                testScheduler.runCurrent()
                val follower = async { runCatching { snapshot.rows() } }
                testScheduler.runCurrent()
                gate.complete(Unit)

                leader.await().exceptionOrNull()?.message shouldBe "snapshot load boom"
                follower.await().exceptionOrNull()?.message shouldBe "snapshot load boom"
                loads.get() shouldBe 1

                snapshot.rows().shouldBeRight() shouldContainExactly listOf("recovered")
                loads.get() shouldBe 2
            }
        }
    })
