package app.hononeko.miru

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import arrow.core.left
import arrow.core.right
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import org.slf4j.Logger

class LegacyMusicStartupWarningTest :
    FunSpec({
        fun trackPlay() =
            PlaybackHistoryRecord(
                id = "play-trk-1",
                serverId = "srv-1",
                userId = "u-1",
                media = MediaMetadataRecord(ratingKey = "trk-1", mediaType = "track", title = "Feather", durationMs = 175_000L),
                viewOffsetMs = 175_000L,
                player = PlayerRecord(playerName = "Plexamp"),
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                startedAtMs = 1_000L,
                stoppedAtMs = 176_000L,
                watchedDurationSec = 175,
                completionPercent = 100.0,
                isWatched = true,
            )

        test("logs startup WARN when artist library sections or historical track plays exist") {
            val libRepo = mockk<LibraryRepository>()
            val historyRepo = mockk<HistoryReadRepository>()
            val log = mockk<Logger>(relaxed = true)

            coEvery { libRepo.findAllSections() } returns
                listOf(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "3",
                        title = "Music",
                        sectionType = "artist",
                        itemCount = 20,
                        updatedAtMs = 1_000L,
                    ),
                ).right()
            coEvery { historyRepo.query(any()) } returns
                HistoryPage(items = listOf(trackPlay()), totalCount = 1L, limit = 1, offset = 0).right()

            val result = warnIfLegacyMusicDataPresent(libRepo, historyRepo, log)
            result.artistLibrarySectionCount shouldBe 1
            result.hasTrackHistory shouldBe true
            result.hasLegacyMusicData shouldBe true
            verify(exactly = 1) { log.warn(any<String>(), eq(1), eq(true)) }
        }

        test("does not log WARN when database has no artist libraries and no track history") {
            val libRepo = mockk<LibraryRepository>()
            val historyRepo = mockk<HistoryReadRepository>()
            val log = mockk<Logger>(relaxed = true)

            coEvery { libRepo.findAllSections() } returns
                listOf(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "1",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 10,
                        updatedAtMs = 1_000L,
                    ),
                ).right()
            coEvery { historyRepo.query(any()) } returns
                HistoryPage(items = emptyList(), totalCount = 0L, limit = 1, offset = 0).right()

            val result = warnIfLegacyMusicDataPresent(libRepo, historyRepo, log)
            result.artistLibrarySectionCount shouldBe 0
            result.hasTrackHistory shouldBe false
            result.hasLegacyMusicData shouldBe false
            verify(exactly = 0) { log.warn(any<String>(), any<Any>(), any<Any>()) }
        }

        test("fails open without throwing when repository queries return PersistenceError") {
            val libRepo = mockk<LibraryRepository>()
            val historyRepo = mockk<HistoryReadRepository>()
            val log = mockk<Logger>(relaxed = true)

            coEvery { libRepo.findAllSections() } returns MiruError.PersistenceError("findAllSections", "db busy").left()
            coEvery { historyRepo.query(any()) } returns MiruError.PersistenceError("query", "db busy").left()

            val result = warnIfLegacyMusicDataPresent(libRepo, historyRepo, log)
            result.hasLegacyMusicData shouldBe false
            verify(exactly = 0) { log.warn(any<String>(), any<Any>(), any<Any>()) }
        }
    })
