package app.hononeko.miru.http

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.http.parametersOf

class HttpQueryParamsTest :
    FunSpec({
        test("parses booleans with optional, default, and validation error handling") {
            parseBooleanValue("flag", " TRUE ").shouldBeRight(true)
            parseBooleanValue("flag", "False").shouldBeRight(false)
            parseBooleanValue("flag", "yes", message = "Bad flag", fieldError = "invalid").shouldBeLeft().let { err ->
                err.message shouldBe "Bad flag"
                err.fieldErrors shouldBe mapOf("flag" to "invalid")
            }

            val params = parametersOf("a" to listOf("true"), "b" to listOf("  "), "c" to listOf("nope"))
            parseOptionalBooleanParam(params, "a").shouldBeRight(true)
            parseOptionalBooleanParam(params, "b").shouldBeRight(null)
            parseOptionalBooleanParam(params, "missing").shouldBeRight(null)
            parseOptionalBooleanParam(params, "c").shouldBeLeft().fieldErrors shouldBe mapOf("c" to "must be 'true' or 'false'")

            parseBooleanQueryParam(params, "missing", defaultValue = true).shouldBeRight(true)
            parseBooleanQueryParam(params, "b", defaultValue = false).shouldBeRight(false)
            parseBooleanQueryParam(params, "a", defaultValue = false).shouldBeRight(true)
            parseBooleanQueryParam(params, "c", defaultValue = true).shouldBeLeft()
        }

        test("parses int, optional long, and positive long params") {
            val params =
                parametersOf(
                    "limit" to listOf("25"),
                    "blank" to listOf(""),
                    "bad" to listOf("abc"),
                    "big" to listOf("9876543210"),
                )
            parseIntQueryParam(params, "limit", defaultValue = 10).shouldBeRight(25)
            parseIntQueryParam(params, "blank", defaultValue = 10).shouldBeRight(10)
            parseIntQueryParam(params, "missing", defaultValue = 10).shouldBeRight(10)
            parseIntQueryParam(params, "bad", defaultValue = 10).shouldBeLeft().fieldErrors shouldBe
                mapOf("bad" to "must be a valid integer")

            parseOptionalLongParam(params, "big").shouldBeRight(9_876_543_210L)
            parseOptionalLongParam(params, "blank").shouldBeRight(null)
            parseOptionalLongParam(params, "bad").shouldBeLeft().fieldErrors shouldBe
                mapOf("bad" to "must be a valid 64-bit integer")

            parsePositiveLongParam(" 123 ", "pinId").shouldBeRight(123L)
            parsePositiveLongParam("0", "pinId").shouldBeLeft().fieldErrors shouldBe mapOf("pinId" to "must be a positive integer")
            parsePositiveLongParam("-5", "pinId").shouldBeLeft()
            parsePositiveLongParam(null, "pinId").shouldBeLeft()
        }
    })
