package app.hononeko.miru.persistence.repository

import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.MediaUserLinkRecord
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.port.PostCommitCoroutineContext
import app.hononeko.miru.persistence.port.PostCommitHookRegistry
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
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

class CachingAuthRepositoriesTest :
    FunSpec({
        context("CachingUserPreferencesRepository") {
            test("caches hits, bypasses when inactive, evicts LRU eldest entry, and invalidates on upsert/exception") {
                val active = AtomicBoolean(true)
                val delegate = mockk<UserPreferencesRepository>()
                val p1 = UserPreferencesRecord(accountId = "acc-1", updatedAtMs = 1L)
                val p2 = UserPreferencesRecord(accountId = "acc-2", updatedAtMs = 2L)
                val p3 = UserPreferencesRecord(accountId = "acc-3", updatedAtMs = 3L)

                coEvery { delegate.findByAccountId("acc-1") } returns p1.right()
                coEvery { delegate.findByAccountId("acc-2") } returns p2.right()
                coEvery { delegate.findByAccountId("acc-3") } returns p3.right()
                coEvery { delegate.findByAccountId("acc-missing") } returns null.right()
                coEvery { delegate.upsert(p1) } returns p1.right()
                coEvery { delegate.upsert(p2) } throws IllegalStateException("boom")

                val repo = CachingUserPreferencesRepository(delegate, isCacheActive = { active.get() }, maxEntries = 2)

                // Cache hit + negative null caching
                repo.findByAccountId("acc-1").shouldBeRight() shouldBe p1
                repo.findByAccountId("acc-1").shouldBeRight() shouldBe p1
                coVerify(exactly = 1) { delegate.findByAccountId("acc-1") }

                repo.findByAccountId("acc-missing").shouldBeRight() shouldBe null
                repo.findByAccountId("acc-missing").shouldBeRight() shouldBe null
                coVerify(exactly = 1) { delegate.findByAccountId("acc-missing") }

                // Exceeding maxEntries=2 evicts eldest
                repo.findByAccountId("acc-2").shouldBeRight() shouldBe p2
                repo.findByAccountId("acc-3").shouldBeRight() shouldBe p3
                repo.findByAccountId("acc-1").shouldBeRight() shouldBe p1
                coVerify(exactly = 2) { delegate.findByAccountId("acc-1") }

                // upsert invalidates account; exception also invalidates
                repo.upsert(p1).shouldBeRight()
                repo.findByAccountId("acc-1").shouldBeRight()
                coVerify(exactly = 3) { delegate.findByAccountId("acc-1") }

                shouldThrow<IllegalStateException> { repo.upsert(p2) }

                // invalidateCache clears all; inactive bypasses cache
                repo.invalidateCache()
                active.set(false)
                repo.findByAccountId("acc-1").shouldBeRight()
                repo.findByAccountId("acc-1").shouldBeRight()
                coVerify(exactly = 5) { delegate.findByAccountId("acc-1") }
            }

            test("bypasses cache inside active write transactions to prevent rollback poisoning and allow read-your-own-writes") {
                val delegate = mockk<UserPreferencesRepository>()
                val committed = UserPreferencesRecord(accountId = "acc-tx", updatedAtMs = 1L)
                val uncommitted = UserPreferencesRecord(accountId = "acc-tx", theme = "light", updatedAtMs = 2L)
                val writeTxRegistry =
                    object : PostCommitHookRegistry {
                        override val isReadOnly: Boolean = false

                        override fun addPostCommitHook(action: () -> Unit) = Unit
                    }

                var current: UserPreferencesRecord? = uncommitted
                coEvery { delegate.findByAccountId("acc-tx") } answers { current.right() }

                val repo = CachingUserPreferencesRepository(delegate, isCacheActive = { true })

                // Cold read inside rolling-back write TX must NOT poison cache
                withContext(PostCommitCoroutineContext(writeTxRegistry)) {
                    repo.findByAccountId("acc-tx").shouldBeRight() shouldBe uncommitted
                }

                // After rollback, outside read loads committed state
                current = committed
                repo.findByAccountId("acc-tx").shouldBeRight() shouldBe committed
                repo.findByAccountId("acc-tx").shouldBeRight() shouldBe committed
                coVerify(exactly = 2) { delegate.findByAccountId("acc-tx") }

                // Warm cache is bypassed inside active write TX so caller reads uncommitted writes
                current = uncommitted
                withContext(PostCommitCoroutineContext(writeTxRegistry)) {
                    repo.findByAccountId("acc-tx").shouldBeRight() shouldBe uncommitted
                }
                coVerify(exactly = 3) { delegate.findByAccountId("acc-tx") }

                // Outside caller still sees cached committed value
                repo.findByAccountId("acc-tx").shouldBeRight() shouldBe committed
                coVerify(exactly = 3) { delegate.findByAccountId("acc-tx") }
            }
        }

        context("CachingAuthAccountLinksRepository") {
            test("serves snapshot queries from memory, bypasses when inactive, and invalidates on writes/errors/exceptions") {
                val active = AtomicBoolean(true)
                val delegate = mockk<AuthAccountRepository>()
                val links = mapOf("u-1" to "acc-1", "u-2" to "acc-1", "u-3" to "acc-2")
                val linkRecords =
                    listOf(
                        MediaUserLinkRecord("acc-1", "u-1", "srv-1", MediaUserLinkSource.SELF_VERIFIED, 1L),
                        MediaUserLinkRecord("acc-1", "u-2", "srv-2", MediaUserLinkSource.ADMIN_MANUAL, 2L),
                        MediaUserLinkRecord("acc-2", "u-3", "srv-1", MediaUserLinkSource.AUTO_EMAIL, 3L),
                    )

                coEvery { delegate.findAllMediaUserLinkRecords() } returns linkRecords.right()
                coEvery { delegate.findAllMediaUserLinks() } returns links.right()
                coEvery { delegate.findAccountIdByMediaUserId("u-1") } returns "acc-1".right()
                coEvery { delegate.findAccountIdsByMediaUserIds(listOf("u-1")) } returns mapOf("u-1" to "acc-1").right()
                coEvery { delegate.findLinkedMediaUserIds("acc-1") } returns setOf("u-1", "u-2").right()
                coEvery { delegate.findLinkedMediaUserLinks("acc-1") } returns linkRecords.filter { it.accountId == "acc-1" }.right()
                coEvery {
                    delegate.addSelfVerifiedMediaUserLink("acc-1", "u-4", "srv-3", 10L)
                } returns SelfVerifiedLinkOutcome.Linked.right()
                coEvery {
                    delegate.addSelfVerifiedMediaUserLink("acc-1", "u-1", "srv-1", 10L)
                } returns SelfVerifiedLinkOutcome.AlreadyLinked.right()
                coEvery { delegate.replaceLinkedMediaUserIds("acc-1", setOf("u-1"), 10L, null) } returns Unit.right()
                coEvery { delegate.replaceLinkedMediaUserIds("acc-err", emptySet(), 10L, null) } throws IllegalStateException("db")
                coEvery { delegate.replaceLinkedMediaUserIdsIfAuto("acc-1", setOf("u-1"), 10L) } returns false.right()
                coEvery { delegate.replaceLinkedMediaUserIdsIfAuto("acc-2", setOf("u-3"), 10L) } returns true.right()
                coEvery { delegate.replaceLinkedMediaUserIdsIfAuto("acc-left", emptySet(), 10L) } returns
                    MiruError.PersistenceError("replace", "fail").left()
                coEvery { delegate.replaceLinkedMediaUserIdsIfAuto("acc-throw", emptySet(), 10L) } throws IllegalStateException("boom")
                coEvery { delegate.delete("acc-noop") } returns false.right()
                coEvery { delegate.delete("acc-del") } returns true.right()
                coEvery { delegate.delete("acc-left") } returns MiruError.PersistenceError("delete", "fail").left()
                coEvery { delegate.delete("acc-throw") } throws IllegalStateException("boom")

                val repo = CachingAuthAccountLinksRepository(delegate, isCacheActive = { active.get() })

                // Snapshot populated once across all read methods
                repo.findAllMediaUserLinks().shouldBeRight() shouldBe links
                repo.findAllMediaUserLinkRecords().shouldBeRight() shouldBe linkRecords
                repo.findAccountIdByMediaUserId("u-1").shouldBeRight() shouldBe "acc-1"
                repo.findAccountIdByMediaUserId("unknown").shouldBeRight() shouldBe null
                repo.findAccountIdsByMediaUserIds(emptyList()).shouldBeRight() shouldBe emptyMap()
                repo.findAccountIdsByMediaUserIds(listOf("u-1", "missing")).shouldBeRight() shouldBe mapOf("u-1" to "acc-1")
                repo.findLinkedMediaUserIds("acc-1").shouldBeRight() shouldBe setOf("u-1", "u-2")
                repo.findLinkedMediaUserLinks("acc-1").shouldBeRight() shouldBe linkRecords.filter { it.accountId == "acc-1" }
                repo.findLinkedMediaUserIds("acc-none").shouldBeRight() shouldBe emptySet()
                coVerify(exactly = 1) { delegate.findAllMediaUserLinkRecords() }

                // No-op replaceIfAuto(false), AlreadyLinked, and delete(false) do NOT invalidate snapshot
                repo.replaceLinkedMediaUserIdsIfAuto("acc-1", setOf("u-1"), 10L).shouldBeRight() shouldBe false
                repo.addSelfVerifiedMediaUserLink("acc-1", "u-1", "srv-1", 10L).shouldBeRight() shouldBe
                    SelfVerifiedLinkOutcome.AlreadyLinked
                repo.delete("acc-noop").shouldBeRight() shouldBe false
                repo.findAllMediaUserLinks().shouldBeRight()
                coVerify(exactly = 1) { delegate.findAllMediaUserLinkRecords() }

                // Self-verified Linked write invalidates snapshot
                repo.addSelfVerifiedMediaUserLink("acc-1", "u-4", "srv-3", 10L).shouldBeRight() shouldBe SelfVerifiedLinkOutcome.Linked
                repo.findAllMediaUserLinks().shouldBeRight()
                coVerify(exactly = 2) { delegate.findAllMediaUserLinkRecords() }

                // Mutating writes and Left errors invalidate snapshot
                repo.replaceLinkedMediaUserIds("acc-1", setOf("u-1"), 10L).shouldBeRight()
                repo.findAllMediaUserLinks().shouldBeRight()
                coVerify(exactly = 3) { delegate.findAllMediaUserLinkRecords() }

                repo.replaceLinkedMediaUserIdsIfAuto("acc-2", setOf("u-3"), 10L).shouldBeRight() shouldBe true
                repo.replaceLinkedMediaUserIdsIfAuto("acc-left", emptySet(), 10L).shouldBeLeft()
                repo.delete("acc-del").shouldBeRight() shouldBe true
                repo.delete("acc-left").shouldBeLeft()

                shouldThrow<IllegalStateException> { repo.replaceLinkedMediaUserIds("acc-err", emptySet(), 10L) }
                shouldThrow<IllegalStateException> { repo.replaceLinkedMediaUserIdsIfAuto("acc-throw", emptySet(), 10L) }
                shouldThrow<IllegalStateException> { repo.delete("acc-throw") }

                // Inactive mode delegates directly without caching
                active.set(false)
                repo.findAllMediaUserLinks().shouldBeRight()
                repo.findAccountIdByMediaUserId("u-1").shouldBeRight() shouldBe "acc-1"
                repo.findAccountIdsByMediaUserIds(listOf("u-1")).shouldBeRight() shouldBe mapOf("u-1" to "acc-1")
                repo.findLinkedMediaUserIds("acc-1").shouldBeRight() shouldBe setOf("u-1", "u-2")
                repo.findLinkedMediaUserLinks("acc-1").shouldBeRight() shouldBe linkRecords.filter { it.accountId == "acc-1" }
                coVerify(exactly = 1) { delegate.findAccountIdByMediaUserId("u-1") }
                coVerify(exactly = 1) { delegate.findAccountIdsByMediaUserIds(listOf("u-1")) }
                coVerify(exactly = 1) { delegate.findLinkedMediaUserIds("acc-1") }
                coVerify(exactly = 1) { delegate.findLinkedMediaUserLinks("acc-1") }
            }

            test("coalesces concurrent cold reads via single-flight and preserves HA point-lookup bypass without table scans") {
                runTest {
                    val active = AtomicBoolean(true)
                    val loadCalls = AtomicInteger()
                    val gate = CompletableDeferred<Unit>()
                    val links = mapOf("u-1" to "acc-1", "u-2" to "acc-1", "u-3" to "acc-2")
                    val linkRecords =
                        listOf(
                            MediaUserLinkRecord("acc-1", "u-1", "srv-1", MediaUserLinkSource.ADMIN_MANUAL, 1L),
                            MediaUserLinkRecord("acc-1", "u-2", "srv-2", MediaUserLinkSource.ADMIN_MANUAL, 2L),
                            MediaUserLinkRecord("acc-2", "u-3", "srv-1", MediaUserLinkSource.ADMIN_MANUAL, 3L),
                        )
                    val delegate = mockk<AuthAccountRepository>()

                    coEvery { delegate.findAllMediaUserLinkRecords() } coAnswers {
                        loadCalls.incrementAndGet()
                        gate.await()
                        linkRecords.right()
                    }
                    coEvery { delegate.findAccountIdByMediaUserId("u-1") } returns "acc-1".right()
                    coEvery { delegate.findAccountIdsByMediaUserIds(listOf("u-1", "u-3")) } returns
                        mapOf("u-1" to "acc-1", "u-3" to "acc-2").right()
                    coEvery { delegate.findLinkedMediaUserIds("acc-1") } returns setOf("u-1", "u-2").right()

                    val repo = CachingAuthAccountLinksRepository(delegate, isCacheActive = active::get)

                    // 8 concurrent cold callers across all 4 query shapes share exactly ONE findAllMediaUserLinks() query
                    val jobs =
                        listOf(
                            async { repo.findAllMediaUserLinks().shouldBeRight() shouldBe links },
                            async { repo.findAccountIdByMediaUserId("u-1").shouldBeRight() shouldBe "acc-1" },
                            async { repo.findAccountIdByMediaUserId("u-3").shouldBeRight() shouldBe "acc-2" },
                            async { repo.findLinkedMediaUserIds("acc-1").shouldBeRight() shouldBe setOf("u-1", "u-2") },
                            async { repo.findLinkedMediaUserIds("acc-2").shouldBeRight() shouldBe setOf("u-3") },
                            async {
                                repo.findAccountIdsByMediaUserIds(listOf("u-1", "u-3")).shouldBeRight() shouldBe
                                    mapOf("u-1" to "acc-1", "u-3" to "acc-2")
                            },
                            async { repo.findAllMediaUserLinks().shouldBeRight() shouldBe links },
                            async { repo.findLinkedMediaUserIds("acc-missing").shouldBeRight() shouldBe emptySet() },
                        )
                    testScheduler.runCurrent()
                    loadCalls.get() shouldBe 1
                    gate.complete(Unit)
                    jobs.awaitAll()
                    loadCalls.get() shouldBe 1

                    // HA multi-replica mode (isCacheActive = false): point lookups MUST NOT invoke findAllMediaUserLinks()
                    active.set(false)
                    repo.findAccountIdByMediaUserId("u-1").shouldBeRight() shouldBe "acc-1"
                    repo.findAccountIdsByMediaUserIds(listOf("u-1", "u-3")).shouldBeRight() shouldBe
                        mapOf("u-1" to "acc-1", "u-3" to "acc-2")
                    repo.findLinkedMediaUserIds("acc-1").shouldBeRight() shouldBe setOf("u-1", "u-2")
                    loadCalls.get() shouldBe 1
                    coVerify(exactly = 1) { delegate.findAccountIdByMediaUserId("u-1") }
                    coVerify(exactly = 1) { delegate.findAccountIdsByMediaUserIds(listOf("u-1", "u-3")) }
                    coVerify(exactly = 1) { delegate.findLinkedMediaUserIds("acc-1") }
                }
            }

            test("bypasses link snapshot inside active write transactions and passes non-link writes straight through") {
                val delegate = mockk<AuthAccountRepository>()
                val writeTxRegistry =
                    object : PostCommitHookRegistry {
                        override val isReadOnly: Boolean = false

                        override fun addPostCommitHook(action: () -> Unit) = Unit
                    }
                val acc =
                    AuthAccountRecord(
                        id = "acc-1",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    )
                coEvery { delegate.findAllMediaUserLinkRecords() } returns
                    listOf(MediaUserLinkRecord("acc-1", "u-1", "srv-1", MediaUserLinkSource.ADMIN_MANUAL, 1L)).right()
                coEvery { delegate.findLinkedMediaUserIds("acc-1") } returns setOf("u-1", "u-phantom").right()
                coEvery { delegate.findAccountIdByMediaUserId("u-phantom") } returns "acc-1".right()
                coEvery { delegate.insert(acc) } returns acc.right()
                coEvery { delegate.insertIfAbsent(acc) } returns true.right()
                coEvery {
                    delegate.updateOidcProfile("acc-1", "alice", "alice", null, true, "USER", 2L)
                } returns acc.right()
                coEvery {
                    delegate.activateUnclaimedAccount("acc-1", "alice", "alice", null, "h", "USER", 2L)
                } returns acc.right()
                coEvery { delegate.promoteNoAuthToLocal("acc-1", "alice", "alice", null, "h", 2L) } returns acc.right()
                coEvery {
                    delegate.promoteNoAuthToOidc("acc-1", "alice", "alice", null, true, "sub", "AUTO", 2L)
                } returns acc.right()
                coEvery { delegate.updatePasswordHash("acc-1", "h2", 2L) } returns acc.right()
                coEvery { delegate.updateAccount("acc-1", "ADMIN", false, null, "MANUAL", 2L) } returns acc.right()
                coEvery { delegate.updateMediaUserLinkMode("acc-1", "MANUAL", 2L) } returns acc.right()
                coEvery {
                    delegate.updateProfile("acc-1", DisplayNameMutation.Keep, AvatarMutation.Keep, 2L)
                } returns acc.right()
                coEvery { delegate.setDisplayNameIfUnset("acc-1", "Alice", 2L) } returns true.right()

                val repo = CachingAuthAccountLinksRepository(delegate, isCacheActive = { true })

                // Inside active write TX on cold cache: bypasses snapshot and delegates point query directly
                withContext(PostCommitCoroutineContext(writeTxRegistry)) {
                    repo.findLinkedMediaUserIds("acc-1").shouldBeRight() shouldBe setOf("u-1", "u-phantom")
                    repo.findAccountIdByMediaUserId("u-phantom").shouldBeRight() shouldBe "acc-1"
                }
                coVerify(exactly = 0) { delegate.findAllMediaUserLinkRecords() }

                // Outside TX: populates snapshot cleanly with committed state
                repo.findAllMediaUserLinks().shouldBeRight() shouldBe mapOf("u-1" to "acc-1")
                repo.findAccountIdByMediaUserId("u-phantom").shouldBeRight() shouldBe null
                coVerify(exactly = 1) { delegate.findAllMediaUserLinkRecords() }

                // Non-link writes pass through without invalidating snapshot
                repo.insert(acc).shouldBeRight()
                repo.insertIfAbsent(acc).shouldBeRight()
                repo.updateOidcProfile("acc-1", "alice", "alice", null, true, "USER", 2L).shouldBeRight()
                repo.activateUnclaimedAccount("acc-1", "alice", "alice", null, "h", "USER", 2L).shouldBeRight()
                repo.promoteNoAuthToLocal("acc-1", "alice", "alice", null, "h", 2L).shouldBeRight()
                repo.promoteNoAuthToOidc("acc-1", "alice", "alice", null, true, "sub", "AUTO", 2L).shouldBeRight()
                repo.updatePasswordHash("acc-1", "h2", 2L).shouldBeRight()
                repo.updateAccount("acc-1", "ADMIN", false, null, "MANUAL", 2L).shouldBeRight()
                repo.updateMediaUserLinkMode("acc-1", "MANUAL", 2L).shouldBeRight()
                repo.updateProfile("acc-1", DisplayNameMutation.Keep, AvatarMutation.Keep, 2L).shouldBeRight()
                repo.setDisplayNameIfUnset("acc-1", "Alice", 2L).shouldBeRight()
                repo.findAllMediaUserLinks().shouldBeRight() shouldBe mapOf("u-1" to "acc-1")
                coVerify(exactly = 1) { delegate.findAllMediaUserLinkRecords() }
            }
        }
    })
