package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserPreferencesRecord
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
import java.util.concurrent.atomic.AtomicBoolean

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
        }

        context("CachingAuthAccountLinksRepository") {
            test("serves snapshot queries from memory, bypasses when inactive, and invalidates on writes/errors/exceptions") {
                val active = AtomicBoolean(true)
                val delegate = mockk<AuthAccountRepository>()
                val links = mapOf("u-1" to "acc-1", "u-2" to "acc-1", "u-3" to "acc-2")

                coEvery { delegate.findAllMediaUserLinks() } returns links.right()
                coEvery { delegate.findAccountIdByMediaUserId("u-1") } returns "acc-1".right()
                coEvery { delegate.findAccountIdsByMediaUserIds(listOf("u-1")) } returns mapOf("u-1" to "acc-1").right()
                coEvery { delegate.findLinkedMediaUserIds("acc-1") } returns setOf("u-1", "u-2").right()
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
                repo.findAccountIdByMediaUserId("u-1").shouldBeRight() shouldBe "acc-1"
                repo.findAccountIdByMediaUserId("unknown").shouldBeRight() shouldBe null
                repo.findAccountIdsByMediaUserIds(emptyList()).shouldBeRight() shouldBe emptyMap()
                repo.findAccountIdsByMediaUserIds(listOf("u-1", "missing")).shouldBeRight() shouldBe mapOf("u-1" to "acc-1")
                repo.findLinkedMediaUserIds("acc-1").shouldBeRight() shouldBe setOf("u-1", "u-2")
                repo.findLinkedMediaUserIds("acc-none").shouldBeRight() shouldBe emptySet()
                coVerify(exactly = 1) { delegate.findAllMediaUserLinks() }

                // No-op replaceIfAuto(false) and delete(false) do NOT invalidate snapshot
                repo.replaceLinkedMediaUserIdsIfAuto("acc-1", setOf("u-1"), 10L).shouldBeRight() shouldBe false
                repo.delete("acc-noop").shouldBeRight() shouldBe false
                repo.findAllMediaUserLinks().shouldBeRight()
                coVerify(exactly = 1) { delegate.findAllMediaUserLinks() }

                // Mutating writes and Left errors invalidate snapshot
                repo.replaceLinkedMediaUserIds("acc-1", setOf("u-1"), 10L).shouldBeRight()
                repo.findAllMediaUserLinks().shouldBeRight()
                coVerify(exactly = 2) { delegate.findAllMediaUserLinks() }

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
                coVerify(exactly = 1) { delegate.findAccountIdByMediaUserId("u-1") }
                coVerify(exactly = 1) { delegate.findAccountIdsByMediaUserIds(listOf("u-1")) }
                coVerify(exactly = 1) { delegate.findLinkedMediaUserIds("acc-1") }
            }
        }
    })
