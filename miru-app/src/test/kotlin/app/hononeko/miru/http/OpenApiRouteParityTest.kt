package app.hononeko.miru.http

import app.hononeko.miru.http.auth.MountedApiRoute
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.http.auth.inspectMountedApiRoutes
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.IntegrationsConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.config.SeerrIntegrationConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliCompatConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.createServerRuntime
import app.hononeko.miru.installProductionMiruModule
import app.hononeko.miru.persistence.DatabaseFactory
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.ktor.server.testing.testApplication
import java.nio.file.Files

private val OPENAPI_HTTP_METHODS = setOf("get", "post", "put", "patch", "delete", "head", "options")

/**
 * Parses top-level `paths:` entries and their HTTP methods from OpenAPI 3.x YAML without adding
 * an external YAML library solely for tests.
 */
internal fun parseOpenApiSpecRoutes(yamlText: String): Set<MountedApiRoute> {
    val routes = linkedSetOf<MountedApiRoute>()
    var inPaths = false
    var currentPath: String? = null

    for (rawLine in yamlText.lineSequence()) {
        val line = rawLine.trimEnd()
        if (line == "paths:") {
            inPaths = true
            continue
        }
        if (!inPaths) continue
        if (line.isNotEmpty() && !line.startsWith(" ") && !line.startsWith("#")) {
            break
        }
        val trimmed = line.trimStart()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

        val indent = line.length - trimmed.length
        if (indent == 2 && trimmed.endsWith(":")) {
            currentPath = trimmed.dropLast(1).trim().trim('\'', '"')
        } else if (indent == 4 && currentPath != null && trimmed.endsWith(":")) {
            val method = trimmed.dropLast(1).trim().lowercase()
            if (method in OPENAPI_HTTP_METHODS) {
                routes += MountedApiRoute(method = method.uppercase(), path = currentPath)
            }
        }
    }
    return routes
}

/**
 * Verifies exact 1:1 parity between every `/api/v1` `(HttpMethod, path)` registered on Ktor's
 * production routing tree and `miru-api/src/main/resources/openapi/openapi.yaml` so neither
 * undocumented backend routes nor phantom spec entries can drift unnoticed in CI.
 */
