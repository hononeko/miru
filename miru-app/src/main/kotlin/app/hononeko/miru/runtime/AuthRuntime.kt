package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.artwork.ArtworkProxy
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.service.AccountProfileAutoImporter
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.ComposedAuthCore
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.service.ProfileImportSources
import app.hononeko.miru.auth.service.SessionCleanupService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.installMiruAuth
import app.hononeko.miru.initOidcServices
import app.hononeko.miru.oidc.client.OidcClient
import app.hononeko.miru.webhook.WebhookEmitter
import arrow.core.Either
import arrow.core.raise.either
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
private val PROFILE_IMPORT_DRAIN_BUDGET = 2.seconds

/**
 * Auth runtime bundle owning [AuthService] (and its cohesive sub-services), optional OIDC
 * client/service, [AuthRateLimiter], [SessionCleanupService], auth background scopes (including
 * its own [profileImportScope]), and [installAuth] Ktor plugin installation.
 */
class AuthRuntime internal constructor(
    private val appConfig: AppConfig,
    val emailLinker: EmailMediaUserLinker,
    val authService: AuthService,
    val authRateLimiter: AuthRateLimiter,
    val adminProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    val authActivityScope: CoroutineScope,
    val profileImportScope: CoroutineScope,
    val sessionCleanupScope: CoroutineScope,
    val sessionCleanupService: SessionCleanupService,
    val profileAutoImporter: AccountProfileAutoImporter? = null,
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
            { drainCoroutineScope(profileImportScope, PROFILE_IMPORT_DRAIN_BUDGET, label = "auth profile import") },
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
}

private data class AuthCoreComponents(
    val composed: ComposedAuthCore<EmailMediaUserLinker>,
    val profileAutoImporter: AccountProfileAutoImporter?,
)

private fun composeAuthCore(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    principalCacheActive: () -> Boolean,
    principalCacheTtlMs: Long,
    authActivityScope: CoroutineScope,
    adapterResolver: ServerAdapterResolver?,
    artworkProxyService: ArtworkProxy?,
    profileImportScope: CoroutineScope?,
): AuthCoreComponents {
    val clock: () -> Long = { System.currentTimeMillis() }
    var createdImporter: AccountProfileAutoImporter? = null
    val composed =
        AuthService.compose(
            accountRepository = persistenceRuntime.accountRepository,
            sessionRepository = persistenceRuntime.sessionRepository,
            apiKeyRepository = persistenceRuntime.apiKeyRepository,
            userRepository = persistenceRuntime.userRepository,
            passwordHasher = Argon2idPasswordHasher(),
            authConfig = appConfig.auth,
            clock = clock,
            preferencesRepository = persistenceRuntime.userPreferencesRepository,
            principalCacheTtlMs = principalCacheTtlMs,
            principalCacheActive = principalCacheActive,
            transactionRunner = persistenceRuntime.transactionRunner,
            activityTouchScope = authActivityScope,
            supportsUserIdentityProvider = { serverId ->
                adapterResolver?.capabilitiesForServer(serverId)?.supportsUserIdentity ?: true
            },
            webPushRepository = persistenceRuntime.webPushRepository,
            emailLinkerFactory = { credentialAuth, accountProfiles ->
                val profileAutoImporter =
                    if (artworkProxyService != null && profileImportScope != null) {
                        AccountProfileAutoImporter(
                            accountProfileService = accountProfiles,
                            accountRepository = persistenceRuntime.accountRepository,
                            userRepository = persistenceRuntime.userRepository,
                            mediaServerRepository = persistenceRuntime.mediaServerRepository,
                            profileImport = ProfileImportSources(artworkProxyService = artworkProxyService),
                            scope = profileImportScope,
                        )
                    } else {
                        null
                    }
                createdImporter = profileAutoImporter
                EmailMediaUserLinker(
                    accountRepository = persistenceRuntime.accountRepository,
                    userRepository = persistenceRuntime.userRepository,
                    authConfig = appConfig.auth,
                    clock = clock,
                    onAccountLinksChanged = { accountId -> credentialAuth.invalidateAccount(accountId) },
                    onInitialLinks = profileAutoImporter?.let { importer -> importer::onInitialLinks },
                )
            },
        )
    return AuthCoreComponents(composed = composed, profileAutoImporter = createdImporter)
}

/**
 * Constructs [AuthRuntime] with all auth domain services, email linker, profile auto-importer,
 * and optional OIDC services wired purely at construction time. Returns [Either.Left] on initial
 * admin bootstrap failure without calling `exitProcess` or closing caller-owned resources.
 */
internal fun createAuthRuntime(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    principalCacheActive: () -> Boolean,
    principalCacheTtlMs: Long = AuthService.DEFAULT_PRINCIPAL_CACHE_TTL_MS,
    enablePeriodicSessionCleanupLoop: Boolean = false,
    adapterResolver: ServerAdapterResolver? = null,
    artworkProxyService: ArtworkProxy? = null,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    adminProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
): Either<MiruError, AuthRuntime> {
    val authActivityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-activity-touch"))
    val profileImportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-profile-import"))
    var sessionCleanupScope: CoroutineScope? = null
    var oidcClient: OidcClient? = null
    return try {
        either {
            val authCore =
                composeAuthCore(
                    appConfig = appConfig,
                    persistenceRuntime = persistenceRuntime,
                    principalCacheActive = principalCacheActive,
                    principalCacheTtlMs = principalCacheTtlMs,
                    authActivityScope = authActivityScope,
                    adapterResolver = adapterResolver,
                    artworkProxyService = artworkProxyService,
                    profileImportScope = profileImportScope,
                )
            val composed = authCore.composed

            val bootstrapResult = runBlocking { composed.authService.bootstrapAdminIfConfigured() }
            bootstrapResult
                .onLeft { error ->
                    authRuntimeLogger.error("Initial admin bootstrap failed: {}", error.message)
                }.map {}
                .bind()

            val (createdOidcClient, oidcAuthService) =
                initOidcServices(
                    appConfig = appConfig,
                    authService = composed.authService,
                    accountRepository = persistenceRuntime.accountRepository,
                    emailLinker = composed.emailLinker,
                    webhookEmitter = webhookEmitter,
                )
            oidcClient = createdOidcClient
            val createdCleanupScope =
                CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-session-cleanup"))
            sessionCleanupScope = createdCleanupScope
            val sessionCleanupService =
                SessionCleanupService(
                    sessionRepository = persistenceRuntime.sessionRepository,
                    scope = createdCleanupScope,
                    onExpiredCleaned = { nowMs -> composed.authService.evictExpiredSessions(nowMs) },
                    enablePeriodicLoop = enablePeriodicSessionCleanupLoop,
                )
            AuthRuntime(
                appConfig = appConfig,
                emailLinker = composed.emailLinker,
                authService = composed.authService,
                authRateLimiter = AuthRateLimiter(appConfig.auth.rateLimit),
                adminProbeRateLimiter = adminProbeRateLimiter,
                authActivityScope = authActivityScope,
                profileImportScope = profileImportScope,
                sessionCleanupScope = createdCleanupScope,
                sessionCleanupService = sessionCleanupService,
                profileAutoImporter = authCore.profileAutoImporter,
                oidcClient = createdOidcClient,
                oidcAuthService = oidcAuthService,
            )
        }.onLeft {
            sessionCleanupScope?.cancel()
            profileImportScope.cancel()
            authActivityScope.cancel()
            oidcClient?.close()
        }
    } catch (t: Throwable) {
        sessionCleanupScope?.cancel()
        profileImportScope.cancel()
        authActivityScope.cancel()
        oidcClient?.close()
        throw t
    }
}
