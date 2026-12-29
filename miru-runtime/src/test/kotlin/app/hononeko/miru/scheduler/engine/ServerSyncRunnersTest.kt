package app.hononeko.miru.scheduler.engine

import app.hononeko.miru.adapter.runtime.ManagedMediaServerRuntime
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.adapter.runtime.MediaUserSyncService
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

class ServerSyncRunnersTest :
    FunSpec({
        fun runtime(configured: Boolean): ManagedMediaServerRuntime =
            mockk {
                every { isConfigured() } returns configured
            }

        val sampleError = MiruError.UpstreamUnavailable("plex", "offline")

        test("runDeepLibraryScanAcrossServers handles empty, all-fail, partial-fail, and singular/plural summaries") {
            runDeepLibraryScanAcrossServers(listOf(runtime(false) to mockk())).shouldBeRight() shouldBe
                "No configured media servers"

            val ok1 = mockk<LibraryStatsCollector>()
            coEvery { ok1.syncDeep(null) } returns
                LibrarySyncSummary(
                    mode = LibrarySyncMode.DEEP,
                    syncedSections = 1,
                    totalItemsSynced = 1,
                    snapshotsCreated = 1,
                    prunedItems = 0,
                    syncedAtMs = 1L,
                ).right()
            val ok2 = mockk<LibraryStatsCollector>()
            coEvery { ok2.syncDeep(null) } returns
                LibrarySyncSummary(
                    mode = LibrarySyncMode.DEEP,
                    syncedSections = 2,
                    totalItemsSynced = 5,
                    snapshotsCreated = 2,
                    prunedItems = 0,
                    syncedAtMs = 2L,
                ).right()
            val bad = mockk<LibraryStatsCollector>()
            coEvery { bad.syncDeep(null) } returns sampleError.left()

            runDeepLibraryScanAcrossServers(listOf(runtime(true) to bad)).shouldBeLeft() shouldBe sampleError
            runDeepLibraryScanAcrossServers(listOf(runtime(true) to ok1)).shouldBeRight() shouldBe
                "Scanned 1 server (1 library, 1 item)"
            runDeepLibraryScanAcrossServers(listOf(runtime(true) to ok1, runtime(true) to ok2, runtime(true) to bad))
                .shouldBeRight() shouldBe "Scanned 2 servers (3 libraries, 6 items); 1 failed"
        }

        test("runLibraryMetadataEnrichAcrossServers handles empty, all-fail, already-enriched, enriched, and partial failures") {
            runLibraryMetadataEnrichAcrossServers(emptyList()).shouldBeRight() shouldBe "No configured media servers"

            val enriched = mockk<LibraryStatsCollector>()
            coEvery { enriched.enrichMetadataIfNeeded() } returns
                LibrarySyncSummary(
                    mode = LibrarySyncMode.DEEP,
                    syncedSections = 1,
                    totalItemsSynced = 12,
                    snapshotsCreated = 0,
                    prunedItems = 0,
                    syncedAtMs = 3L,
                ).right()
            val noop = mockk<LibraryStatsCollector>()
            coEvery { noop.enrichMetadataIfNeeded() } returns null.right()
            val bad = mockk<LibraryStatsCollector>()
            coEvery { bad.enrichMetadataIfNeeded() } returns sampleError.left()

            runLibraryMetadataEnrichAcrossServers(listOf(runtime(true) to bad)).shouldBeLeft() shouldBe sampleError
            runLibraryMetadataEnrichAcrossServers(listOf(runtime(true) to noop)).shouldBeRight() shouldBe
                "Metadata already enriched"
            runLibraryMetadataEnrichAcrossServers(listOf(runtime(true) to noop, runtime(true) to bad)).shouldBeRight() shouldBe
                "Metadata already enriched; 1 failed"
            runLibraryMetadataEnrichAcrossServers(listOf(runtime(true) to enriched)).shouldBeRight() shouldBe
                "Enriched metadata across 1 server (12 items)"
            runLibraryMetadataEnrichAcrossServers(listOf(runtime(true) to enriched, runtime(true) to bad)).shouldBeRight() shouldBe
                "Enriched metadata across 1 server (12 items); 1 failed"
        }

        test("runLibraryAccessSyncAcrossServers and runUserSyncAcrossServers cover empty, failure, success, and partial failure") {
            runLibraryAccessSyncAcrossServers(emptyList()).shouldBeRight() shouldBe "No configured media servers"
            runUserSyncAcrossServers(emptyList()).shouldBeRight() shouldBe "No configured media servers"

            val accessOk = mockk<LibraryStatsCollector>()
            coEvery { accessOk.syncLibraryAccess() } returns 1.right()
            val accessBad = mockk<LibraryStatsCollector>()
            coEvery { accessBad.syncLibraryAccess() } returns sampleError.left()

            runLibraryAccessSyncAcrossServers(listOf(runtime(true) to accessBad)).shouldBeLeft() shouldBe sampleError
            runLibraryAccessSyncAcrossServers(listOf(runtime(true) to accessOk)).shouldBeRight() shouldBe
                "Synced library access for 1 user across 1 server"
            runLibraryAccessSyncAcrossServers(listOf(runtime(true) to accessOk, runtime(true) to accessBad)).shouldBeRight() shouldBe
                "Synced library access for 1 user across 1 server; 1 failed"

            val userOk = mockk<MediaUserSyncService>()
            coEvery { userOk.syncOnce() } returns 4.right()
            val userBad = mockk<MediaUserSyncService>()
            coEvery { userBad.syncOnce() } returns sampleError.left()

            runUserSyncAcrossServers(listOf(runtime(true) to userBad)).shouldBeLeft() shouldBe sampleError
            runUserSyncAcrossServers(listOf(runtime(true) to userOk)).shouldBeRight() shouldBe
                "Synced 4 users across 1 server"
            runUserSyncAcrossServers(listOf(runtime(true) to userOk, runtime(true) to userBad)).shouldBeRight() shouldBe
                "Synced 4 users across 1 server; 1 failed"
        }
    })
