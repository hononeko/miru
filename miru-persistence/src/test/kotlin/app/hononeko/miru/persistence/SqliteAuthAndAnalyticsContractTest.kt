package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import java.nio.file.Files
import java.nio.file.Path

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
    })
