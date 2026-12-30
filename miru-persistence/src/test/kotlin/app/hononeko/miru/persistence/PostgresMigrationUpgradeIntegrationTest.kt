package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.nio.file.Files

/**
 * PostgreSQL upgrade & dual-DB schema parity integration tests.
 *
 * Exercises populated upgrades from previous releases (`2.11.0` / `V76` -> HEAD, `V87` -> `V88`)
 * and verifies SQLite <-> PostgreSQL table/column parity plus primary-key presence on every table.
 */
class PostgresMigrationUpgradeIntegrationTest :
    FunSpec({
        test("populated 2.11.0 (V76) database upgrades cleanly to HEAD on PostgreSQL") {
            val pgConfig = SharedPostgresContainer.createDatabaseConfig(prefix = "miru_pg_upg_211")
            assertPopulatedUpgradeFrom211(pgConfig)
        }

        test("V88 does not overwrite an existing media_requests_sync row on PostgreSQL") {
            val pgConfig = SharedPostgresContainer.createDatabaseConfig(prefix = "miru_pg_v88_existing")
            assertV88DoesNotOverwriteExistingMediaRequestsSync(pgConfig)
        }

        test("SQLite and PostgreSQL share identical tables and columns, and every PostgreSQL table has a PK") {
            val pgConfig = SharedPostgresContainer.createDatabaseConfig(prefix = "miru_pg_schema_parity")
            val sqliteDir = Files.createTempDirectory("miru-sqlite-schema-parity-")
            try {
                val sqliteConfig = DatabaseConfig.Sqlite(sqliteDir.resolve("miru.db").toString())
                val pgSchema =
                    DatabaseFactory.createAndMigrate(pgConfig).shouldBeRight().use { pgHandle ->
                        pgHandle.dataSource.connection.use { conn ->
                            val tablesWithoutPk = findPostgresTablesWithoutPrimaryKey(conn)
                            withClue("PostgreSQL tables missing a PRIMARY KEY: $tablesWithoutPk") {
                                tablesWithoutPk.shouldBeEmpty()
                            }
                            readPostgresTableColumns(conn)
                        }
                    }
                val sqliteSchema =
                    DatabaseFactory.createAndMigrate(sqliteConfig).shouldBeRight().use { sqliteHandle ->
                        sqliteHandle.dataSource.connection.use { conn ->
                            readSqliteTableColumns(conn)
                        }
                    }

                pgSchema.keys shouldBe sqliteSchema.keys
                for ((table, pgCols) in pgSchema) {
                    withClue("Column mismatch on table '$table'") {
                        pgCols shouldBe sqliteSchema[table]
                    }
                }
            } finally {
                sqliteDir.toFile().deleteRecursively()
            }
        }
    })
