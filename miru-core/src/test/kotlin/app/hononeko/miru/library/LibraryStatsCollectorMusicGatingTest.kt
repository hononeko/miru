package app.hononeko.miru.library

import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.repository.LibraryRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class LibraryStatsCollectorMusicGatingTest :
    FunSpec({
        test("skips ARTIST sections non-destructively during fast, deep, and timeline syncs when ENABLE_MUSIC is false") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

            every { adapter.serverType } returns "plex"
            every { adapter.capabilities } returns MediaServerCapabilities.FULL
            coEvery { adapter.fetchLibrarySections() } returns
                listOf(
                    LibrarySectionInfo(sectionKey = "1", title = "Movies", type = LibrarySectionType.MOVIE, count = 10),
                    LibrarySectionInfo(sectionKey = "3", title = "Music", type = LibrarySectionType.ARTIST, count = 50),
                ).right()
            coEvery { adapter.fetchLibraryCount("1", any()) } returns 10.right()
            coEvery { adapter.fetchLibraryItems("1", any(), any(), any()) } returns
                LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()).right()
            coEvery { adapter.fetchUserLibraryAccess() } returns emptyList<app.hononeko.miru.adapter.MediaUserLibraryAccess>().right()
            coEvery { libRepo.findSectionsByServerIncludingExcluded("srv-1") } returns
                listOf(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "3",
                        title = "Music",
                        sectionType = "artist",
                        itemCount = 50,
                        updatedAtMs = 1_000L,
                    ),
                ).right()
            coEvery { libRepo.upsertSection(any()) } returns Unit.right()
            coEvery { libRepo.deleteItemsNotIn(any(), any(), any()) } returns 0.right()
            coEvery { libRepo.insertSnapshot(any()) } returns Unit.right()
            coEvery { libRepo.findCachedRatingKeys(any(), any()) } returns emptySet<String>().right()
            coEvery { libRepo.replaceUserLibraryAccess(any(), any()) } returns Unit.right()

            val collector =
                LibraryStatsCollector(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    libraryRepository = libRepo,
                    scope = scope,
                    clock = { 5_000L },
                    enablePeriodicLoop = false,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            // Fast sync skips ARTIST with zero upstream calls and does not delete existing DB section
            val fast = collector.syncFastCounts().shouldBeRight()
            fast.syncedSections shouldBe 1
            coVerify(exactly = 0) { adapter.fetchLibraryCount("3", any()) }
            coVerify(exactly = 0) { libRepo.deleteItemsNotIn("srv-1", "3", any()) }

            // Deep sync skips ARTIST with zero upstream item/count fetches
            val deep = collector.syncDeep().shouldBeRight()
            deep.syncedSections shouldBe 1
            coVerify(exactly = 0) { adapter.fetchLibraryItems("3", any(), any(), any()) }
            coVerify(exactly = 0) { libRepo.deleteItemsNotIn("srv-1", "3", any()) }

            // Timeline incremental sync for disabled ARTIST section silently returns empty summary (no error)
            val timeline = collector.syncTimelineIncremental("3").shouldBeRight()
            timeline.syncedSections shouldBe 0
            coVerify(exactly = 0) { adapter.fetchLibraryCount("3", any()) }

            // Explicit manual sync targeting disabled ARTIST section returns 409 Conflict
            collector.syncFastCounts(sectionKeyFilter = "3").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            collector.syncDeep(sectionKeyFilter = "3").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

            scope.cancel()
        }
    })
