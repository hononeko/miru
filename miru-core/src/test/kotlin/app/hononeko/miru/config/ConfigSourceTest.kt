package app.hononeko.miru.config

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class ConfigSourceTest :
    FunSpec({
        test("Empty and fromMap return expected values") {
            ConfigSource.Empty.stringOrNull("miru.server.port").shouldBeNull()

            val fromMap = ConfigSource.fromMap(mapOf("a.b" to "123"))
            fromMap.stringOrNull("a.b") shouldBe "123"
            fromMap.stringOrNull("missing").shouldBeNull()
        }

        test("fromClasspathResource parses classpath HOCON resources and returns null when missing") {
            val source = ConfigSource.fromClasspathResource("sample-config.conf").shouldNotBeNull()
            source.stringOrNull("miru.server.host") shouldBe "127.0.0.1"
            source.stringOrNull("miru.server.port") shouldBe "9090"

            ConfigSource.fromClasspathResource("does-not-exist.conf").shouldBeNull()
        }

        test("fromHoconString handles comments, colons, inline blocks, escapes, and URLs with slashes") {
            val hocon =
                """
                # full-line hash comment
                // full-line slash comment
                miru {
                  url = "https://example.com:8443/path#anchor" // inline comment
                  colonKey: "escaped \"quote\" \\slash\n\t\r\x" # hash inline
                  inline { a = 1 }
                  assignedBlock = {
                    b = true,
                  }
                }
                """.trimIndent()
            val source = ConfigSource.fromHoconString(hocon)

            source.stringOrNull("miru.url") shouldBe "https://example.com:8443/path#anchor"
            source.stringOrNull("miru.colonKey") shouldBe
                """escaped "quote" \slash""" + '\n' + '\t' + '\r' + """\x"""
            source.stringOrNull("miru.inline.a") shouldBe "1"
            source.stringOrNull("miru.assignedBlock.b") shouldBe "true"
        }
    })
