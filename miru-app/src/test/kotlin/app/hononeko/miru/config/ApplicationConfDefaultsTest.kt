package app.hononeko.miru.config

import app.hononeko.miru.auth.TestCredentials
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class ApplicationConfDefaultsTest :
    FunSpec({
        val validSecret = TestCredentials.sessionSecret(seed = "app-conf-defaults")

        test("application.conf avoids duplicating Kotlin defaults and preserves AUTH_MODE=oidc auto-enable") {
            val source = ConfigSource.fromClasspathResource("application.conf").shouldNotBeNull()

            val fromKotlinOnly = AppConfigLoader.load(env = mapOf("AUTH_SESSION_SECRET" to validSecret), hocon = null).shouldBeRight()
            val fromClasspathHocon =
                AppConfigLoader.load(env = mapOf("AUTH_SESSION_SECRET" to validSecret), hocon = source).shouldBeRight()
            fromClasspathHocon shouldBe fromKotlinOnly

            // AUTH_MODE=oidc without explicit OIDC_ENABLED must auto-enable OIDC
            // (not be shadowed by a duplicate default in application.conf).
            val oidcAutoEnabled =
                AppConfigLoader
                    .load(
                        env =
                            mapOf(
                                "AUTH_MODE" to "oidc",
                                "AUTH_SESSION_SECRET" to validSecret,
                                "OIDC_ISSUER_URL" to "https://sso.example.com/application/o/miru",
                                "OIDC_CLIENT_ID" to "miru-client",
                                "OIDC_REDIRECT_URI" to "https://miru.example.com/api/v1/auth/oidc/callback",
                                "OIDC_ADMIN_GROUPS" to "miru-admins",
                            ),
                        hocon = source,
                    ).shouldBeRight()
            oidcAutoEnabled.auth.oidc.enabled shouldBe true
        }

        test("application.conf documents every miru.* HOCON key path read by AppConfigLoader") {
            class RecordingConfigSource : ConfigSource {
                val accessedPaths = linkedSetOf<String>()

                override fun stringOrNull(path: String): String? {
                    accessedPaths.add(path)
                    return null
                }
            }

            val sqliteRecorder = RecordingConfigSource()
            AppConfigLoader.load(env = mapOf("AUTH_SESSION_SECRET" to validSecret), hocon = sqliteRecorder).shouldBeRight()

            val postgresRecorder = RecordingConfigSource()
            AppConfigLoader
                .load(
                    env =
                        mapOf(
                            "DB_ENGINE" to "postgres",
                            "DATABASE_URL" to "jdbc:postgresql://db.local:5432/miru",
                            "DATABASE_USER" to "miru",
                            "DATABASE_PASSWORD" to TestCredentials.password(),
                            "AUTH_MODE" to "none",
                        ),
                    hocon = postgresRecorder,
                ).shouldBeRight()

            val expectedPaths = sqliteRecorder.accessedPaths + postgresRecorder.accessedPaths
            val rawText =
                requireNotNull(ApplicationConfDefaultsTest::class.java.getResourceAsStream("/application.conf")) {
                    "Missing /application.conf classpath resource"
                }.bufferedReader(Charsets.UTF_8).use { it.readText() }

            // Uncomment every `# ` block/entry line inside `miru { ... }` to verify exact HOCON key parity
            val uncommented =
                rawText
                    .lineSequence()
                    .map { line ->
                        if (line.trimStart().startsWith("# ") && !line.startsWith("#")) {
                            line.replaceFirst("# ", "")
                        } else {
                            line
                        }
                    }.joinToString("\n")
            val parsedTemplate = ConfigSource.fromHoconString(uncommented)
            val missingPaths = expectedPaths.filter { parsedTemplate.stringOrNull(it) == null }.sorted()
            withClue("application.conf template is missing HOCON key(s): ${missingPaths.joinToString(", ")}") {
                missingPaths shouldBe emptyList()
            }
        }

        test("HOCON overrides apply for unquoted URLs and yield to environment variables") {
            val customHocon =
                ConfigSource.fromHoconString(
                    """
                    miru {
                      server {
                        port = 9091
                      }
                      mediaServers {
                        plexTvBaseUrl = https://proxy.plex.local:8443 // trailing comment
                      }
                      artworkCache {
                        imageLibPath = /custom/libmiru_img.so
                      }
                    }
                    """.trimIndent(),
                )

            val loaded = AppConfigLoader.load(env = mapOf("AUTH_SESSION_SECRET" to validSecret), hocon = customHocon).shouldBeRight()
            loaded.server.port shouldBe 9091
            loaded.mediaServers.plexTvBaseUrl shouldBe "https://proxy.plex.local:8443"
            loaded.artworkCache.imageLibPath shouldBe "/custom/libmiru_img.so"

            val envWins =
                AppConfigLoader
                    .load(
                        env =
                            mapOf(
                                "AUTH_SESSION_SECRET" to validSecret,
                                "MIRU_PORT" to "8088",
                                "PLEX_TV_BASE_URL" to "https://override.plex.local",
                            ),
                        hocon = customHocon,
                    ).shouldBeRight()
            envWins.server.port shouldBe 8088
            envWins.mediaServers.plexTvBaseUrl shouldBe "https://override.plex.local"
        }
    })
