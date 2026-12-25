package app.hononeko.miru.service

import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicLong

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

        fun adapter(supportsLibraryAccess: Boolean = true): FullMediaServerAdapter =
            mockk<FullMediaServerAdapter>(relaxed = true).also {
                every { it.capabilities } returns MediaServerCapabilities(supportsLibraryAccess = supportsLibraryAccess)
                every { it.mediaDetails } returns it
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

        test("requireAnyLibraryAccess and requireAccessForKnownSection cover cache TTL, disabled cache, and invalidation") {
            val clock = AtomicLong(10_000L)
            var cacheEnabled = true
            val repo = mockk<LibraryRepository>(relaxed = true)
            val serverAdapter = adapter()
            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(allLibrariesServerIds = setOf("srv-1"), allowedSections = emptySet()).right()
            coEvery { repo.findSection("srv-1", "1") } returns (null as LibrarySectionRecord?).right()

            val checker =
                MediaSectionAccessChecker(
                    libraryRepository = repo,
                    adapter = serverAdapter,
                    clock = clock::get,
                    cacheTtlMs = 5_000L,
                    maxCacheEntries = 2,
                    isCacheActive = { cacheEnabled },
                )

            checker.requireAnyLibraryAccess(admin, "rk-1").shouldBeRight().shouldBeNull()
            checker.requireAnyLibraryAccess(unlinkedUser, "rk-1").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // Populate cache, hit cache, expire TTL, invalidate, and disable cache
            checker.requireAnyLibraryAccess(linkedUser, "rk-1").shouldBeRight()
            checker.requireAnyLibraryAccess(linkedUser, "rk-1").shouldBeRight()
            coVerify(exactly = 1) { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) }

            clock.addAndGet(6_000L)
            checker.requireAnyLibraryAccess(linkedUser, "rk-1").shouldBeRight()
            coVerify(exactly = 2) { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) }

            checker.invalidateCache()
            checker.requireAnyLibraryAccess(linkedUser, "rk-1").shouldBeRight()
            coVerify(exactly = 3) { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) }

            cacheEnabled = false
            checker.requireAccessForKnownSection(linkedUser, "rk-1", null, serverId = "srv-1").shouldBeRight()
            checker.requireAccessForKnownSection(linkedUser, "rk-2", null, serverId = "srv-other").shouldBeLeft()
            checker.requireAccessForKnownSection(admin, "rk-2", null, serverId = "srv-other").shouldBeRight()
            checker.requireAccessForKnownSection(linkedUser, "rk-3", "1", serverId = "srv-1").shouldBeRight()
        }

        test("requireAccessForRatingKey covers DB lookup, upstream NotFound/error, multi-server unscoped, and unrestricted servers") {
            val repo = mockk<LibraryRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)
            val plexAdapter = adapter(supportsLibraryAccess = true)
            val siloAdapter = adapter(supportsLibraryAccess = false)

            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(
                    allLibrariesServerIds = emptySet(),
                    allowedSections = setOf("srv-plex" to "1"),
                ).right()
            coEvery { userRepo.findByIds(setOf("u-alice")) } returns
                listOf(
                    UserRecord(
                        id = "u-alice",
                        serverId = "srv-silo",
                        externalUserId = "ext-1",
                        username = "alice",
                        displayName = "Alice",
                        email = null,
                        thumbUrl = null,
                        isAdmin = false,
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).right()
            coEvery { repo.findSectionKeysByRatingKey("rk-db-ok") } returns setOf("srv-plex" to "1").right()
            coEvery { repo.findSectionKeysByRatingKey("rk-db-deny") } returns setOf("srv-plex" to "2").right()
            coEvery { repo.findSectionKeysByRatingKey("rk-404") } returns emptySet<Pair<String, String>>().right()
            coEvery { repo.findSectionKeysByRatingKey("rk-err") } returns emptySet<Pair<String, String>>().right()
            coEvery { repo.findSectionKeysByRatingKey("rk-up-ok") } returns emptySet<Pair<String, String>>().right()
            coEvery { repo.findSection("srv-plex", "1") } returns (null as LibrarySectionRecord?).right()
            coEvery { repo.findSectionsByKey("1") } returns emptyList<LibrarySectionRecord>().right()

            coEvery { plexAdapter.fetchMediaSectionKey("rk-404") } returns MiruError.NotFound("media", "rk-404").left()
            coEvery { plexAdapter.fetchMediaSectionKey("rk-err") } returns MiruError.UpstreamUnavailable("plex", "502").left()
            coEvery { plexAdapter.fetchMediaSectionKey("rk-up-ok") } returns "1".right()

            val resolver =
                ServerAdapterResolver.of(
                    adapterForServer = { serverId ->
                        when (serverId) {
                            "srv-plex" -> plexAdapter
                            "srv-silo" -> siloAdapter
                            else -> null
                        }
                    },
                    capabilitiesForServer = { serverId ->
                        when (serverId) {
                            "srv-silo" -> MediaServerCapabilities(supportsLibraryAccess = false)
                            else -> MediaServerCapabilities(supportsLibraryAccess = true)
                        }
                    },
                    activeServerAdapters = { listOf("srv-plex" to plexAdapter, "srv-silo" to siloAdapter) },
                )

            val checker =
                MediaSectionAccessChecker(
                    libraryRepository = repo,
                    adapterResolver = resolver,
                    maxCacheEntries = 2,
                    userRepository = userRepo,
                )

            // Scoped DB hit (allowed + denied) and unrestricted server bypass
            checker.requireAccessForRatingKey(linkedUser, "rk-db-ok", serverId = "srv-plex").shouldBeRight()
            checker.requireAccessForRatingKey(linkedUser, "rk-db-deny", serverId = "srv-plex").shouldBeLeft()
            checker.requireAccessForRatingKey(linkedUser, "rk-anything", serverId = "srv-silo").shouldBeRight()
            checker.requireAccessForRatingKey(linkedUser, "rk-anything", serverId = "srv-unknown").shouldBeLeft()

            // Scoped upstream fallback: NotFound -> Forbidden, UpstreamUnavailable -> propagated, ok -> allowed
            checker.requireAccessForRatingKey(linkedUser, "rk-404", serverId = "srv-plex").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            checker.requireAccessForRatingKey(linkedUser, "rk-err", serverId = "srv-plex").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            checker.requireAccessForRatingKey(linkedUser, "rk-up-ok", serverId = "srv-plex").shouldBeRight()

            // Unscoped lookup across active servers succeeds via srv-silo unrestricted capability
            checker.requireAccessForRatingKey(linkedUser, "rk-404", serverId = null).shouldBeRight()

            // Unscoped lookup with only plexAdapter propagates UpstreamUnavailable on rk-err and Forbidden on empty adapters
            val plexOnlyChecker = MediaSectionAccessChecker(repo, ServerAdapterResolver.single(plexAdapter, "srv-plex"))
            plexOnlyChecker.requireAccessForRatingKey(linkedUser, "rk-err", serverId = null).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            val emptyResolver = ServerAdapterResolver.of(adapterForServer = { null }, activeServerAdapters = { emptyList() })
            val emptyChecker = MediaSectionAccessChecker(repo, emptyResolver)
            emptyChecker.requireAccessForRatingKey(linkedUser, "rk-404", serverId = null).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
        }

        test("requireAccessForRatingKey allows allLibraries viewers for section-less Live TV without upstream lookup") {
            val repo = mockk<LibraryRepository>(relaxed = true)
            val plexAdapter = adapter(supportsLibraryAccess = true)
            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(
                    allLibrariesServerIds = setOf("srv-plex"),
                    allowedSections = emptySet(),
                ).right()
            coEvery { repo.findSectionKeysByRatingKey("rk-livetv-ephemeral") } returns
                emptySet<Pair<String, String>>().right()

            val checker = MediaSectionAccessChecker(repo, ServerAdapterResolver.single(plexAdapter, "srv-plex"))

            checker.requireAccessForRatingKey(linkedUser, "rk-livetv-ephemeral", serverId = "srv-plex").shouldBeRight()
            coVerify(exactly = 0) { plexAdapter.fetchMediaSectionKey(any()) }
        }

        test("allows non-admin USER without allLibraries to access their own Live TV ratingKey while staying fail-closed for VOD") {
            val bob =
                MiruPrincipal(
                    accountId = "acc-bob",
                    username = "bob",
                    role = MiruRole.USER,
                    linkedMediaUserIds = setOf("u-bob"),
                    authSource = AuthSource.SESSION_COOKIE,
                )
            val repo = mockk<LibraryRepository>(relaxed = true)
            val plexAdapter = adapter(supportsLibraryAccess = true)
            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(
                    allLibrariesServerIds = emptySet(),
                    allowedSections = setOf("srv-plex" to "1"),
                ).right()
            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-bob")) } returns
                ResolvedLibraryAccess(
                    allLibrariesServerIds = emptySet(),
                    allowedSections = setOf("srv-plex" to "1"),
                ).right()
            coEvery { repo.findSectionKeysByRatingKey("rk-live-null") } returns emptySet<Pair<String, String>>().right()
            coEvery { repo.findSectionKeysByRatingKey("rk-live-404") } returns emptySet<Pair<String, String>>().right()
            coEvery { repo.findSectionKeysByRatingKey("rk-vod-cached") } returns setOf("srv-plex" to "2").right()
            coEvery { repo.findSectionKeysByRatingKey("rk-vod-up") } returns emptySet<Pair<String, String>>().right()
            coEvery { repo.findSection("srv-plex", "2") } returns
                LibrarySectionRecord("srv-plex", "2", "Private", "movie", 5, updatedAtMs = 1L).right()

            coEvery { plexAdapter.fetchMediaSectionKey("rk-live-null") } returns (null as String?).right()
            coEvery { plexAdapter.fetchMediaSectionKey("rk-live-404") } returns MiruError.NotFound("media", "rk-live-404").left()
            coEvery { plexAdapter.fetchMediaSectionKey("rk-vod-up") } returns "2".right()

            val checker =
                MediaSectionAccessChecker(
                    libraryRepository = repo,
                    adapterResolver = ServerAdapterResolver.single(plexAdapter, "srv-plex"),
                    ownsLiveTvRatingKey = { serverId, ratingKey, userIds ->
                        (serverId == null || serverId == "srv-plex") &&
                            "u-alice" in userIds &&
                            ratingKey in setOf("rk-live-null", "rk-live-404", "rk-vod-cached", "rk-vod-up")
                    },
                )

            // Alice owns section-less Live TV (upstream returns null or NotFound) -> allowed both scoped & unscoped
            checker.requireAccessForRatingKey(linkedUser, "rk-live-null", serverId = "srv-plex").shouldBeRight()
            checker.requireAccessForRatingKey(linkedUser, "rk-live-404", serverId = "srv-plex").shouldBeRight()
            checker.requireAccessForRatingKey(linkedUser, "rk-live-null", serverId = null).shouldBeRight()
            checker.requireAccessForKnownSection(linkedUser, "rk-live-null", sectionKey = null, serverId = "srv-plex").shouldBeRight()

            // Bob does NOT own Alice's Live TV -> 403 Forbidden
            checker.requireAccessForRatingKey(bob, "rk-live-null", serverId = "srv-plex").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            checker.requireAccessForKnownSection(bob, "rk-live-null", sectionKey = null, serverId = "srv-plex").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            // VOD items in forbidden section "2" remain fail-closed even for Alice
            checker.requireAccessForRatingKey(linkedUser, "rk-vod-cached", serverId = "srv-plex").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            checker.requireAccessForRatingKey(linkedUser, "rk-vod-up", serverId = "srv-plex").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()
            checker.requireAccessForKnownSection(linkedUser, "rk-vod-up", sectionKey = "2", serverId = "srv-plex").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Forbidden>()

            // User with zero VOD library shares still accesses their own Live TV item
            coEvery { repo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns ResolvedLibraryAccess.EMPTY.right()
            checker.invalidateCache()
            checker.requireAccessForRatingKey(linkedUser, "rk-live-null", serverId = "srv-plex").shouldBeRight()
            checker.requireAccessForKnownSection(linkedUser, "rk-live-null", sectionKey = null, serverId = "srv-plex").shouldBeRight()
        }
    })
