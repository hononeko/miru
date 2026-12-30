package app.hononeko.miru.library.collector

import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.LibraryCursorPage
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionCounts
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.runtime.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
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
import kotlinx.coroutines.delay

class LibraryStatsCollectorMusicGatingTest :
    FunSpec({
        test("skips ARTIST sections non-destructively during fast, deep, and timeline syncs when ENABLE_MUSIC is false") {
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

            every { adapter.serverType } returns "plex"
            every { adapter.capabilities } returns MediaServerCapabilities.FULL
            every { adapter.libraryCatalog } returns adapter
            every { adapter.realtimeEvents } returns adapter
            coEvery { adapter.fetchLibrarySections() } returns
                listOf(
                    LibrarySectionInfo(sectionKey = "1", title = "Movies", type = LibrarySectionType.MOVIE, count = 10),
                    LibrarySectionInfo(sectionKey = "3", title = "Music", type = LibrarySectionType.ARTIST, count = 50),
                ).right()
            coEvery { adapter.fetchLibraryCount("1", any()) } returns 10.right()
            coEvery { adapter.fetchSectionCounts(match { it.sectionKey == "1" }) } returns
                LibrarySectionCounts(itemCount = 10, childCount = 0, leafCount = 10).right()
            coEvery { adapter.fetchLibraryItems("1", any(), any(), any()) } returns
                LibraryItemsPage(totalSize = 0, offset = 0, items = emptyList()).right()
            coEvery { adapter.fetchLibraryItemsPage("1", any(), any(), any()) } returns
                LibraryCursorPage(items = emptyList(), nextCursor = null, totalSize = 0).right()
            coEvery { adapter.fetchRecentLibraryItemsPage("1", any(), any(), any()) } returns
                LibraryCursorPage(items = emptyList(), nextCursor = null, totalSize = 0).right()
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
            coEvery { libRepo.deleteItemsUpdatedBefore(any(), any(), any()) } returns 0.right()
            coEvery { libRepo.insertSnapshot(any()) } returns Unit.right()
            coEvery { libRepo.findRecentlyAdded(any(), any(), any()) } returns emptyList<MediaItemCacheRecord>().right()
            coEvery { libRepo.findExistingRatingKeys(any(), any(), any()) } returns emptySet<String>().right()
            coEvery { libRepo.replaceUserLibraryAccess(any(), any()) } returns Unit.right()
            coEvery { libRepo.lacksGrandparentKeys("srv-1") } returns false.right()
            coEvery { libRepo.lacksEpisodeIndices("srv-1") } returns false.right()
            coEvery { libRepo.findUnsnapshottedNonEmptySectionKeys("srv-1") } returns setOf("1", "3").right()
            coEvery { libRepo.findSection("srv-1", "1") } returns null.right()
            coEvery { libRepo.findSnapshots("srv-1", "1", any(), any(), any()) } returns emptyList<LibrarySnapshotRecord>().right()

            val emittedEvents = mutableListOf<WebhookEvent>()
            val collector =
                LibraryStatsCollector(
                    adapter = adapter,
                    serverIdProvider = { "srv-1".right() },
                    libraryRepository = libRepo,
                    scope = scope,
                    clock = { 5_000L },
                    webhookEmitter = WebhookEmitter { event -> emittedEvents.add(event) },
                    enablePeriodicLoop = false,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            // Fast sync skips ARTIST with zero upstream calls and does not delete existing DB section
            val fast = collector.syncFastCounts().shouldBeRight()
            fast.syncedSections shouldBe 1
            coVerify(exactly = 0) { adapter.fetchLibraryCount("3", any()) }
            coVerify(exactly = 0) { adapter.fetchSectionCounts(match { it.sectionKey == "3" }) }
            coVerify(exactly = 0) { libRepo.deleteItemsUpdatedBefore("srv-1", "3", any()) }

            // Deep sync skips ARTIST with zero upstream item/count fetches
            val deep = collector.syncDeep().shouldBeRight()
            deep.syncedSections shouldBe 1
            coVerify(exactly = 0) { adapter.fetchLibraryItems("3", any(), any(), any()) }
            coVerify(exactly = 0) { adapter.fetchLibraryItemsPage("3", any(), any(), any()) }
            coVerify(exactly = 0) { libRepo.deleteItemsUpdatedBefore("srv-1", "3", any()) }

            // Timeline incremental sync for disabled ARTIST section silently returns empty summary (no error)
            val timeline = collector.syncTimelineIncremental("3").shouldBeRight()
            timeline.syncedSections shouldBe 0
            coVerify(exactly = 0) { adapter.fetchLibraryCount("3", any()) }
            coVerify(exactly = 0) { adapter.fetchSectionCounts(match { it.sectionKey == "3" }) }

            // Unscoped timeline sync and initial bootstrap also skip disabled ARTIST section cleanly
            val unscopedTimeline = collector.syncTimelineIncremental(null).shouldBeRight()
            unscopedTimeline.syncedSections shouldBe 1
            val initialBootstrap = collector.syncInitial().shouldBeRight()
            initialBootstrap.syncedSections shouldBe 1
            coVerify(exactly = 0) { adapter.fetchLibraryCount("3", any()) }
            coVerify(exactly = 0) { adapter.fetchSectionCounts(match { it.sectionKey == "3" }) }
            coVerify(exactly = 0) { adapter.fetchLibraryItems("3", any(), any(), any()) }
            coVerify(exactly = 0) { adapter.fetchLibraryItemsPage("3", any(), any(), any()) }

            // Explicit manual sync targeting disabled ARTIST section returns 409 Conflict without emitting sync_failed
            emittedEvents.clear()
            collector.syncFastCounts(sectionKeyFilter = "3").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            collector.syncDeep(sectionKeyFilter = "3").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            emittedEvents.shouldBeEmpty()

            // Best-effort catch-up sync with allowSkipDisabled=true skips disabled ARTIST cleanly with zero webhooks
            collector.triggerSync(deep = false, sectionKey = "3", allowSkipDisabled = true).shouldBeRight().syncedSections shouldBe 0
            collector.triggerSync(deep = true, sectionKey = "3", allowSkipDisabled = true).shouldBeRight().syncedSections shouldBe 0
            emittedEvents.shouldBeEmpty()

            // MediaServerRegistry.triggerSectionsCatchUpSyncAsync skips disabled ARTIST without emitting failure webhooks
            val runtime =
                mockk<ManagedMediaServerRuntime>(relaxed = true) {
                    every { runtimeKey } returns "srv-1"
                    every { cachedServerIdOrNull() } returns "srv-1"
                    every { isConfigured() } returns true
                    every { capabilities } returns MediaServerCapabilities.FULL
                    every { libraryStatsCollector } returns collector
                }
            val registry =
                MediaServerRegistry(
                    mediaServerRepository = mockk<MediaServerRepository>(relaxed = true),
                    staticRuntimes = listOf(runtime),
                    enabledFeatures = emptySet(),
                )
            registry.triggerSectionsCatchUpSyncAsync("srv-1", setOf("3"))
            delay(100)
            emittedEvents.shouldBeEmpty()
            registry.stop()

            scope.cancel()
        }
    })
