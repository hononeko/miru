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

        test("fromHoconString handles comments, colons, inline blocks, escapes, and quoted URLs with slashes") {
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

        test("fromHoconString preserves unquoted URL schemes while still stripping // and # comments") {
            val hocon =
                """
                // leading comment
                miru {
                  plexTvBaseUrl = https://plex.tv
                  plainHttp = http://plex.local:32400/library // trailing comment after unquoted URL
                  pgUrl = jdbc:postgresql://postgres.db.svc:5432/miru?sslmode=require # hash comment
                  colonAssigned: https://sso.example.com/application/o/miru // trailing comment
                  fileUri = file:///data/miru.db
                  wsUri = wss://media.example.com:8443/socket
                  emptyAfterColon: // comment after colon separator
                  nonUrl = value // stripped comment
                }
                """.trimIndent()
            val source = ConfigSource.fromHoconString(hocon)

            source.stringOrNull("miru.plexTvBaseUrl") shouldBe "https://plex.tv"
            source.stringOrNull("miru.plainHttp") shouldBe "http://plex.local:32400/library"
            source.stringOrNull("miru.pgUrl") shouldBe "jdbc:postgresql://postgres.db.svc:5432/miru?sslmode=require"
            source.stringOrNull("miru.colonAssigned") shouldBe "https://sso.example.com/application/o/miru"
            source.stringOrNull("miru.fileUri") shouldBe "file:///data/miru.db"
            source.stringOrNull("miru.wsUri") shouldBe "wss://media.example.com:8443/socket"
            source.stringOrNull("miru.emptyAfterColon") shouldBe ""
            source.stringOrNull("miru.nonUrl") shouldBe "value"
        }
    })
