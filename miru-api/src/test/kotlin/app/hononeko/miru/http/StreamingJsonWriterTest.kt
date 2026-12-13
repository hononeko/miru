package app.hononeko.miru.http

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

private fun renderJson(block: StreamingJsonWriter.() -> Unit): String {
    val out = ByteArrayOutputStream()
    StreamingJsonWriter.writeTo(out, block)
    return out.toString(StandardCharsets.UTF_8)
}

class StreamingJsonWriterTest :
    FunSpec({
        test("writes objects, arrays, primitives, and nulls as valid RFC 8259 JSON") {
            val json =
                renderJson {
                    obj {
                        field("str", "hello")
                        field("nullStr", null as String?)
                        field("int", 42)
                        field("nullInt", null as Int?)
                        field("long", 9_000_000_000L)
                        field("nullLong", null as Long?)
                        field("double", 1.25)
                        field("nanDouble", Double.NaN)
                        field("infDouble", Double.POSITIVE_INFINITY)
                        field("nullDouble", null as Double?)
                        field("boolTrue", true)
                        field("boolFalse", false)
                        field("nullBool", null as Boolean?)
                        fieldNull("explicitNull")
                        field("arr") {
                            arr {
                                value("a")
                                value(null as String?)
                                value(1)
                                value(null as Int?)
                                value(2L)
                                value(null as Long?)
                                value(3.5)
                                value(Double.NEGATIVE_INFINITY)
                                value(true)
                                value(false)
                                value(null as Boolean?)
                                valueNull()
                                obj { field("nested", "ok") }
                            }
                        }
                        field("emptyObj") { obj { } }
                        field("emptyArr") { arr { } }
                    }
                }

            val parsed = Json.parseToJsonElement(json).jsonObject
            parsed["str"] shouldBe JsonPrimitive("hello")
            parsed["nullStr"] shouldBe JsonNull
            parsed["int"] shouldBe JsonPrimitive(42)
            parsed["nullInt"] shouldBe JsonNull
            parsed["long"] shouldBe JsonPrimitive(9_000_000_000L)
            parsed["nullLong"] shouldBe JsonNull
            parsed["double"] shouldBe JsonPrimitive(1.25)
            parsed["nanDouble"] shouldBe JsonNull
            parsed["infDouble"] shouldBe JsonNull
            parsed["nullDouble"] shouldBe JsonNull
            parsed["boolTrue"] shouldBe JsonPrimitive(true)
            parsed["boolFalse"] shouldBe JsonPrimitive(false)
            parsed["nullBool"] shouldBe JsonNull
            parsed["explicitNull"] shouldBe JsonNull
            parsed["emptyObj"]?.jsonObject?.isEmpty() shouldBe true
            parsed["emptyArr"] shouldBe JsonArray(emptyList())

            val arr = parsed["arr"]!!.jsonArray
            arr.size shouldBe 13
            arr[0] shouldBe JsonPrimitive("a")
            arr[1] shouldBe JsonNull
            arr[2] shouldBe JsonPrimitive(1)
            arr[3] shouldBe JsonNull
            arr[4] shouldBe JsonPrimitive(2L)
            arr[5] shouldBe JsonNull
            arr[6] shouldBe JsonPrimitive(3.5)
            arr[7] shouldBe JsonNull
            arr[8] shouldBe JsonPrimitive(true)
            arr[9] shouldBe JsonPrimitive(false)
            arr[10] shouldBe JsonNull
            arr[11] shouldBe JsonNull
            arr[12].jsonObject["nested"] shouldBe JsonPrimitive("ok")
        }

        test("escapes quotes, backslashes, whitespace controls, low control chars, and preserves Unicode") {
            val raw =
                buildString {
                    append("quote\"slash\\bs")
                    append('\b')
                    append("ff")
                    append('\u000C')
                    append("nl")
                    append('\n')
                    append("cr")
                    append('\r')
                    append("tab")
                    append('\t')
                    append("ctrl")
                    append('\u0000')
                    append('\u0007')
                    append('\u001f')
                    append("-Amélie-見る")
                }
            val json =
                renderJson {
                    obj {
                        field("text", raw)
                    }
                }

            json shouldBe
                """{"text":"quote\"slash\\bs\bff\fnl\ncr\rtab\tctrl\u0000\u0007\u001f-Amélie-見る"}"""
            Json.parseToJsonElement(json).jsonObject["text"]!!.jsonPrimitive.content shouldBe raw
        }

        test("grows nesting stack cleanly beyond initial depth") {
            fun StreamingJsonWriter.nest(remaining: Int) {
                if (remaining == 0) {
                    value("leaf")
                } else {
                    arr { nest(remaining - 1) }
                }
            }

            val json = renderJson { nest(24) }
            var current = Json.parseToJsonElement(json)
            repeat(24) {
                current = current.jsonArray.single()
            }
            current shouldBe JsonPrimitive("leaf")
        }
    })
