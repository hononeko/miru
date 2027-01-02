package app.hononeko.miru.config

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.persistence.model.GuardrailMode
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.withClue
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.nio.file.Path

class AppConfigLoaderTest :
    FunSpec({
        val validSecret = TestCredentials.sessionSecret()

        fun baseSqliteEnv(overrides: Map<String, String> = emptyMap()): Map<String, String> =
            mapOf(
                "AUTH_SESSION_SECRET" to validSecret,
            ) + overrides

        test("accepts every bounded setting at its limits and rejects the value one past each limit") {
            val postgres =
                mapOf(
                    "DB_ENGINE" to "postgres",
                    "DATABASE_URL" to "jdbc:postgresql://db.local:5432/miru",
                    "DATABASE_USER" to "miru",
                    "DATABASE_PASSWORD" to TestCredentials.password(),
                )
            val message = "m".repeat(GuardrailsConfig.MAX_MESSAGE_LENGTH)

            /** A setting, the values at its limits, the values one past them, and the other settings it needs. */
            data class Bound(
                val key: String,
                val accepted: List<String>,
                val rejected: List<String>,
                val with: Map<String, String> = emptyMap(),
            )
            val bounds =
                listOf(
                    Bound("MIRU_PORT", listOf("1", "65535"), listOf("0", "65536", "-1", "2147483648", "80.0")),
                    Bound(
                        "MIRU_MAX_HEADER_SIZE_BYTES",
                        listOf("${ServerConfig.MIN_MAX_HEADER_SIZE_BYTES}", "${ServerConfig.MAX_MAX_HEADER_SIZE_BYTES}"),
                        listOf(
                            "${ServerConfig.MIN_MAX_HEADER_SIZE_BYTES - 1}",
                            "0",
                            "-1",
                            "${ServerConfig.MAX_MAX_HEADER_SIZE_BYTES + 1}",
                            "large",
                        ),
                    ),
                    Bound("METRICS_PORT", listOf("1", "65535"), listOf("0", "65536")),
                    Bound("SQLITE_READ_POOL_SIZE", listOf("1"), listOf("0", "-1")),
                    Bound("DATABASE_MAX_POOL_SIZE", listOf("1"), listOf("0", "-1"), with = postgres),
                    Bound("DATABASE_READ_MAX_POOL_SIZE", listOf("1"), listOf("0", "-1"), with = postgres),
                    Bound(
                        "DATABASE_STATEMENT_TIMEOUT_MS",
                        listOf("0", "${DatabaseConfig.Postgres.MAX_STATEMENT_TIMEOUT_MS}"),
                        listOf("-1", "${DatabaseConfig.Postgres.MAX_STATEMENT_TIMEOUT_MS + 1}", "fast"),
                        with = postgres,
                    ),
                    Bound(
                        "DATABASE_READ_STATEMENT_TIMEOUT_MS",
                        listOf("0", "${DatabaseConfig.Postgres.MAX_STATEMENT_TIMEOUT_MS}"),
                        listOf("-1", "${DatabaseConfig.Postgres.MAX_STATEMENT_TIMEOUT_MS + 1}", "slow"),
                        with = postgres,
                    ),
                    Bound(
                        "ANALYTICS_MAX_CONCURRENT_READS",
                        listOf(
                            "${AnalyticsConfig.MIN_MAX_CONCURRENT_READS}",
                            "${AnalyticsConfig.MAX_MAX_CONCURRENT_READS}",
                        ),
                        listOf("0", "-1", "${AnalyticsConfig.MAX_MAX_CONCURRENT_READS + 1}", "many"),
                    ),
                    Bound(
                        "ANALYTICS_READ_ACQUIRE_TIMEOUT_MS",
                        listOf(
                            "${AnalyticsConfig.MIN_READ_ACQUIRE_TIMEOUT_MS}",
                            "${AnalyticsConfig.MAX_READ_ACQUIRE_TIMEOUT_MS}",
                        ),
                        listOf("-1", "${AnalyticsConfig.MAX_READ_ACQUIRE_TIMEOUT_MS + 1}", "soon"),
                    ),
                    Bound("MEDIA_SERVERS_POLL_INTERVAL_SECONDS", listOf("5", "${Int.MAX_VALUE}"), listOf("4", "0", "2147483648")),
                    Bound(
                        "MEDIA_SERVERS_REQUEST_TIMEOUT_SECONDS",
                        listOf(
                            "${MediaServersConfig.MIN_REQUEST_TIMEOUT_SECONDS}",
                            "${MediaServersConfig.MAX_REQUEST_TIMEOUT_SECONDS}",
                        ),
                        listOf(
                            "${MediaServersConfig.MIN_REQUEST_TIMEOUT_SECONDS - 1}",
                            "0",
                            "${MediaServersConfig.MAX_REQUEST_TIMEOUT_SECONDS + 1}",
                            "slow",
                        ),
                    ),
                    Bound(
                        "MIRU_MAX_MEDIA_SERVERS",
                        listOf("${MediaServersConfig.MIN_MAX_SERVERS}", "${MediaServersConfig.MAX_MAX_SERVERS}"),
                        listOf("0", "-1", "${MediaServersConfig.MAX_MAX_SERVERS + 1}", "ten"),
                    ),
                    Bound(
                        "STATS_CACHE_MAX_MB",
                        listOf("0", "${StatsCacheConfig.MAX_MEGABYTES}"),
                        listOf("-1", "${StatsCacheConfig.MAX_MEGABYTES + 1}"),
                    ),
                    Bound(
                        "STATS_CACHE_TTL_SECONDS",
                        listOf("1", "${StatsCacheConfig.MAX_TTL_SECONDS}"),
                        listOf("0", "${StatsCacheConfig.MAX_TTL_SECONDS + 1}"),
                    ),
                    Bound("MIN_PLAY_DURATION_SECONDS", listOf("0"), listOf("-1")),
                    Bound("RESUME_MERGE_WINDOW_SECONDS", listOf("0"), listOf("-1")),
                    Bound("CONTINUATION_MERGE_WINDOW_SECONDS", listOf("0"), listOf("-1")),
                    Bound("WATCHED_THRESHOLD_PERCENT", listOf("1", "100"), listOf("0", "101")),
                    Bound("AUTH_SESSION_SECRET", listOf("s".repeat(32)), listOf("s".repeat(31), "")),
                    Bound("MIRU_ENCRYPTION_KEY", listOf("k".repeat(32)), listOf("k".repeat(31))),
                    Bound("AUTH_RATE_LIMIT_WINDOW_SECONDS", listOf("1", "3600"), listOf("0", "3601")),
                    Bound("AUTH_RATE_LIMIT_LOGIN_MAX_ATTEMPTS", listOf("1", "10000"), listOf("0", "10001")),
                    Bound("AUTH_RATE_LIMIT_ACCOUNT_MAX_FAILURES", listOf("1", "10000"), listOf("0", "10001")),
                    Bound("AUTH_RATE_LIMIT_SETUP_MAX_ATTEMPTS", listOf("1", "10000"), listOf("0", "10001")),
                    Bound(
                        "GUARDRAIL_PAUSED_TIMEOUT_MINUTES",
                        listOf("${GuardrailsConfig.MIN_PAUSED_TIMEOUT_MINUTES}", "${GuardrailsConfig.MAX_PAUSED_TIMEOUT_MINUTES}"),
                        listOf("${GuardrailsConfig.MIN_PAUSED_TIMEOUT_MINUTES - 1}", "${GuardrailsConfig.MAX_PAUSED_TIMEOUT_MINUTES + 1}"),
                    ),
                    Bound(
                        "GUARDRAIL_CONCURRENT_STREAMS_MAX",
                        listOf("${GuardrailsConfig.MIN_CONCURRENT_STREAMS_MAX}", "${GuardrailsConfig.MAX_CONCURRENT_STREAMS_MAX}"),
                        listOf("${GuardrailsConfig.MIN_CONCURRENT_STREAMS_MAX - 1}", "${GuardrailsConfig.MAX_CONCURRENT_STREAMS_MAX + 1}"),
                    ),
                    Bound("GUARDRAIL_4K_TRANSCODE_MESSAGE", listOf(message), listOf(message + "m")),
                    Bound("GUARDRAIL_PAUSED_TIMEOUT_MESSAGE", listOf(message), listOf(message + "m")),
                    Bound("GUARDRAIL_CONCURRENT_STREAMS_MESSAGE", listOf(message), listOf(message + "m")),
                    Bound(
                        "TAUTULLI_MAX_IMPORT_BYTES",
                        listOf("${TautulliImportConfig.MIN_MAX_UPLOAD_BYTES}", "${TautulliImportConfig.MAX_MAX_UPLOAD_BYTES}"),
                        listOf(
                            "${TautulliImportConfig.MIN_MAX_UPLOAD_BYTES - 1}",
                            "${TautulliImportConfig.MAX_MAX_UPLOAD_BYTES + 1}",
                            "not-a-number",
                        ),
                    ),
                    Bound(
                        "LEADER_ELECTION_RETRY_INTERVAL_SECONDS",
                        listOf(
                            "${LeaderElectionConfig.MIN_RETRY_INTERVAL_SECONDS}",
                            "${LeaderElectionConfig.MAX_RETRY_INTERVAL_SECONDS}",
                        ),
                        listOf(
                            "${LeaderElectionConfig.MIN_RETRY_INTERVAL_SECONDS - 1}",
                            "${LeaderElectionConfig.MAX_RETRY_INTERVAL_SECONDS + 1}",
                            "fast",
                        ),
                    ),
                    Bound(
                        "LEADER_ELECTION_HEALTH_CHECK_INTERVAL_SECONDS",
                        listOf(
                            "${LeaderElectionConfig.MIN_HEALTH_CHECK_INTERVAL_SECONDS}",
                            "${LeaderElectionConfig.MAX_HEALTH_CHECK_INTERVAL_SECONDS}",
                        ),
                        listOf(
                            "${LeaderElectionConfig.MIN_HEALTH_CHECK_INTERVAL_SECONDS - 1}",
                            "${LeaderElectionConfig.MAX_HEALTH_CHECK_INTERVAL_SECONDS + 1}",
                            "slow",
                        ),
                    ),
                )

            for (bound in bounds) {
                for (value in bound.accepted) {
                    withClue("${bound.key}=${value.take(40)} (${value.length} characters)") {
                        AppConfigLoader.load(env = baseSqliteEnv(bound.with + (bound.key to value))).shouldBeRight()
                    }
                }
                for (value in bound.rejected) {
                    withClue("${bound.key}=${value.take(40)} (${value.length} characters)") {
                        AppConfigLoader
                            .load(env = baseSqliteEnv(bound.with + (bound.key to value)))
                            .shouldBeLeft()
                            .fieldErrors
                            .keys shouldBe setOf(bound.key)
                    }
                }
            }
        }

        test("loads valid sqlite configuration with defaults") {
            val config = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()

            config.server.host shouldBe "0.0.0.0"
            config.server.port shouldBe 8080
            config.database shouldBe DatabaseConfig.Sqlite("./data/miru.db")
            config.mediaServers.plexTvBaseUrl shouldBe "https://plex.tv"
            config.mediaServers.pollIntervalSeconds shouldBe 20
            config.mediaServers.websocketEnabled shouldBe true
            config.mediaServers.maxServers shouldBe 10
            config.mediaServers.servers shouldBe emptyList()
            config.session.minPlayDurationSeconds shouldBe 120
            config.session.resumeMergeWindowSeconds shouldBe 120
            config.session.continuationMergeWindowSeconds shouldBe 1_800
            config.session.watchedThresholdPercent shouldBe 85
            config.auth.mode shouldBe AuthMode.LOCAL
        }

        test("loads valid postgres configuration and redacts sensitive fields in toString") {
            val dbPassword = TestCredentials.password()
            val plexToken = TestCredentials.plexToken()
            val adminPassword = TestCredentials.password()
            val env =
                baseSqliteEnv(
                    mapOf(
                        "DB_ENGINE" to "postgres",
                        "DATABASE_URL" to "jdbc:postgresql://10.10.1.218:5432/miru",
                        "DATABASE_USER" to "miru_app",
                        "DATABASE_PASSWORD" to dbPassword,
                        "DATABASE_MAX_POOL_SIZE" to "15",
                        "MEDIA_SERVER_HOME_TYPE" to "plex",
                        "MEDIA_SERVER_HOME_URL" to "http://plex.local:32400/",
                        "MEDIA_SERVER_HOME_TOKEN" to plexToken,
                        "MIRU_ADMIN_USERNAME" to "admin",
                        "MIRU_ADMIN_PASSWORD" to adminPassword,
                        "MIRU_CORS_ALLOWED_ORIGINS" to "http://localhost:5173, https://miru.hononeko.app",
                    ),
                )

            val config = AppConfigLoader.load(env = env).shouldBeRight()
            val pg = config.database.shouldBeInstanceOf<DatabaseConfig.Postgres>()
            pg.url shouldBe "jdbc:postgresql://10.10.1.218:5432/miru"
            pg.maxPoolSize shouldBe 15
            config.server.corsAllowedOrigins shouldBe listOf("http://localhost:5173", "https://miru.hononeko.app")
            config.mediaServers.servers.single().baseUrl shouldBe "http://plex.local:32400"

            val rendered = config.toString()
            rendered shouldNotContain plexToken
            rendered shouldNotContain dbPassword
            rendered shouldNotContain validSecret
            rendered shouldNotContain adminPassword
        }

        test("falls back to HOCON values when environment variables are absent") {
            val hocon =
                ConfigSource.of(
                    "miru.server.port" to "9090",
                    "miru.mediaServers.pollIntervalSeconds" to "35",
                    "miru.mediaServers.websocketEnabled" to "false",
                    "miru.mediaServers.maxServers" to "12",
                    "miru.auth.mode" to "none",
                    "miru.auth.rateLimit.loginMaxAttempts" to "31",
                    "miru.auth.rateLimit.accountMaxFailures" to "6",
                    "miru.auth.rateLimit.setupMaxAttempts" to "5",
                )

            val config = AppConfigLoader.load(env = emptyMap(), hocon = hocon).shouldBeRight()
            config.server.port shouldBe 9090
            config.mediaServers.pollIntervalSeconds shouldBe 35
            config.mediaServers.websocketEnabled shouldBe false
            config.mediaServers.maxServers shouldBe 12
            config.auth.mode shouldBe AuthMode.NONE
            config.auth.rateLimit.loginMaxPerIp shouldBe 31
            config.auth.rateLimit.loginMaxFailuresPerAccount shouldBe 6
            config.auth.rateLimit.setupMaxPerIp shouldBe 5
        }

        test("accumulates multiple startup validation errors in one ValidationError") {
            val env =
                mapOf(
                    "MIRU_PORT" to "99999",
                    "DB_ENGINE" to "postgres",
                    "DATABASE_URL" to "mysql://wrong",
                    "DATABASE_MAX_POOL_SIZE" to "0",
                    "MEDIA_SERVERS_POLL_INTERVAL_SECONDS" to "2",
                    "MEDIA_SERVERS_WEBSOCKET_ENABLED" to "maybe",
                    "MIRU_MAX_MEDIA_SERVERS" to "99",
                    "MIN_PLAY_DURATION_SECONDS" to "-1",
                    "RESUME_MERGE_WINDOW_SECONDS" to "-5",
                    "CONTINUATION_MERGE_WINDOW_SECONDS" to "-10",
                    "WATCHED_THRESHOLD_PERCENT" to "101",
                    "AUTH_MODE" to "local",
                    "AUTH_SESSION_SECRET" to "too-short",
                    "MIRU_ADMIN_USERNAME" to "admin",
                )

            val error = AppConfigLoader.load(env = env).shouldBeLeft()
            error.fieldErrors.keys shouldBe
                setOf(
                    "MIRU_PORT",
                    "DATABASE_URL",
                    "DATABASE_USER",
                    "DATABASE_PASSWORD",
                    "DATABASE_MAX_POOL_SIZE",
                    "MEDIA_SERVERS_POLL_INTERVAL_SECONDS",
                    "MEDIA_SERVERS_WEBSOCKET_ENABLED",
                    "MIRU_MAX_MEDIA_SERVERS",
                    "MIN_PLAY_DURATION_SECONDS",
                    "RESUME_MERGE_WINDOW_SECONDS",
                    "CONTINUATION_MERGE_WINDOW_SECONDS",
                    "WATCHED_THRESHOLD_PERCENT",
                    "AUTH_SESSION_SECRET",
                    "MIRU_ADMIN_PASSWORD",
                )
        }

        test("rejects unknown database engine and auth mode") {
            val env =
                baseSqliteEnv(
                    mapOf(
                        "DB_ENGINE" to "oracle",
                        "AUTH_MODE" to "kerberos",
                    ),
                )

            val error = AppConfigLoader.load(env = env).shouldBeLeft()
            error.fieldErrors shouldContainKey "DB_ENGINE"
            error.fieldErrors shouldContainKey "AUTH_MODE"
        }

        test("rejects weak bootstrap admin password") {
            val weakPasswords =
                listOf(
                    "Short1a",
                    "alllowercase12",
                    "ALLUPPERCASE12",
                    "NoDigitsPassword!",
                )
            for (weak in weakPasswords) {
                val env =
                    baseSqliteEnv(
                        mapOf(
                            "MIRU_ADMIN_USERNAME" to "admin",
                            "MIRU_ADMIN_PASSWORD" to weak,
                        ),
                    )

                val error = AppConfigLoader.load(env = env).shouldBeLeft()
                error.fieldErrors.keys shouldBe setOf("MIRU_ADMIN_PASSWORD")
            }
        }

        test("loads OIDC-only and hybrid configurations and redacts OIDC_CLIENT_SECRET") {
            val oidcClientSecret = TestCredentials.token(prefix = "oidc")
            val oidcOnlyEnv =
                baseSqliteEnv(
                    mapOf(
                        "AUTH_MODE" to "oidc",
                        "AUTH_ALLOW_LOCAL_LOGIN" to "false",
                        "OIDC_ISSUER_URL" to "https://sso.example.com/application/o/miru/",
                        "OIDC_CLIENT_ID" to "miru-client",
                        "OIDC_CLIENT_SECRET" to oidcClientSecret,
                        "OIDC_REDIRECT_URI" to "https://miru.example.com/api/v1/auth/oidc/callback",
                        "OIDC_DISPLAY_NAME" to "Authentik",
                        "OIDC_SCOPES" to "openid,profile,email,groups",
                        "OIDC_GROUPS_CLAIM" to "roles",
                        "OIDC_ADMIN_GROUPS" to "miru-admins,infra",
                        "OIDC_USER_GROUPS" to "miru-users",
                        "OIDC_AUTO_LINK_BY_EMAIL" to "false",
                        "OIDC_POST_LOGOUT_REDIRECT_URI" to "https://miru.example.com/login",
                    ),
                )

            val config = AppConfigLoader.load(env = oidcOnlyEnv).shouldBeRight()
            config.auth.mode shouldBe AuthMode.OIDC
            config.auth.localLoginEnabled shouldBe false
            config.auth.oidcEnabled shouldBe true
            config.auth.oidc.issuerUrl shouldBe "https://sso.example.com/application/o/miru"
            config.auth.oidc.clientId shouldBe "miru-client"
            config.auth.oidc.displayName shouldBe "Authentik"
            config.auth.oidc.scopes shouldBe listOf("openid", "profile", "email", "groups")
            config.auth.oidc.groupsClaim shouldBe "roles"
            config.auth.oidc.adminGroups shouldBe setOf("miru-admins", "infra")
            config.auth.oidc.userGroups shouldBe setOf("miru-users")
            config.auth.oidc.autoLinkByEmail shouldBe false
            config.auth.oidc.postLogoutRedirectUri shouldBe "https://miru.example.com/login"

            config.toString() shouldNotContain oidcClientSecret

            // Hybrid mode: AUTH_MODE=local + OIDC_ENABLED=true
            val hybridEnv =
                oidcOnlyEnv + mapOf(
                    "AUTH_MODE" to "local",
                    "AUTH_ALLOW_LOCAL_LOGIN" to "true",
                    "OIDC_ENABLED" to "true",
                )
            val hybridConfig = AppConfigLoader.load(env = hybridEnv).shouldBeRight()
            hybridConfig.auth.mode shouldBe AuthMode.LOCAL
            hybridConfig.auth.localLoginEnabled shouldBe true
            hybridConfig.auth.oidcEnabled shouldBe true
        }

        test("validates OIDC required fields and provider enablement rules") {
            val missingOidcFields =
                baseSqliteEnv(
                    mapOf(
                        "AUTH_MODE" to "oidc",
                        "OIDC_ISSUER_URL" to "ftp://invalid",
                        "OIDC_CLIENT_ID" to "  ",
                        "OIDC_REDIRECT_URI" to "not-a-url",
                        "OIDC_POST_LOGOUT_REDIRECT_URI" to "invalid-uri",
                    ),
                )
            val oidcErr = AppConfigLoader.load(env = missingOidcFields).shouldBeLeft()
            oidcErr.fieldErrors shouldContainKey "OIDC_ISSUER_URL"
            oidcErr.fieldErrors shouldContainKey "OIDC_CLIENT_ID"
            oidcErr.fieldErrors shouldContainKey "OIDC_REDIRECT_URI"
            oidcErr.fieldErrors shouldContainKey "OIDC_ADMIN_GROUPS"
            oidcErr.fieldErrors shouldContainKey "OIDC_POST_LOGOUT_REDIRECT_URI"

            // AUTH_MODE=local with AUTH_ALLOW_LOCAL_LOGIN=false and OIDC disabled fails
            val noProviderEnv =
                baseSqliteEnv(
                    mapOf(
                        "AUTH_MODE" to "local",
                        "AUTH_ALLOW_LOCAL_LOGIN" to "false",
                        "OIDC_ENABLED" to "false",
                    ),
                )
            val noProviderErr = AppConfigLoader.load(env = noProviderEnv).shouldBeLeft()
            noProviderErr.fieldErrors shouldContainKey "AUTH_ALLOW_LOCAL_LOGIN"

            // AUTH_MODE=oidc with OIDC_ENABLED=false fails
            val disabledOidcMode =
                baseSqliteEnv(
                    mapOf(
                        "AUTH_MODE" to "oidc",
                        "OIDC_ENABLED" to "false",
                    ),
                )
            val disabledErr = AppConfigLoader.load(env = disabledOidcMode).shouldBeLeft()
            disabledErr.fieldErrors shouldContainKey "OIDC_ENABLED"
        }

        test("allows zero-config startup with no MEDIA_SERVER_* variables") {
            val config =
                AppConfigLoader
                    .load(env = mapOf("AUTH_SESSION_SECRET" to validSecret))
                    .shouldBeRight()

            config.mediaServers.servers shouldBe emptyList()
            config.mediaServers.pollIntervalSeconds shouldBe 20
            config.mediaServers.websocketEnabled shouldBe true
            config.mediaServers.maxServers shouldBe 10
        }

        test("fails fast with migration guidance when any removed 1.x PLEX_* or JELLYFIN_* env var is set") {
            val removedVars =
                listOf(
                    "PLEX_URL" to "http://plex:32400",
                    "PLEX_TOKEN" to "tok",
                    "PLEX_POLL_INTERVAL_SECONDS" to "20",
                    "PLEX_WEBSOCKET_ENABLED" to "true",
                    "PLEX_CLIENT_IDENTIFIER" to "miru-1",
                    "JELLYFIN_URL" to "http://jellyfin:8096",
                    "JELLYFIN_API_KEY" to "key",
                    "JELLYFIN_POLL_INTERVAL_SECONDS" to "20",
                    "JELLYFIN_WEBSOCKET_ENABLED" to "true",
                    "JELLYFIN_CLIENT_IDENTIFIER" to "miru-jf",
                )
            for ((name, value) in removedVars) {
                val err = AppConfigLoader.load(env = baseSqliteEnv(mapOf(name to value))).shouldBeLeft()
                err.fieldErrors.keys shouldBe setOf(name)
                err.fieldErrors.getValue(name) shouldContain "removed in Miru 2.0"
                err.fieldErrors.getValue(name) shouldContain "docs/upgrading/2.0.md"
            }

            // Blank legacy env vars count as unset and do not fail startup
            AppConfigLoader.load(env = baseSqliteEnv(mapOf("PLEX_URL" to "   ", "JELLYFIN_API_KEY" to ""))).shouldBeRight()
        }

        test("validates MIRU_ENCRYPTION_KEY length and redacts encryptionKey") {
            val shortKeyErr =
                AppConfigLoader
                    .load(
                        env =
                            mapOf(
                                "AUTH_SESSION_SECRET" to validSecret,
                                "MIRU_ENCRYPTION_KEY" to "too-short",
                            ),
                    ).shouldBeLeft()
            shortKeyErr.fieldErrors.keys shouldBe setOf("MIRU_ENCRYPTION_KEY")

            val encKey = TestCredentials.encryptionKey()
            val config =
                AppConfigLoader
                    .load(
                        env =
                            mapOf(
                                "AUTH_SESSION_SECRET" to validSecret,
                                "MIRU_ENCRYPTION_KEY" to encKey,
                            ),
                    ).shouldBeRight()
            config.security.encryptionKey shouldBe encKey
            config.toString() shouldNotContain encKey
        }

        test("loads and validates PLEX_TV_BASE_URL from env and HOCON") {
            val fromEnv =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf("PLEX_TV_BASE_URL" to "http://127.0.0.1:19876/"),
                            ),
                    ).shouldBeRight()
            fromEnv.mediaServers.plexTvBaseUrl shouldBe "http://127.0.0.1:19876"

            val fromHocon =
                AppConfigLoader
                    .load(
                        env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                        hocon = ConfigSource.of("miru.mediaServers.plexTvBaseUrl" to "http://plex-tv.internal:8080/"),
                    ).shouldBeRight()
            fromHocon.mediaServers.plexTvBaseUrl shouldBe "http://plex-tv.internal:8080"

            val invalid =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf("PLEX_TV_BASE_URL" to "ftp://invalid.plex.tv"),
                            ),
                    ).shouldBeLeft()
            invalid.fieldErrors.keys shouldBe setOf("PLEX_TV_BASE_URL")
        }

        test("loads default disabled guardrails, env/HOCON overrides, and validates guardrail settings") {
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.guardrails.transcode4kMode shouldBe GuardrailMode.DISABLED
            defaults.guardrails.pausedTimeoutMode shouldBe GuardrailMode.DISABLED
            defaults.guardrails.pausedTimeoutMinutes shouldBe 30
            defaults.guardrails.concurrentStreamsMode shouldBe GuardrailMode.DISABLED
            defaults.guardrails.concurrentStreamsMax shouldBe 2

            val configured =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "GUARDRAIL_4K_TRANSCODE_MODE" to "warn",
                                    "GUARDRAIL_4K_TRANSCODE_MESSAGE" to "Use Direct Play",
                                    "GUARDRAIL_PAUSED_TIMEOUT_MODE" to "enforce",
                                    "GUARDRAIL_PAUSED_TIMEOUT_MINUTES" to "45",
                                    "GUARDRAIL_PAUSED_TIMEOUT_MESSAGE" to "Paused too long",
                                    "GUARDRAIL_CONCURRENT_STREAMS_MODE" to "WARN",
                                    "GUARDRAIL_CONCURRENT_STREAMS_MAX" to "3",
                                    "GUARDRAIL_CONCURRENT_STREAMS_MESSAGE" to "Too many streams",
                                ),
                            ),
                    ).shouldBeRight()
            configured.guardrails.transcode4kMode shouldBe GuardrailMode.WARN
            configured.guardrails.transcode4kMessage shouldBe "Use Direct Play"
            configured.guardrails.pausedTimeoutMode shouldBe GuardrailMode.ENFORCE
            configured.guardrails.pausedTimeoutMinutes shouldBe 45
            configured.guardrails.pausedTimeoutMessage shouldBe "Paused too long"
            configured.guardrails.concurrentStreamsMode shouldBe GuardrailMode.WARN
            configured.guardrails.concurrentStreamsMax shouldBe 3
            configured.guardrails.concurrentStreamsMessage shouldBe "Too many streams"

            val hoconConfigured =
                AppConfigLoader
                    .load(
                        env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                        hocon =
                            ConfigSource.of(
                                "miru.guardrails.transcode4k.mode" to "enforce",
                                "miru.guardrails.pausedTimeout.minutes" to "15",
                                "miru.guardrails.concurrentStreams.max" to "4",
                            ),
                    ).shouldBeRight()
            hoconConfigured.guardrails.transcode4kMode shouldBe GuardrailMode.ENFORCE
            hoconConfigured.guardrails.pausedTimeoutMinutes shouldBe 15
            hoconConfigured.guardrails.concurrentStreamsMax shouldBe 4

            val invalid =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "GUARDRAIL_4K_TRANSCODE_MODE" to "kill",
                                    "GUARDRAIL_4K_TRANSCODE_MESSAGE" to "x".repeat(501),
                                    "GUARDRAIL_PAUSED_TIMEOUT_MODE" to "maybe",
                                    "GUARDRAIL_PAUSED_TIMEOUT_MINUTES" to "0",
                                    "GUARDRAIL_PAUSED_TIMEOUT_MESSAGE" to "line1\nline2",
                                    "GUARDRAIL_CONCURRENT_STREAMS_MODE" to "alert",
                                    "GUARDRAIL_CONCURRENT_STREAMS_MAX" to "51",
                                ),
                            ),
                    ).shouldBeLeft()
            invalid.fieldErrors.keys shouldBe
                setOf(
                    "GUARDRAIL_4K_TRANSCODE_MODE",
                    "GUARDRAIL_4K_TRANSCODE_MESSAGE",
                    "GUARDRAIL_PAUSED_TIMEOUT_MODE",
                    "GUARDRAIL_PAUSED_TIMEOUT_MINUTES",
                    "GUARDRAIL_PAUSED_TIMEOUT_MESSAGE",
                    "GUARDRAIL_CONCURRENT_STREAMS_MODE",
                    "GUARDRAIL_CONCURRENT_STREAMS_MAX",
                )
        }

        test("turns on the Tautulli API only on request") {
            AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight().tautulliCompat.enabled shouldBe false
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("ENABLE_TAUTULLI_COMPAT_API" to "true")))
                .shouldBeRight()
                .tautulliCompat.enabled shouldBe true
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("ENABLE_TAUTULLI_COMPAT_API" to "yes")))
                .shouldBeLeft()
                .fieldErrors.keys shouldBe setOf("ENABLE_TAUTULLI_COMPAT_API")
        }

        test("loads and validates UPDATE_CHECK_ENABLED from env and HOCON") {
            AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight().updateCheck.enabled shouldBe true
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("UPDATE_CHECK_ENABLED" to "false")))
                .shouldBeRight()
                .updateCheck.enabled shouldBe false
            AppConfigLoader
                .load(
                    env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                    hocon = ConfigSource.of("miru.auth.mode" to "none", "miru.updateCheck.enabled" to "false"),
                ).shouldBeRight()
                .updateCheck.enabled shouldBe false
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("UPDATE_CHECK_ENABLED" to "maybe")))
                .shouldBeLeft()
                .fieldErrors.keys shouldBe setOf("UPDATE_CHECK_ENABLED")
        }

        test("loads and validates TELEMETRY_ENABLED and honors DO_NOT_TRACK") {
            AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight().telemetry.enabled shouldBe true
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("TELEMETRY_ENABLED" to "false")))
                .shouldBeRight()
                .telemetry.enabled shouldBe false
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("DO_NOT_TRACK" to "1")))
                .shouldBeRight()
                .telemetry.enabled shouldBe false
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("TELEMETRY_ENABLED" to "true", "DO_NOT_TRACK" to "TRUE")))
                .shouldBeRight()
                .telemetry.enabled shouldBe false
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("DO_NOT_TRACK" to "0")))
                .shouldBeRight()
                .telemetry.enabled shouldBe true
            AppConfigLoader
                .load(
                    env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                    hocon = ConfigSource.of("miru.auth.mode" to "none", "miru.telemetry.enabled" to "false"),
                ).shouldBeRight()
                .telemetry.enabled shouldBe false
            AppConfigLoader
                .load(
                    env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                    hocon = ConfigSource.of("miru.auth.mode" to "none", "miru.telemetry.doNotTrack" to "1"),
                ).shouldBeRight()
                .telemetry.enabled shouldBe false
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("TELEMETRY_ENABLED" to "maybe")))
                .shouldBeLeft()
                .fieldErrors.keys shouldBe setOf("TELEMETRY_ENABLED")
        }

        test("loads and validates AUTH_COOKIE_SECURE") {
            AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight().auth.cookieSecure shouldBe CookieSecureMode.AUTO
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("AUTH_COOKIE_SECURE" to "true")))
                .shouldBeRight()
                .auth.cookieSecure shouldBe CookieSecureMode.ALWAYS
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("AUTH_COOKIE_SECURE" to "always")))
                .shouldBeRight()
                .auth.cookieSecure shouldBe CookieSecureMode.ALWAYS
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("AUTH_COOKIE_SECURE" to "false")))
                .shouldBeRight()
                .auth.cookieSecure shouldBe CookieSecureMode.NEVER
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("AUTH_COOKIE_SECURE" to "never")))
                .shouldBeRight()
                .auth.cookieSecure shouldBe CookieSecureMode.NEVER
            // No longer a fallback
            AppConfigLoader
                .load(env = baseSqliteEnv(mapOf("COOKIE_SECURE" to "never")))
                .shouldBeRight()
                .auth.cookieSecure shouldBe CookieSecureMode.AUTO
            AppConfigLoader
                .load(env = mapOf("AUTH_SESSION_SECRET" to validSecret), hocon = ConfigSource.of("miru.auth.cookieSecure" to "always"))
                .shouldBeRight()
                .auth.cookieSecure shouldBe CookieSecureMode.ALWAYS

            val invalid =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("AUTH_COOKIE_SECURE" to "sometimes")))
                    .shouldBeLeft()
            invalid.fieldErrors.keys shouldBe setOf("AUTH_COOKIE_SECURE")
        }

        test("loads and validates MIRU_TRUST_PROXY_HEADERS and AUTH_RATE_LIMIT_* settings") {
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.server.trustProxyHeaders shouldBe false
            defaults.auth.rateLimit shouldBe AuthRateLimitConfig()

            val configured =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MIRU_TRUST_PROXY_HEADERS" to "true",
                                    "AUTH_RATE_LIMIT_ENABLED" to "false",
                                    "AUTH_RATE_LIMIT_WINDOW_SECONDS" to "120",
                                    "AUTH_RATE_LIMIT_LOGIN_MAX_ATTEMPTS" to "30",
                                    "AUTH_RATE_LIMIT_ACCOUNT_MAX_FAILURES" to "5",
                                    "AUTH_RATE_LIMIT_SETUP_MAX_ATTEMPTS" to "4",
                                ),
                            ),
                    ).shouldBeRight()
            configured.server.trustProxyHeaders shouldBe true
            configured.auth.rateLimit shouldBe
                AuthRateLimitConfig(
                    enabled = false,
                    windowSeconds = 120,
                    loginMaxPerIp = 30,
                    loginMaxFailuresPerAccount = 5,
                    setupMaxPerIp = 4,
                )

            val invalid =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MIRU_TRUST_PROXY_HEADERS" to "yes",
                                    "AUTH_RATE_LIMIT_ENABLED" to "no",
                                    "AUTH_RATE_LIMIT_WINDOW_SECONDS" to "0",
                                    "AUTH_RATE_LIMIT_LOGIN_MAX_ATTEMPTS" to "0",
                                    "AUTH_RATE_LIMIT_ACCOUNT_MAX_FAILURES" to "10001",
                                    "AUTH_RATE_LIMIT_SETUP_MAX_ATTEMPTS" to "abc",
                                ),
                            ),
                    ).shouldBeLeft()
            invalid.fieldErrors.keys shouldBe
                setOf(
                    "MIRU_TRUST_PROXY_HEADERS",
                    "AUTH_RATE_LIMIT_ENABLED",
                    "AUTH_RATE_LIMIT_WINDOW_SECONDS",
                    "AUTH_RATE_LIMIT_LOGIN_MAX_ATTEMPTS",
                    "AUTH_RATE_LIMIT_ACCOUNT_MAX_FAILURES",
                    "AUTH_RATE_LIMIT_SETUP_MAX_ATTEMPTS",
                )
        }

        test("loads and validates MIRU_MAX_HEADER_SIZE_BYTES from env and HOCON") {
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.server.maxHeaderSizeBytes shouldBe ServerConfig.DEFAULT_MAX_HEADER_SIZE_BYTES
            defaults.server.maxHeaderSizeBytes shouldBe 32_768

            val fromEnv =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("MIRU_MAX_HEADER_SIZE_BYTES" to "49152")))
                    .shouldBeRight()
            fromEnv.server.maxHeaderSizeBytes shouldBe 49_152

            val hocon = ConfigSource.of("miru.server.maxHeaderSizeBytes" to "24576")
            val fromHocon =
                AppConfigLoader
                    .load(env = baseSqliteEnv(), hocon = hocon)
                    .shouldBeRight()
            fromHocon.server.maxHeaderSizeBytes shouldBe 24_576

            val envOverridesHocon =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("MIRU_MAX_HEADER_SIZE_BYTES" to "65536")), hocon = hocon)
                    .shouldBeRight()
            envOverridesHocon.server.maxHeaderSizeBytes shouldBe 65_536

            val tooSmall =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("MIRU_MAX_HEADER_SIZE_BYTES" to "8191")))
                    .shouldBeLeft()
            tooSmall.fieldErrors.keys shouldBe setOf("MIRU_MAX_HEADER_SIZE_BYTES")

            val tooLarge =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("MIRU_MAX_HEADER_SIZE_BYTES" to "65537")))
                    .shouldBeLeft()
            tooLarge.fieldErrors.keys shouldBe setOf("MIRU_MAX_HEADER_SIZE_BYTES")
        }

        test("loads and validates METRICS_* settings from env and HOCON") {
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.metrics shouldBe MetricsConfig(enabled = false, host = "0.0.0.0", port = 9090)

            val fromEnv =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "METRICS_ENABLED" to "true",
                                    "METRICS_HOST" to "127.0.0.1",
                                    "METRICS_PORT" to "9100",
                                ),
                            ),
                    ).shouldBeRight()
            fromEnv.metrics shouldBe MetricsConfig(enabled = true, host = "127.0.0.1", port = 9100)

            val fromHocon =
                AppConfigLoader
                    .load(
                        env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                        hocon =
                            ConfigSource.of(
                                "miru.metrics.enabled" to "true",
                                "miru.metrics.host" to "10.0.0.5",
                                "miru.metrics.port" to "8080",
                            ),
                    ).shouldBeRight()
            fromHocon.metrics shouldBe MetricsConfig(enabled = true, host = "10.0.0.5", port = 8080)

            val invalid =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "METRICS_ENABLED" to "maybe",
                                    "METRICS_PORT" to "70000",
                                ),
                            ),
                    ).shouldBeLeft()
            invalid.fieldErrors.keys shouldBe setOf("METRICS_ENABLED", "METRICS_PORT")

            val zeroPort =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("METRICS_PORT" to "0")))
                    .shouldBeLeft()
            zeroPort.fieldErrors.keys shouldBe setOf("METRICS_PORT")
        }

        test("loads and validates STATS_CACHE_* settings from env and HOCON") {
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.statsCache shouldBe StatsCacheConfig(maxMegabytes = 16, ttlSeconds = 300, staleWhileRevalidateSeconds = 30)
            defaults.database.slowQueryMs shouldBe DatabaseConfig.DEFAULT_SLOW_QUERY_MS

            val customSlowQuery =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("DB_SLOW_QUERY_MS" to "250")))
                    .shouldBeRight()
            customSlowQuery.database.slowQueryMs shouldBe 250L

            val disabledSlowQuery =
                AppConfigLoader
                    .load(
                        env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                        hocon = ConfigSource.of("miru.database.slowQueryMs" to "0"),
                    ).shouldBeRight()
            disabledSlowQuery.database.slowQueryMs shouldBe 0L

            val invalidSlowQuery =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("DB_SLOW_QUERY_MS" to "60001")))
                    .shouldBeLeft()
            invalidSlowQuery.fieldErrors.keys shouldBe setOf("DB_SLOW_QUERY_MS")

            val negativeSlowQuery =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("DB_SLOW_QUERY_MS" to "-5")))
                    .shouldBeLeft()
            negativeSlowQuery.fieldErrors.keys shouldBe setOf("DB_SLOW_QUERY_MS")

            val fromEnv =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "STATS_CACHE_MAX_MB" to "0",
                                    "STATS_CACHE_TTL_SECONDS" to "60",
                                    "STATS_CACHE_SWR_SECONDS" to "0",
                                ),
                            ),
                    ).shouldBeRight()
            fromEnv.statsCache shouldBe StatsCacheConfig(maxMegabytes = 0, ttlSeconds = 60, staleWhileRevalidateSeconds = 0)

            val fromHocon =
                AppConfigLoader
                    .load(
                        env = mapOf("AUTH_SESSION_SECRET" to validSecret),
                        hocon =
                            ConfigSource.of(
                                "miru.statsCache.maxMb" to "64",
                                "miru.statsCache.ttlSeconds" to "900",
                                "miru.statsCache.staleWhileRevalidateSeconds" to "120",
                            ),
                    ).shouldBeRight()
            fromHocon.statsCache shouldBe StatsCacheConfig(maxMegabytes = 64, ttlSeconds = 900, staleWhileRevalidateSeconds = 120)

            val invalid =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "STATS_CACHE_MAX_MB" to "-1",
                                    "STATS_CACHE_TTL_SECONDS" to "0",
                                    "STATS_CACHE_SWR_SECONDS" to "-1",
                                ),
                            ),
                    ).shouldBeLeft()
            invalid.fieldErrors.keys shouldBe setOf("STATS_CACHE_MAX_MB", "STATS_CACHE_TTL_SECONDS", "STATS_CACHE_SWR_SECONDS")

            val tooLarge =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "STATS_CACHE_MAX_MB" to "4096",
                                    "STATS_CACHE_TTL_SECONDS" to "soon",
                                    "STATS_CACHE_SWR_SECONDS" to "3601",
                                ),
                            ),
                    ).shouldBeLeft()
            tooLarge.fieldErrors.keys shouldBe setOf("STATS_CACHE_MAX_MB", "STATS_CACHE_TTL_SECONDS", "STATS_CACHE_SWR_SECONDS")
        }

        test("parses, validates, and redacts keyed MEDIA_SERVER_<KEY>_* multi-server configuration") {
            val homePlexToken = TestCredentials.plexToken()
            val plex4kToken = TestCredentials.plexToken()
            val studioJfKey = TestCredentials.jellyfinApiKey()
            val vaultSiloKey = TestCredentials.siloApiKey()
            val env =
                baseSqliteEnv(
                    mapOf(
                        "MEDIA_SERVERS_POLL_INTERVAL_SECONDS" to "30",
                        "MEDIA_SERVERS_REQUEST_TIMEOUT_SECONDS" to "45",
                        "MEDIA_SERVERS_WEBSOCKET_ENABLED" to "false",
                        "MIRU_MAX_MEDIA_SERVERS" to "5",
                        "MEDIA_SERVER_HOME_TYPE" to "PLEX",
                        "MEDIA_SERVER_HOME_URL" to "http://plex-home:32400/",
                        "MEDIA_SERVER_HOME_TOKEN" to homePlexToken,
                        "MEDIA_SERVER_HOME_NAME" to "Home Plex",
                        "MEDIA_SERVER_HOME_SLUG" to "Home-Plex",
                        "MEDIA_SERVER_HOME_EXTERNAL_URL" to "https://app.plex.tv/",
                        "MEDIA_SERVER_HOME_POLL_INTERVAL_SECONDS" to "15",
                        "MEDIA_SERVER_HOME_REQUEST_TIMEOUT_SECONDS" to "60",
                        "MEDIA_SERVER_HOME_WEBSOCKET_ENABLED" to "true",
                        "MEDIA_SERVER_HOME_CLIENT_IDENTIFIER" to "miru-home",
                        "MEDIA_SERVER_PLEX_4K_TYPE" to "plex",
                        "MEDIA_SERVER_PLEX_4K_URL" to "http://plex-4k:32400",
                        "MEDIA_SERVER_PLEX_4K_TOKEN" to plex4kToken,
                        "MEDIA_SERVER_STUDIO_TYPE" to "jellyfin",
                        "MEDIA_SERVER_STUDIO_URL" to "https://jellyfin.local:8920/",
                        "MEDIA_SERVER_STUDIO_TOKEN" to studioJfKey,
                        "MEDIA_SERVER_STUDIO_POLL_INTERVAL_SECONDS" to "25",
                        "MEDIA_SERVER_STUDIO_WEBSOCKET_ENABLED" to "false",
                        "MEDIA_SERVER_STUDIO_CLIENT_IDENTIFIER" to "miru-jf-prod",
                        "MEDIA_SERVER_VAULT_TYPE" to "SILO",
                        "MEDIA_SERVER_VAULT_URL" to "http://silo.local:8080/",
                        "MEDIA_SERVER_VAULT_TOKEN" to vaultSiloKey,
                    ),
                )

            val loaded = AppConfigLoader.load(env = env).shouldBeRight()
            loaded.mediaServers.pollIntervalSeconds shouldBe 30
            loaded.mediaServers.requestTimeoutSeconds shouldBe 45
            loaded.mediaServers.websocketEnabled shouldBe false
            loaded.mediaServers.maxServers shouldBe 5
            loaded.mediaServers.servers.map { it.key } shouldBe listOf("HOME", "PLEX_4K", "STUDIO", "VAULT")

            val home = loaded.mediaServers.servers.first { it.key == "HOME" }
            home.serverType shouldBe "plex"
            home.baseUrl shouldBe "http://plex-home:32400"
            home.token shouldBe homePlexToken
            home.name shouldBe "Home Plex"
            home.slug shouldBe "home-plex"
            home.externalUrl shouldBe "https://app.plex.tv"
            home.pollIntervalSeconds shouldBe 15
            home.requestTimeoutSeconds shouldBe 60
            home.websocketEnabled shouldBe true
            home.clientIdentifier shouldBe "miru-home"

            val studio = loaded.mediaServers.servers.first { it.key == "STUDIO" }
            studio.serverType shouldBe "jellyfin"
            studio.baseUrl shouldBe "https://jellyfin.local:8920"
            studio.pollIntervalSeconds shouldBe 25
            studio.websocketEnabled shouldBe false
            studio.clientIdentifier shouldBe "miru-jf-prod"

            val vault = loaded.mediaServers.servers.first { it.key == "VAULT" }
            vault.serverType shouldBe "silo"
            vault.baseUrl shouldBe "http://silo.local:8080"
            vault.token shouldBe vaultSiloKey

            val rendered = loaded.toString()
            rendered shouldNotContain homePlexToken
            rendered shouldNotContain plex4kToken
            rendered shouldNotContain vaultSiloKey
            rendered shouldNotContain studioJfKey
        }

        test("validates MEDIA_SERVER_<KEY>_ALLOW_SELF_LINKING against provider capability and boolean syntax") {
            val ok =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MEDIA_SERVER_HOME_TYPE" to "plex",
                                    "MEDIA_SERVER_HOME_URL" to "http://plex:32400",
                                    "MEDIA_SERVER_HOME_TOKEN" to TestCredentials.plexToken("self-link-plex"),
                                    "MEDIA_SERVER_HOME_ALLOW_SELF_LINKING" to "true",
                                    "MEDIA_SERVER_JF_TYPE" to "jellyfin",
                                    "MEDIA_SERVER_JF_URL" to "http://jf:8096",
                                    "MEDIA_SERVER_JF_TOKEN" to TestCredentials.jellyfinApiKey("self-link-jf"),
                                    "MEDIA_SERVER_JF_ALLOW_SELF_LINKING" to "true",
                                    "MEDIA_SERVER_SILO_TYPE" to "silo",
                                    "MEDIA_SERVER_SILO_URL" to "http://silo:8080",
                                    "MEDIA_SERVER_SILO_TOKEN" to TestCredentials.siloApiKey("self-link-silo"),
                                    "MEDIA_SERVER_SILO_ALLOW_SELF_LINKING" to "false",
                                ),
                            ),
                    ).shouldBeRight()
            ok.mediaServers.servers.first { it.key == "HOME" }.allowSelfLinking shouldBe true
            ok.mediaServers.servers.first { it.key == "JF" }.allowSelfLinking shouldBe true
            ok.mediaServers.servers.first { it.key == "SILO" }.allowSelfLinking shouldBe false

            // Rejects allowSelfLinking=true on unsupported providers (silo, navidrome, opensubsonic, dispatcharr)
            val unsupported =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_MUSIC" to "true",
                                    "ENABLE_LIVE_TV" to "true",
                                    "MEDIA_SERVER_SILO_TYPE" to "silo",
                                    "MEDIA_SERVER_SILO_URL" to "http://silo:8080",
                                    "MEDIA_SERVER_SILO_TOKEN" to TestCredentials.siloApiKey("sl-silo"),
                                    "MEDIA_SERVER_SILO_ALLOW_SELF_LINKING" to "true",
                                    "MEDIA_SERVER_NAVI_TYPE" to "navidrome",
                                    "MEDIA_SERVER_NAVI_URL" to "http://navi:4533",
                                    "MEDIA_SERVER_NAVI_TOKEN" to TestCredentials.token("sl-navi"),
                                    "MEDIA_SERVER_NAVI_ALLOW_SELF_LINKING" to "true",
                                    "MEDIA_SERVER_SUB_TYPE" to "opensubsonic",
                                    "MEDIA_SERVER_SUB_URL" to "http://sub:4533",
                                    "MEDIA_SERVER_SUB_TOKEN" to TestCredentials.token("sl-sub"),
                                    "MEDIA_SERVER_SUB_ALLOW_SELF_LINKING" to "true",
                                    "MEDIA_SERVER_TV_TYPE" to "dispatcharr",
                                    "MEDIA_SERVER_TV_URL" to "http://tv:9191",
                                    "MEDIA_SERVER_TV_TOKEN" to TestCredentials.token("sl-tv"),
                                    "MEDIA_SERVER_TV_ALLOW_SELF_LINKING" to "true",
                                    "MEDIA_SERVER_BADBOOL_TYPE" to "plex",
                                    "MEDIA_SERVER_BADBOOL_URL" to "http://plex-bad:32400",
                                    "MEDIA_SERVER_BADBOOL_TOKEN" to TestCredentials.plexToken("sl-bad"),
                                    "MEDIA_SERVER_BADBOOL_ALLOW_SELF_LINKING" to "yes",
                                ),
                            ),
                    ).shouldBeLeft()
            unsupported.fieldErrors.keys shouldBe
                setOf(
                    "MEDIA_SERVER_SILO_ALLOW_SELF_LINKING",
                    "MEDIA_SERVER_NAVI_ALLOW_SELF_LINKING",
                    "MEDIA_SERVER_SUB_ALLOW_SELF_LINKING",
                    "MEDIA_SERVER_TV_ALLOW_SELF_LINKING",
                    "MEDIA_SERVER_BADBOOL_ALLOW_SELF_LINKING",
                )

            // TokenCrypto.hmacSha256Hex is deterministic and secret-dependent
            val h1 = app.hononeko.miru.auth.TokenCrypto.hmacSha256Hex("self-link:plex:acc-1", "secret-a")
            val h2 = app.hononeko.miru.auth.TokenCrypto.hmacSha256Hex("self-link:plex:acc-1", "secret-a")
            val h3 = app.hononeko.miru.auth.TokenCrypto.hmacSha256Hex("self-link:plex:acc-1", "secret-b")
            h1 shouldBe h2
            h1.length shouldBe 64
            (h1 == h3) shouldBe false
        }

        test("rejects malformed keyed MEDIA_SERVER_<KEY>_* multi-server configuration") {
            val invalid =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MEDIA_SERVER_HOME_UNKNOWN" to "foo",
                                    "MEDIA_SERVER_bad-key_URL" to "http://plex:32400",
                                    "MEDIA_SERVER_BROKEN_TYPE" to "emby",
                                    "MEDIA_SERVER_BROKEN_URL" to "ftp://bad",
                                    "MEDIA_SERVER_BROKEN_TOKEN" to "line1\nline2",
                                    "MEDIA_SERVER_BROKEN_NAME" to "x".repeat(129),
                                    "MEDIA_SERVER_BROKEN_SLUG" to "bad slug!",
                                    "MEDIA_SERVER_BROKEN_EXTERNAL_URL" to "ftp://bad.example.com",
                                    "MEDIA_SERVER_BROKEN_POLL_INTERVAL_SECONDS" to "2",
                                    "MEDIA_SERVER_BROKEN_REQUEST_TIMEOUT_SECONDS" to "999",
                                    "MEDIA_SERVER_BROKEN_WEBSOCKET_ENABLED" to "maybe",
                                ),
                            ),
                    ).shouldBeLeft()
            invalid.fieldErrors.keys shouldBe
                setOf(
                    "MEDIA_SERVER_HOME_UNKNOWN",
                    "MEDIA_SERVER_bad-key_URL",
                    "MEDIA_SERVER_BROKEN_TYPE",
                    "MEDIA_SERVER_BROKEN_URL",
                    "MEDIA_SERVER_BROKEN_TOKEN",
                    "MEDIA_SERVER_BROKEN_NAME",
                    "MEDIA_SERVER_BROKEN_SLUG",
                    "MEDIA_SERVER_BROKEN_EXTERNAL_URL",
                    "MEDIA_SERVER_BROKEN_POLL_INTERVAL_SECONDS",
                    "MEDIA_SERVER_BROKEN_REQUEST_TIMEOUT_SECONDS",
                    "MEDIA_SERVER_BROKEN_WEBSOCKET_ENABLED",
                )

            val dupAndCap =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MIRU_MAX_MEDIA_SERVERS" to "1",
                                    "MEDIA_SERVER_A_TYPE" to "plex",
                                    "MEDIA_SERVER_A_URL" to "http://plex:32400",
                                    "MEDIA_SERVER_A_TOKEN" to "tok-a",
                                    "MEDIA_SERVER_A_SLUG" to "shared-slug",
                                    "MEDIA_SERVER_B_TYPE" to "plex",
                                    "MEDIA_SERVER_B_URL" to "http://plex:32400/",
                                    "MEDIA_SERVER_B_TOKEN" to "tok-b",
                                    "MEDIA_SERVER_B_SLUG" to "shared-slug",
                                    "MEDIA_SERVER_C_TYPE" to "jellyfin",
                                    "MEDIA_SERVER_C_URL" to "http://jf:8096",
                                    "MEDIA_SERVER_C_TOKEN" to "tok-c",
                                ),
                            ),
                    ).shouldBeLeft()
            dupAndCap.fieldErrors shouldContainKey "MEDIA_SERVER_B_SLUG"
            dupAndCap.fieldErrors shouldContainKey "MEDIA_SERVER_B_URL"
            dupAndCap.fieldErrors shouldContainKey "MIRU_MAX_MEDIA_SERVERS"
        }

        test("loads and validates SQLITE_READ_POOL_SIZE from env and HOCON") {
            val fromEnv =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("SQLITE_READ_POOL_SIZE" to "8")))
                    .shouldBeRight()
            fromEnv.database shouldBe DatabaseConfig.Sqlite(path = "./data/miru.db", readPoolSize = 8)

            val hocon =
                ConfigSource.of(
                    "miru.database.sqlite.path" to "/tmp/hocon.db",
                    "miru.database.sqlite.readPoolSize" to "6",
                    "miru.auth.mode" to "none",
                )
            val fromHocon = AppConfigLoader.load(env = emptyMap(), hocon = hocon).shouldBeRight()
            fromHocon.database shouldBe DatabaseConfig.Sqlite(path = "/tmp/hocon.db", readPoolSize = 6)

            val zeroPool =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("SQLITE_READ_POOL_SIZE" to "0")))
                    .shouldBeLeft()
            zeroPool.fieldErrors shouldContainKey "SQLITE_READ_POOL_SIZE"

            val nonNumericPool =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("SQLITE_READ_POOL_SIZE" to "abc")))
                    .shouldBeLeft()
            nonNumericPool.fieldErrors shouldContainKey "SQLITE_READ_POOL_SIZE"
        }

        test("loads and validates PostgreSQL read pool URL, pool sizing, timeouts, and analytics bulkhead settings") {
            val pgPassword = TestCredentials.password()
            val loaded =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "DB_ENGINE" to "postgres",
                                    "DATABASE_URL" to "jdbc:postgresql://primary:5432/miru",
                                    "DATABASE_READ_URL" to "jdbc:postgresql://replica:5432/miru",
                                    "DATABASE_USER" to "miru",
                                    "DATABASE_PASSWORD" to pgPassword,
                                    "DATABASE_MAX_POOL_SIZE" to "8",
                                    "DATABASE_READ_MAX_POOL_SIZE" to "12",
                                    "DATABASE_STATEMENT_TIMEOUT_MS" to "15000",
                                    "DATABASE_READ_STATEMENT_TIMEOUT_MS" to "45000",
                                    "DATABASE_PG_BRIN_ENABLED" to "true",
                                    "ANALYTICS_MAX_CONCURRENT_READS" to "6",
                                    "ANALYTICS_READ_ACQUIRE_TIMEOUT_MS" to "2500",
                                ),
                            ),
                    ).shouldBeRight()
            val pg = loaded.database.shouldBeInstanceOf<DatabaseConfig.Postgres>()
            pg.url shouldBe "jdbc:postgresql://primary:5432/miru"
            pg.readUrl shouldBe "jdbc:postgresql://replica:5432/miru"
            pg.maxPoolSize shouldBe 8
            pg.readMaxPoolSize shouldBe 12
            pg.statementTimeoutMs shouldBe 15_000
            pg.readStatementTimeoutMs shouldBe 45_000
            pg.brinIndexEnabled shouldBe true
            pg.toString() shouldNotContain pgPassword
            loaded.analytics.maxConcurrentReads shouldBe 6
            loaded.analytics.readAcquireTimeoutMs shouldBe 2_500L

            val badReadUrl =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "DB_ENGINE" to "postgres",
                                    "DATABASE_URL" to "jdbc:postgresql://primary:5432/miru",
                                    "DATABASE_READ_URL" to "http://not-postgres:5432/miru",
                                    "DATABASE_PG_BRIN_ENABLED" to "maybe",
                                    "DATABASE_USER" to "miru",
                                    "DATABASE_PASSWORD" to pgPassword,
                                ),
                            ),
                    ).shouldBeLeft()
            badReadUrl.fieldErrors shouldContainKey "DATABASE_READ_URL"
            badReadUrl.fieldErrors shouldContainKey "DATABASE_PG_BRIN_ENABLED"
        }

        test("loads TautulliImportConfig from env and HOCON with defaults") {
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.tautulliImport shouldBe
                TautulliImportConfig(
                    maxUploadBytes = TautulliImportConfig.DEFAULT_MAX_UPLOAD_BYTES,
                    tmpDir = null,
                )

            val fromEnv =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "TAUTULLI_MAX_IMPORT_BYTES" to "2147483648",
                                    "TAUTULLI_IMPORT_TMP_DIR" to "  /var/tmp/miru-imports  ",
                                ),
                            ),
                    ).shouldBeRight()
            fromEnv.tautulliImport shouldBe
                TautulliImportConfig(
                    maxUploadBytes = 2_147_483_648L,
                    tmpDir = "/var/tmp/miru-imports",
                )

            val hocon =
                ConfigSource.of(
                    "miru.tautulliImport.maxUploadBytes" to "536870912",
                    "miru.tautulliImport.tmpDir" to "/data/custom-staging",
                    "miru.auth.mode" to "none",
                )
            val fromHocon = AppConfigLoader.load(env = emptyMap(), hocon = hocon).shouldBeRight()
            fromHocon.tautulliImport shouldBe
                TautulliImportConfig(
                    maxUploadBytes = 536_870_912L,
                    tmpDir = "/data/custom-staging",
                )
        }

        test("resolveTautulliImportStagingDir honors explicit tmpDir, SQLite parent dir, and fallbacks") {
            val tmpFallback = Path.of(System.getProperty("java.io.tmpdir")).resolve("miru-import-tmp")
            val tempRoot = Files.createTempDirectory("miru-staging-dir-test-")
            try {
                val baseConfig = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()

                // Explicit tmpDir overrides everything
                val explicit =
                    baseConfig.copy(
                        tautulliImport = TautulliImportConfig(tmpDir = tempRoot.resolve("explicit").toString()),
                    )
                resolveTautulliImportStagingDir(explicit) shouldBe tempRoot.resolve("explicit")

                // File-backed SQLite resolves <sqliteParent>/.miru-import-tmp
                val sqliteDir = tempRoot.resolve("sqlite-data")
                Files.createDirectories(sqliteDir)
                val sqliteConfig =
                    baseConfig.copy(
                        database = DatabaseConfig.Sqlite(path = sqliteDir.resolve("miru.db").toString()),
                    )
                resolveTautulliImportStagingDir(sqliteConfig) shouldBe sqliteDir.resolve(".miru-import-tmp")
                Files.isDirectory(sqliteDir.resolve(".miru-import-tmp")) shouldBe true

                // In-memory SQLite and file: URIs fall back to java.io.tmpdir/miru-import-tmp
                resolveTautulliImportStagingDir(
                    baseConfig.copy(database = DatabaseConfig.Sqlite(path = ":memory:")),
                ) shouldBe tmpFallback
                resolveTautulliImportStagingDir(
                    baseConfig.copy(database = DatabaseConfig.Sqlite(path = "file:memdb1?mode=memory")),
                ) shouldBe tmpFallback

                // PostgreSQL falls back to java.io.tmpdir/miru-import-tmp
                resolveTautulliImportStagingDir(
                    baseConfig.copy(
                        database =
                            DatabaseConfig.Postgres(
                                url = "jdbc:postgresql://localhost:5432/miru",
                                user = "miru",
                                password = TestCredentials.password(),
                            ),
                    ),
                ) shouldBe tmpFallback

                // Uncreatable/unwritable SQLite parent directory falls back gracefully to java.io.tmpdir
                val blockerFile = Files.createFile(tempRoot.resolve("not-a-directory"))
                val brokenSqliteConfig =
                    baseConfig.copy(
                        database = DatabaseConfig.Sqlite(path = blockerFile.resolve("miru.db").toString()),
                    )
                resolveTautulliImportStagingDir(brokenSqliteConfig) shouldBe tmpFallback
            } finally {
                tempRoot.toFile().deleteRecursively()
            }
        }

        test("loads and validates LeaderElectionConfig from env and HOCON and rejects SQLite enablement") {
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.leaderElection shouldBe
                LeaderElectionConfig(
                    enabled = false,
                    lockKey = LeaderElectionConfig.DEFAULT_LOCK_KEY,
                    retryIntervalSeconds = 1,
                    healthCheckIntervalSeconds = 5,
                )

            val pgPassword = TestCredentials.password()
            val pgEnv =
                baseSqliteEnv(
                    mapOf(
                        "DB_ENGINE" to "postgres",
                        "DATABASE_URL" to "jdbc:postgresql://db.local:5432/miru",
                        "DATABASE_USER" to "miru",
                        "DATABASE_PASSWORD" to pgPassword,
                        "LEADER_ELECTION_ENABLED" to "true",
                        "LEADER_ELECTION_LOCK_KEY" to "-42",
                        "LEADER_ELECTION_RETRY_INTERVAL_SECONDS" to "2",
                        "LEADER_ELECTION_HEALTH_CHECK_INTERVAL_SECONDS" to "10",
                    ),
                )
            val fromEnv = AppConfigLoader.load(env = pgEnv).shouldBeRight()
            fromEnv.leaderElection shouldBe
                LeaderElectionConfig(
                    enabled = true,
                    lockKey = -42L,
                    retryIntervalSeconds = 2,
                    healthCheckIntervalSeconds = 10,
                )

            val fromHocon =
                AppConfigLoader
                    .load(
                        env = emptyMap(),
                        hocon =
                            ConfigSource.of(
                                "miru.database.engine" to "postgres",
                                "miru.database.postgres.url" to "jdbc:postgresql://db.local:5432/miru",
                                "miru.database.postgres.user" to "miru",
                                "miru.database.postgres.password" to pgPassword,
                                "miru.auth.mode" to "none",
                                "miru.leaderElection.enabled" to "true",
                                "miru.leaderElection.lockKey" to "9876543210",
                                "miru.leaderElection.retryIntervalSeconds" to "3",
                                "miru.leaderElection.healthCheckIntervalSeconds" to "15",
                            ),
                    ).shouldBeRight()
            fromHocon.leaderElection shouldBe
                LeaderElectionConfig(
                    enabled = true,
                    lockKey = 9_876_543_210L,
                    retryIntervalSeconds = 3,
                    healthCheckIntervalSeconds = 15,
                )

            val sqliteEnabled =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("LEADER_ELECTION_ENABLED" to "true")))
                    .shouldBeLeft()
            sqliteEnabled.fieldErrors shouldBe
                mapOf(
                    "LEADER_ELECTION_ENABLED" to
                        "requires DB_ENGINE=postgres (SQLite deployments must use Recreate or StatefulSet)",
                )

            val invalidValues =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "LEADER_ELECTION_ENABLED" to "maybe",
                                    "LEADER_ELECTION_LOCK_KEY" to "not-a-long",
                                ),
                            ),
                    ).shouldBeLeft()
            invalidValues.fieldErrors.keys shouldBe setOf("LEADER_ELECTION_ENABLED", "LEADER_ELECTION_LOCK_KEY")
        }

        test("parses and validates ARTWORK_CACHE_* settings with defaults and bounds") {
            val baseEnv =
                mapOf(
                    "AUTH_MODE" to "none",
                )
            val defaults = AppConfigLoader.load(env = baseEnv).shouldBeRight().artworkCache
            defaults.maxMegabytes shouldBe ArtworkCacheConfig.DEFAULT_MAX_MEGABYTES
            defaults.ttlSeconds shouldBe ArtworkCacheConfig.DEFAULT_TTL_SECONDS
            defaults.negativeTtlSeconds shouldBe ArtworkCacheConfig.DEFAULT_NEGATIVE_TTL_SECONDS
            defaults.diskMaxMegabytes shouldBe ArtworkCacheConfig.DEFAULT_DISK_MAX_MEGABYTES
            defaults.diskTtlSeconds shouldBe ArtworkCacheConfig.DEFAULT_DISK_TTL_SECONDS
            defaults.diskDir shouldBe null

            val custom =
                AppConfigLoader
                    .load(
                        env =
                            baseEnv +
                                mapOf(
                                    "ARTWORK_CACHE_MAX_MB" to "32",
                                    "ARTWORK_CACHE_TTL_SECONDS" to "3600",
                                    "ARTWORK_CACHE_NEGATIVE_TTL_SECONDS" to "120",
                                    "ARTWORK_CACHE_DISK_MAX_MB" to "256",
                                    "ARTWORK_CACHE_DISK_TTL_SECONDS" to "86400",
                                    "ARTWORK_CACHE_DISK_DIR" to "/var/cache/miru-art",
                                ),
                    ).shouldBeRight()
                    .artworkCache
            custom.maxMegabytes shouldBe 32
            custom.ttlSeconds shouldBe 3600
            custom.negativeTtlSeconds shouldBe 120
            custom.diskMaxMegabytes shouldBe 256
            custom.diskTtlSeconds shouldBe 86400
            custom.diskDir shouldBe "/var/cache/miru-art"

            val invalid =
                AppConfigLoader
                    .load(
                        env =
                            baseEnv +
                                mapOf(
                                    "ARTWORK_CACHE_MAX_MB" to "9999",
                                    "ARTWORK_CACHE_TTL_SECONDS" to "5",
                                    "ARTWORK_CACHE_NEGATIVE_TTL_SECONDS" to "-1",
                                    "ARTWORK_CACHE_DISK_MAX_MB" to "5000",
                                    "ARTWORK_CACHE_DISK_TTL_SECONDS" to "10",
                                ),
                    ).shouldBeLeft()
            invalid.fieldErrors shouldContainKey "ARTWORK_CACHE_MAX_MB"
            invalid.fieldErrors shouldContainKey "ARTWORK_CACHE_TTL_SECONDS"
            invalid.fieldErrors shouldContainKey "ARTWORK_CACHE_NEGATIVE_TTL_SECONDS"
            invalid.fieldErrors shouldContainKey "ARTWORK_CACHE_DISK_MAX_MB"
            invalid.fieldErrors shouldContainKey "ARTWORK_CACHE_DISK_TTL_SECONDS"
        }

        test("validates and normalizes MIRU_CORS_ALLOWED_ORIGINS entries (MRU-185)") {
            val env =
                baseSqliteEnv(
                    mapOf(
                        "MIRU_CORS_ALLOWED_ORIGINS" to
                            listOf(
                                "HTTP://LocalHost:5173",
                                "HTTPS://Miru.Example.COM:443",
                                "https://app.example.com:8443",
                                "http://[::1]:5173",
                                "http://127.0.0.1:80",
                            ).joinToString(", "),
                    ),
                )
            val config = AppConfigLoader.load(env = env).shouldBeRight()
            config.server.corsAllowedOrigins shouldBe
                listOf(
                    "http://localhost:5173",
                    "https://miru.example.com",
                    "https://app.example.com:8443",
                    "http://[::1]:5173",
                    "http://127.0.0.1",
                )

            CorsOrigin.parse("https://miru.example.com:443")!!.matches(CorsOrigin.parse("https://miru.example.com")!!) shouldBe true
            CorsOrigin.parse("http://miru.example.com")!!.matches(CorsOrigin.parse("https://miru.example.com")!!) shouldBe false
        }

        test("rejects wildcard, scheme-less, and malformed MIRU_CORS_ALLOWED_ORIGINS entries (MRU-185)") {
            val invalidValues =
                listOf(
                    "*",
                    "https://*",
                    "http://*",
                    "https://*.example.com",
                    "https://app.*.example.com",
                    "app.local",
                    "localhost:5173",
                    "//example.com",
                    "ftp://example.com",
                    "javascript:alert(1)",
                    "file:///etc/passwd",
                    "null",
                    "https://user@example.com",
                    "https://user:pass@example.com",
                    "https://@example.com",
                    "https://example.com/",
                    "https://example.com/api",
                    "https://example.com?foo=bar",
                    "https://example.com?",
                    "https://example.com#frag",
                    "https://example.com#",
                    "https://",
                    "http://:8080",
                    "https://example.com:",
                    "https://example.com:0",
                    "https://example.com:080",
                    "https://example.com:65536",
                    "https://example.com:abc",
                    "https://exam ple.com",
                    "https://example.com\\evil",
                    "https://.example.com",
                    "https://example.com.",
                    "https://a..example.com",
                    ",",
                    "https://good.example.com, *",
                    "https://good.example.com, app.local",
                )

            for (raw in invalidValues) {
                val err =
                    AppConfigLoader
                        .load(env = baseSqliteEnv(mapOf("MIRU_CORS_ALLOWED_ORIGINS" to raw)))
                        .shouldBeLeft()
                err.fieldErrors shouldContainKey "MIRU_CORS_ALLOWED_ORIGINS"
            }

            // HOCON fallback also rejects invalid origins
            val hoconErr =
                AppConfigLoader
                    .load(
                        env = baseSqliteEnv(),
                        hocon = ConfigSource.of("miru.server.corsAllowedOrigins" to "https://*"),
                    ).shouldBeLeft()
            hoconErr.fieldErrors shouldContainKey "MIRU_CORS_ALLOWED_ORIGINS"
        }

        test("validates SQLITE_PATH against control chars, :resource:, smuggled query params, and unknown file: URI params") {
            val validPaths =
                listOf(
                    "./data/miru.db",
                    ":memory:",
                    "file:miru_test?mode=memory&cache=shared",
                    "file:/tmp/miru.db?cache=shared&immutable=1",
                    "file:/tmp/miru.db",
                )
            for (path in validPaths) {
                val cfg =
                    AppConfigLoader
                        .load(env = baseSqliteEnv(mapOf("SQLITE_PATH" to path)))
                        .shouldBeRight()
                cfg.database.shouldBeInstanceOf<DatabaseConfig.Sqlite>().path shouldBe path
            }

            val invalidPaths =
                listOf(
                    "./data/miru.db\nfoo",
                    "./data/miru.db\rfoo",
                    "./data/miru.db\u0000",
                    ":resource:org/example/test.db",
                    "./data/miru.db?journal_mode=OFF",
                    "./data/miru.db;ATTACH DATABASE",
                    "file:/tmp/miru.db?vfs=unix-none",
                    "file:/tmp/miru.db?=invalid",
                )
            for (path in invalidPaths) {
                val err =
                    AppConfigLoader
                        .load(env = baseSqliteEnv(mapOf("SQLITE_PATH" to path)))
                        .shouldBeLeft()
                err.fieldErrors shouldContainKey "SQLITE_PATH"
            }
        }

        test("rejects control characters and disallowed pgJDBC parameters in DATABASE_URL and DATABASE_READ_URL") {
            val pgPassword = TestCredentials.password()
            val validPgEnv =
                baseSqliteEnv(
                    mapOf(
                        "DB_ENGINE" to "postgres",
                        "DATABASE_URL" to "jdbc:postgresql://pg-a:5432,pg-b:5432/miru?sslmode=require&currentSchema=miru",
                        "DATABASE_READ_URL" to "jdbc:postgresql://pg-ro:5432/miru?sslmode=verify-full&targetServerType=preferSecondary",
                        "DATABASE_USER" to "miru",
                        "DATABASE_PASSWORD" to pgPassword,
                    ),
                )
            AppConfigLoader.load(env = validPgEnv).shouldBeRight()

            val disallowedUrls =
                listOf(
                    "jdbc:postgresql://db.local:5432/miru?socketFactory=com.evil.Factory",
                    "jdbc:postgresql://db.local:5432/miru?sslmode=require&SOCKETFACTORYARG=x",
                    "jdbc:postgresql://db.local:5432/miru?sslfactory=com.evil.Ssl",
                    "jdbc:postgresql://db.local:5432/miru?sslfactoryarg=arg",
                    "jdbc:postgresql://db.local:5432/miru?sslpasswordcallback=com.evil.Cb",
                    "jdbc:postgresql://db.local:5432/miru?authenticationPluginClassName=com.evil.Auth",
                    "jdbc:postgresql://db.local:5432/miru?loggerFile=/tmp/pwn.log",
                    "jdbc:postgresql://db.local:5432/miru?options=-c%20statement_timeout=0",
                    "jdbc:postgresql://db.local:5432/miru?%73ocketFactory=com.evil.Factory",
                    "jdbc:postgresql://db.local:5432/miru\nfoo",
                )
            for (badUrl in disallowedUrls) {
                val primaryErr =
                    AppConfigLoader
                        .load(
                            env =
                                baseSqliteEnv(
                                    mapOf(
                                        "DB_ENGINE" to "postgres",
                                        "DATABASE_URL" to badUrl,
                                        "DATABASE_USER" to "miru",
                                        "DATABASE_PASSWORD" to pgPassword,
                                    ),
                                ),
                        ).shouldBeLeft()
                primaryErr.fieldErrors shouldContainKey "DATABASE_URL"

                val readErr =
                    AppConfigLoader
                        .load(
                            env =
                                baseSqliteEnv(
                                    mapOf(
                                        "DB_ENGINE" to "postgres",
                                        "DATABASE_URL" to "jdbc:postgresql://db.local:5432/miru",
                                        "DATABASE_READ_URL" to badUrl,
                                        "DATABASE_USER" to "miru",
                                        "DATABASE_PASSWORD" to pgPassword,
                                    ),
                                ),
                        ).shouldBeLeft()
                readErr.fieldErrors shouldContainKey "DATABASE_READ_URL"
            }
        }

        test("parses ENABLE_SEERR_INTEGRATION from env and HOCON and derives enabledFeatures()") {
            val defaultFeatures =
                setOf(
                    MiruFeature.NOTIFICATIONS,
                    MiruFeature.MEDIA_REQUESTS,
                    MiruFeature.MEDIA_REQUEST_TRIAGE,
                    MiruFeature.REPORTED_ISSUES,
                )
            val defaultConfig = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaultConfig.integrations.seerr.enabled shouldBe false
            defaultConfig.enabledFeatures() shouldBe defaultFeatures

            val hoconEnabled =
                ConfigSource.fromHoconString(
                    """
                    miru {
                      tautulliCompat { enabled = true }
                      integrations {
                        seerr { enabled = true }
                      }
                    }
                    """.trimIndent(),
                )
            val fromHocon = AppConfigLoader.load(env = baseSqliteEnv(), hocon = hoconEnabled).shouldBeRight()
            fromHocon.integrations.seerr.enabled shouldBe true
            fromHocon.tautulliCompat.enabled shouldBe true
            fromHocon.enabledFeatures() shouldBe
                (defaultFeatures + setOf(MiruFeature.TAUTULLI_COMPAT, MiruFeature.SEERR_INTEGRATION))

            val envOverridesHocon =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_SEERR_INTEGRATION" to "false",
                                    "ENABLE_TAUTULLI_COMPAT_API" to "false",
                                ),
                            ),
                        hocon = hoconEnabled,
                    ).shouldBeRight()
            envOverridesHocon.integrations.seerr.enabled shouldBe false
            envOverridesHocon.enabledFeatures() shouldBe defaultFeatures

            val envSeerrOnly =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("ENABLE_SEERR_INTEGRATION" to "true")))
                    .shouldBeRight()
            envSeerrOnly.integrations.seerr.enabled shouldBe true
            envSeerrOnly.enabledFeatures() shouldBe (defaultFeatures + MiruFeature.SEERR_INTEGRATION)

            val invalid =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("ENABLE_SEERR_INTEGRATION" to "yes")))
                    .shouldBeLeft()
            invalid.fieldErrors shouldContainKey "ENABLE_SEERR_INTEGRATION"
        }

        test("parses deployment notifications, requests, triage, issues, and declarative SEERR_* flags") {
            val defaultConfig = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaultConfig.notifications.enabled shouldBe true
            defaultConfig.requests.enabled shouldBe true
            defaultConfig.requests.allowTriage shouldBe true
            defaultConfig.issues.enabled shouldBe true

            // Turning ENABLE_MEDIA_REQUESTS=false also drops MEDIA_REQUEST_TRIAGE from enabledFeatures()
            val disabled =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_NOTIFICATIONS" to "false",
                                    "ENABLE_MEDIA_REQUESTS" to "false",
                                    "MEDIA_REQUESTS_ALLOW_TRIAGE" to "true",
                                    "ENABLE_REPORTED_ISSUES" to "false",
                                ),
                            ),
                    ).shouldBeRight()
            disabled.notifications.enabled shouldBe false
            disabled.requests.enabled shouldBe false
            disabled.issues.enabled shouldBe false
            disabled.enabledFeatures() shouldBe emptySet()

            // Declarative Seerr config with secret redaction when ENABLE_SEERR_INTEGRATION=true
            val seerrKey = TestCredentials.apiKey(prefix = "seerr")
            val declared =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_SEERR_INTEGRATION" to "true",
                                    "SEERR_URL" to "http://seerr.svc:5055/",
                                    "SEERR_API_KEY" to seerrKey,
                                    "SEERR_EXTERNAL_URL" to "https://requests.example.com/",
                                    "SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS" to "true",
                                    "SEERR_REQUESTS_ENABLED" to "true",
                                    "SEERR_ISSUES_ENABLED" to "false",
                                ),
                            ),
                    ).shouldBeRight()
            declared.integrations.seerr.enabled shouldBe true
            declared.integrations.seerr.isDeclared shouldBe true
            declared.integrations.seerr.url shouldBe "http://seerr.svc:5055"
            declared.integrations.seerr.externalUrl shouldBe "https://requests.example.com"
            declared.integrations.seerr.showExternalUrlToViewers shouldBe true
            declared.integrations.seerr.requestsEnabled shouldBe true
            declared.integrations.seerr.issuesEnabled shouldBe false
            declared.toString() shouldNotContain seerrKey
            val declaredIntegration = declared.integrations.declaredIntegrations().values.single()
            declaredIntegration.baseUrl shouldBe "http://seerr.svc:5055"
            declaredIntegration.secret shouldBe seerrKey
            declaredIntegration.enabled shouldBe true
            declaredIntegration.toString() shouldNotContain seerrKey

            // Fail-fast validations on declarative Seerr env vars
            AppConfigLoader
                .load(
                    env =
                        baseSqliteEnv(
                            mapOf(
                                "ENABLE_SEERR_INTEGRATION" to "true",
                                "SEERR_URL" to "http://seerr.svc:5055",
                            ),
                        ),
                ).shouldBeLeft()
                .fieldErrors shouldContainKey "SEERR_API_KEY"

            AppConfigLoader
                .load(
                    env =
                        baseSqliteEnv(
                            mapOf(
                                "ENABLE_SEERR_INTEGRATION" to "true",
                                "SEERR_API_KEY" to seerrKey,
                            ),
                        ),
                ).shouldBeLeft()
                .fieldErrors shouldContainKey "SEERR_URL"

            AppConfigLoader
                .load(
                    env =
                        baseSqliteEnv(
                            mapOf(
                                "ENABLE_SEERR_INTEGRATION" to "false",
                                "SEERR_URL" to "http://seerr.svc:5055",
                                "SEERR_API_KEY" to seerrKey,
                            ),
                        ),
                ).shouldBeLeft()
                .fieldErrors shouldContainKey "SEERR_URL"

            AppConfigLoader
                .load(
                    env =
                        baseSqliteEnv(
                            mapOf(
                                "ENABLE_SEERR_INTEGRATION" to "true",
                                "SEERR_URL" to "http://seerr.svc:5055",
                                "SEERR_API_KEY" to seerrKey,
                                "SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS" to "true",
                            ),
                        ),
                ).shouldBeLeft()
                .fieldErrors shouldContainKey "SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS"

            AppConfigLoader
                .load(
                    env =
                        baseSqliteEnv(
                            mapOf(
                                "ENABLE_SEERR_INTEGRATION" to "true",
                                "SEERR_URL" to "http://user:pass@seerr.svc:5055",
                                "SEERR_API_KEY" to seerrKey,
                            ),
                        ),
                ).shouldBeLeft()
                .fieldErrors shouldContainKey "SEERR_URL"
        }

        test("parses ENABLE_MUSIC and ENABLE_LIVE_TV flags and gates declared server types") {
            val defaultFeatures =
                setOf(
                    MiruFeature.NOTIFICATIONS,
                    MiruFeature.MEDIA_REQUESTS,
                    MiruFeature.MEDIA_REQUEST_TRIAGE,
                    MiruFeature.REPORTED_ISSUES,
                )
            val defaults = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaults.mediaServers.features.music shouldBe false
            defaults.mediaServers.features.liveTv shouldBe false
            defaults.enabledFeatures() shouldBe defaultFeatures

            val hocon =
                ConfigSource.fromHoconString(
                    """
                    miru {
                      mediaServers {
                        features {
                          music { enabled = true }
                          liveTv { enabled = true }
                        }
                      }
                    }
                    """.trimIndent(),
                )
            val fromHocon = AppConfigLoader.load(env = baseSqliteEnv(), hocon = hocon).shouldBeRight()
            fromHocon.mediaServers.features.music shouldBe true
            fromHocon.mediaServers.features.liveTv shouldBe true
            fromHocon.enabledFeatures() shouldBe (defaultFeatures + setOf(MiruFeature.MUSIC, MiruFeature.LIVE_TV))

            // Rejects disabled music/live TV server types with actionable env flag error
            val naviUsername = TestCredentials.username(prefix = "navi")
            val naviCred = TestCredentials.password()
            val subsonicApiKey = TestCredentials.apiKey(prefix = "sub")
            val disabledMusic =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MEDIA_SERVER_NAVI_TYPE" to "navidrome",
                                    "MEDIA_SERVER_NAVI_URL" to "http://navidrome:4533",
                                    "MEDIA_SERVER_NAVI_USERNAME" to naviUsername,
                                    "MEDIA_SERVER_NAVI_PASSWORD" to naviCred,
                                ),
                            ),
                    ).shouldBeLeft()
            disabledMusic.fieldErrors["MEDIA_SERVER_NAVI_TYPE"].orEmpty() shouldContain "ENABLE_MUSIC=true"

            val disabledLiveTv =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MEDIA_SERVER_TV_TYPE" to "dispatcharr",
                                    "MEDIA_SERVER_TV_URL" to "http://dispatcharr:9191",
                                    "MEDIA_SERVER_TV_TOKEN" to TestCredentials.token(),
                                ),
                            ),
                    ).shouldBeLeft()
            disabledLiveTv.fieldErrors["MEDIA_SERVER_TV_TYPE"].orEmpty() shouldContain "ENABLE_LIVE_TV=true"

            // Accepts username/password and token auth when ENABLE_MUSIC=true
            val enabledMusic =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_MUSIC" to "true",
                                    "MEDIA_SERVER_NAVI_TYPE" to "navidrome",
                                    "MEDIA_SERVER_NAVI_URL" to "http://navidrome:4533",
                                    "MEDIA_SERVER_NAVI_USERNAME" to naviUsername,
                                    "MEDIA_SERVER_NAVI_PASSWORD" to naviCred,
                                    "MEDIA_SERVER_SUB_TYPE" to "opensubsonic",
                                    "MEDIA_SERVER_SUB_URL" to "http://gonic:4747",
                                    "MEDIA_SERVER_SUB_TOKEN" to subsonicApiKey,
                                ),
                            ),
                    ).shouldBeRight()
            enabledMusic.mediaServers.servers.size shouldBe 2
            val navi = enabledMusic.mediaServers.servers.first { it.key == "NAVI" }
            navi.credentials shouldBe
                app.hononeko.miru.adapter.ServerCredentials
                    .UsernamePassword(naviUsername, naviCred)
            enabledMusic.toString() shouldNotContain naviCred
            enabledMusic.toString() shouldNotContain subsonicApiKey

            // Rejects mixing TOKEN with USERNAME/PASSWORD
            val mixedCreds =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_MUSIC" to "true",
                                    "MEDIA_SERVER_NAVI_TYPE" to "navidrome",
                                    "MEDIA_SERVER_NAVI_URL" to "http://navidrome:4533",
                                    "MEDIA_SERVER_NAVI_TOKEN" to TestCredentials.token(),
                                    "MEDIA_SERVER_NAVI_USERNAME" to naviUsername,
                                    "MEDIA_SERVER_NAVI_PASSWORD" to TestCredentials.password(),
                                ),
                            ),
                    ).shouldBeLeft()
            mixedCreds.fieldErrors shouldContainKey "MEDIA_SERVER_NAVI_TOKEN"

            // Rejects USERNAME/PASSWORD on token-only providers (e.g. plex)
            val unsupportedUserPass =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "MEDIA_SERVER_HOME_TYPE" to "plex",
                                    "MEDIA_SERVER_HOME_URL" to "http://plex:32400",
                                    "MEDIA_SERVER_HOME_USERNAME" to naviUsername,
                                    "MEDIA_SERVER_HOME_PASSWORD" to TestCredentials.password(),
                                ),
                            ),
                    ).shouldBeLeft()
            unsupportedUserPass.fieldErrors shouldContainKey "MEDIA_SERVER_HOME_USERNAME"

            // Rejects unimplemented nodecasttv server type even when ENABLE_LIVE_TV=true
            val unsupportedNodecast =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_LIVE_TV" to "true",
                                    "MEDIA_SERVER_NC_TYPE" to "nodecasttv",
                                    "MEDIA_SERVER_NC_URL" to "http://nodecasttv:3000",
                                    "MEDIA_SERVER_NC_TOKEN" to TestCredentials.token(),
                                ),
                            ),
                    ).shouldBeLeft()
            unsupportedNodecast.fieldErrors shouldContainKey "MEDIA_SERVER_NC_TYPE"

            // Rejects invalid boolean values
            val badFlags =
                AppConfigLoader
                    .load(
                        env =
                            baseSqliteEnv(
                                mapOf(
                                    "ENABLE_MUSIC" to "yep",
                                    "ENABLE_LIVE_TV" to "nope",
                                ),
                            ),
                    ).shouldBeLeft()
            badFlags.fieldErrors shouldContainKey "ENABLE_MUSIC"
            badFlags.fieldErrors shouldContainKey "ENABLE_LIVE_TV"
        }

        test("loads MIRU_IMAGE_LIB_PATH via env and HOCON fallback and rejects control characters") {
            val defaultConfig = AppConfigLoader.load(env = baseSqliteEnv()).shouldBeRight()
            defaultConfig.artworkCache.imageLibPath shouldBe null

            val fromHocon =
                AppConfigLoader
                    .load(
                        env = baseSqliteEnv(),
                        hocon = ConfigSource.of("miru.artworkCache.imageLibPath" to " /custom/hocon/libmiru_img.so "),
                    ).shouldBeRight()
            fromHocon.artworkCache.imageLibPath shouldBe "/custom/hocon/libmiru_img.so"

            val envOverridesHocon =
                AppConfigLoader
                    .load(
                        env = baseSqliteEnv(mapOf("MIRU_IMAGE_LIB_PATH" to " /custom/env/libmiru_img.so ")),
                        hocon = ConfigSource.of("miru.artworkCache.imageLibPath" to "/custom/hocon/libmiru_img.so"),
                    ).shouldBeRight()
            envOverridesHocon.artworkCache.imageLibPath shouldBe "/custom/env/libmiru_img.so"

            val controlCharErr =
                AppConfigLoader
                    .load(env = baseSqliteEnv(mapOf("MIRU_IMAGE_LIB_PATH" to "/opt/miru/\nlibmiru_img.so")))
                    .shouldBeLeft()
            controlCharErr.fieldErrors shouldContainKey "MIRU_IMAGE_LIB_PATH"

            MiruFeature.TAUTULLI_COMPAT.disabledError().message shouldBe "Tautulli compatibility API is disabled"
            MiruFeature.SEERR_INTEGRATION.disabledError().message shouldBe "Seerr integration is disabled"
        }
    })
