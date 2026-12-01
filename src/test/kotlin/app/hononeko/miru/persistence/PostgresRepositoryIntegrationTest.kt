package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs

class PostgresRepositoryIntegrationTest :
    FunSpec({
        var handle: DatabaseHandle? = null

        fun requireHandle(): DatabaseHandle = checkNotNull(handle) { "Postgres handle not initialized" }

        beforeSpec {
            handle =
                DatabaseFactory
                    .createAndMigrate(SharedPostgresContainer.createDatabaseConfig("miru_test", maxPoolSize = 4))
                    .shouldBeRight()
        }

        afterSpec {
            handle?.close()
        }

        test("passes DatabaseReadinessCheck, shares single pool handle, and redacts passwords on connection errors") {
            val db = requireHandle()
            db.dialect shouldBe DatabaseDialect.POSTGRES
            db.readDataSource shouldBeSameInstanceAs db.dataSource
            db.readDatabase shouldBeSameInstanceAs db.database
            DatabaseReadinessCheck(db).check().shouldBeRight()

            val secretPassword = "super-secret-pg-password-999"
            val failed =
                DatabaseFactory
                    .createAndMigrate(
                        DatabaseConfig.Postgres(
                            url = SharedPostgresContainer.jdbcUrl,
                            user = "nonexistent_user",
                            password = secretPassword,
                            maxPoolSize = 2,
                        ),
                    ).shouldBeLeft()
            failed.message shouldNotContain secretPassword
        }

        test("V8 marks existing SSO accounts AUTO only when their links are all email matches") {
            assertMediaUserLinkModeBackfill(
                SharedPostgresContainer.createDatabaseConfig("miru_link_mode_backfill", maxPoolSize = 2),
            )
        }

        test("V16 and V17 index the plays and library items an existing database already has") {
            assertQueryIndexesBuildOverExistingRows(
                SharedPostgresContainer.createDatabaseConfig("miru_query_indexes", maxPoolSize = 2),
            )
        }

        include(repositoryContractSpec { requireHandle() })
        include(referenceSnapshotContractSpec { requireHandle() })
        include(statsCacheContractSpec { requireHandle() })
        include(analyticsPushdownParitySpec { requireHandle() })
        include(limitBoundaryContractSpec { requireHandle() })
        include(transactionRunnerContractSpec { requireHandle() })
    })
