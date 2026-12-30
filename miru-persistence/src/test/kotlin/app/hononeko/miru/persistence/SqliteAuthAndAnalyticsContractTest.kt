package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.requests.CanonicalRequestStatus
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

class SqliteAuthAndAnalyticsContractTest :
    FunSpec({
        var tempDir: Path? = null
        var handle: DatabaseHandle? = null

        fun requireHandle(): DatabaseHandle = checkNotNull(handle) { "SQLite handle not initialized" }

        beforeSpec {
            val dir = Files.createTempDirectory("miru-sqlite-auth-analytics-test-")
            tempDir = dir
            val dbPath = dir.resolve("miru.db")
            handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeRight()
        }

        afterSpec {
            handle?.close()
            tempDir?.toFile()?.deleteRecursively()
        }

        include(repositoryAuthAndOpsContractSpec { requireHandle() })
        include(analyticsPushdownParitySpec { requireHandle() })
        include(mediaRequestContractSpec { requireHandle() })
        include(reportedIssueContractSpec { requireHandle() })
        include(notificationPolicyContractSpec { requireHandle() })
        include(inboundWebhookContractSpec { requireHandle() })

        test("V80 migration backfills seerr_requests_cache when external_integrations stores uppercase SEERR") {
            val upgradeDir = Files.createTempDirectory("miru-v80-backfill-test-")
            val upgradeDb = upgradeDir.resolve("upgrade.db")
            val jdbcUrl = "jdbc:sqlite:$upgradeDb"
            try {
                Flyway
                    .configure()
                    .dataSource(jdbcUrl, null, null)
                    .locations("classpath:db/migration/sqlite")
                    .javaMigrations(
                        BackfillHistoryDimensionsMigration(),
                        BackfillMediaGraphMigration(),
                        ReconcileMediaGraphMigration(),
                    ).target("79")
                    .load()
                    .migrate()

                DriverManager.getConnection(jdbcUrl).use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute(
                            """
                            INSERT INTO external_integrations
                                (id, integration_type, base_url, encrypted_secret, config_json, enabled, created_at_ms, updated_at_ms)
                            VALUES
                                ('int-seerr-1', 'SEERR', 'http://seerr.local', NULL, '{}', 1, 1000, 1000)
                            """.trimIndent(),
                        )
                        stmt.execute(
                            """
                            INSERT INTO seerr_requests_cache
                                (request_id, request_status, media_status, is_4k, media_type, tmdb_id,
                                 seerr_user_id, requester_display_name, requested_at_ms, synced_at_ms)
                            VALUES
                                (42, 'pending', 'pending', 1, 'movie', 693134, 7, 'Alice', 5000, 6000)
                            """.trimIndent(),
                        )
                    }
                }

                val upgraded = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(upgradeDb.toString())).shouldBeRight()
                try {
                    val repo = ExposedMediaRequestRepository(upgraded)
                    val migrated = repo.findByExternalKey("seerr", "int-seerr-1", "42").shouldBeRight().shouldNotBeNull()
                    migrated.id shouldBe "seerr-int-seerr-1-42"
                    migrated.sourceType shouldBe "seerr"
                    migrated.sourceInstanceId shouldBe "int-seerr-1"
                    migrated.requestStatus shouldBe CanonicalRequestStatus.PENDING
                    migrated.is4k shouldBe true
                    migrated.tmdbId shouldBe 693134L
                    migrated.externalRequesterId shouldBe "7"
                    migrated.requesterDisplayName shouldBe "Alice"
                } finally {
                    upgraded.close()
                }
            } finally {
                upgradeDir.toFile().deleteRecursively()
            }
        }
    })
