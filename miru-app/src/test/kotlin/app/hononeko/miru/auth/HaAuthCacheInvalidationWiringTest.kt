package app.hononeko.miru.auth

import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.service.AuthInvalidationEvent
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.repository.CachingUserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.runtime.buildAlwaysOnShutdownTasks
import app.hononeko.miru.runtime.createAuthRuntime
import app.hononeko.miru.runtime.createPersistenceRuntime
import app.hononeko.miru.runtime.startAlwaysOnRuntimeHooks
import app.hononeko.miru.runtime.wireAuthCacheInvalidationListeners
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private class FakeInvalidationBus : AuthCacheInvalidationBus {
    val started = AtomicBoolean(false)
    val stopped = AtomicBoolean(false)
    val closed = AtomicBoolean(false)
    val healthyState = AtomicBoolean(false)
    private val messageListeners = CopyOnWriteArrayList<(AuthCacheInvalidationMessage) -> Unit>()
    private val healthListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    override val isHealthy: Boolean
        get() = healthyState.get()

    override fun start() {
        started.set(true)
    }

    override suspend fun stop() {
        stopped.set(true)
        healthyState.set(false)
    }

    override fun close() {
        closed.set(true)
        healthyState.set(false)
    }

    override fun addMessageListener(listener: (AuthCacheInvalidationMessage) -> Unit): () -> Unit {
        messageListeners += listener
        return { messageListeners -= listener }
    }

    override fun addHealthListener(listener: (Boolean) -> Unit): () -> Unit {
        healthListeners += listener
        return { healthListeners -= listener }
    }

    fun emitHealth(connected: Boolean) {
        if (connected) {
            healthListeners.forEach { it(true) }
            healthyState.set(true)
        } else {
            healthyState.set(false)
            healthListeners.forEach { it(false) }
        }
    }

    fun emitMessage(message: AuthCacheInvalidationMessage) {
        messageListeners.forEach { it(message) }
    }
}

