package app.hononeko.miru.config

import io.kotest.assertions.arrow.core.shouldBeRight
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

        test("fromClasspathResource parses application.conf defaults accurately") {
            val source = ConfigSource.fromClasspathResource("application.conf").shouldNotBeNull()

            source.stringOrNull("miru.server.host") shouldBe "0.0.0.0"
            source.stringOrNull("miru.server.port") shouldBe "8080"
            source.stringOrNull("miru.database.engine") shouldBe "sqlite"
            source.stringOrNull("miru.database.slowQueryMs") shouldBe "500"
            source.stringOrNull("miru.database.sqlite.path") shouldBe "./data/miru.db"
            source.stringOrNull("miru.database.sqlite.readPoolSize") shouldBe "4"
            source.stringOrNull("miru.database.postgres.statementTimeoutMs") shouldBe "30000"
            source.stringOrNull("miru.mediaServers.plexTvBaseUrl") shouldBe "https://plex.tv"
            source.stringOrNull("miru.statsCache.staleWhileRevalidateSeconds") shouldBe "30"
            source.stringOrNull("miru.analytics.maxConcurrentReads") shouldBe "4"
            source.stringOrNull("miru.auth.oidc.scopes") shouldBe "openid,profile,email,groups"
            source.stringOrNull("miru.guardrails.transcode4k.mode") shouldBe "disabled"

            val loaded =
                AppConfigLoader
                    .load(
                        env = mapOf("AUTH_SESSION_SECRET" to "0123456789abcdef0123456789abcdef"),
                        hocon = source,
                    ).shouldBeRight()
            loaded.server.port shouldBe 8080
            loaded.database.slowQueryMs shouldBe 500L
            loaded.statsCache.staleWhileRevalidateSeconds shouldBe 30
            loaded.analytics.maxConcurrentReads shouldBe 4
        }

        test("fromClasspathResource returns null for missing resource") {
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
