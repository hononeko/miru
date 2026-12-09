package app.hononeko.miru.auth

import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.toRuntimeOptions
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.adapter.runtime.ServerInstanceRuntime
import app.hononeko.miru.cleanupOnStartupFailure
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.createSyncServices
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.repository.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.registerLifecycleHandlers
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.ktor.server.testing.testApplication
import java.nio.file.Files

class SessionCleanupLifecycleTest :
    FunSpec({
        test("Application sync wiring starts, stops, and cleans up SessionCleanupService cleanly") {
            val dir = Files.createTempDirectory("miru-session-cleanup-wiring-")
            val dbPath = dir.resolve("cleanup.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle)
                val runtimeManager =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(baseUrl = "", token = "").toRuntimeOptions(),
                        databaseHandle = handle,
                        mediaServerRepository = serverRepo,
                    )
                val registry = MediaServerRegistry(listOf(runtimeManager), serverRepo)
                val syncServices =
                    createSyncServices(
                        mediaServerRegistry = registry,
                        libraryRepository = ExposedLibraryRepository(handle),
                        userRepository = ExposedUserRepository(handle),
                        sessionRepository = ExposedAuthSessionRepository(handle),
                    )
                testApplication {
                    application {
                        registerLifecycleHandlers(
                            syncServices = syncServices,
                            databaseHandle = handle,
                            metricsRuntime = null,
                            realtime = registry,
                        )
                    }
                    startApplication()
                }

                val handle2 = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("cleanup2.db").toString())).shouldBeRight()
                val serverRepo2 = ExposedMediaServerRepository(handle2)
                val runtimeManager2 =
                    ServerInstanceRuntime(
                        provider = PlexMediaServerProvider(),
                        options = PlexConfig(baseUrl = "", token = "").toRuntimeOptions(),
                        databaseHandle = handle2,
                        mediaServerRepository = serverRepo2,
                    )
                val registry2 = MediaServerRegistry(listOf(runtimeManager2), serverRepo2)
                val syncServices2 =
                    createSyncServices(
                        mediaServerRegistry = registry2,
                        libraryRepository = ExposedLibraryRepository(handle2),
                        userRepository = ExposedUserRepository(handle2),
                        sessionRepository = ExposedAuthSessionRepository(handle2),
                    )
                cleanupOnStartupFailure(
                    syncServices = syncServices2,
                    plexRuntimeManager = registry2,
                    databaseHandle = handle2,
                )
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
