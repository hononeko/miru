package app.hononeko.miru.scheduler

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class CronExpressionTest :
    FunSpec({
        test("parses hourly, stepped, range, and list expressions") {
            val hourly = CronExpression.parse("0 * * * *").shouldBeRight()
            hourly.nextRunAfter(Instant.parse("2026-04-15T10:00:00Z")) shouldBe Instant.parse("2026-04-15T11:00:00Z")
            hourly.nextRunAfter(Instant.parse("2026-04-15T10:00:30Z")) shouldBe Instant.parse("2026-04-15T11:00:00Z")
            hourly.nextRunAfter(Instant.parse("2026-04-15T10:45:00Z")) shouldBe Instant.parse("2026-04-15T11:00:00Z")

            val everySixHours = CronExpression.parse("0 */6 * * *").shouldBeRight()
            everySixHours.nextRunAfter(Instant.parse("2026-04-15T00:00:00Z")) shouldBe Instant.parse("2026-04-15T06:00:00Z")
            everySixHours.nextRunAfter(Instant.parse("2026-04-15T18:01:00Z")) shouldBe Instant.parse("2026-04-16T00:00:00Z")

            val steppedRange = CronExpression.parse("10-30/10 9,17 * * *").shouldBeRight()
            steppedRange.nextRunAfter(Instant.parse("2026-04-15T09:10:00Z")) shouldBe Instant.parse("2026-04-15T09:20:00Z")
            steppedRange.nextRunAfter(Instant.parse("2026-04-15T09:30:00Z")) shouldBe Instant.parse("2026-04-15T17:10:00Z")

            val startWithStep = CronExpression.parse("15/20 * * * *").shouldBeRight()
            startWithStep.nextRunAfter(Instant.parse("2026-04-15T09:14:00Z")) shouldBe Instant.parse("2026-04-15T09:15:00Z")
            startWithStep.nextRunAfter(Instant.parse("2026-04-15T09:15:00Z")) shouldBe Instant.parse("2026-04-15T09:35:00Z")
            startWithStep.nextRunAfter(Instant.parse("2026-04-15T09:35:00Z")) shouldBe Instant.parse("2026-04-15T09:55:00Z")
            startWithStep.nextRunAfter(Instant.parse("2026-04-15T09:55:00Z")) shouldBe Instant.parse("2026-04-15T10:15:00Z")
        }

        test("handles month-end, 30/31-day months, and leap years (Feb 29)") {
            val thirtyFirst = CronExpression.parse("0 4 31 * *").shouldBeRight()
            thirtyFirst.nextRunAfter(Instant.parse("2026-01-31T04:00:00Z")) shouldBe Instant.parse("2026-03-31T04:00:00Z")
            thirtyFirst.nextRunAfter(Instant.parse("2026-03-31T04:00:00Z")) shouldBe Instant.parse("2026-05-31T04:00:00Z")
            thirtyFirst.nextRunAfter(Instant.parse("2026-12-31T04:00:00Z")) shouldBe Instant.parse("2027-01-31T04:00:00Z")

            val leapDay = CronExpression.parse("30 2 29 2 *").shouldBeRight()
            leapDay.nextRunAfter(Instant.parse("2026-01-01T00:00:00Z")) shouldBe Instant.parse("2028-02-29T02:30:00Z")
            leapDay.nextRunAfter(Instant.parse("2028-02-29T02:30:00Z")) shouldBe Instant.parse("2032-02-29T02:30:00Z")
        }

        test("handles day-of-week 0 and 7 as Sunday and Vixie OR semantics when both dom and dow are restricted") {
            val sundayZero = CronExpression.parse("0 0 * * 0").shouldBeRight()
            val sundaySeven = CronExpression.parse("0 0 * * 7").shouldBeRight()
            // 2026-04-15 is Wednesday; next Sunday is 2026-04-19
            sundayZero.nextRunAfter(Instant.parse("2026-04-15T12:00:00Z")) shouldBe Instant.parse("2026-04-19T00:00:00Z")
            sundaySeven.nextRunAfter(Instant.parse("2026-04-15T12:00:00Z")) shouldBe Instant.parse("2026-04-19T00:00:00Z")

            // 15th of month OR Monday
            val domOrDow = CronExpression.parse("0 8 15 * 1").shouldBeRight()
            // 2026-04-15 09:00 (Wed) -> next Monday is 2026-04-20
            domOrDow.nextRunAfter(Instant.parse("2026-04-15T09:00:00Z")) shouldBe Instant.parse("2026-04-20T08:00:00Z")
            // 2026-04-14 09:00 (Tue) -> 15th is tomorrow
            domOrDow.nextRunAfter(Instant.parse("2026-04-14T09:00:00Z")) shouldBe Instant.parse("2026-04-15T08:00:00Z")
        }

        test("respects custom ZoneId and normalizes whitespace") {
            val expr = CronExpression.parse("  0   9   *   *   *  ").shouldBeRight()
            expr.expression shouldBe "0 9 * * *"
            expr.toString() shouldBe "0 9 * * *"
            expr.nextRunAfter(
                Instant.parse("2026-04-15T07:00:00Z"),
                ZoneId.of("UTC+2"),
            ) shouldBe Instant.parse("2026-04-16T07:00:00Z")
            expr.nextRunAfter(
                Instant.parse("2026-04-15T06:59:00Z"),
                ZoneOffset.ofHours(2),
            ) shouldBe Instant.parse("2026-04-15T07:00:00Z")
        }

        test("matches verifies exact minute boundaries against parsed cron fields") {
            val yearly = CronExpression.parse("0 12 30 11 *").shouldBeRight()
            yearly.matches(Instant.parse("2027-11-30T12:00:00Z")) shouldBe true
            yearly.matches(Instant.parse("2027-11-30T12:00:30Z")) shouldBe false
            yearly.matches(Instant.parse("2026-12-04T03:00:00Z")) shouldBe false
            yearly.matches(Instant.parse("2027-11-30T12:01:00Z")) shouldBe false
        }

        test("rejects invalid cron expressions") {
            val invalid =
                listOf(
                    "",
                    "   ",
                    "* * * *",
                    "* * * * * *",
                    "60 * * * *",
                    "-1 * * * *",
                    "0 24 * * *",
                    "0 0 0 * *",
                    "0 0 32 * *",
                    "0 0 * 0 *",
                    "0 0 * 13 *",
                    "0 0 * * 8",
                    "*/0 * * * *",
                    "*/-2 * * * *",
                    "10-5 * * * *",
                    "1,,2 * * * *",
                    "abc * * * *",
                    "1/2/3 * * * *",
                    "1-2-3 * * * *",
                    "0 0 31 2 *",
                    "0 0 31 4,6,9,11 *",
                )
            for (expr in invalid) {
                CronExpression.parse(expr).shouldBeLeft()
            }
        }
    })
