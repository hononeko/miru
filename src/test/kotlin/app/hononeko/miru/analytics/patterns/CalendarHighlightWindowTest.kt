package app.hononeko.miru.analytics.patterns

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate

class CalendarHighlightWindowTest :
    FunSpec({
        test("Priority 1 holiday windows resolve globally regardless of hemisphere including UNKNOWN") {
            val hemispheres = listOf(Hemisphere.NORTHERN, Hemisphere.SOUTHERN, Hemisphere.UNKNOWN)
            for (h in hemispheres) {
                // Valentine's: Feb 1 - Feb 15
                resolveCalendarHighlightWindow(LocalDate.of(2026, 2, 1), h) shouldBe CalendarHighlightWindow.VALENTINES
                resolveCalendarHighlightWindow(LocalDate.of(2026, 2, 14), h) shouldBe CalendarHighlightWindow.VALENTINES
                resolveCalendarHighlightWindow(LocalDate.of(2026, 2, 15), h) shouldBe CalendarHighlightWindow.VALENTINES
                resolveCalendarHighlightWindow(LocalDate.of(2026, 2, 16), h) shouldBe CalendarHighlightWindow.EVERGREEN

                // Halloween: Oct 10 - Nov 1
                resolveCalendarHighlightWindow(LocalDate.of(2026, 10, 10), h) shouldBe CalendarHighlightWindow.HALLOWEEN
                resolveCalendarHighlightWindow(LocalDate.of(2026, 10, 31), h) shouldBe CalendarHighlightWindow.HALLOWEEN
                resolveCalendarHighlightWindow(LocalDate.of(2026, 11, 1), h) shouldBe CalendarHighlightWindow.HALLOWEEN
                resolveCalendarHighlightWindow(LocalDate.of(2026, 11, 2), h) shouldBe CalendarHighlightWindow.EVERGREEN

                // Festive: Dec 1 - Dec 26
                resolveCalendarHighlightWindow(LocalDate.of(2026, 11, 30), h) shouldBe CalendarHighlightWindow.EVERGREEN
                resolveCalendarHighlightWindow(LocalDate.of(2026, 12, 1), h) shouldBe CalendarHighlightWindow.FESTIVE
                resolveCalendarHighlightWindow(LocalDate.of(2026, 12, 25), h) shouldBe CalendarHighlightWindow.FESTIVE
                resolveCalendarHighlightWindow(LocalDate.of(2026, 12, 26), h) shouldBe CalendarHighlightWindow.FESTIVE

                // New Year: Dec 27 - Jan 7
                resolveCalendarHighlightWindow(LocalDate.of(2026, 12, 27), h) shouldBe CalendarHighlightWindow.NEW_YEAR
                resolveCalendarHighlightWindow(LocalDate.of(2026, 12, 31), h) shouldBe CalendarHighlightWindow.NEW_YEAR
                resolveCalendarHighlightWindow(LocalDate.of(2027, 1, 1), h) shouldBe CalendarHighlightWindow.NEW_YEAR
                resolveCalendarHighlightWindow(LocalDate.of(2027, 1, 7), h) shouldBe CalendarHighlightWindow.NEW_YEAR
            }
        }

        test("Priority 2 astronomical first-month seasonal windows resolve accurately for Northern, Southern, and Unknown hemispheres") {
            // Mar 20 - Apr 19: Spring (N) / Autumn (S)
            resolveCalendarHighlightWindow(LocalDate.of(2026, 3, 19), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.EVERGREEN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 3, 20), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.SPRING
            resolveCalendarHighlightWindow(LocalDate.of(2026, 4, 19), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.SPRING
            resolveCalendarHighlightWindow(LocalDate.of(2026, 4, 20), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.EVERGREEN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 3, 20), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.AUTUMN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 4, 19), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.AUTUMN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 3, 25), Hemisphere.UNKNOWN) shouldBe CalendarHighlightWindow.EVERGREEN

            // Jun 21 - Jul 20: Summer (N) / Winter (S)
            resolveCalendarHighlightWindow(LocalDate.of(2026, 6, 20), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.EVERGREEN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 6, 21), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.SUMMER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 7, 20), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.SUMMER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 7, 21), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.EVERGREEN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 6, 21), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.WINTER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 7, 20), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.WINTER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 7, 1), Hemisphere.UNKNOWN) shouldBe CalendarHighlightWindow.EVERGREEN

            // Sep 22 - Oct 9: Autumn (N) / Spring (S)
            resolveCalendarHighlightWindow(LocalDate.of(2026, 9, 21), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.EVERGREEN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 9, 22), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.AUTUMN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 10, 9), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.AUTUMN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 9, 22), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.SPRING
            resolveCalendarHighlightWindow(LocalDate.of(2026, 10, 9), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.SPRING
            resolveCalendarHighlightWindow(LocalDate.of(2026, 10, 1), Hemisphere.UNKNOWN) shouldBe CalendarHighlightWindow.EVERGREEN
            // Oct 10 flips cleanly to Halloween (Priority 1) with no overlap
            resolveCalendarHighlightWindow(LocalDate.of(2026, 10, 10), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.HALLOWEEN

            // Jan 8 - Jan 19: Winter (N) / Summer (S)
            resolveCalendarHighlightWindow(LocalDate.of(2026, 1, 8), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.WINTER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 1, 19), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.WINTER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 1, 20), Hemisphere.NORTHERN) shouldBe CalendarHighlightWindow.EVERGREEN
            resolveCalendarHighlightWindow(LocalDate.of(2026, 1, 8), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.SUMMER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 1, 19), Hemisphere.SOUTHERN) shouldBe CalendarHighlightWindow.SUMMER
            resolveCalendarHighlightWindow(LocalDate.of(2026, 1, 12), Hemisphere.UNKNOWN) shouldBe CalendarHighlightWindow.EVERGREEN
        }

        test("isYearInReviewSeason and yearInReviewSpotlightYear cover Dec 1 - Jan 7 boundaries") {
            isYearInReviewSeason(LocalDate.of(2026, 11, 30)) shouldBe false
            isYearInReviewSeason(LocalDate.of(2026, 12, 1)) shouldBe true
            isYearInReviewSeason(LocalDate.of(2026, 12, 31)) shouldBe true
            isYearInReviewSeason(LocalDate.of(2027, 1, 1)) shouldBe true
            isYearInReviewSeason(LocalDate.of(2027, 1, 7)) shouldBe true
            isYearInReviewSeason(LocalDate.of(2027, 1, 8)) shouldBe false

            yearInReviewSpotlightYear(LocalDate.of(2026, 12, 1)) shouldBe 2026
            yearInReviewSpotlightYear(LocalDate.of(2026, 12, 31)) shouldBe 2026
            yearInReviewSpotlightYear(LocalDate.of(2027, 1, 1)) shouldBe 2026
            yearInReviewSpotlightYear(LocalDate.of(2027, 1, 7)) shouldBe 2026
            yearInReviewSpotlightYear(LocalDate.of(2026, 6, 15)) shouldBe 2025
        }

        test("snapshotWindowKey formats holiday, New Year, season, and Evergreen keys cleanly") {
            snapshotWindowKey(LocalDate.of(2026, 10, 15), CalendarHighlightWindow.HALLOWEEN) shouldBe "2026:halloween"
            snapshotWindowKey(LocalDate.of(2026, 12, 29), CalendarHighlightWindow.NEW_YEAR) shouldBe "2026:new_year"
            snapshotWindowKey(LocalDate.of(2027, 1, 3), CalendarHighlightWindow.NEW_YEAR) shouldBe "2026:new_year"
            snapshotWindowKey(LocalDate.of(2026, 3, 25), CalendarHighlightWindow.SPRING) shouldBe "2026:spring"
            snapshotWindowKey(LocalDate.of(2026, 5, 10), CalendarHighlightWindow.EVERGREEN) shouldBe "2026-05:evergreen"
            snapshotWindowKey(LocalDate.of(2026, 11, 15), CalendarHighlightWindow.EVERGREEN) shouldBe "2026-11:evergreen"
        }

        test("evergreen and seasonal windows expose expected display titles") {
            CalendarHighlightWindow.EVERGREEN.title shouldBe "Highlights & Patterns"
            CalendarHighlightWindow.FESTIVE.title shouldBe "Festive Season"
            CalendarHighlightWindow.HALLOWEEN.title shouldBe "Spooky Season"
            CalendarHighlightWindow.VALENTINES.title shouldBe "Valentine's Picks"
            CalendarHighlightWindow.NEW_YEAR.title shouldBe "New Year's Spotlight"
        }
    })
