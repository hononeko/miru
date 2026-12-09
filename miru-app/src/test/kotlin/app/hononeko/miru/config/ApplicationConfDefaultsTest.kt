package app.hononeko.miru.config

import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class ApplicationConfDefaultsTest :
    FunSpec({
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
    })
