package app.hononeko.miru.auth

import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.registerLifecycleHandlers
import app.hononeko.miru.runtime.createAuthRuntime
import app.hononeko.miru.runtime.createPersistenceRuntime
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.isActive
import java.nio.file.Files

class SessionCleanupLifecycleTest :
    FunSpec({
        test("AuthRuntime and PersistenceRuntime bundles start, stop, and clean up SessionCleanupService cleanly") {
            val dir = Files.createTempDirectory("miru-session-cleanup-wiring-")
            val dbPath = dir.resolve("cleanup.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val appConfig =
                    AppConfig(
                        server = ServerConfig("127.0.0.1", 0),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = AuthConfig(mode = AuthMode.NONE),
                    )
                val persistenceRuntime =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = StatsResultCache(maxBytes = 0L, ttlMs = 60_000L),
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val authRuntime =
                    createAuthRuntime(
                        appConfig = appConfig,
                        persistenceRuntime = persistenceRuntime,
                        principalCacheActive = { true },
                        enablePeriodicSessionCleanupLoop = true,
                    ).shouldBeRight()
                testApplication {
                    application {
                        registerLifecycleHandlers(bundles = listOf(authRuntime, persistenceRuntime))
                    }
                    startApplication()
                }
                authRuntime.sessionCleanupScope.isActive.shouldBeFalse()
                authRuntime.authActivityScope.isActive.shouldBeFalse()

                val dbPath2 = dir.resolve("cleanup2.db").toString()
                val handle2 = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath2)).shouldBeRight()
                val persistenceRuntime2 =
                    createPersistenceRuntime(
                        databaseHandle = handle2,
                        statsCache = StatsResultCache(maxBytes = 0L, ttlMs = 60_000L),
                        isLeader = { true },
                        singleReplicaCacheActive = { true },
                    )
                val authRuntime2 =
                    createAuthRuntime(
                        appConfig = appConfig.copy(database = DatabaseConfig.Sqlite(dbPath2)),
                        persistenceRuntime = persistenceRuntime2,
                        principalCacheActive = { true },
                        enablePeriodicSessionCleanupLoop = true,
                    ).shouldBeRight()
                cleanupOnStartupFailure(bundles = listOf(authRuntime2, persistenceRuntime2))
                authRuntime2.sessionCleanupScope.isActive.shouldBeFalse()
                authRuntime2.authActivityScope.isActive.shouldBeFalse()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
