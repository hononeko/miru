package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

class StreamsAndUsersGrandparentCacheTest :
    FunSpec({
        fun session(
            ratingKey: String,
            mediaType: String,
        ): ActiveSessionRecord =
            ActiveSessionRecord(
                serverId = "srv-1",
                sessionKey = "sk-1",
                userId = "u-1",
                state = "playing",
                viewOffsetMs = 10_000L,
                initialViewOffsetMs = 0L,
                startedAtMs = 1_000L,
                lastSeenAtMs = 10_000L,
                media =
                    MediaMetadataRecord(
                        ratingKey = ratingKey,
                        mediaType = mediaType,
                        title = "Title",
                        durationMs = 60_000L,
                    ),
                player = PlayerRecord(playerName = "Web"),
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
            )

        test("toActiveStreamDto skips grandparent lookup for movies and live_tv and caches episode lookups") {
            val activeRepo = mockk<ActiveSessionRepository>(relaxed = true)
            val historyRepo = mockk<HistoryReadRepository>(relaxed = true)
            val userRepo =
                mockk<UserRepository>(relaxed = true).apply {
                    coEvery { findByIds(any()) } returns
                        listOf(
                            UserRecord(
                                id = "u-1",
                                serverId = "srv-1",
                                externalUserId = "ext-1",
                                username = "alice",
                                createdAtMs = 1L,
                                updatedAtMs = 1L,
                            ),
                        ).right()
                }
            val graphRepo =
                mockk<MediaGraphReadRepository>(relaxed = true).apply {
                    coEvery { findGrandparentKeysForItems(setOf("srv-1" to "ep-1")) } returns
                        mapOf(("srv-1" to "ep-1") to "show-1").right()
                }

            val service =
                StreamsAndUsersService(
                    activeSessionRepository = activeRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                    mediaGraphReadRepository = graphRepo,
                )

            // Non-hierarchical types never query mediaGraphReadRepository
            service.toActiveStreamDto(session("mov-1", "movie")).shouldBeRight().media.grandparentRatingKey.shouldBeNull()
            service.toActiveStreamDto(session("ch-1", "live_tv")).shouldBeRight().media.grandparentRatingKey.shouldBeNull()
            coVerify(exactly = 0) { graphRepo.findGrandparentKeysForItems(any()) }

            // Repeated SSE ticks for an episode query DB once and serve subsequent ticks from TTL cache
            service.toActiveStreamDto(session("ep-1", "episode")).shouldBeRight().media.grandparentRatingKey shouldBe "show-1"
            service.toActiveStreamDto(session("ep-1", "episode")).shouldBeRight().media.grandparentRatingKey shouldBe "show-1"
            service.toActiveStreamDto(session("ep-1", "episode")).shouldBeRight().media.grandparentRatingKey shouldBe "show-1"
            coVerify(exactly = 1) { graphRepo.findGrandparentKeysForItems(setOf("srv-1" to "ep-1")) }
        }

        test("listUsers filters disabled music sections from sharedLibraries for both allLibraries and explicit section lists") {
            val admin = MiruPrincipal(accountId = "admin-1", username = "admin", role = MiruRole.ADMIN)
            val activeRepo =
                mockk<ActiveSessionRepository>(relaxed = true).apply {
                    coEvery { findAll() } returns emptyList<ActiveSessionRecord>().right()
                }
            val historyRepo =
                mockk<HistoryReadRepository>(relaxed = true).apply {
                    coEvery { summarizeByUser(any(), any()) } returns emptyMap<String, UserPlaybackSummary>().right()
                }
            val alice = UserRecord("u-1", "srv-1", "ext-1", "alice", "Alice", createdAtMs = 1L, updatedAtMs = 1L)
            val bob = UserRecord("u-2", "srv-1", "ext-2", "bob", "Bob", createdAtMs = 1L, updatedAtMs = 1L)
            val userRepo =
                mockk<UserRepository>(relaxed = true).apply {
                    coEvery { findAll() } returns listOf(alice, bob).right()
                }
            val catalogRepo =
                mockk<LibraryCatalogRepository>(relaxed = true).apply {
                    coEvery { findSectionsByServer("srv-1") } returns
                        listOf(
                            LibrarySectionRecord("srv-1", "1", "Movies", "movie", 10, updatedAtMs = 1L),
                            LibrarySectionRecord("srv-1", "3", "Music", "artist", 50, updatedAtMs = 1L),
                        ).right()
                    coEvery { findSectionsByServerIncludingExcluded("srv-1") } returns
                        listOf(
                            LibrarySectionRecord("srv-1", "1", "Movies", "movie", 10, updatedAtMs = 1L),
                            LibrarySectionRecord("srv-1", "3", "Music", "artist", 50, updatedAtMs = 1L),
                            LibrarySectionRecord("srv-1", "4", "Excluded Music", "artist", 20, updatedAtMs = 1L),
                        ).right()
                }
            val accessRepo =
                mockk<LibraryAccessRepository>(relaxed = true).apply {
                    coEvery { findUserLibraryAccessByServer("srv-1") } returns
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-1",
                                externalUserId = "ext-1",
                                allLibraries = true,
                                sectionKeys = emptySet(),
                                updatedAtMs = 1L,
                            ),
                            UserLibraryAccessRecord(
                                serverId = "srv-1",
                                externalUserId = "ext-2",
                                allLibraries = false,
                                sectionKeys = setOf("1", "3", "4"),
                                updatedAtMs = 1L,
                            ),
                        ).right()
                }

            val musicOffService =
                StreamsAndUsersService(
                    activeSessionRepository = activeRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                    libraryCatalogRepository = catalogRepo,
                    libraryAccessRepository = accessRepo,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )
            val offUsers = musicOffService.listUsers(admin).shouldBeRight().users.associateBy { it.id }
            offUsers.getValue("u-1").sharedLibraries shouldContainExactly listOf("1")
            offUsers.getValue("u-2").sharedLibraries shouldContainExactly listOf("1")

            val musicOnService =
                StreamsAndUsersService(
                    activeSessionRepository = activeRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                    libraryCatalogRepository = catalogRepo,
                    libraryAccessRepository = accessRepo,
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                )
            val onUsers = musicOnService.listUsers(admin).shouldBeRight().users.associateBy { it.id }
            onUsers.getValue("u-1").sharedLibraries shouldContainExactly listOf("1", "3")
            onUsers.getValue("u-2").sharedLibraries shouldContainExactly listOf("1", "3", "4")
        }
    })
