package app.hononeko.miru.analytics.patterns

import java.time.LocalDate
import java.time.Month

private const val VALENTINES_START_DAY = 1
private const val VALENTINES_END_DAY = 15
private const val HALLOWEEN_OCT_START_DAY = 10
private const val FESTIVE_START_DAY = 1
private const val FESTIVE_END_DAY = 26
private const val NEW_YEAR_DEC_START_DAY = 27
private const val NEW_YEAR_JAN_END_DAY = 7

private const val EQUINOX_MAR_START_DAY = 20
private const val EQUINOX_APR_END_DAY = 19
private const val SOLSTICE_JUN_START_DAY = 21
private const val SOLSTICE_JUL_END_DAY = 20
private const val EQUINOX_SEP_START_DAY = 22
private const val EQUINOX_OCT_END_DAY = 9
private const val WINTER_JAN_START_DAY = 8
private const val WINTER_JAN_END_DAY = 19

/**
 * Exclusive single-theme-per-day calendar highlight windows used by Timely Personal Highlights.
 *
 * Precedence:
 * 1. Global holiday lead-up windows (`VALENTINES`, `HALLOWEEN`, `FESTIVE`, `NEW_YEAR`).
 * 2. Astronomical first-month seasonal windows (`SPRING`, `SUMMER`, `AUTUMN`, `WINTER`) when
 *    no holiday window is active and [Hemisphere] is known.
 * 3. [EVERGREEN] fallback for all other dates or when hemisphere is [Hemisphere.UNKNOWN].
 */
enum class CalendarHighlightWindow(
    val key: String,
    val theme: SeasonTheme?,
    val title: String,
) {
    VALENTINES("valentines", SeasonTheme.VALENTINES, "Valentine's Picks"),
    HALLOWEEN("halloween", SeasonTheme.HALLOWEEN, "Spooky Season"),
    FESTIVE("festive", SeasonTheme.FESTIVE, "Festive Season"),
    NEW_YEAR("new_year", SeasonTheme.NEW_YEAR, "New Year's Spotlight"),
    SPRING("spring", SeasonTheme.SPRING, "Hello Spring"),
    SUMMER("summer", SeasonTheme.SUMMER, "Summer Mode"),
    AUTUMN("autumn", SeasonTheme.AUTUMN, "Autumn Return"),
    WINTER("winter", SeasonTheme.WINTER, "Winter Mode"),
    EVERGREEN("evergreen", null, "Highlights & Patterns"),
}

fun resolveCalendarHighlightWindow(
    today: LocalDate,
    hemisphere: Hemisphere,
): CalendarHighlightWindow {
    resolveHolidayWindow(today)?.let { return it }
    if (hemisphere == Hemisphere.UNKNOWN) return CalendarHighlightWindow.EVERGREEN
    return resolveSeasonalWindow(today, hemisphere) ?: CalendarHighlightWindow.EVERGREEN
}

private fun resolveHolidayWindow(today: LocalDate): CalendarHighlightWindow? {
    val month = today.month
    val day = today.dayOfMonth
    return when {
        month == Month.FEBRUARY && day in VALENTINES_START_DAY..VALENTINES_END_DAY ->
            CalendarHighlightWindow.VALENTINES
        (month == Month.OCTOBER && day >= HALLOWEEN_OCT_START_DAY) ||
            (month == Month.NOVEMBER && day == 1) ->
            CalendarHighlightWindow.HALLOWEEN
        month == Month.DECEMBER && day in FESTIVE_START_DAY..FESTIVE_END_DAY ->
            CalendarHighlightWindow.FESTIVE
        (month == Month.DECEMBER && day >= NEW_YEAR_DEC_START_DAY) ||
            (month == Month.JANUARY && day <= NEW_YEAR_JAN_END_DAY) ->
            CalendarHighlightWindow.NEW_YEAR
        else -> null
    }
}

private fun resolveSeasonalWindow(
    today: LocalDate,
    hemisphere: Hemisphere,
): CalendarHighlightWindow? {
    val month = today.month
    val day = today.dayOfMonth
    val isNorth = hemisphere == Hemisphere.NORTHERN
    return when {
        (month == Month.MARCH && day >= EQUINOX_MAR_START_DAY) ||
            (month == Month.APRIL && day <= EQUINOX_APR_END_DAY) ->
            if (isNorth) CalendarHighlightWindow.SPRING else CalendarHighlightWindow.AUTUMN
        (month == Month.JUNE && day >= SOLSTICE_JUN_START_DAY) ||
            (month == Month.JULY && day <= SOLSTICE_JUL_END_DAY) ->
            if (isNorth) CalendarHighlightWindow.SUMMER else CalendarHighlightWindow.WINTER
        (month == Month.SEPTEMBER && day >= EQUINOX_SEP_START_DAY) ||
            (month == Month.OCTOBER && day <= EQUINOX_OCT_END_DAY) ->
            if (isNorth) CalendarHighlightWindow.AUTUMN else CalendarHighlightWindow.SPRING
        month == Month.JANUARY && day in WINTER_JAN_START_DAY..WINTER_JAN_END_DAY ->
            if (isNorth) CalendarHighlightWindow.WINTER else CalendarHighlightWindow.SUMMER
        else -> null
    }
}

/** True only during the Year in Review spotlight season (`Dec 1 – Jan 7` inclusive). */
fun isYearInReviewSeason(today: LocalDate): Boolean =
    today.month == Month.DECEMBER || (today.month == Month.JANUARY && today.dayOfMonth <= NEW_YEAR_JAN_END_DAY)

/** Target Year in Review spotlight year: current year in December, previous year otherwise. */
fun yearInReviewSpotlightYear(today: LocalDate): Int =
    if (today.month == Month.DECEMBER) today.year else today.year - 1

/**
 * Computes the persisted snapshot `window_key` for `(today, window)`.
 * - New Year's (`Jan 1–7`) anchors to the preceding December's year (`"<year-1>:new_year"`).
 * - Evergreen uses a year-month key (`"YYYY-MM:evergreen"`) so rolling highlights stay fresh.
 * - All other windows use `"<year>:<window.key>"`.
 */
fun snapshotWindowKey(
    today: LocalDate,
    window: CalendarHighlightWindow,
): String =
    when (window) {
        CalendarHighlightWindow.NEW_YEAR -> {
            val anchorYear = if (today.month == Month.JANUARY) today.year - 1 else today.year
            "$anchorYear:${window.key}"
        }
        CalendarHighlightWindow.EVERGREEN -> {
            val monthStr = today.monthValue.toString().padStart(2, '0')
            "${today.year}-$monthStr:${window.key}"
        }
        else -> "${today.year}:${window.key}"
    }
