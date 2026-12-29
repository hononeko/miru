package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ExcludedLibraryRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleOverlapPairRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk

class LibraryBundleServiceTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "acc-1",
                username = "admin",
                role = MiruRole.ADMIN,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.SESSION_COOKIE,
            )
        val plex =
            MediaServerRecord(
                id = "srv-plex",
                serverType = "PLEX",
                name = "Plex",
                machineId = "m-plex",
                baseUrl = "http://plex:32400",
                encryptedToken = "enc-tok",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val jf =
            MediaServerRecord(
                id = "srv-jf",
                serverType = "JELLYFIN",
                name = "Jellyfin",
                machineId = "m-jf",
                baseUrl = "http://jf:8096",
                encryptedToken = "enc-tok",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val disconnected =
            MediaServerRecord(
                id = "srv-off",
                serverType = "SILO",
                name = "Offline",
                machineId = "m-off",
                baseUrl = "http://silo:8080",
                encryptedToken = null,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

        fun sec(
            serverId: String,
            key: String,
            title: String,
            type: String = "movie",
            items: Int = 50,
        ) = LibrarySectionRecord(
            serverId = serverId,
            sectionKey = key,
            title = title,
            sectionType = type,
            itemCount = items,
            totalSizeBytes = items * 1_000L,
            lastSyncedAtMs = 100L,
            updatedAtMs = 100L,
        )

        test("listBundles enriches ACTIVE, EXCLUDED, DISCONNECTED, and MISSING member statuses") {
            val bundleRepo = mockk<LibraryBundleRepository>()
            val libraryRepo = mockk<LibraryRepository>()
            val exclusionRepo = mockk<LibraryExclusionRepository>()
            val serverRepo = mockk<MediaServerRepository>()

            coEvery { bundleRepo.findAll() } returns emptyList<LibraryBundleRecord>().right()
            val service = LibraryBundleService(bundleRepo, libraryRepo, exclusionRepo, serverRepo)
            service.listBundles().shouldBeRight().shouldBeEmpty()

            coEvery { bundleRepo.findAll() } returns
                listOf(
                    LibraryBundleRecord(
                        id = "b-1",
                        name = "Movies",
                        sectionType = "movie",
                        members =
                            listOf(
                                LibraryBundleMemberRecord("b-1", "srv-plex", "1", 1L),
                                LibraryBundleMemberRecord("b-1", "srv-jf", "2", 1L),
                                LibraryBundleMemberRecord("b-1", "srv-off", "3", 1L),
                                LibraryBundleMemberRecord("b-1", "srv-deleted", "4", 1L),
                                LibraryBundleMemberRecord("b-1", "srv-plex", "99", 1L),
                            ),
                        createdAtMs = 1L,
                        updatedAtMs = 2L,
                    ),
                ).right()
            coEvery { serverRepo.findAll() } returns listOf(plex, jf, disconnected).right()
            coEvery { exclusionRepo.findAll() } returns listOf(ExcludedLibraryRecord("srv-jf", "2", 1L)).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-plex") } returns listOf(sec("srv-plex", "1", "Movies")).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-jf") } returns listOf(sec("srv-jf", "2", "Movies")).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-off") } returns emptyList<LibrarySectionRecord>().right()

            val listed = service.listBundles().shouldBeRight().single()
            listed.members.map { it.status } shouldContainExactly
                listOf(
                    BundleMemberStatus.ACTIVE,
                    BundleMemberStatus.EXCLUDED,
                    BundleMemberStatus.DISCONNECTED,
                    BundleMemberStatus.MISSING,
                    BundleMemberStatus.MISSING,
                )
            listed.activeMemberCount shouldBe 1
            listed.degraded shouldBe true
        }

        test("create, update, and delete validate names, member counts, duplicate servers, type mismatches, exclusions, and missing IDs") {
            val bundleRepo = mockk<LibraryBundleRepository>()
            val libraryRepo = mockk<LibraryRepository>()
            val exclusionRepo = mockk<LibraryExclusionRepository>()
            val serverRepo = mockk<MediaServerRepository>()

            coEvery { serverRepo.findAll() } returns listOf(plex, jf).right()
            coEvery { exclusionRepo.findAll() } returns listOf(ExcludedLibraryRecord("srv-jf", "excl", 1L)).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-plex") } returns
                listOf(sec("srv-plex", "1", "Movies", "movie"), sec("srv-plex", "2", "TV", "show")).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-jf") } returns
                listOf(
                    sec("srv-jf", "m", "Movies", "movie"),
                    sec("srv-jf", "t", "Shows", "show"),
                    sec("srv-jf", "excl", "Excluded", "movie"),
                ).right()

            val service =
                LibraryBundleService(bundleRepo, libraryRepo, exclusionRepo, serverRepo, clock = { 500L }, idGenerator = { "b-new" })

            // Invalid names (blank, control chars, > 128 chars)
            val validMembers = listOf(LibraryBundleMemberRefRecord("srv-plex", "1"), LibraryBundleMemberRefRecord("srv-jf", "m"))
            service.createBundle(admin, "   ", validMembers).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.createBundle(admin, "Bad\nName", validMembers).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.createBundle(admin, "x".repeat(130), validMembers).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            // Invalid member refs (< 2, blank server/section, duplicate server)
            val m = { s: String, k: String -> LibraryBundleMemberRefRecord(s, k) }
            service.createBundle(admin, "M", listOf(m("srv-plex", "1"))).shouldBeLeft()
            service.createBundle(admin, "M", listOf(m(" ", "1"), m("srv-jf", "m"))).shouldBeLeft()
            service.createBundle(admin, "M", listOf(m("srv-plex", " "), m("srv-jf", "m"))).shouldBeLeft()
            service.createBundle(admin, "M", listOf(m("srv-plex", "1"), m("srv-plex", "2"))).shouldBeLeft()

            // Consistency failures: missing server, missing section, excluded section, mismatched sectionType
            service.createBundle(admin, "M", listOf(m("srv-unknown", "1"), m("srv-jf", "m"))).shouldBeLeft()
            service.createBundle(admin, "M", listOf(m("srv-plex", "missing"), m("srv-jf", "m"))).shouldBeLeft()
            service.createBundle(admin, "M", listOf(m("srv-plex", "1"), m("srv-jf", "excl"))).shouldBeLeft()
            service.createBundle(admin, "M", listOf(m("srv-plex", "1"), m("srv-jf", "t"))).shouldBeLeft()

            // Valid create + update (name-only & members) + delete
            val stored =
                LibraryBundleRecord(
                    id = "b-new",
                    name = "All Movies",
                    sectionType = "movie",
                    members =
                        listOf(
                            LibraryBundleMemberRecord("b-new", "srv-plex", "1", 500L),
                            LibraryBundleMemberRecord("b-new", "srv-jf", "m", 500L),
                        ),
                    createdAtMs = 500L,
                    updatedAtMs = 500L,
                )
            coEvery { bundleRepo.create("b-new", "All Movies", "movie", validMembers, 500L) } returns stored.right()
            val created = service.createBundle(admin, " All Movies ", validMembers).shouldBeRight()
            created.id shouldBe "b-new"
            created.degraded shouldBe false

            service.updateBundle(admin, "   ", "X", null).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            coEvery { bundleRepo.findById("missing") } returns null.right()
            service.updateBundle(admin, "missing", "X", null).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            coEvery { bundleRepo.findById("b-new") } returns stored.right()
            coEvery { bundleRepo.update("b-new", "Renamed", "movie", validMembers, 500L) } returns stored.copy(name = "Renamed").right()
            service.updateBundle(admin, "b-new", "Renamed", null).shouldBeRight().name shouldBe "Renamed"
            coEvery { bundleRepo.update("b-new", "All Movies", "movie", validMembers, 500L) } returns stored.right()
            service.updateBundle(admin, "b-new", null, validMembers).shouldBeRight().name shouldBe "All Movies"

            service.deleteBundle(admin, "   ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            coEvery { bundleRepo.delete("missing") } returns false.right()
            service.deleteBundle(admin, "missing").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            coEvery { bundleRepo.delete("b-new") } returns true.right()
            service.deleteBundle(admin, "b-new").shouldBeRight()
        }

        test("suggestBundles filters by server count, overlap thresholds, connected components, and fallback names") {
            val bundleRepo = mockk<LibraryBundleRepository>()
            val libraryRepo = mockk<LibraryRepository>()
            val exclusionRepo = mockk<LibraryExclusionRepository>()
            val serverRepo = mockk<MediaServerRepository>()
            val service = LibraryBundleService(bundleRepo, libraryRepo, exclusionRepo, serverRepo)

            // < 2 servers -> empty
            coEvery { serverRepo.findAll() } returns listOf(plex).right()
            service.suggestBundles().shouldBeRight().shouldBeEmpty()

            // >= 2 servers, < 2 unbundled sections -> empty
            coEvery { serverRepo.findAll() } returns listOf(plex, jf).right()
            coEvery { bundleRepo.findAll() } returns emptyList<LibraryBundleRecord>().right()
            coEvery { libraryRepo.findAllSections() } returns listOf(sec("srv-plex", "1", "Movies")).right()
            service.suggestBundles().shouldBeRight().shouldBeEmpty()

            // Qualifying high overlap + moderate overlap (>=10 items & >=30%) + rejected low overlap + fallback blank titles
            coEvery { libraryRepo.findAllSections() } returns
                listOf(
                    sec("srv-plex", "m1", "Movies", "movie", 100),
                    sec("srv-jf", "m2", "Movies", "movie", 80),
                    sec("srv-plex", "s1", " ", "show", 40),
                    sec("srv-jf", "s2", "", "show", 40),
                    sec("srv-plex", "p1", "", "photo", 10),
                    sec("srv-jf", "p2", "", "photo", 10),
                ).right()
            coEvery { libraryRepo.findBundleOverlapPairs(any()) } returns
                listOf(
                    // Qualifies: 60 / 80 = 75% >= 50%
                    LibraryBundleOverlapPairRecord("srv-plex", "m1", "srv-jf", "m2", "movie", 60, 100, 80),
                    // Qualifies: 14 / 40 = 35% >= 30% and >= 10 shared
                    LibraryBundleOverlapPairRecord("srv-plex", "s1", "srv-jf", "s2", "show", 14, 40, 40),
                    // Rejected: 0 shared
                    LibraryBundleOverlapPairRecord("srv-plex", "p1", "srv-jf", "p2", "photo", 0, 10, 10),
                ).right()

            val suggestions = service.suggestBundles().shouldBeRight()
            suggestions.map { it.suggestedName to it.sectionType } shouldContainExactly
                listOf("Movies" to "movie", "TV Shows" to "show")
            suggestions[0].overlapPercent shouldBe 75.0
            suggestions[1].overlapPercent shouldBe 35.0
        }

        test("filters music bundles and suggestions and rejects bundling artist libraries when ENABLE_MUSIC is false") {
            val bundleRepo = mockk<LibraryBundleRepository>()
            val libraryRepo = mockk<LibraryRepository>()
            val exclusionRepo = mockk<LibraryExclusionRepository>()
            val serverRepo = mockk<MediaServerRepository>()

            coEvery { serverRepo.findAll() } returns listOf(plex, jf).right()
            coEvery { exclusionRepo.findAll() } returns emptyList<ExcludedLibraryRecord>().right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-plex") } returns
                listOf(sec("srv-plex", "1", "Movies", "movie"), sec("srv-plex", "3", "Music", "artist")).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-jf") } returns
                listOf(sec("srv-jf", "2", "Movies", "movie"), sec("srv-jf", "4", "Music", "artist")).right()
            coEvery { libraryRepo.findAllSections() } returns
                listOf(
                    sec("srv-plex", "1", "Movies", "movie", 100),
                    sec("srv-jf", "2", "Movies", "movie", 80),
                    sec("srv-plex", "3", "Music", "artist", 50),
                    sec("srv-jf", "4", "Music", "artist", 50),
                ).right()
            val musicBundle =
                LibraryBundleRecord(
                    id = "b-mus",
                    name = "Music",
                    sectionType = "artist",
                    members =
                        listOf(
                            LibraryBundleMemberRecord("b-mus", "srv-plex", "3", 1L),
                            LibraryBundleMemberRecord("b-mus", "srv-jf", "4", 1L),
                        ),
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            coEvery { bundleRepo.findById("b-mus") } returns musicBundle.right()
            coEvery { bundleRepo.findAll() } returns
                listOf(
                    LibraryBundleRecord(
                        id = "b-mov",
                        name = "Movies",
                        sectionType = "movie",
                        members =
                            listOf(
                                LibraryBundleMemberRecord("b-mov", "srv-plex", "1", 1L),
                                LibraryBundleMemberRecord("b-mov", "srv-jf", "2", 1L),
                            ),
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                    musicBundle,
                ).right()
            coEvery { libraryRepo.findBundleOverlapPairs(any()) } returns emptyList<LibraryBundleOverlapPairRecord>().right()

            val disabledService =
                LibraryBundleService(
                    libraryBundleRepository = bundleRepo,
                    libraryRepository = libraryRepo,
                    libraryExclusionRepository = exclusionRepo,
                    mediaServerRepository = serverRepo,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            disabledService.listBundles().shouldBeRight().map { it.id } shouldContainExactly listOf("b-mov")
            disabledService.suggestBundles().shouldBeRight().shouldBeEmpty()
            disabledService
                .createBundle(
                    admin,
                    "Music Bundle",
                    listOf(LibraryBundleMemberRefRecord("srv-plex", "3"), LibraryBundleMemberRefRecord("srv-jf", "4")),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            disabledService
                .updateBundle(admin, "b-mus", rawName = "Renamed Music", rawMembers = null)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }
    })
