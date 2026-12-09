package app.hononeko.miru.persistence

import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec

class AppPostgresPersistenceIntegrationTest :
    FunSpec({
        var handle: DatabaseHandle? = null

        fun requireHandle(): DatabaseHandle = checkNotNull(handle) { "Postgres handle not initialized" }

        beforeSpec {
            handle =
                DatabaseFactory
                    .createAndMigrate(SharedPostgresContainer.createDatabaseConfig("miru_app_wiring", maxPoolSize = 4))
                    .shouldBeRight()
        }

        afterSpec {
            handle?.close()
        }

        include(appPersistenceContractSpec { requireHandle() })
    })
