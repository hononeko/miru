package app.hononeko.miru.analytics.patterns

import java.time.LocalDate
import java.time.Month
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

internal const val PATTERN_DAYS_PER_YEAR_APPROX = 365
internal const val PATTERN_SECONDS_PER_HOUR = 3_600.0
internal const val PATTERN_MINUTES_PER_HOUR = 60.0
internal const val PATTERN_HOURS_PER_DAY = 24
internal const val PATTERN_PERCENT_SCALE = 100.0
internal const val PATTERN_MONTHS_PER_YEAR = 12

private const val CAL_FESTIVE_START_DAY = 15
private const val CAL_FESTIVE_END_DAY = 26
private const val CAL_HALLOWEEN_START_DAY = 18
private const val CAL_VALENTINES_START_DAY = 13
private const val CAL_VALENTINES_END_DAY = 15
private const val CAL_NYE_DEC_DAY = 31
private const val CAL_NYE_JAN_END_DAY = 2

internal val PATTERN_SHORT_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
internal val PATTERN_LOCAL_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

/** Meteorological 3-month quarters shared across Wrapped seasonal rituals and Timely Highlights. */
internal enum class MeteorologicalQuarter(
    val monthRangeLabel: String,
) {
    DJF("Dec–Feb"),
    MAM("Mar–May"),
    JJA("Jun–Aug"),
    SON("Sep–Nov"),
}

internal data class SeasonDescriptor(
    val label: String,
    val theme: SeasonTheme?,
)

internal data class SeasonWindowMapping(
    val incoming: MeteorologicalQuarter,
    val preceding: MeteorologicalQuarter,
    val incomingName: String,
    val precedingName: String,
)

internal fun quarterOfMonth(month: Month): MeteorologicalQuarter =
    when (month) {
        Month.DECEMBER, Month.JANUARY, Month.FEBRUARY -> MeteorologicalQuarter.DJF
        Month.MARCH, Month.APRIL, Month.MAY -> MeteorologicalQuarter.MAM
        Month.JUNE, Month.JULY, Month.AUGUST -> MeteorologicalQuarter.JJA
        Month.SEPTEMBER, Month.OCTOBER, Month.NOVEMBER -> MeteorologicalQuarter.SON
    }

/**
 * Returns the [MeteorologicalQuarter] and logical season-instance year for [date].
 * December belongs to the upcoming DJF season (`date.year + 1`) so Dec–Feb stay contiguous.
 */
internal fun quarterInstanceOfDate(date: LocalDate): Pair<MeteorologicalQuarter, Int> {
    val month: Month = date.month
    return when (month) {
        Month.DECEMBER -> MeteorologicalQuarter.DJF to (date.year + 1)
        Month.JANUARY, Month.FEBRUARY -> MeteorologicalQuarter.DJF to date.year
        Month.MARCH, Month.APRIL, Month.MAY -> MeteorologicalQuarter.MAM to date.year
        Month.JUNE, Month.JULY, Month.AUGUST -> MeteorologicalQuarter.JJA to date.year
        Month.SEPTEMBER, Month.OCTOBER, Month.NOVEMBER -> MeteorologicalQuarter.SON to date.year
    }
}

internal fun oppositeQuarter(quarter: MeteorologicalQuarter): MeteorologicalQuarter =
    when (quarter) {
        MeteorologicalQuarter.DJF -> MeteorologicalQuarter.JJA
        MeteorologicalQuarter.MAM -> MeteorologicalQuarter.SON
        MeteorologicalQuarter.JJA -> MeteorologicalQuarter.DJF
        MeteorologicalQuarter.SON -> MeteorologicalQuarter.MAM
    }

