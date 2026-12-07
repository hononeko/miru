package app.hononeko.miru.persistence.repository

import app.hononeko.miru.persistence.model.HistoryCursor
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

private fun collectorPlay(
    id: String,
    stoppedAtMs: Long,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = "u-1",
        media =
            MediaMetadataRecord(
                ratingKey = "rk-$id",
                mediaType = "movie",
                title = "Title $id",
                durationMs = 3_600_000L,
            ),
        viewOffsetMs = 3_600_000L,
        watchedDurationSec = 3_600,
        completionPercent = 100.0,
        isWatched = true,
        streamTech = StreamTechRecord(streamDecision = "transcode", hwTranscode = false),
        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
        startedAtMs = stoppedAtMs - 3_600_000L,
        stoppedAtMs = stoppedAtMs,
    )

class HistoryCursorAndCollectorTest :
    FunSpec({
        test("matchesCursor respects DESC and ASC ordering with identical stoppedAtMs tie-breaking") {
            val cursor = HistoryCursor(stoppedAtMs = 5_000L, id = "b")

            matchesCursor(collectorPlay("z", 6_000L), cursor, HistorySortDirection.DESC) shouldBe false
            matchesCursor(collectorPlay("a", 5_000L), cursor, HistorySortDirection.DESC) shouldBe false
            matchesCursor(collectorPlay("b", 5_000L), cursor, HistorySortDirection.DESC) shouldBe false
            matchesCursor(collectorPlay("c", 5_000L), cursor, HistorySortDirection.DESC) shouldBe true
            matchesCursor(collectorPlay("a", 4_000L), cursor, HistorySortDirection.DESC) shouldBe true

            matchesCursor(collectorPlay("z", 4_000L), cursor, HistorySortDirection.ASC) shouldBe false
            matchesCursor(collectorPlay("a", 5_000L), cursor, HistorySortDirection.ASC) shouldBe false
            matchesCursor(collectorPlay("b", 5_000L), cursor, HistorySortDirection.ASC) shouldBe false
            matchesCursor(collectorPlay("c", 5_000L), cursor, HistorySortDirection.ASC) shouldBe true
            matchesCursor(collectorPlay("a", 6_000L), cursor, HistorySortDirection.ASC) shouldBe true
        }

        test("PostFilteredPageCollector handles offset mode, cursor mode, includeTotal=false early stop, and zero limit") {
            val descPlays =
                listOf(
                    collectorPlay("p1", 9_000L),
                    collectorPlay("p2", 8_000L),
                    collectorPlay("p3", 5_000L),
                    collectorPlay("p4", 5_000L),
                    collectorPlay("p5", 2_000L),
                )

            // Offset mode with includeTotal = true and supportsCursor = true
            val offsetCollector =
                PostFilteredPageCollector(
                    safeLimit = 2,
                    effectiveOffset = 1,
                    supportsCursor = true,
                    activeCursor = null,
                    cursorMode = false,
                    sortDir = HistorySortDirection.DESC,
                    includeTotal = true,
                )
            for (play in descPlays) {
                offsetCollector.acceptAndCheckStop(play) shouldBe false
            }
            val offsetPage = offsetCollector.toHistoryPage()
            offsetPage.items.map { it.id } shouldContainExactly listOf("p2", "p3")
            offsetPage.totalCount shouldBe 5L
            offsetPage.nextCursor shouldBe HistoryCursor(5_000L, "p3")

            // Cursor mode with includeTotal = true counts all rows while slicing after cursor
            val cursorWithTotal =
                PostFilteredPageCollector(
                    safeLimit = 2,
                    effectiveOffset = 0,
                    supportsCursor = true,
                    activeCursor = HistoryCursor(8_000L, "p2"),
                    cursorMode = true,
                    sortDir = HistorySortDirection.DESC,
                    includeTotal = true,
                )
            for (play in descPlays) {
                cursorWithTotal.acceptAndCheckStop(play) shouldBe false
            }
            val cursorPage = cursorWithTotal.toHistoryPage()
            cursorPage.items.map { it.id } shouldContainExactly listOf("p3", "p4")
            cursorPage.totalCount shouldBe 5L
            cursorPage.nextCursor shouldBe HistoryCursor(5_000L, "p4")

            // Cursor mode with includeTotal = false stops as soon as hasMore is known
            val cursorEarlyStop =
                PostFilteredPageCollector(
                    safeLimit = 2,
                    effectiveOffset = 0,
                    supportsCursor = true,
                    activeCursor = null,
                    cursorMode = true,
                    sortDir = HistorySortDirection.DESC,
                    includeTotal = false,
                )
            var visited = 0
            for (play in descPlays) {
                visited++
                if (cursorEarlyStop.acceptAndCheckStop(play)) break
            }
            visited shouldBe 3
            val earlyPage = cursorEarlyStop.toHistoryPage()
            earlyPage.items.map { it.id } shouldContainExactly listOf("p1", "p2")
            earlyPage.totalCount shouldBe 0L
            earlyPage.nextCursor shouldBe HistoryCursor(8_000L, "p2")

            // Non-cursor sort with includeTotal = false stops at endExclusive and returns null nextCursor
            val nonCursorEarlyStop =
                PostFilteredPageCollector(
                    safeLimit = 2,
                    effectiveOffset = 0,
                    supportsCursor = false,
                    activeCursor = null,
                    cursorMode = false,
                    sortDir = HistorySortDirection.DESC,
                    includeTotal = false,
                )
            var nonCursorVisited = 0
            for (play in descPlays) {
                nonCursorVisited++
                if (nonCursorEarlyStop.acceptAndCheckStop(play)) break
            }
            nonCursorVisited shouldBe 2
            nonCursorEarlyStop.toHistoryPage().nextCursor.shouldBeNull()

            // Zero-limit cursor mode stops immediately with empty items and null nextCursor
            val zeroLimitCollector =
                PostFilteredPageCollector(
                    safeLimit = 0,
                    effectiveOffset = 0,
                    supportsCursor = true,
                    activeCursor = null,
                    cursorMode = true,
                    sortDir = HistorySortDirection.DESC,
                    includeTotal = false,
                )
            zeroLimitCollector.acceptAndCheckStop(descPlays.first()) shouldBe true
            val zeroPage = zeroLimitCollector.toHistoryPage()
            zeroPage.items.shouldBeEmpty()
            zeroPage.nextCursor.shouldBeNull()
        }
    })
