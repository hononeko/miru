package app.hononeko.miru.service

import app.hononeko.miru.adapter.DelegatingMediaServerAdapter
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.runtime.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.ExcludedLibraryRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify

class LibraryExclusionServiceTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "acc-1",
                username = "admin",
                role = MiruRole.ADMIN,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.SESSION_COOKIE,
            )
        val server =
            MediaServerRecord(
                id = "srv-1",
                serverType = "PLEX",
                name = "Home Plex",
                machineId = "mach-1",
                baseUrl = "http://plex:32400",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

        fun session(
            ratingKey: String,
            sectionKey: String? = null,
        ) = ActiveSessionRecord(
            serverId = "srv-1",
            sessionKey = "s-$ratingKey",
            userId = "u-1",
            media =
                MediaMetadataRecord(
                    ratingKey = ratingKey,
                    mediaType = "movie",
                    title = "T",
                    librarySectionKey = sectionKey,
                    durationMs = 1_000L,
                ),
            streamTech = StreamTechRecord(streamDecision = "direct_play"),
            player = PlayerRecord(),
            state = "playing",
            startedAtMs = 1L,
            lastSeenAtMs = 2L,
            viewOffsetMs = 0L,
        )

        test("validates server ID, handles live fetch unavailable, counts active streams via fallback, and attaches bundles") {
            val registry = mockk<MediaServerRegistry>()
            val serverRepo = mockk<MediaServerRepository>()
            val libraryRepo = mockk<LibraryRepository>()
            val exclusionRepo = mockk<LibraryExclusionRepository>()
            val bundleRepo = mockk<LibraryBundleRepository>()

            coEvery { serverRepo.findById("missing") } returns null.right()
            coEvery { serverRepo.findById("srv-1") } returns server.right()
            every { registry.featurePolicy } returns MediaFeaturePolicy.ALL_ENABLED
            every { registry.runtimeForServerId("srv-1") } returns null
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-1") } returns
                listOf(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "sec-1",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 10,
                        totalSizeBytes = 1000L,
                        lastSyncedAtMs = 100L,
                        updatedAtMs = 100L,
                    ),
                ).right()
            coEvery { exclusionRepo.findByServer("srv-1") } returns setOf("sec-old").right()
            coEvery { exclusionRepo.findAll() } returns
                listOf(ExcludedLibraryRecord("srv-2", "sec-excluded", 1L)).right()
            coEvery { bundleRepo.findAll() } returns
                listOf(
                    LibraryBundleRecord(
                        id = "b-1",
                        name = "All Movies",
                        sectionType = "movie",
                        members =
                            listOf(
                                LibraryBundleMemberRecord("b-1", "srv-1", "sec-1", 1L),
                                LibraryBundleMemberRecord("b-1", "srv-2", "sec-excluded", 1L),
                            ),
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                    LibraryBundleRecord(
                        id = "b-other",
                        name = "Other Server Only",
                        sectionType = "show",
                        members = listOf(LibraryBundleMemberRecord("b-other", "srv-2", "sec-tv", 1L)),
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).right()
            coEvery { registry.currentSessions() } returns listOf(session("rk-1", "sec-1"), session("rk-2", null))
            coEvery { libraryRepo.findSectionKeyForRatingKey("srv-1", "rk-2") } returns "sec-1".right()

            val service =
                LibraryExclusionService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = serverRepo,
                    libraryRepository = libraryRepo,
                    libraryExclusionRepository = exclusionRepo,
                    libraryBundleRepository = bundleRepo,
                )

            service.listServerLibraries("   ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.listServerLibraries("missing").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            val result = service.listServerLibraries("srv-1").shouldBeRight()
            result.liveFetchUnavailable shouldBe true
            result.libraries.map { it.sectionKey } shouldContainExactly listOf("sec-1", "sec-old")
            val movies = result.libraries.first { it.sectionKey == "sec-1" }
            movies.activeStreamCount shouldBe 2
            movies.bundleId shouldBe "b-1"
            movies.bundleActiveMemberCount shouldBe 1
            result.libraries.first { it.sectionKey == "sec-old" }.excluded shouldBe true
        }

        test("replaceExcludedLibraries validates section keys, tolerates discard failure, and merges live sections") {
            val registry = mockk<MediaServerRegistry>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>()
            val libraryRepo = mockk<LibraryRepository>()
            val exclusionRepo = mockk<LibraryExclusionRepository>()
            val catalog = mockk<LibraryCatalogCapability>()
            val adapter =
                mockk<DelegatingMediaServerAdapter> {
                    every { libraryCatalog } returns catalog
                }
            val runtime =
                mockk<ManagedMediaServerRuntime> {
                    every { isConfigured() } returns true
                    every { capabilities } returns MediaServerCapabilities.FULL
                    every { this@mockk.adapter } returns adapter
                }

            coEvery { serverRepo.findById("srv-1") } returns server.right()
            every { registry.featurePolicy } returns MediaFeaturePolicy.ALL_ENABLED
            every { registry.runtimeForServerId("srv-1") } returns runtime
            coEvery { catalog.fetchLibrarySections() } returns
                listOf(
                    LibrarySectionInfo("sec-1", "Movies Live", LibrarySectionType.MOVIE, 5),
                    LibrarySectionInfo("sec-2", "TV Live", LibrarySectionType.SHOW, 8),
                ).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-1") } returns emptyList<LibrarySectionRecord>().right()
            coEvery { exclusionRepo.findByServer("srv-1") } returns setOf("sec-2").right()
            coEvery { exclusionRepo.replaceForServer("srv-1", setOf("sec-1"), any()) } returns setOf("sec-1").right()
            coEvery { registry.discardExcludedSessions("srv-1", setOf("sec-1")) } returns
                MiruError.InternalError("discard failed").left()
            coEvery { registry.currentSessions() } returns emptyList()

            var callbackServerId: String? = null
            val service =
                LibraryExclusionService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = serverRepo,
                    libraryRepository = libraryRepo,
                    libraryExclusionRepository = exclusionRepo,
                    onExclusionsChanged = { callbackServerId = it },
                )

            // Rejects blank, control-char, and overly long section keys
            service
                .replaceExcludedLibraries(admin, "srv-1", setOf("   "))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .replaceExcludedLibraries(admin, "srv-1", setOf("bad\nkey"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            service
                .replaceExcludedLibraries(admin, "srv-1", setOf("a".repeat(300)))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            val updated = service.replaceExcludedLibraries(admin, "srv-1", setOf(" sec-1 ")).shouldBeRight()
            updated.liveFetchUnavailable shouldBe false
            updated.discardedStreamCount shouldBe 0
            updated.reEnabledSectionKeys shouldContainExactly listOf("sec-2")
            callbackServerId shouldBe "srv-1"
            updated.libraries.first { it.sectionKey == "sec-1" }.excluded shouldBe true
            updated.libraries.first { it.sectionKey == "sec-2" }.excluded shouldBe false

            // Live adapter failure gracefully marks liveFetchUnavailable = true
            coEvery { catalog.fetchLibrarySections() } returns MiruError.UpstreamUnavailable("plex", "down").left()
            service.listServerLibraries("srv-1").shouldBeRight().liveFetchUnavailable shouldBe true
        }

        test("hides disabled artist sections and bundles and preserves artist exclusions when ENABLE_MUSIC is false") {
            val registry = mockk<MediaServerRegistry>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>()
            val libraryRepo = mockk<LibraryRepository>()
            val exclusionRepo = mockk<LibraryExclusionRepository>()
            val bundleRepo = mockk<LibraryBundleRepository>()
            val catalog = mockk<LibraryCatalogCapability>()
            val adapter =
                mockk<DelegatingMediaServerAdapter> {
                    every { libraryCatalog } returns catalog
                }
            val runtime =
                mockk<ManagedMediaServerRuntime> {
                    every { isConfigured() } returns true
                    every { capabilities } returns MediaServerCapabilities.FULL
                    every { this@mockk.adapter } returns adapter
                }

            every { registry.featurePolicy } returns MediaFeaturePolicy(emptySet())
            every { registry.runtimeForServerId("srv-1") } returns runtime
            coEvery { registry.currentSessions() } returns emptyList()
            coEvery { registry.discardExcludedSessions(any(), any()) } returns 0.right()
            coEvery { serverRepo.findById("srv-1") } returns server.right()
            coEvery { catalog.fetchLibrarySections() } returns
                listOf(
                    LibrarySectionInfo("sec-1", "Movies", LibrarySectionType.MOVIE, 10),
                    LibrarySectionInfo("sec-2", "TV Shows", LibrarySectionType.SHOW, 8),
                    LibrarySectionInfo("sec-3", "Music", LibrarySectionType.ARTIST, 50),
                ).right()
            coEvery { libraryRepo.findSectionsByServerIncludingExcluded("srv-1") } returns
                listOf(
                    LibrarySectionRecord("srv-1", "sec-1", "Movies", "movie", 10, updatedAtMs = 100L),
                    LibrarySectionRecord("srv-1", "sec-3", "Music", "artist", 50, updatedAtMs = 100L),
                ).right()
            coEvery { exclusionRepo.findByServer("srv-1") } returns setOf("sec-2", "sec-3").right()
            coEvery { exclusionRepo.findAll() } returns
                listOf(
                    ExcludedLibraryRecord("srv-1", "sec-2", 1L),
                    ExcludedLibraryRecord("srv-1", "sec-3", 1L),
                ).right()
            coEvery { bundleRepo.findAll() } returns
                listOf(
                    LibraryBundleRecord(
                        id = "b-music",
                        name = "Music Bundle",
                        sectionType = "artist",
                        members = listOf(LibraryBundleMemberRecord("b-music", "srv-1", "sec-3", 1L)),
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).right()
            val persistedCaptures = mutableListOf<Set<String>>()
            coEvery { exclusionRepo.replaceForServer("srv-1", any(), any()) } answers {
                val keys = secondArg<Set<String>>()
                persistedCaptures += keys
                keys.right()
            }

            val service =
                LibraryExclusionService(
                    mediaServerRegistry = registry,
                    mediaServerRepository = serverRepo,
                    libraryRepository = libraryRepo,
                    libraryExclusionRepository = exclusionRepo,
                    libraryBundleRepository = bundleRepo,
                )

            val listed = service.listServerLibraries("srv-1").shouldBeRight()
            listed.libraries.map { it.sectionKey } shouldContainExactly listOf("sec-1", "sec-2")
            listed.libraries.none { it.bundleId == "b-music" } shouldBe true

            // Admin submits exclusions for visible libraries only (omitting hidden sec-3, un-excluding sec-2, excluding sec-1)
            val updated = service.replaceExcludedLibraries(admin, "srv-1", setOf("sec-1")).shouldBeRight()
            persistedCaptures.single() shouldBe setOf("sec-1", "sec-3")
            updated.reEnabledSectionKeys shouldContainExactly listOf("sec-2")
            updated.libraries.map { it.sectionKey } shouldContainExactly listOf("sec-1", "sec-2")
            verify(exactly = 1) { registry.triggerSectionsCatchUpSyncAsync("srv-1", setOf("sec-2")) }
        }
    })