internal fun describeQuarter(
    quarter: MeteorologicalQuarter,
    hemisphere: Hemisphere,
): SeasonDescriptor =
    when (hemisphere) {
        Hemisphere.NORTHERN ->
            when (quarter) {
                MeteorologicalQuarter.DJF -> SeasonDescriptor("Winter", SeasonTheme.WINTER)
                MeteorologicalQuarter.MAM -> SeasonDescriptor("Spring", SeasonTheme.SPRING)
                MeteorologicalQuarter.JJA -> SeasonDescriptor("Summer", SeasonTheme.SUMMER)
                MeteorologicalQuarter.SON -> SeasonDescriptor("Autumn", SeasonTheme.AUTUMN)
            }
        Hemisphere.SOUTHERN ->
            when (quarter) {
                MeteorologicalQuarter.DJF -> SeasonDescriptor("Summer", SeasonTheme.SUMMER)
                MeteorologicalQuarter.MAM -> SeasonDescriptor("Autumn", SeasonTheme.AUTUMN)
                MeteorologicalQuarter.JJA -> SeasonDescriptor("Winter", SeasonTheme.WINTER)
                MeteorologicalQuarter.SON -> SeasonDescriptor("Spring", SeasonTheme.SPRING)
            }
        Hemisphere.UNKNOWN -> SeasonDescriptor(quarter.monthRangeLabel, null)
    }

internal fun seasonMappingFor(
    window: CalendarHighlightWindow,
    hemisphere: Hemisphere,
): SeasonWindowMapping? {
    val isNorth = hemisphere == Hemisphere.NORTHERN
    return when (window) {
        CalendarHighlightWindow.SPRING ->
            if (isNorth) {
                SeasonWindowMapping(MeteorologicalQuarter.MAM, MeteorologicalQuarter.DJF, "Spring", "Winter")
            } else {
                SeasonWindowMapping(MeteorologicalQuarter.SON, MeteorologicalQuarter.JJA, "Spring", "Winter")
            }
        CalendarHighlightWindow.SUMMER ->
            if (isNorth) {
                SeasonWindowMapping(MeteorologicalQuarter.JJA, MeteorologicalQuarter.MAM, "Summer", "Spring")
            } else {
                SeasonWindowMapping(MeteorologicalQuarter.DJF, MeteorologicalQuarter.SON, "Summer", "Spring")
            }
        CalendarHighlightWindow.AUTUMN ->
            if (isNorth) {
                SeasonWindowMapping(MeteorologicalQuarter.SON, MeteorologicalQuarter.JJA, "Autumn", "Summer")
            } else {
                SeasonWindowMapping(MeteorologicalQuarter.MAM, MeteorologicalQuarter.DJF, "Autumn", "Summer")
            }
        CalendarHighlightWindow.WINTER ->
            if (isNorth) {
                SeasonWindowMapping(MeteorologicalQuarter.DJF, MeteorologicalQuarter.SON, "Winter", "Autumn")
            } else {
                SeasonWindowMapping(MeteorologicalQuarter.JJA, MeteorologicalQuarter.MAM, "Winter", "Autumn")
            }
        else -> null
    }
}

internal fun circularDayDistance(
    dayA: Int,
    dayB: Int,
): Int {
    val raw = abs(dayA - dayB)
    return min(raw, PATTERN_DAYS_PER_YEAR_APPROX - raw)
}

internal fun classifyHolidayTheme(date: LocalDate): SeasonTheme? =
    when {
        date.month == Month.DECEMBER && date.dayOfMonth in CAL_FESTIVE_START_DAY..CAL_FESTIVE_END_DAY -> SeasonTheme.FESTIVE
        (date.month == Month.OCTOBER && date.dayOfMonth >= CAL_HALLOWEEN_START_DAY) ||
            (date.month == Month.NOVEMBER && date.dayOfMonth == 1) -> SeasonTheme.HALLOWEEN
        date.month == Month.FEBRUARY && date.dayOfMonth in CAL_VALENTINES_START_DAY..CAL_VALENTINES_END_DAY ->
            SeasonTheme.VALENTINES
        (date.month == Month.DECEMBER && date.dayOfMonth == CAL_NYE_DEC_DAY) ||
            (date.month == Month.JANUARY && date.dayOfMonth <= CAL_NYE_JAN_END_DAY) -> SeasonTheme.NEW_YEAR
        else -> null
    }

internal fun themeEyebrow(theme: SeasonTheme): String =
    when (theme) {
        SeasonTheme.FESTIVE -> "Festive Season"
        SeasonTheme.HALLOWEEN -> "Spooky Season"
        SeasonTheme.VALENTINES -> "Valentine's"
        SeasonTheme.NEW_YEAR -> "New Year's"
        SeasonTheme.SPRING -> "Hello Spring"
        SeasonTheme.SUMMER -> "Summer Mode"
        SeasonTheme.AUTUMN -> "Autumn Return"
        SeasonTheme.WINTER -> "Winter Mode"
    }
