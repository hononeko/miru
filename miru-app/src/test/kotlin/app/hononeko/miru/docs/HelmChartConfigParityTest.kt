package app.hononeko.miru.docs

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.AppConfigLoader
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path

/**
 * Container-image-baked env vars intentionally omitted from Helm `values.yaml` (set in `Dockerfile`
 * and still overridable via `extraEnv` for custom images).
 */
private val HELM_CONTAINER_BAKED_ALLOWLIST: Set<String> =
    setOf(
        "STATIC_WEB_DIR",
        "MIRU_IMAGE_LIB_PATH",
    )

private val EXPECTED_DECLARED_MEDIA_SERVER_SUFFIXES: List<String> =
    listOf(
        "TYPE",
        "URL",
        "TOKEN",
        "USERNAME",
        "PASSWORD",
        "NAME",
        "SLUG",
        "EXTERNAL_URL",
        "POLL_INTERVAL_SECONDS",
        "REQUEST_TIMEOUT_SECONDS",
        "WEBSOCKET_ENABLED",
        "CLIENT_IDENTIFIER",
        "ALLOW_SELF_LINKING",
    )

/**
 * Automated parity test verifying that every operational environment variable read by
 * [AppConfigLoader] and `logback.xml` is mapped in the Miru Helm chart (`charts/miru/`), and
 * that no stale or unknown env vars linger in `configmap.yaml` or `secret.yaml`.
 */
class HelmChartConfigParityTest :
    FunSpec({
        val validSecret = TestCredentials.sessionSecret(seed = "helm-parity")

        test("charts/miru templates map every operational AppConfig and logback env var with zero drift") {
            class RecordingEnvMap(
                private val delegate: Map<String, String>,
            ) : java.util.AbstractMap<String, String>() {
                val accessedKeys = linkedSetOf<String>()

                override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
                    get() = delegate.toMutableMap().entries

                override fun get(key: String): String? {
                    accessedKeys.add(key)
                    return delegate[key]
                }
            }

            val sqliteEnv =
                RecordingEnvMap(
                    mapOf(
                        "AUTH_SESSION_SECRET" to validSecret,
                        "AUTH_MODE" to "local",
                        "OIDC_ENABLED" to "true",
                        "OIDC_ISSUER_URL" to "https://sso.example.com/application/o/miru",
                        "OIDC_CLIENT_ID" to "miru-client",
                        "OIDC_REDIRECT_URI" to "https://miru.example.com/api/v1/auth/oidc/callback",
                        "OIDC_ADMIN_GROUPS" to "miru-admins",
                    ),
                )
            AppConfigLoader.load(env = sqliteEnv).shouldBeRight()

            val postgresEnv =
                RecordingEnvMap(
                    mapOf(
                        "DB_ENGINE" to "postgres",
                        "DATABASE_URL" to "jdbc:postgresql://db.local:5432/miru",
                        "DATABASE_USER" to "miru",
                        "DATABASE_PASSWORD" to TestCredentials.password(),
                        "AUTH_MODE" to "none",
                    ),
                )
            AppConfigLoader.load(env = postgresEnv).shouldBeRight()

            // PORT is the fallback env key for MIRU_PORT.
            val runtimeAppConfigKeys = (sqliteEnv.accessedKeys + postgresEnv.accessedKeys) - "PORT"
            val logbackXml =
                requireNotNull(HelmChartConfigParityTest::class.java.getResourceAsStream("/logback.xml")) {
                    "Missing /logback.xml classpath resource"
                }.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val logbackKeys =
                Regex("""\$\{([A-Z][A-Z0-9_]*):-""")
                    .findAll(logbackXml)
                    .map { it.groupValues[1] }
                    .toSet()

            val allSupportedVars = runtimeAppConfigKeys + logbackKeys
            val expectedHelmVars = allSupportedVars - HELM_CONTAINER_BAKED_ALLOWLIST

            val configMapText = Files.readString(Path.of("charts/miru/templates/configmap.yaml"))
            val secretText = Files.readString(Path.of("charts/miru/templates/secret.yaml"))

            val configMapVars =
                Regex("""(?m)^\s+([A-Z][A-Z0-9_]+):""")
                    .findAll(configMapText)
                    .map { it.groupValues[1] }
                    .toSet()
            val secretVars =
                Regex(""""([A-Z][A-Z0-9_]+)"""")
                    .findAll(secretText)
                    .map { it.groupValues[1] }
                    .filterNot { it.startsWith("MEDIA_SERVER_") }
                    .toSet()
            val actualHelmVars = configMapVars + secretVars

            val missingInHelm = (expectedHelmVars - actualHelmVars).sorted()
            val unknownInHelm = (actualHelmVars - allSupportedVars).sorted()

            withClue(
                buildString {
                    if (missingInHelm.isNotEmpty()) {
                        appendLine("Operational env vars missing from charts/miru/templates/{configmap,secret}.yaml:")
                        missingInHelm.forEach { appendLine("  - $it") }
                    }
                    if (unknownInHelm.isNotEmpty()) {
                        appendLine("Unknown/stale env vars present in charts/miru/templates/{configmap,secret}.yaml:")
                        unknownInHelm.forEach { appendLine("  + $it") }
                    }
                },
            ) {
                missingInHelm.shouldBeEmpty()
                unknownInHelm.shouldBeEmpty()
                actualHelmVars shouldBe expectedHelmVars
            }

            // Verify every keyed MEDIA_SERVER_<KEY>_* suffix is also rendered by ConfigMap or Secret
            val combinedTemplates = configMapText + "\n" + secretText
            for (suffix in EXPECTED_DECLARED_MEDIA_SERVER_SUFFIXES) {
                withClue("Helm templates must render MEDIA_SERVER_<KEY>_$suffix") {
                    Regex("""MEDIA_SERVER_(?:\{\{\s*\${'$'}k\s*}}|%s)_$suffix""").containsMatchIn(combinedTemplates) shouldBe true
                }
            }
        }

        test("charts/miru values.yaml and values.schema.json expose all operational sections and preserve edge tag placeholder") {
            val valuesYaml = Files.readString(Path.of("charts/miru/values.yaml"))
            val schemaJson = Files.readString(Path.of("charts/miru/values.schema.json"))

            valuesYaml shouldContain """tag: "edge""""
            val expectedYamlKeys =
                listOf(
                    "maxHeaderSizeBytes:",
                    "statsCache:",
                    "readPoolSize:",
                    "brinIndexEnabled:",
                    "lockKey:",
                    "retryIntervalSeconds:",
                    "healthCheckIntervalSeconds:",
                    "doNotTrack:",
                )
            for (token in expectedYamlKeys) {
                withClue("charts/miru/values.yaml must declare $token") {
                    valuesYaml shouldContain token
                }
            }
            val expectedSchemaKeys =
                listOf(
                    "\"maxHeaderSizeBytes\"",
                    "\"statsCache\"",
                    "\"readPoolSize\"",
                    "\"brinIndexEnabled\"",
                    "\"lockKey\"",
                    "\"retryIntervalSeconds\"",
                    "\"healthCheckIntervalSeconds\"",
                    "\"doNotTrack\"",
                )
            for (token in expectedSchemaKeys) {
                withClue("charts/miru/values.schema.json must validate $token") {
                    schemaJson shouldContain token
                }
            }
        }
    })
