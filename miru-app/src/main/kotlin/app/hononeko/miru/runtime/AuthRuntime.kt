package app.hononeko.miru.runtime

import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.artwork.ArtworkProxy
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.auth.service.AccountManagementService
import app.hononeko.miru.auth.service.AccountProfileAutoImporter
import app.hononeko.miru.auth.service.AccountProfileService
import app.hononeko.miru.auth.service.ApiKeyService
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthInvalidationBus
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.CredentialAuthService
import app.hononeko.miru.auth.service.CredentialCacheConfig
import app.hononeko.miru.auth.service.EmailMediaUserLinker
import app.hononeko.miru.auth.service.LocalAuthService
import app.hononeko.miru.auth.service.PasswordHashExecutor
import app.hononeko.miru.auth.service.ProfileImportSources
import app.hononeko.miru.auth.service.SessionCleanupService
import app.hononeko.miru.auth.service.SessionIssuer
import app.hononeko.miru.auth.service.UserPreferencesService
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
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val authRuntimeLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.AuthRuntime")
private val AUTH_ACTIVITY_DRAIN_BUDGET = 2.seconds

/**
 * Auth runtime bundle owning [AuthService] (and its cohesive sub-services), optional OIDC
 * client/service, [AuthRateLimiter], [SessionCleanupService], auth background scopes, and
 * [installAuth] Ktor plugin installation.
 */
class AuthRuntime internal constructor(
    private val appConfig: AppConfig,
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
}

private data class ComposedAuthCore(
    val emailLinker: EmailMediaUserLinker,
    val authService: AuthService,
)

private fun composeAuthCore(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    principalCacheActive: () -> Boolean,
    authActivityScope: CoroutineScope,
    adapterResolver: ServerAdapterResolver?,
    artworkProxyService: ArtworkProxy?,
    profileImportScope: CoroutineScope?,
): ComposedAuthCore {
    val clock: () -> Long = { System.currentTimeMillis() }
    val idGenerator: () -> String = { UUID.randomUUID().toString() }
    val invalidationBus = AuthInvalidationBus()
    val passwordExecutor = PasswordHashExecutor(Argon2idPasswordHasher())
    val sessionIssuer =
        SessionIssuer(
            sessionRepository = persistenceRuntime.sessionRepository,
            authConfig = appConfig.auth,
            clock = clock,
            idGenerator = idGenerator,
        )
    val credentialAuth =
        CredentialAuthService(
            accountRepository = persistenceRuntime.accountRepository,
            sessionRepository = persistenceRuntime.sessionRepository,
            apiKeyRepository = persistenceRuntime.apiKeyRepository,
            authConfig = appConfig.auth,
            sessionIssuer = sessionIssuer,
            invalidationBus = invalidationBus,
            cacheConfig = CredentialCacheConfig(principalCacheActive = principalCacheActive),
            clock = clock,
            activityTouchScope = authActivityScope,
        )
    val accountProfiles =
        AccountProfileService(
            accountRepository = persistenceRuntime.accountRepository,
            userRepository = persistenceRuntime.userRepository,
            credentialAuthService = credentialAuth,
            clock = clock,
        )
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
    val emailLinker =
        EmailMediaUserLinker(
            accountRepository = persistenceRuntime.accountRepository,
            userRepository = persistenceRuntime.userRepository,
            authConfig = appConfig.auth,
            clock = clock,
            onAccountLinksChanged = { accountId -> credentialAuth.invalidateAccount(accountId) },
            onInitialLinks = profileAutoImporter?.let { importer -> importer::onInitialLinks },
        )
    val localAuth =
        LocalAuthService(
            accountRepository = persistenceRuntime.accountRepository,
            sessionRepository = persistenceRuntime.sessionRepository,
            passwordExecutor = passwordExecutor,
            sessionIssuer = sessionIssuer,
            credentialAuthService = credentialAuth,
            authConfig = appConfig.auth,
            transactionRunner = persistenceRuntime.transactionRunner,
            clock = clock,
            idGenerator = idGenerator,
        )
    val accountManagement =
        AccountManagementService(
            accountRepository = persistenceRuntime.accountRepository,
            sessionRepository = persistenceRuntime.sessionRepository,
            userRepository = persistenceRuntime.userRepository,
            passwordExecutor = passwordExecutor,
            credentialAuthService = credentialAuth,
            accountProfileService = accountProfiles,
            authConfig = appConfig.auth,
            emailLinker = emailLinker,
            transactionRunner = persistenceRuntime.transactionRunner,
            clock = clock,
            idGenerator = idGenerator,
            supportsUserIdentityProvider = { serverId ->
                adapterResolver?.capabilitiesForServer(serverId)?.supportsUserIdentity ?: true
            },
        )
    val apiKeys =
        ApiKeyService(
            accountRepository = persistenceRuntime.accountRepository,
            apiKeyRepository = persistenceRuntime.apiKeyRepository,
            credentialAuthService = credentialAuth,
            transactionRunner = persistenceRuntime.transactionRunner,
            clock = clock,
            idGenerator = idGenerator,
        )
    val preferences =
        UserPreferencesService(
            accountRepository = persistenceRuntime.accountRepository,
            preferencesRepository = persistenceRuntime.userPreferencesRepository,
            clock = clock,
        )
    val authService =
        AuthService.fromServices(
            authConfig = appConfig.auth,
            emailLinker = emailLinker,
            credentialAuth = credentialAuth,
            localAuth = localAuth,
            accountProfiles = accountProfiles,
            accountManagement = accountManagement,
            apiKeys = apiKeys,
            preferences = preferences,
            clock = clock,
        )
    return ComposedAuthCore(emailLinker = emailLinker, authService = authService)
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
    enablePeriodicSessionCleanupLoop: Boolean = false,
    adapterResolver: ServerAdapterResolver? = null,
    artworkProxyService: ArtworkProxy? = null,
    profileImportScope: CoroutineScope? = null,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    adminProbeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
): Either<MiruError, AuthRuntime> =
    either {
        val authActivityScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-activity-touch"))
        val composed =
            composeAuthCore(
                appConfig = appConfig,
                persistenceRuntime = persistenceRuntime,
                principalCacheActive = principalCacheActive,
                authActivityScope = authActivityScope,
                adapterResolver = adapterResolver,
                artworkProxyService = artworkProxyService,
                profileImportScope = profileImportScope,
            )

        val bootstrapResult = runBlocking { composed.authService.bootstrapAdminIfConfigured() }
        bootstrapResult
            .onLeft { error ->
                authRuntimeLogger.error("Initial admin bootstrap failed: {}", error.message)
                authActivityScope.cancel()
            }.map {}
            .bind()

        val (oidcClient, oidcAuthService) =
            initOidcServices(
                appConfig = appConfig,
                authService = composed.authService,
                accountRepository = persistenceRuntime.accountRepository,
                emailLinker = composed.emailLinker,
                webhookEmitter = webhookEmitter,
            )
        val sessionCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("auth-session-cleanup"))
        val sessionCleanupService =
            SessionCleanupService(
                sessionRepository = persistenceRuntime.sessionRepository,
                scope = sessionCleanupScope,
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
            sessionCleanupScope = sessionCleanupScope,
            sessionCleanupService = sessionCleanupService,
            oidcClient = oidcClient,
            oidcAuthService = oidcAuthService,
        )
    }
