package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.repository.LibraryRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk

class MediaSectionAccessCheckerTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "acc-admin",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val unlinkedUser =
            MiruPrincipal(
                accountId = "acc-unlinked",
                username = "unlinked",
                role = MiruRole.USER,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.SESSION_COOKIE,
            )
        val linkedUser =
            MiruPrincipal(
                accountId = "acc-alice",
                username = "alice",
                role = MiruRole.USER,
                linkedMediaUserIds = setOf("u-alice"),
                authSource = AuthSource.SESSION_COOKIE,
            )

        fun adapter(supportsLibraryAccess: Boolean = true): MediaServerAdapter =
            mockk<MediaServerAdapter>(relaxed = true).also {
                every { it.capabilities } returns MediaServerCapabilities(supportsLibraryAccess = supportsLibraryAccess)
            }

        test("canAccessKnownSection returns true for ADMIN without touching repository or upstream HTTP") {
            val repo = mockk<LibraryRepository>(relaxed = true)
            val serverAdapter = adapter()
            val checker = MediaSectionAccessChecker(repo, ServerAdapterResolver.single(serverAdapter, "srv-1"))

            checker.canAccessKnownSection(admin, "srv-1", "1").shouldBeRight().shouldBeTrue()
            coVerify(exactly = 0) { repo.findAccessibleLibrariesForMediaUsers(any()) }
            coVerify(exactly = 0) { serverAdapter.fetchMediaSectionKey(any()) }
        }

        test("canAccessKnownSection fails closed for unlinked users, missing libraryRepository, or empty access") {
            val repo = mockk<LibraryRepository>(relaxed = true)
            val serverAdapter = adapter()

            val noRepoChecker = MediaSectionAccessChecker(null, ServerAdapterResolver.single(serverAdapter, "srv-1"))
            noRepoChecker.canAccessKnownSection(linkedUser, "srv-1", "1").shouldBeRight().shouldBeFalse()

            val checker = MediaSectionAccessChecker(repo, ServerAdapterResolver.single(serverAdapter, "srv-1"))
            checker.canAccessKnownSection(unlinkedUser, "srv-1", "1").shouldBeRight().shouldBeFalse()

            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(allLibrariesServerIds = emptySet(), allowedSections = emptySet()).right()
            checker.canAccessKnownSection(linkedUser, "srv-1", "1").shouldBeRight().shouldBeFalse()
        }

        test("canAccessKnownSection checks allowed vs restricted sections via DB/cache with zero upstream calls") {
            val repo = mockk<LibraryRepository>(relaxed = true)
            val serverAdapter = adapter()
            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(
                    allLibrariesServerIds = emptySet(),
                    allowedSections = setOf("srv-1" to "1"),
                ).right()
            coEvery { repo.findSection("srv-1", "1") } returns
                LibrarySectionRecord(
                    serverId = "srv-1",
                    sectionKey = "1",
                    title = "Movies",
                    sectionType = "movie",
                    itemCount = 10,
                    updatedAtMs = 1_000L,
                ).right()
            coEvery { repo.findSection("srv-1", "2") } returns
                LibrarySectionRecord(
                    serverId = "srv-1",
                    sectionKey = "2",
                    title = "Private",
                    sectionType = "movie",
                    itemCount = 5,
                    updatedAtMs = 1_000L,
                ).right()

            val checker = MediaSectionAccessChecker(repo, ServerAdapterResolver.single(serverAdapter, "srv-1"))

            checker.canAccessKnownSection(linkedUser, "srv-1", "1").shouldBeRight().shouldBeTrue()
            checker.canAccessKnownSection(linkedUser, "srv-1", "2").shouldBeRight().shouldBeFalse()
            checker.canAccessKnownSection(linkedUser, "srv-1", null).shouldBeRight().shouldBeFalse()
            // Second check reuses cached access + section metadata
            checker.canAccessKnownSection(linkedUser, "srv-1", "1").shouldBeRight().shouldBeTrue()

            coVerify(exactly = 1) { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) }
            coVerify(exactly = 0) { serverAdapter.fetchMediaSectionKey(any()) }
        }
    })
