package app.hononeko.miru.domain

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant

class IsoTimestampParserTest :
    FunSpec({
        test("parses UTC instants, explicit offsets, and fractional seconds") {
            val expected = Instant.parse("2025-03-15T12:30:45Z")
            IsoTimestampParser.parseInstant("2025-03-15T12:30:45Z") shouldBe expected
            IsoTimestampParser.parseInstant("  2025-03-15T14:30:45+02:00  ") shouldBe expected
            IsoTimestampParser.parseInstant("2025-03-15T07:30:45-05:00") shouldBe expected
            IsoTimestampParser.parseEpochSeconds("2025-03-15T12:30:45.987Z") shouldBe expected.epochSecond
            IsoTimestampParser.parseEpochMillis("2025-03-15T12:30:45.250Z") shouldBe expected.toEpochMilli() + 250L
            IsoTimestampParser.parsePositiveEpochMillis("2025-03-15T12:30:45Z") shouldBe expected.toEpochMilli()
        }

        test("respects allowUtcLocalDateTime toggle for offset-less timestamps") {
            val expected = Instant.parse("2025-03-15T12:30:45Z")
            IsoTimestampParser.parseInstant("2025-03-15T12:30:45").shouldBeNull()
            IsoTimestampParser.parseEpochSeconds("2025-03-15T12:30:45").shouldBeNull()
            IsoTimestampParser.parseEpochMillis("2025-03-15T12:30:45").shouldBeNull()

            IsoTimestampParser.parseInstant("2025-03-15T12:30:45", allowUtcLocalDateTime = true) shouldBe expected
            IsoTimestampParser.parseEpochSeconds("2025-03-15T12:30:45", allowUtcLocalDateTime = true) shouldBe
                expected.epochSecond
            IsoTimestampParser.parseEpochMillis("2025-03-15T12:30:45.500", allowUtcLocalDateTime = true) shouldBe
                expected.toEpochMilli() + 500L
        }

        test("parsePositiveEpochMillis filters zero and pre-epoch timestamps") {
            IsoTimestampParser.parseEpochMillis("1970-01-01T00:00:00Z") shouldBe 0L
            IsoTimestampParser.parsePositiveEpochMillis("1970-01-01T00:00:00Z").shouldBeNull()
            IsoTimestampParser.parsePositiveEpochMillis("1969-12-31T23:59:59Z").shouldBeNull()
        }

        test("returns null for null, blank, and malformed values") {
            listOf(null, "", "   ", "not-a-timestamp", "2025-13-40T99:99:99Z").forEach { raw ->
                IsoTimestampParser.parseInstant(raw).shouldBeNull()
                IsoTimestampParser.parseInstant(raw, allowUtcLocalDateTime = true).shouldBeNull()
                IsoTimestampParser.parseEpochSeconds(raw).shouldBeNull()
                IsoTimestampParser.parseEpochMillis(raw).shouldBeNull()
                IsoTimestampParser.parsePositiveEpochMillis(raw).shouldBeNull()
            }
        }
    })
