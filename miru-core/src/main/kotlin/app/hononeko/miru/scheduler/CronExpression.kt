package app.hononeko.miru.scheduler

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.time.DayOfWeek
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Lightweight 5-field cron expression evaluator (`minute hour day-of-month month day-of-week`).
 *
 * Supports wildcards, step syntax (`* / n`), single values, ranges (`a-b`), stepped ranges (`a-b/n`),
 * and comma-separated lists.
 * Day-of-week accepts `0..7` where both `0` and `7` represent Sunday.
 * When both day-of-month and day-of-week are restricted (neither is `*`), standard Vixie cron
 * semantics apply: a date matches if either day-of-month or day-of-week matches.
 */
class CronExpression private constructor(
    val expression: String,
    private val minutes: Set<Int>,
    private val hours: Set<Int>,
    private val daysOfMonth: Set<Int>,
    private val months: Set<Int>,
    private val daysOfWeek: Set<Int>,
    private val domWildcard: Boolean,
    private val dowWildcard: Boolean,
) {
    /**
     * Returns the next [Instant] strictly after [fromInstant] (at minute granularity) in [zone].
     */
    fun nextRunAfter(
        fromInstant: Instant,
        zone: ZoneId = ZoneOffset.UTC,
    ): Instant {
        var candidate =
            fromInstant
                .atZone(zone)
                .truncatedTo(ChronoUnit.MINUTES)
                .plusMinutes(1)
        val maxYear = candidate.year + MAX_SEARCH_YEARS

        while (candidate.year <= maxYear) {
            if (candidate.monthValue !in months) {
                candidate = advanceToNextMonth(candidate)
                continue
            }
            if (!matchesDay(candidate)) {
                candidate = candidate.plusDays(1).withHour(0).withMinute(0)
                continue
            }
            if (candidate.hour !in hours) {
                candidate = advanceToNextHour(candidate)
                continue
            }
            if (candidate.minute !in minutes) {
                candidate = advanceToNextMinute(candidate)
                continue
            }
            return candidate.toInstant()
        }
        error("Unable to find next cron execution for '$expression' within $MAX_SEARCH_YEARS years")
    }

    /**
     * Returns true when [instant] lands on an exact minute boundary matched by this cron expression in [zone].
     */
    fun matches(
        instant: Instant,
        zone: ZoneId = ZoneOffset.UTC,
    ): Boolean {
        val zdt = instant.atZone(zone)
        return zdt.second == 0 &&
            zdt.nano == 0 &&
            zdt.monthValue in months &&
            matchesDay(zdt) &&
            zdt.hour in hours &&
            zdt.minute in minutes
    }

    private fun matchesDay(dateTime: ZonedDateTime): Boolean {
        val domMatch = dateTime.dayOfMonth in daysOfMonth
        val dowMatch = dateTime.dayOfWeek.toCronDow() in daysOfWeek
        return when {
            domWildcard && dowWildcard -> true
            domWildcard -> dowMatch
            dowWildcard -> domMatch
            else -> domMatch || dowMatch
        }
    }

    private fun advanceToNextMonth(current: ZonedDateTime): ZonedDateTime {
        val nextMonth = months.firstOrNull { it > current.monthValue }
        return if (nextMonth != null) {
            current
                .withDayOfMonth(1)
                .withMonth(nextMonth)
                .withHour(0)
                .withMinute(0)
        } else {
            current
                .plusYears(1)
                .withMonth(months.first())
                .withDayOfMonth(1)
                .withHour(0)
                .withMinute(0)
        }
    }

    private fun advanceToNextHour(current: ZonedDateTime): ZonedDateTime {
        val nextHour = hours.firstOrNull { it > current.hour }
        return if (nextHour != null) {
            current.withHour(nextHour).withMinute(0)
        } else {
            current.plusDays(1).withHour(0).withMinute(0)
        }
    }

    private fun advanceToNextMinute(current: ZonedDateTime): ZonedDateTime {
        val nextMinute = minutes.firstOrNull { it > current.minute }
        return if (nextMinute != null) {
            current.withMinute(nextMinute)
        } else {
            current.plusHours(1).withMinute(0)
        }
    }

    override fun equals(other: Any?): Boolean = other is CronExpression && expression == other.expression

    override fun hashCode(): Int = expression.hashCode()

    override fun toString(): String = expression

    companion object {
        private const val FIELD_COUNT = 5
        private const val MINUTE_MIN = 0
        private const val MINUTE_MAX = 59
        private const val HOUR_MIN = 0
        private const val HOUR_MAX = 23
        private const val DOM_MIN = 1
        private const val DOM_MAX = 31
        private const val MONTH_MIN = 1
        private const val MONTH_MAX = 12
        private const val DOW_MIN = 0
        private const val DOW_MAX = 7
        private const val SUNDAY_ALT = 7
        private const val LEAP_REFERENCE_YEAR = 2024
        private const val MAX_SEARCH_YEARS = 8
        const val MAX_EXPRESSION_LENGTH = 128

        fun parse(raw: String): Either<MiruError.ValidationError, CronExpression> =
            either {
                val trimmed = raw.trim()
                ensure(trimmed.isNotEmpty()) {
                    validationError("Cron expression cannot be blank")
                }
                ensure(trimmed.length <= MAX_EXPRESSION_LENGTH) {
                    validationError("Cron expression must be at most $MAX_EXPRESSION_LENGTH characters")
                }
                val parts = trimmed.split(Regex("\\s+"))
                ensure(parts.size == FIELD_COUNT) {
                    validationError("Cron expression must have exactly 5 fields (minute hour dom month dow)")
                }

                val minutes = parseField(parts[0], "minute", MINUTE_MIN, MINUTE_MAX).bind()
                val hours = parseField(parts[1], "hour", HOUR_MIN, HOUR_MAX).bind()
                val daysOfMonth = parseField(parts[2], "day-of-month", DOM_MIN, DOM_MAX).bind()
                val months = parseField(parts[3], "month", MONTH_MIN, MONTH_MAX).bind()
                val rawDaysOfWeek = parseField(parts[4], "day-of-week", DOW_MIN, DOW_MAX).bind()
                val daysOfWeek =
                    rawDaysOfWeek
                        .map { if (it == SUNDAY_ALT) 0 else it }
                        .toSortedSet()

                val domWildcard = parts[2] == "*"
                val dowWildcard = parts[4] == "*"

                if (dowWildcard) {
                    val hasValidDate =
                        months.any { month ->
                            val maxDayInMonth = YearMonth.of(LEAP_REFERENCE_YEAR, month).lengthOfMonth()
                            daysOfMonth.any { day -> day <= maxDayInMonth }
                        }
                    ensure(hasValidDate) {
                        validationError("Cron expression '$trimmed' does not match any valid calendar date")
                    }
                }

                CronExpression(
                    expression = parts.joinToString(" "),
                    minutes = minutes,
                    hours = hours,
                    daysOfMonth = daysOfMonth,
                    months = months,
                    daysOfWeek = daysOfWeek,
                    domWildcard = domWildcard,
                    dowWildcard = dowWildcard,
                )
            }

        private fun parseField(
            field: String,
            fieldName: String,
            min: Int,
            max: Int,
        ): Either<MiruError.ValidationError, Set<Int>> =
            either {
                ensure(field.isNotEmpty()) {
                    validationError("Empty $fieldName field in cron expression")
                }
                val values = sortedSetOf<Int>()
                val segments = field.split(',')
                for (segment in segments) {
                    ensure(segment.isNotEmpty()) {
                        validationError("Empty list item in $fieldName field '$field'")
                    }
                    parseSegment(segment, fieldName, min, max, values).bind()
                }
                ensure(values.isNotEmpty()) {
                    validationError("No valid values in $fieldName field '$field'")
                }
                values
            }

        private fun parseSegment(
            segment: String,
            fieldName: String,
            min: Int,
            max: Int,
            target: MutableSet<Int>,
        ): Either<MiruError.ValidationError, Unit> =
            either {
                val slashParts = segment.split('/')
                ensure(slashParts.size <= 2) {
                    validationError("Invalid step syntax '$segment' in $fieldName field")
                }
                val rangePart = slashParts[0]
                val step =
                    if (slashParts.size == 2) {
                        val parsedStep = slashParts[1].toIntOrNull()
                        ensure(parsedStep != null && parsedStep > 0) {
                            validationError("Invalid step '${slashParts[1]}' in $fieldName field; step must be >= 1")
                        }
                        parsedStep
                    } else {
                        1
                    }

                val (start, end) =
                    when {
                        rangePart == "*" -> min to max
                        '-' in rangePart -> {
                            val bounds = rangePart.split('-')
                            ensure(bounds.size == 2) {
                                validationError("Invalid range '$rangePart' in $fieldName field")
                            }
                            val s = parseBound(bounds[0], fieldName, min, max).bind()
                            val e = parseBound(bounds[1], fieldName, min, max).bind()
                            ensure(s <= e) {
                                validationError("Range start $s exceeds end $e in $fieldName field")
                            }
                            s to e
                        }
                        else -> {
                            val single = parseBound(rangePart, fieldName, min, max).bind()
                            if (slashParts.size == 2) single to max else single to single
                        }
                    }

                var current = start
                while (current <= end) {
                    target += current
                    current += step
                }
            }

        private fun parseBound(
            raw: String,
            fieldName: String,
            min: Int,
            max: Int,
        ): Either<MiruError.ValidationError, Int> =
            either {
                val value = raw.toIntOrNull()
                ensure(value != null && value in min..max) {
                    validationError("Value '$raw' out of bounds for $fieldName ($min..$max)")
                }
                value
            }

        private fun validationError(message: String): MiruError.ValidationError =
            MiruError.ValidationError(
                message = message,
                fieldErrors = mapOf("cronExpression" to message),
            )
    }
}

private fun DayOfWeek.toCronDow(): Int =
    when (this) {
        DayOfWeek.SUNDAY -> 0
        DayOfWeek.MONDAY -> 1
        DayOfWeek.TUESDAY -> 2
        DayOfWeek.WEDNESDAY -> 3
        DayOfWeek.THURSDAY -> 4
        DayOfWeek.FRIDAY -> 5
        DayOfWeek.SATURDAY -> 6
    }
