package app.hononeko.miru

import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.TautulliImportConfig
import app.hononeko.miru.config.UpdateCheckConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files

class ProductionServerWiringTest :
    FunSpec({
        test("createServerRuntime wires library exclusion and library bundle routes into production buildMainServer") {
            val dir = Files.createTempDirectory("miru-prod-wiring-test-")
            val dbPath = dir.resolve("wiring.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val httpClient = HttpClient(OkHttp)
            var serverStarted = false
            var runtime: ServerRuntime? = null
            try {
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        metrics = MetricsConfig(enabled = false),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                    )
                val createdRuntime =
                    createServerRuntime(
                        appConfig = appConfig,
                        appVersion = "test-prod-wiring",
                        databaseHandle = handle,
                    ).shouldBeRight()
                runtime = createdRuntime

                // Seed after runtime creation so no live media server adapter attempts outbound I/O on startup.
                val serverId = "srv-wiring-test"
                createdRuntime.persistenceRuntime.mediaServerRepository
                    .upsert(
                        MediaServerRecord(
                            id = serverId,
                            slug = serverId,
                            name = "Wiring Test Server",
                            serverType = "PLEX",
                            machineId = "mach-wiring-test",
                            baseUrl = "http://127.0.0.1:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                createdRuntime.server.start(wait = false)
                serverStarted = true
                val baseUrl = "http://127.0.0.1:${createdRuntime.server.engine.resolvedConnectors().first().port}"

                val bundlesResponse = httpClient.get("$baseUrl/api/v1/admin/library-bundles")
                bundlesResponse.status shouldBe HttpStatusCode.OK
                bundlesResponse.bodyAsText() shouldContain "\"bundles\""

                val suggestionsResponse = httpClient.get("$baseUrl/api/v1/admin/library-bundles/suggestions")
                suggestionsResponse.status shouldBe HttpStatusCode.OK
                suggestionsResponse.bodyAsText() shouldContain "\"suggestions\""

                val createBundleResponse =
                    httpClient.post("$baseUrl/api/v1/admin/library-bundles") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"name":"","members":[]}""")
                    }
                createBundleResponse.status shouldBe HttpStatusCode.BadRequest

                val patchBundleResponse =
                    httpClient.patch("$baseUrl/api/v1/admin/library-bundles/missing-bundle") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"name":"Renamed"}""")
                    }
                patchBundleResponse.status shouldBe HttpStatusCode.NotFound
                patchBundleResponse.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                val deleteBundleResponse = httpClient.delete("$baseUrl/api/v1/admin/library-bundles/missing-bundle")
                deleteBundleResponse.status shouldBe HttpStatusCode.NotFound
                deleteBundleResponse.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                val serverLibrariesResponse = httpClient.get("$baseUrl/api/v1/admin/servers/$serverId/libraries")
                serverLibrariesResponse.status shouldBe HttpStatusCode.OK
                serverLibrariesResponse.bodyAsText() shouldContain "\"libraries\""

                val updateExcludedResponse =
                    httpClient.put("$baseUrl/api/v1/admin/servers/$serverId/excluded-libraries") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"excludedSectionKeys":[]}""")
                    }
                updateExcludedResponse.status shouldBe HttpStatusCode.OK
                updateExcludedResponse.bodyAsText() shouldContain "\"reEnabledSectionKeys\""
            } finally {
                httpClient.close()
                val activeRuntime = runtime
                if (serverStarted && activeRuntime != null) {
                    withContext(Dispatchers.IO) {
                        activeRuntime.server.stop(NETTY_SHUTDOWN_GRACE_PERIOD_MS, NETTY_SHUTDOWN_TIMEOUT_MS)
                    }
                } else if (activeRuntime != null) {
                    cleanupOnStartupFailure(
                        bundles = activeRuntime.bundles,
                        leaderElectionCoordinator = activeRuntime.leaderElectionCoordinator,
                    )
                } else {
                    handle.close()
                }
                dir.toFile().deleteRecursively()
            }
        }

        test("buildMainServer honors configured Netty maxHeaderSize for large cookie headers and rejects oversized headers") {
            val dir = Files.createTempDirectory("miru-netty-max-header-test-")
            val dbPath = dir.resolve("headers.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val httpClient = HttpClient(OkHttp)
            var serverStarted = false
            var runtime: ServerRuntime? = null
            try {
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                        metrics = MetricsConfig(enabled = false),
                        tautulliImport = TautulliImportConfig(tmpDir = dir.resolve("staging").toString()),
                        updateCheck = UpdateCheckConfig(enabled = false),
                    )
                val createdRuntime =
                    createServerRuntime(
                        appConfig = appConfig,
                        appVersion = "test-netty-headers",
                        databaseHandle = handle,
                    ).shouldBeRight()
                runtime = createdRuntime

                createdRuntime.server.start(wait = false)
                serverStarted = true
                val baseUrl = "http://127.0.0.1:${createdRuntime.server.engine.resolvedConnectors().first().port}"

                // Exceeds Netty's default 8192-byte header cap but fits comfortably within Miru's 32768-byte default.
                val largeCookie = "session=${"a".repeat(12_000)}"
                val accepted =
                    httpClient.get("$baseUrl/healthz") {
                        header(HttpHeaders.Cookie, largeCookie)
                    }
                accepted.status shouldBe HttpStatusCode.OK

                // Exceeds Miru's configured 32768-byte limit and must be rejected by Netty.
                val oversizedCookie = "session=${"b".repeat(ServerConfig.DEFAULT_MAX_HEADER_SIZE_BYTES + 2_048)}"
                val rejected =
                    httpClient.get("$baseUrl/healthz") {
                        header(HttpHeaders.Cookie, oversizedCookie)
                    }
                rejected.status shouldBeIn listOf(HttpStatusCode.BadRequest, HttpStatusCode.RequestHeaderFieldTooLarge)
            } finally {
                httpClient.close()
                val activeRuntime = runtime
                if (serverStarted && activeRuntime != null) {
                    withContext(Dispatchers.IO) {
                        activeRuntime.server.stop(NETTY_SHUTDOWN_GRACE_PERIOD_MS, NETTY_SHUTDOWN_TIMEOUT_MS)
                    }
                } else if (activeRuntime != null) {
                    cleanupOnStartupFailure(
                        bundles = activeRuntime.bundles,
                        leaderElectionCoordinator = activeRuntime.leaderElectionCoordinator,
                    )
                } else {
                    handle.close()
                }
                dir.toFile().deleteRecursively()
            }
        }
    })
