package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.artwork.ArtworkProxyService
import app.hononeko.miru.auth.AccountProfileAutoImporter
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.Argon2idPasswordHasher
import app.hononeko.miru.auth.AuthRateLimiter
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.EmailMediaUserLinker
import app.hononeko.miru.auth.ProfileImportSources
import app.hononeko.miru.auth.SessionCleanupService
import app.hononeko.miru.auth.installMiruAuth
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.oidc.OidcClient
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.initOidcServices
import app.hononeko.miru.webhook.WebhookEmitter
import io.ktor.server.application.Application
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

private val authRuntimeLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.AuthRuntime")
private val AUTH_ACTIVITY_DRAIN_BUDGET = 2.seconds

/**
 * Auth runtime bundle owning [AuthService] (including its bounded principal cache), optional OIDC
 * client/service, [AuthRateLimiter], [SessionCleanupService], auth background scopes, and
 * [installAuth] Ktor plugin installation.
 */
class AuthRuntime internal constructor(
    private val appConfig: AppConfig,
    private val persistenceRuntime: PersistenceRuntime,
    val emailLinker: EmailMediaUserLinker,
    val authService: AuthService,
    val authRateLimiter: AuthRateLimiter,
    val adminProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    val authActivityScope: CoroutineScope,
    val sessionCleanupScope: CoroutineScope,
    val sessionCleanupService: SessionCleanupService,
    val oidcClient: OidcClient? = null,
    val oidcAuthService: OidcAuthService? = null,
) : RuntimeBundle {
    override val name: String = "auth"

    override val cacheInvalidatables: List<CacheInvalidatable> =
        listOf(CacheInvalidatable { authService.invalidateAll() })

    override val leaderLifecycles: List<LeaderManagedLifecycle> =
        listOf(
            leaderManagedLifecycle(
                name = "auth-session-cleanup",
                start = sessionCleanupService::start,
                stop = sessionCleanupService::stop,
            ),
        )

    override val scopeShutdownHooks: List<() -> Unit> =
        listOf(
            { sessionCleanupScope.cancel() },
            { drainCoroutineScope(authActivityScope, AUTH_ACTIVITY_DRAIN_BUDGET, label = "auth activity touch") },
        )

    override val closeables: List<AutoCloseable>
        get() = listOfNotNull(oidcClient)

    fun installAuth(application: Application) {
        application.installMiruAuth(
            authService = authService,
            authConfig = appConfig.auth,
            enabledFeatures = appConfig.enabledFeatures(),
        )
    }

    fun withOidc(webhookEmitter: WebhookEmitter): AuthRuntime {
        val (client, service) =
            initOidcServices(
                appConfig = appConfig,
                authService = authService,
                accountRepository = persistenceRuntime.accountRepository,
                emailLinker = emailLinker,
                webhookEmitter = webhookEmitter,
            )
        return AuthRuntime(
            appConfig = appConfig,
            persistenceRuntime = persistenceRuntime,
            emailLinker = emailLinker,
            authService = authService,
            authRateLimiter = authRateLimiter,
            adminProbeRateLimiter = adminProbeRateLimiter,
            authActivityScope = authActivityScope,
            sessionCleanupScope = sessionCleanupScope,
            sessionCleanupService = sessionCleanupService,
            oidcClient = client,
            oidcAuthService = service,
        )
    }

    fun attachProfileAutoImporter(
        artworkProxyService: ArtworkProxyService,
        scope: CoroutineScope,
    ) {
        AccountProfileAutoImporter(
            authService = authService,
            accountRepository = persistenceRuntime.accountRepository,
            userRepository = persistenceRuntime.userRepository,
            mediaServerRepository = persistenceRuntime.mediaServerRepository,
            profileImport = ProfileImportSources(artworkProxyService = artworkProxyService),
            scope = scope,
        ).attachTo(emailLinker)
    }
}

internal fun createAuthRuntime(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    principalCacheActive: () -> Boolean,
    enablePeriodicSessionCleanupLoop: Boolean = false,
    adapterResolverProvider: () -> ServerAdapterResolver? = { null },
    onBootstrapFailure: (MiruError) -> Nothing = { error ->
        throw IllegalStateException("Initial admin bootstrap failed: ${error.message}")
    },
): AuthRuntime {
    val emailLinker =
        EmailMediaUserLinker(
            accountRepository = persistenceRuntime.accountRepository,
            userRepository = persistenceRuntime.userRepository,
            authConfig = appConfig.auth,
        )
    val authActivityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-activity-touch"))
    val authService =
        AuthService(
            accountRepository = persistenceRuntime.accountRepository,
            sessionRepository = persistenceRuntime.sessionRepository,
            apiKeyRepository = persistenceRuntime.apiKeyRepository,
            userRepository = persistenceRuntime.userRepository,
            passwordHasher = Argon2idPasswordHasher(),
            authConfig = appConfig.auth,
            preferencesRepository = persistenceRuntime.userPreferencesRepository,
            emailLinker = emailLinker,
            principalCacheActive = principalCacheActive,
            transactionRunner = persistenceRuntime.transactionRunner,
            activityTouchScope = authActivityScope,
            supportsUserIdentityProvider = { serverId ->
                adapterResolverProvider()?.capabilitiesForServer(serverId)?.supportsUserIdentity ?: true
            },
        )
    runBlocking {
        authService.bootstrapAdminIfConfigured()
    }.onLeft { error ->
        authRuntimeLogger.error("Initial admin bootstrap failed: {}", error.message)
        persistenceRuntime.close()
        onBootstrapFailure(error)
    }
    val sessionCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-session-cleanup"))
    val sessionCleanupService =
        SessionCleanupService(
            sessionRepository = persistenceRuntime.sessionRepository,
            scope = sessionCleanupScope,
            onExpiredCleaned = { nowMs -> authService.evictExpiredSessions(nowMs) },
            enablePeriodicLoop = enablePeriodicSessionCleanupLoop,
        )
    return AuthRuntime(
        appConfig = appConfig,
        persistenceRuntime = persistenceRuntime,
        emailLinker = emailLinker,
        authService = authService,
        authRateLimiter = AuthRateLimiter(appConfig.auth.rateLimit),
        adminProbeRateLimiter = AdminProbeRateLimiter(),
        authActivityScope = authActivityScope,
        sessionCleanupScope = sessionCleanupScope,
        sessionCleanupService = sessionCleanupService,
    )
}
