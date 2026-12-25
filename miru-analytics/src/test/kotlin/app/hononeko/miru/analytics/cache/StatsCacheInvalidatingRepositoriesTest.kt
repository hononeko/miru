package app.hononeko.miru.analytics.cache

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk

private fun sampleAccount(id: String = "acc-1"): AuthAccountRecord =
    AuthAccountRecord(
        id = id,
        username = "alice",
        usernameNormalized = "alice",
        passwordHash = "hash",
        role = "USER",
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
    )

class StatsCacheInvalidatingRepositoriesTest :
    FunSpec({
        test(
            "StatsInvalidatingAuthAccountRepository invalidates on all mutating methods " +
                "including updateAccount, updateOidcProfile, and updateMediaUserLinkMode",
        ) {
            val delegate = mockk<AuthAccountRepository>()
            var invalidations = 0
            val linkChangedAccounts = mutableListOf<String>()
            val repo =
                StatsInvalidatingAuthAccountRepository(
                    delegate = delegate,
                    invalidate = { invalidations++ },
                    onAccountLinksChanged = { linkChangedAccounts += it },
                )
            val acc = sampleAccount()

            coEvery { delegate.insert(acc) } returns Either.Right(acc)
            coEvery { delegate.insertIfAbsent(acc) } returns Either.Right(true)
            coEvery {
                delegate.updateOidcProfile("acc-1", "alice2", "alice2", "a@b.c", true, "ADMIN", 2_000L)
            } returns Either.Right(acc)
            coEvery {
                delegate.activateUnclaimedAccount("acc-1", "alice", "alice", null, "h", "USER", 2_000L)
            } returns Either.Right(acc)
            coEvery {
                delegate.promoteNoAuthToLocal("acc-1", "alice", "alice", null, "h", 2_000L)
            } returns Either.Right(acc)
            coEvery {
                delegate.promoteNoAuthToOidc("acc-1", "alice", "alice", null, true, "sub", "AUTO", 2_000L)
            } returns Either.Right(acc)
            coEvery { delegate.updateAccount("acc-1", "ADMIN", false, null, "MANUAL", 2_000L) } returns Either.Right(acc)
            coEvery { delegate.updateMediaUserLinkMode("acc-1", "MANUAL", 2_000L) } returns Either.Right(acc)
            coEvery {
                delegate.updateProfile("acc-1", DisplayNameMutation.Keep, AvatarMutation.Keep, 2_000L)
            } returns Either.Right(acc)
            coEvery { delegate.setDisplayNameIfUnset("acc-1", "Alice", 2_000L) } returns Either.Right(true)
            coEvery { delegate.replaceLinkedMediaUserIds("acc-1", setOf("u-1"), 2_000L, null) } returns Either.Right(Unit)
            coEvery { delegate.replaceLinkedMediaUserIdsIfAuto("acc-1", setOf("u-1"), 2_000L) } returns Either.Right(true)
            coEvery { delegate.delete("acc-1") } returns Either.Right(true)

            // Passive / read methods
            coEvery { delegate.updatePasswordHash("acc-1", "new-hash", 2_000L) } returns Either.Right(acc)
            coEvery { delegate.findById("acc-1") } returns Either.Right(acc)
            coEvery { delegate.findAvatarById("acc-1") } returns Either.Right(null)
            coEvery { delegate.findProfilesByIds(listOf("acc-1")) } returns Either.Right(emptyMap())
            coEvery { delegate.findAllAccountProfiles() } returns Either.Right(emptyMap())
            coEvery { delegate.findByNormalizedUsername("alice") } returns Either.Right(acc)
            coEvery { delegate.findByProviderAndSubject("OIDC", "sub") } returns Either.Right(acc)
            coEvery { delegate.findAll() } returns Either.Right(listOf(acc))
            coEvery { delegate.count() } returns Either.Right(1L)
            coEvery { delegate.countLoginAccounts() } returns Either.Right(1L)
            coEvery { delegate.countAdmins() } returns Either.Right(1L)
            coEvery { delegate.countActiveAdmins() } returns Either.Right(1L)
            coEvery { delegate.findPrimaryActiveLoginAdmin(null) } returns Either.Right(acc)
            coEvery { delegate.findLinkedMediaUserIds("acc-1") } returns Either.Right(setOf("u-1"))
            coEvery { delegate.findAllMediaUserLinks() } returns Either.Right(mapOf("u-1" to "acc-1"))
            coEvery { delegate.findAccountIdByMediaUserId("u-1") } returns Either.Right("acc-1")
            coEvery { delegate.findAccountIdsByMediaUserIds(listOf("u-1")) } returns Either.Right(mapOf("u-1" to "acc-1"))

            // Reads + password hash never invalidate
            repo.updatePasswordHash("acc-1", "new-hash", 2_000L).shouldBeRight()
            repo.findById("acc-1").shouldBeRight()
            repo.findAvatarById("acc-1").shouldBeRight()
            repo.findProfilesByIds(listOf("acc-1")).shouldBeRight()
            repo.findAllAccountProfiles().shouldBeRight()
            repo.findByNormalizedUsername("alice").shouldBeRight()
            repo.findByProviderAndSubject("OIDC", "sub").shouldBeRight()
            repo.findAll().shouldBeRight()
            repo.count().shouldBeRight()
            repo.countLoginAccounts().shouldBeRight()
            repo.countAdmins().shouldBeRight()
            repo.countActiveAdmins().shouldBeRight()
            repo.findPrimaryActiveLoginAdmin(null).shouldBeRight()
            repo.findLinkedMediaUserIds("acc-1").shouldBeRight()
            repo.findAllMediaUserLinks().shouldBeRight()
            repo.findAccountIdByMediaUserId("u-1").shouldBeRight()
            repo.findAccountIdsByMediaUserIds(listOf("u-1")).shouldBeRight()
            invalidations shouldBe 0

            // Every mutating method invalidates
            repo.insert(acc).shouldBeRight()
            repo.insertIfAbsent(acc).shouldBeRight()
            repo.updateOidcProfile("acc-1", "alice2", "alice2", "a@b.c", true, "ADMIN", 2_000L).shouldBeRight()
            repo.activateUnclaimedAccount("acc-1", "alice", "alice", null, "h", "USER", 2_000L).shouldBeRight()
            repo.promoteNoAuthToLocal("acc-1", "alice", "alice", null, "h", 2_000L).shouldBeRight()
            repo.promoteNoAuthToOidc("acc-1", "alice", "alice", null, true, "sub", "AUTO", 2_000L).shouldBeRight()
            repo.updateAccount("acc-1", "ADMIN", false, null, "MANUAL", 2_000L).shouldBeRight()
            repo.updateMediaUserLinkMode("acc-1", "MANUAL", 2_000L).shouldBeRight()
            repo.updateProfile("acc-1", DisplayNameMutation.Keep, AvatarMutation.Keep, 2_000L).shouldBeRight()
            repo.setDisplayNameIfUnset("acc-1", "Alice", 2_000L).shouldBeRight()
            repo.replaceLinkedMediaUserIds("acc-1", setOf("u-1"), 2_000L, null).shouldBeRight()
            repo.replaceLinkedMediaUserIdsIfAuto("acc-1", setOf("u-1"), 2_000L).shouldBeRight()
            repo.delete("acc-1").shouldBeRight()

            invalidations shouldBe 13
            linkChangedAccounts shouldContainExactly listOf("acc-1", "acc-1", "acc-1")
        }

        test(
            "StatsInvalidatingLibraryRepository invalidates on replaceUserLibraryAccess, " +
                "snapshots, items, and sections while passing reads through",
        ) {
            val delegate = mockk<LibraryRepository>()
            var globalInvalidations = 0
            val scopedLibraryInvalidations = mutableListOf<Set<String>>()
            val repo =
                StatsInvalidatingLibraryRepository(
                    delegate = delegate,
                    invalidate = { globalInvalidations++ },
                    invalidateLibraries = { scopedLibraryInvalidations += it },
                )

            val section = LibrarySectionRecord("srv-1", "sec-1", "Movies", "movie", updatedAtMs = 1_000L)
            val snapshot = LibrarySnapshotRecord("snap-1", "srv-1", "sec-1", 1_000L, 10, 0, 10, 100L, 60_000L)
            val item =
                MediaItemCacheRecord(
                    serverId = "srv-1",
                    ratingKey = "rk-1",
                    sectionKey = "sec-1",
                    mediaType = "movie",
                    title = "Dune",
                    addedAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            val access = UserLibraryAccessRecord("srv-1", "ext-1", allLibraries = false, sectionKeys = setOf("sec-1"), updatedAtMs = 1_000L)
            val dbErr = MiruError.PersistenceError("lib", "io error")

            coEvery { delegate.upsertSection(section) } returns Either.Right(Unit)
            coEvery { delegate.insertSnapshot(snapshot) } returns Either.Right(Unit)
            coEvery { delegate.upsertMediaItems(emptyList()) } returns Either.Right(0)
            coEvery { delegate.upsertMediaItems(listOf(item)) } returnsMany listOf(Either.Right(0), Either.Right(1), Either.Left(dbErr))
            coEvery { delegate.deleteItemsNotIn("srv-1", "sec-1", setOf("rk-1")) } returnsMany listOf(Either.Right(0), Either.Right(2))
            coEvery { delegate.replaceUserLibraryAccess("srv-1", listOf(access)) } returns Either.Right(Unit)
            coEvery { delegate.compactSnapshots(5_000L) } returnsMany listOf(Either.Right(0), Either.Right(3))
            coEvery { delegate.findAllSections() } returns Either.Right(listOf(section))
            coEvery { delegate.findSection("srv-1", "sec-1") } returns Either.Right(section)
            coEvery { delegate.findUserLibraryAccessByServer("srv-1") } returns Either.Right(listOf(access))
            coEvery { delegate.countCachedItemsByServer("srv-1") } returns Either.Right(1L)

            // Reads do not invalidate
            repo.findAllSections().shouldBeRight()
            repo.findSection("srv-1", "sec-1").shouldBeRight()
            repo.findUserLibraryAccessByServer("srv-1").shouldBeRight()
            repo.countCachedItemsByServer("srv-1").shouldBeRight()
            globalInvalidations shouldBe 0
            scopedLibraryInvalidations shouldBe emptyList()

            // Scoped library writes
            repo.upsertSection(section).shouldBeRight()
            repo.insertSnapshot(snapshot).shouldBeRight()
            repo.upsertMediaItems(emptyList()).shouldBeRight() shouldBe 0
            repo.upsertMediaItems(listOf(item)).shouldBeRight() shouldBe 0
            repo.upsertMediaItems(listOf(item)).shouldBeRight() shouldBe 1
            repo.upsertMediaItems(listOf(item)).shouldBeLeft()
            repo.deleteItemsNotIn("srv-1", "sec-1", setOf("rk-1")).shouldBeRight() shouldBe 0
            repo.deleteItemsNotIn("srv-1", "sec-1", setOf("rk-1")).shouldBeRight() shouldBe 2

            scopedLibraryInvalidations shouldContainExactly
                listOf(setOf("srv-1"), setOf("srv-1"), setOf("srv-1"), setOf("srv-1"))
            globalInvalidations shouldBe 1 // defensive invalidation on upsertMediaItems Left

            // Hard global invalidation on replaceUserLibraryAccess and non-zero compactSnapshots
            repo.replaceUserLibraryAccess("srv-1", listOf(access)).shouldBeRight()
            globalInvalidations shouldBe 2
            repo.compactSnapshots(5_000L).shouldBeRight() shouldBe 0
            globalInvalidations shouldBe 2
            repo.compactSnapshots(5_000L).shouldBeRight() shouldBe 3
            globalInvalidations shouldBe 3
        }
    })
