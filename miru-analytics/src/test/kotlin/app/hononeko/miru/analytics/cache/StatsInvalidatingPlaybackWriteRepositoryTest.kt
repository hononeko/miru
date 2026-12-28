package app.hononeko.miru.analytics.cache

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk

private fun samplePlaybackRecord(id: String = "ph-1"): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = "u-1",
        media = MediaMetadataRecord("rk-1", "movie", "Inception", durationMs = 7_200_000L),
        viewOffsetMs = 7_200_000L,
        watchedDurationSec = 7_200,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = StreamTechRecord("direct_play"),
        player = PlayerRecord(playerName = "Apple TV"),
        startedAtMs = 1_750_000_000_000L,
        stoppedAtMs = 1_750_007_200_000L,
        externalImportKey = "tautulli:srv-1:1",
    )

class StatsInvalidatingPlaybackWriteRepositoryTest :
    FunSpec({
        test("upgradeSparseBatch and deleteDuplicatesBatch invalidate cache iff count > 0 or on error") {
            val delegate = mockk<PlaybackWriteRepository>()
            var globalInvalidations = 0
            val repo =
                StatsInvalidatingPlaybackWriteRepository(
                    delegate = delegate,
                    invalidate = { globalInvalidations++ },
                )

            val upgrade = PlaybackHistoryUpgrade(targetId = "ph-sparse", upgradedRecord = samplePlaybackRecord())
            val removal = DuplicateRemovalSpec(loserId = "ph-lose", keeperId = "ph-keep")
            val dbErr = MiruError.PersistenceError("test", "db failure")

            coEvery { delegate.upgradeSparseBatch(any()) } returnsMany
                listOf(Either.Right(0), Either.Right(2), Either.Left(dbErr))
            coEvery { delegate.deleteDuplicatesBatch(any()) } returnsMany
                listOf(Either.Right(0), Either.Right(3), Either.Left(dbErr))

            // Zero rows upgraded -> no invalidation
            repo.upgradeSparseBatch(listOf(upgrade)).shouldBeRight() shouldBe 0
            globalInvalidations shouldBe 0
            // Positive rows upgraded -> invalidates
            repo.upgradeSparseBatch(listOf(upgrade)).shouldBeRight() shouldBe 2
            globalInvalidations shouldBe 1
            // Error -> invalidates defensively
            repo.upgradeSparseBatch(listOf(upgrade)).shouldBeLeft()
            globalInvalidations shouldBe 2

            // Zero rows deleted -> no invalidation
            repo.deleteDuplicatesBatch(listOf(removal)).shouldBeRight() shouldBe 0
            globalInvalidations shouldBe 2
            // Positive rows deleted -> invalidates
            repo.deleteDuplicatesBatch(listOf(removal)).shouldBeRight() shouldBe 3
            globalInvalidations shouldBe 3
            // Error -> invalidates defensively
            repo.deleteDuplicatesBatch(listOf(removal)).shouldBeLeft()
            globalInvalidations shouldBe 4
        }

        test("explicit read/metadata delegations pass through without invalidating cache") {
            val delegate = mockk<PlaybackWriteRepository>()
            var globalInvalidations = 0
            val repo =
                StatsInvalidatingPlaybackWriteRepository(
                    delegate = delegate,
                    invalidate = { globalInvalidations++ },
                )
            val record = samplePlaybackRecord()

            coEvery { delegate.claimsActiveSessionOnFinalize } returns true
            coEvery { delegate.findExistingImportKeys(setOf("k1")) } returns Either.Right(setOf("k1"))
            coEvery { delegate.findExistingImportKeysForServer("srv-1", setOf("k1")) } returns Either.Right(setOf("k1"))
            coEvery { delegate.hasAnyForServer("srv-empty") } returns Either.Right(false)
            coEvery { delegate.hasAnyForServer("srv-populated") } returns Either.Right(true)
            coEvery { delegate.findLatestMergeCandidate("srv-1", "u-1", "rk-1", 100L, null) } returns Either.Right(record)

            repo.claimsActiveSessionOnFinalize shouldBe true
            repo.findExistingImportKeys(setOf("k1")).shouldBeRight() shouldBe setOf("k1")
            repo.findExistingImportKeysForServer("srv-1", setOf("k1")).shouldBeRight() shouldBe setOf("k1")
            repo.hasAnyForServer("srv-empty").shouldBeRight() shouldBe false
            repo.hasAnyForServer("srv-populated").shouldBeRight() shouldBe true
            repo.findLatestMergeCandidate("srv-1", "u-1", "rk-1", 100L, null).shouldBeRight() shouldBe record
            globalInvalidations shouldBe 0
        }
    })