class HaAuthCacheInvalidationWiringTest :
    FunSpec({
        test("wireAuthCacheInvalidationListeners handles health flips safely, routes messages, and caches prefs on leader") {
            val dir = Files.createTempDirectory("miru-ha-invalidation-wiring-")
            val dbPath = dir.resolve("ha-wiring.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val bus = FakeInvalidationBus()
            val isLeader = AtomicBoolean(true)
            val statsCache = StatsResultCache(isCacheActive = { isLeader.get() })
            val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret())
            val appConfig =
                app.hononeko.miru.config.AppConfig(
                    server = app.hononeko.miru.config.ServerConfig("127.0.0.1", 0),
                    database = DatabaseConfig.Sqlite(dbPath),
                    session = app.hononeko.miru.config.SessionConfig(),
                    auth = authConfig,
                )

            try {
                val persistence =
                    createPersistenceRuntime(
                        databaseHandle = handle,
                        statsCache = statsCache,
                        isLeader = { isLeader.get() },
                        singleReplicaCacheActive = { false },
                        authCacheInvalidationBus = bus,
                        authLinksCacheTtlMs = AuthService.DEFAULT_HA_PRINCIPAL_CACHE_TTL_MS,
                    )
                val authRuntime =
                    createAuthRuntime(
                        appConfig = appConfig,
                        persistenceRuntime = persistence,
                        principalCacheActive = { bus.isHealthy },
                        principalCacheTtlMs = AuthService.DEFAULT_HA_PRINCIPAL_CACHE_TTL_MS,
                    ).shouldBeRight()
                val unregisterWire =
                    wireAuthCacheInvalidationListeners(
                        bus = bus,
                        authService = authRuntime.authService,
                        persistenceRuntime = persistence,
                        statsCache = statsCache,
                    )

                val sseEvents = CopyOnWriteArrayList<AuthInvalidationEvent>()
                val unregisterSse = authRuntime.authService.addInvalidationListener { sseEvents += it }

                // Always-on lifecycle starts and stops the invalidation bus.
                startAlwaysOnRuntimeHooks(listOf(persistence))
                bus.started.get() shouldBe true
                val shutdownTasks = buildAlwaysOnShutdownTasks(listOf(persistence))
                shutdownTasks.map { it.name }.shouldContainExactly("auth-cache-invalidation-bus")

                val admin =
                    authRuntime.authService
                        .setupInitialAdmin(TestCredentials.username("ha_admin"), TestCredentials.password())
                        .shouldBeRight()

                // Before bus is healthy, principal cache fails closed (bypasses cache).
                authRuntime.authService.authenticateCookie(admin.signedToken).shouldBeRight()
                authRuntime.authService.principalCacheSize() shouldBe 0

                // Connect -> clears fail-closed without emitting AllInvalidated, then caches become active.
                bus.emitHealth(true)
                sseEvents.shouldBeEmpty()
                authRuntime.authService.authenticateCookie(admin.signedToken).shouldBeRight()
                authRuntime.authService.principalCacheSize() shouldBe 1

                // Disconnect -> clears principal cache without closing SSE streams.
                bus.emitHealth(false)
                authRuntime.authService.principalCacheSize() shouldBe 0
                sseEvents.shouldBeEmpty()

                // Reconnect & receive AccountChanged, AccountLinksChanged, CredentialRevoked, AccountSessionsRevoked, AllInvalidated.
                bus.emitHealth(true)
                authRuntime.authService.authenticateCookie(admin.signedToken).shouldBeRight()
                bus.emitMessage(AuthCacheInvalidationMessage.AccountChanged(admin.principal.accountId))
                authRuntime.authService.principalCacheSize() shouldBe 0
                sseEvents.last() shouldBe AuthInvalidationEvent.AccountChanged(admin.principal.accountId)

                authRuntime.authService.authenticateCookie(admin.signedToken).shouldBeRight()
                bus.emitMessage(AuthCacheInvalidationMessage.AccountLinksChanged(admin.principal.accountId))
                authRuntime.authService.principalCacheSize() shouldBe 0

                authRuntime.authService.authenticateCookie(admin.signedToken).shouldBeRight()
                bus.emitMessage(AuthCacheInvalidationMessage.AccountSessionsRevoked(admin.principal.accountId))
                authRuntime.authService.principalCacheSize() shouldBe 0

                authRuntime.authService.authenticateCookie(admin.signedToken).shouldBeRight()
                bus.emitMessage(AuthCacheInvalidationMessage.AllInvalidated)
                authRuntime.authService.principalCacheSize() shouldBe 0

                // CachingUserPreferencesRepository stays active on leader even when singleReplicaCacheActive=false.
                val rawPrefsReads = AtomicInteger(0)
                val leaderPrefs =
                    CachingUserPreferencesRepository(
                        delegate =
                            object : UserPreferencesRepository {
                                override suspend fun findByAccountId(accountId: String) =
                                    persistence.userPreferencesRepository.findByAccountId(accountId).also {
                                        rawPrefsReads.incrementAndGet()
                                    }

                                override suspend fun upsert(preferences: UserPreferencesRecord) =
                                    persistence.userPreferencesRepository.upsert(preferences)
                            },
                        isCacheActive = { isLeader.get() },
                    )
                val prefRecord =
                    UserPreferencesRecord(
                        accountId = admin.principal.accountId,
                        theme = "dark",
                        timeFormat = "24h",
                        dateFormat = "ISO",
                        defaultStatsRange = "30d",
                        relativeTimestamps = true,
                        updatedAtMs = 1_000L,
                    )
                leaderPrefs.upsert(prefRecord).shouldBeRight()
                leaderPrefs.findByAccountId(admin.principal.accountId).shouldBeRight()?.theme shouldBe "dark"
                leaderPrefs.findByAccountId(admin.principal.accountId).shouldBeRight()?.theme shouldBe "dark"
                rawPrefsReads.get() shouldBe 1
                isLeader.set(false)
                leaderPrefs.findByAccountId(admin.principal.accountId).shouldBeRight()?.theme shouldBe "dark"
                rawPrefsReads.get() shouldBe 2

                runBlocking { shutdownTasks.single().stop() }
                bus.stopped.get() shouldBe true
                unregisterSse()
                unregisterWire()
                persistence.close()
                bus.closed.get() shouldBe true
            } finally {
                statsCache.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