class OpenApiRouteParityTest :
    FunSpec({
        test("every mounted /api/v1 route matches openapi.yaml with zero undocumented or phantom entries") {
            val specYaml =
                requireNotNull(OpenApiRouteParityTest::class.java.getResourceAsStream("/openapi/openapi.yaml")) {
                    "Missing /openapi/openapi.yaml classpath resource"
                }.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val specRoutes = parseOpenApiSpecRoutes(specYaml)
            val specApiV1Routes = specRoutes.filter { it.path.startsWith("/api/v1") }.toSet()
            specApiV1Routes.shouldNotBeEmpty()

            val dir = Files.createTempDirectory("miru-openapi-parity-test-")
            val dbPath = dir.resolve("parity.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val appConfig =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 0),
                    database = DatabaseConfig.Sqlite(dbPath),
                    session = SessionConfig(),
                    auth =
                        AuthConfig(
                            mode = AuthMode.LOCAL,
                            sessionSecret = TestCredentials.sessionSecret(),
                            allowLocalLogin = true,
                            oidc =
                                OidcConfig(
                                    enabled = true,
                                    issuerUrl = "https://idp.miru.test",
                                    clientId = "miru-client",
                                    clientSecret = TestCredentials.token(prefix = "oidc"),
                                    redirectUri = "https://miru.local/api/v1/auth/oidc/callback",
                                    adminGroups = setOf("admins"),
                                ),
                        ),
                    tautulliCompat = TautulliCompatConfig(enabled = true),
                    metrics = MetricsConfig(enabled = true, host = "127.0.0.1", port = 0),
                    tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("imports").toString()),
                    integrations = IntegrationsConfig(seerr = SeerrIntegrationConfig(enabled = true)),
                )
            val runtime =
                createServerRuntime(
                    appConfig = appConfig,
                    appVersion = "test-openapi-parity",
                    databaseHandle = handle,
                ).shouldBeRight()

            try {
                lateinit var mountedRoutes: List<MountedApiRoute>
                testApplication {
                    application {
                        installProductionMiruModule(
                            appConfig = appConfig,
                            appVersion = "test-openapi-parity",
                            authRuntime = runtime.authRuntime,
                            coreRuntime = runtime.coreRuntime,
                            analyticsRuntime = runtime.analyticsRuntime,
                            importRuntime = runtime.importRuntime,
                            integrationRuntime = runtime.integrationRuntime,
                        )
                        mountedRoutes = inspectMountedApiRoutes(this)
                    }
                    startApplication()
                }

                val mountedApiV1List = mountedRoutes.filter { it.path.startsWith("/api/v1") }
                val duplicateMounted =
                    mountedApiV1List
                        .groupingBy { it }
                        .eachCount()
                        .filterValues { it > 1 }
                        .keys
                        .sortedBy { "${it.path} ${it.method}" }
                withClue("Duplicate /api/v1 routes registered in Ktor:\n${duplicateMounted.joinToString("\n")}") {
                    duplicateMounted.shouldBeEmpty()
                }

                val mountedApiV1Routes = mountedApiV1List.toSet()
                val undocumentedInOpenApi =
                    (mountedApiV1Routes - specApiV1Routes).sortedBy { "${it.path} ${it.method}" }
                val phantomInOpenApi =
                    (specApiV1Routes - mountedApiV1Routes).sortedBy { "${it.path} ${it.method}" }

                withClue(
                    buildString {
                        if (undocumentedInOpenApi.isNotEmpty()) {
                            appendLine("Mounted /api/v1 routes missing from openapi.yaml:")
                            undocumentedInOpenApi.forEach { appendLine("  + ${it.method} ${it.path}") }
                        }
                        if (phantomInOpenApi.isNotEmpty()) {
                            appendLine("Phantom /api/v1 routes in openapi.yaml not mounted by Ktor:")
                            phantomInOpenApi.forEach { appendLine("  - ${it.method} ${it.path}") }
                        }
                    },
                ) {
                    undocumentedInOpenApi.shouldBeEmpty()
                    phantomInOpenApi.shouldBeEmpty()
                    mountedApiV1Routes shouldBe specApiV1Routes
                }

                // Also verify /tautulli compat routes match openapi.yaml
                val mountedTautulliRoutes = mountedRoutes.filter { it.path.startsWith("/tautulli/") }.toSet()
                val specTautulliRoutes = specRoutes.filter { it.path.startsWith("/tautulli/") }.toSet()
                mountedTautulliRoutes shouldBe specTautulliRoutes

                // Verify every mounted /api/v1 route has a manifest entry and passes recursive SerialDescriptor parity
                val manifest = buildOpenApiRouteManifest()
                val missingFromManifest =
                    (mountedApiV1Routes - manifest.keys).sortedBy { "${it.path} ${it.method}" }
                val phantomInManifest =
                    (manifest.keys - mountedApiV1Routes).sortedBy { "${it.path} ${it.method}" }
                withClue(
                    buildString {
                        if (missingFromManifest.isNotEmpty()) {
                            appendLine("Mounted /api/v1 routes missing from OpenApiRouteManifest:")
                            missingFromManifest.forEach { appendLine("  + ${it.method} ${it.path}") }
                        }
                        if (phantomInManifest.isNotEmpty()) {
                            appendLine("Phantom entries in OpenApiRouteManifest not mounted by Ktor:")
                            phantomInManifest.forEach { appendLine("  - ${it.method} ${it.path}") }
                        }
                    },
                ) {
                    missingFromManifest.shouldBeEmpty()
                    phantomInManifest.shouldBeEmpty()
                }

                val schemaErrors =
                    OpenApiSchemaParityValidator(specYaml).validateAll(
                        routeManifest = manifest,
                        wireValueEnums = buildWireValueEnumsManifest(),
                        sseEventSchemas = buildSseEventSchemasManifest(),
                    )
                withClue("OpenAPI schema parity mismatches (${schemaErrors.size}):\n${schemaErrors.joinToString("\n")}") {
                    schemaErrors.shouldBeEmpty()
                }
            } finally {
                cleanupOnStartupFailure(
                    bundles = runtime.bundles,
                    leaderElectionCoordinator = runtime.leaderElectionCoordinator,
                )
                dir.toFile().deleteRecursively()
            }
        }

        test("inspectMountedApiRoutes handles empty application and parseOpenApiSpecRoutes extracts quoted/unquoted paths") {
            testApplication {
                application {
                    inspectMountedApiRoutes(this).shouldBeEmpty()
                }
                startApplication()
            }

            val sampleYaml =
                """
                openapi: 3.1.0
                paths:
                  # comment inside paths
                  /api/v1/items:
                    get:
                      summary: List
                    post:
                      summary: Create
                  '/api/v1/items/{id}':
                    delete:
                      summary: Remove
                components:
                  schemas: {}
                """.trimIndent()
            parseOpenApiSpecRoutes(sampleYaml) shouldBe
                setOf(
                    MountedApiRoute("GET", "/api/v1/items"),
                    MountedApiRoute("POST", "/api/v1/items"),
                    MountedApiRoute("DELETE", "/api/v1/items/{id}"),
                )
        }
    })
