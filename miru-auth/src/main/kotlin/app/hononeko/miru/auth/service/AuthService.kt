package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.auth.MediaUserLinkMode
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.PasswordPolicy
import app.hononeko.miru.auth.RoleMode
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.WebPushRepository
import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import java.util.UUID

/**
 * Result of composing [AuthService] together with its wired [EmailMediaUserLinker] (when created
 * via [AuthService.compose]).
 */
data class ComposedAuthCore<L : EmailMediaUserLinker?>(
    val authService: AuthService,
    val emailLinker: L,
)

/**
 * Facade composing the cohesive authentication domain services:
 * [credentialAuth], [localAuth], [accountProfiles], [accountManagement], [apiKeys], and [preferences].
 */
@Suppress("LongParameterList")
class AuthService private constructor(
    private val authConfig: AuthConfig,
    private val emailLinker: EmailMediaUserLinker?,
    private val clock: () -> Long,
    val credentialAuth: CredentialAuthService,
    val localAuth: LocalAuthService,
    val accountProfiles: AccountProfileService,
    val accountManagement: AccountManagementService,
    val apiKeys: ApiKeyService,
    val preferences: UserPreferencesService,
) {
    @Suppress("LongParameterList")
    constructor(
        accountRepository: AuthAccountRepository,
        sessionRepository: AuthSessionRepository,
        apiKeyRepository: ApiKeyRepository,
        userRepository: UserRepository,
        passwordHasher: PasswordHasher,
        authConfig: AuthConfig,
        sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
        clock: () -> Long = { System.currentTimeMillis() },
        idGenerator: () -> String = { UUID.randomUUID().toString() },
        preferencesRepository: UserPreferencesRepository? = null,
        emailLinker: EmailMediaUserLinker? = null,
        maxConcurrentPasswordHashes: Int = DEFAULT_MAX_CONCURRENT_PASSWORD_HASHES,
        lastSeenTouchThresholdMs: Long = DEFAULT_LAST_SEEN_TOUCH_THRESHOLD_MS,
        principalCacheTtlMs: Long = DEFAULT_PRINCIPAL_CACHE_TTL_MS,
        principalCacheMaxEntries: Int = DEFAULT_PRINCIPAL_CACHE_MAX_ENTRIES,
        principalCacheActive: () -> Boolean = { true },
        transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
        activityTouchScope: CoroutineScope? = null,
        supportsUserIdentityProvider: suspend (serverId: String) -> Boolean = { true },
        invalidationBus: AuthInvalidationBus = AuthInvalidationBus(),
        webPushRepository: WebPushRepository? = null,
    ) : this(
        components =
            buildComponents(
                accountRepository = accountRepository,
                sessionRepository = sessionRepository,
                apiKeyRepository = apiKeyRepository,
                userRepository = userRepository,
                passwordHasher = passwordHasher,
                authConfig = authConfig,
                sessionTtlMs = sessionTtlMs,
                clock = clock,
                idGenerator = idGenerator,
                preferencesRepository = preferencesRepository,
                emailLinkerFactory = { credentialAuth, _ ->
                    emailLinker?.also { linker ->
                        linker.addOnLinksChangedListener { accountId ->
                            credentialAuth.invalidateAccount(accountId)
                        }
                    }
                },
                maxConcurrentPasswordHashes = maxConcurrentPasswordHashes,
                lastSeenTouchThresholdMs = lastSeenTouchThresholdMs,
                principalCacheTtlMs = principalCacheTtlMs,
                principalCacheMaxEntries = principalCacheMaxEntries,
                principalCacheActive = principalCacheActive,
                transactionRunner = transactionRunner,
                activityTouchScope = activityTouchScope,
                supportsUserIdentityProvider = supportsUserIdentityProvider,
                invalidationBus = invalidationBus,
                webPushRepository = webPushRepository,
            ),
    )

    private constructor(components: AuthServiceComponents<*>) : this(
        authConfig = components.authConfig,
        emailLinker = components.emailLinker,
        clock = components.clock,
        credentialAuth = components.credentialAuth,
        localAuth = components.localAuth,
        accountProfiles = components.accountProfiles,
        accountManagement = components.accountManagement,
        apiKeys = components.apiKeys,
        preferences = components.preferences,
    )

    private data class AuthServiceComponents<L : EmailMediaUserLinker?>(
        val authConfig: AuthConfig,
        val emailLinker: L,
        val clock: () -> Long,
        val credentialAuth: CredentialAuthService,
        val localAuth: LocalAuthService,
        val accountProfiles: AccountProfileService,
        val accountManagement: AccountManagementService,
        val apiKeys: ApiKeyService,
        val preferences: UserPreferencesService,
    )

    /** Whether local username/password login and account creation are enabled. */
    val localLoginEnabled: Boolean
        get() = authConfig.localLoginEnabled

    /** Whether SSO sign-in links AUTO accounts to media users by email (OIDC enabled and OIDC_AUTO_LINK_BY_EMAIL on). */
    val emailLinkingEnabled: Boolean
        get() = emailLinker?.enabled ?: (authConfig.oidcEnabled && authConfig.oidc.autoLinkByEmail)

    fun addInvalidationListener(listener: (AuthInvalidationEvent) -> Unit): () -> Unit =
        credentialAuth.addInvalidationListener(listener)

    suspend fun resolveNoAuthAdmin(): Either<MiruError, MiruPrincipal> = credentialAuth.resolveNoAuthAdmin()

    suspend fun bootstrapAdminIfConfigured(): Either<MiruError, Boolean> = localAuth.bootstrapAdminIfConfigured()

    suspend fun isSetupRequired(): Either<MiruError, Boolean> = localAuth.isSetupRequired()

    suspend fun getAuthProviders(): Either<MiruError, AuthProvidersInfo> = localAuth.getAuthProviders()

    suspend fun setupInitialAdmin(
        username: String,
        password: String,
        email: String? = null,
    ): Either<MiruError, LoginResult> = localAuth.setupInitialAdmin(username, password, email)

    suspend fun login(
        username: String,
        password: String,
    ): Either<MiruError, LoginResult> = localAuth.login(username, password)

    suspend fun issueSessionForAccount(
        account: AuthAccountRecord,
        linkedMediaUserIds: Set<String>,
    ): Either<MiruError, LoginResult> = credentialAuth.issueSessionForAccount(account, linkedMediaUserIds)

    fun invalidateAccount(accountId: String) = credentialAuth.invalidateAccount(accountId)

    fun evictExpiredSessions(nowMs: Long = clock()) = credentialAuth.evictExpiredSessions(nowMs)

    fun invalidateAll() = credentialAuth.invalidateAll()

    fun invalidateAllCacheOnly() = credentialAuth.invalidateAllCacheOnly()

    fun applyRemoteInvalidation(message: AuthCacheInvalidationMessage) = credentialAuth.applyRemoteInvalidation(message)

    fun principalCacheSize(): Int = credentialAuth.principalCacheSize()

    suspend fun logout(signedToken: String?): Either<MiruError, Unit> = credentialAuth.logout(signedToken)

    suspend fun authenticateCookie(signedToken: String): Either<MiruError, MiruPrincipal> =
        credentialAuth.authenticateCookie(signedToken)

    suspend fun authenticateApiKey(rawKey: String): Either<MiruError, MiruPrincipal> =
        credentialAuth.authenticateApiKey(rawKey)

    suspend fun listAccounts(): Either<MiruError, List<AccountWithLinks>> = accountManagement.listAccounts()

    suspend fun createAccount(
        username: String,
        password: String,
        email: String? = null,
        role: MiruRole = MiruRole.USER,
        linkedMediaUserIds: Set<String> = emptySet(),
        displayName: String? = null,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        accountManagement.createAccount(
            username = username,
            password = password,
            email = email,
            role = role,
            linkedMediaUserIds = linkedMediaUserIds,
            displayName = displayName,
            profileImport = profileImport,
        )

    suspend fun createUnclaimedProfile(
        displayName: String,
        linkedMediaUserIds: Collection<String>,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        accountManagement.createUnclaimedProfile(displayName, linkedMediaUserIds, profileImport)

    suspend fun activateUnclaimedProfile(
        id: String,
        username: String,
        password: String,
        email: String? = null,
        role: String = MiruRole.USER.name,
    ): Either<MiruError, AccountWithLinks> =
        accountManagement.activateUnclaimedProfile(id, username, password, email, role)

    suspend fun mergeUnclaimedProfile(
        sourceId: String,
        targetAccountId: String,
        replaceConflictingServerLinks: Boolean = false,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        accountManagement.mergeUnclaimedProfile(sourceId, targetAccountId, replaceConflictingServerLinks, profileImport)

    suspend fun changeOwnPassword(
        principal: MiruPrincipal,
        currentPassword: String,
        newPassword: String,
    ): Either<MiruError, LoginResult?> = localAuth.changeOwnPassword(principal, currentPassword, newPassword)

    suspend fun updateAccount(
        id: String,
        actingAccountId: String,
        role: String? = null,
        roleMode: RoleMode? = null,
        disabled: Boolean? = null,
        password: String? = null,
        selfLinkLocked: Boolean? = null,
        displayName: String? = null,
        clearDisplayName: Boolean = false,
        clearAvatar: Boolean = false,
        importDisplayNameFromServerId: String? = null,
        importAvatarFromServerId: String? = null,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        accountManagement.updateAccount(
            id = id,
            actingAccountId = actingAccountId,
            role = role,
            roleMode = roleMode,
            disabled = disabled,
            password = password,
            selfLinkLocked = selfLinkLocked,
            displayName = displayName,
            clearDisplayName = clearDisplayName,
            clearAvatar = clearAvatar,
            importDisplayNameFromServerId = importDisplayNameFromServerId,
            importAvatarFromServerId = importAvatarFromServerId,
            profileImport = profileImport,
        )

    suspend fun importProfileFromServer(
        accountId: String,
        serverId: String,
        importDisplayName: Boolean,
        importAvatar: Boolean,
        profileImport: ProfileImportSources,
    ): Either<MiruError, AccountWithLinks> =
        accountProfiles.importProfileFromServer(accountId, serverId, importDisplayName, importAvatar, profileImport)

    suspend fun uploadAccountAvatar(
        id: String,
        bytes: ByteArray,
        declaredContentType: String? = null,
    ): Either<MiruError, AccountWithLinks> = accountProfiles.uploadAccountAvatar(id, bytes, declaredContentType)

    suspend fun deleteAccountAvatar(id: String): Either<MiruError, AccountWithLinks> =
        accountProfiles.deleteAccountAvatar(id)

    suspend fun deleteAccount(
        id: String,
        actingAccountId: String,
    ): Either<MiruError, Unit> = accountManagement.deleteAccount(id, actingAccountId)

    suspend fun setLinkedMediaUsers(
        accountId: String,
        mediaUserIds: Set<String>,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        accountManagement.setLinkedMediaUsers(accountId, mediaUserIds, profileImport)

    suspend fun setMediaUserLinkMode(
        accountId: String,
        mode: MediaUserLinkMode,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        accountManagement.setMediaUserLinkMode(accountId, mode, profileImport)

    suspend fun listApiKeys(accountId: String? = null): Either<MiruError, List<ApiKeyRecord>> =
        apiKeys.listApiKeys(accountId)

    suspend fun createApiKey(
        accountId: String,
        name: String,
        role: MiruRole,
        expiresAtMs: Long? = null,
        expiresIn: String? = null,
    ): Either<MiruError, CreatedApiKey> = apiKeys.createApiKey(accountId, name, role, expiresAtMs, expiresIn)

    suspend fun revokeApiKey(id: String): Either<MiruError, Unit> = apiKeys.revokeApiKey(id)

    suspend fun rotateApiKey(
        id: String,
        expiresAtMs: Long? = null,
        expiresIn: String? = null,
    ): Either<MiruError, CreatedApiKey> = apiKeys.rotateApiKey(id, expiresAtMs, expiresIn)

    companion object {
        /**
         * Single authoritative composition path for all auth domain services, supporting custom
         * [emailLinkerFactory] wiring (such as [AccountProfileAutoImporter] in `AuthRuntime`)
         * without duplicating service construction.
         */
        @Suppress("LongParameterList")
        fun <L : EmailMediaUserLinker?> compose(
            accountRepository: AuthAccountRepository,
            sessionRepository: AuthSessionRepository,
            apiKeyRepository: ApiKeyRepository,
            userRepository: UserRepository,
            passwordHasher: PasswordHasher,
            authConfig: AuthConfig,
            sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
            clock: () -> Long = { System.currentTimeMillis() },
            idGenerator: () -> String = { UUID.randomUUID().toString() },
            preferencesRepository: UserPreferencesRepository? = null,
            maxConcurrentPasswordHashes: Int = DEFAULT_MAX_CONCURRENT_PASSWORD_HASHES,
            lastSeenTouchThresholdMs: Long = DEFAULT_LAST_SEEN_TOUCH_THRESHOLD_MS,
            principalCacheTtlMs: Long = DEFAULT_PRINCIPAL_CACHE_TTL_MS,
            principalCacheMaxEntries: Int = DEFAULT_PRINCIPAL_CACHE_MAX_ENTRIES,
            principalCacheActive: () -> Boolean = { true },
            transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
            activityTouchScope: CoroutineScope? = null,
            supportsUserIdentityProvider: suspend (serverId: String) -> Boolean = { true },
            invalidationBus: AuthInvalidationBus = AuthInvalidationBus(),
            webPushRepository: WebPushRepository? = null,
            emailLinkerFactory: (
                credentialAuth: CredentialAuthService,
                accountProfiles: AccountProfileService,
            ) -> L,
        ): ComposedAuthCore<L> {
            val components =
                buildComponents(
                    accountRepository = accountRepository,
                    sessionRepository = sessionRepository,
                    apiKeyRepository = apiKeyRepository,
                    userRepository = userRepository,
                    passwordHasher = passwordHasher,
                    authConfig = authConfig,
                    sessionTtlMs = sessionTtlMs,
                    clock = clock,
                    idGenerator = idGenerator,
                    preferencesRepository = preferencesRepository,
                    emailLinkerFactory = emailLinkerFactory,
                    maxConcurrentPasswordHashes = maxConcurrentPasswordHashes,
                    lastSeenTouchThresholdMs = lastSeenTouchThresholdMs,
                    principalCacheTtlMs = principalCacheTtlMs,
                    principalCacheMaxEntries = principalCacheMaxEntries,
                    principalCacheActive = principalCacheActive,
                    transactionRunner = transactionRunner,
                    activityTouchScope = activityTouchScope,
                    supportsUserIdentityProvider = supportsUserIdentityProvider,
                    invalidationBus = invalidationBus,
                    webPushRepository = webPushRepository,
                )
            return ComposedAuthCore(
                authService = AuthService(components),
                emailLinker = components.emailLinker,
            )
        }

        @Suppress("LongParameterList")
        private fun <L : EmailMediaUserLinker?> buildComponents(
            accountRepository: AuthAccountRepository,
            sessionRepository: AuthSessionRepository,
            apiKeyRepository: ApiKeyRepository,
            userRepository: UserRepository,
            passwordHasher: PasswordHasher,
            authConfig: AuthConfig,
            sessionTtlMs: Long,
            clock: () -> Long,
            idGenerator: () -> String,
            preferencesRepository: UserPreferencesRepository?,
            emailLinkerFactory: (
                credentialAuth: CredentialAuthService,
                accountProfiles: AccountProfileService,
            ) -> L,
            maxConcurrentPasswordHashes: Int,
            lastSeenTouchThresholdMs: Long,
            principalCacheTtlMs: Long,
            principalCacheMaxEntries: Int,
            principalCacheActive: () -> Boolean,
            transactionRunner: DatabaseTransactionRunner,
            activityTouchScope: CoroutineScope?,
            supportsUserIdentityProvider: suspend (serverId: String) -> Boolean,
            invalidationBus: AuthInvalidationBus,
            webPushRepository: WebPushRepository? = null,
        ): AuthServiceComponents<L> {
            val passwordExecutor = PasswordHashExecutor(passwordHasher, maxConcurrentPasswordHashes)
            val sessionIssuer =
                SessionIssuer(
                    sessionRepository = sessionRepository,
                    authConfig = authConfig,
                    sessionTtlMs = sessionTtlMs,
                    clock = clock,
                    idGenerator = idGenerator,
                )
            val credentialAuth =
                CredentialAuthService(
                    accountRepository = accountRepository,
                    sessionRepository = sessionRepository,
                    apiKeyRepository = apiKeyRepository,
                    authConfig = authConfig,
                    sessionIssuer = sessionIssuer,
                    invalidationBus = invalidationBus,
                    cacheConfig =
                        CredentialCacheConfig(
                            lastSeenTouchThresholdMs = lastSeenTouchThresholdMs,
                            principalCacheTtlMs = principalCacheTtlMs,
                            principalCacheMaxEntries = principalCacheMaxEntries,
                            principalCacheActive = principalCacheActive,
                        ),
                    clock = clock,
                    activityTouchScope = activityTouchScope,
                )
            val accountProfiles =
                AccountProfileService(
                    accountRepository = accountRepository,
                    userRepository = userRepository,
                    credentialAuthService = credentialAuth,
                    clock = clock,
                )
            val emailLinker = emailLinkerFactory(credentialAuth, accountProfiles)
            val localAuth =
                LocalAuthService(
                    accountRepository = accountRepository,
                    sessionRepository = sessionRepository,
                    passwordExecutor = passwordExecutor,
                    sessionIssuer = sessionIssuer,
                    credentialAuthService = credentialAuth,
                    authConfig = authConfig,
                    transactionRunner = transactionRunner,
                    clock = clock,
                    idGenerator = idGenerator,
                    webPushRepository = webPushRepository,
                )
            val accountManagement =
                AccountManagementService(
                    accountRepository = accountRepository,
                    sessionRepository = sessionRepository,
                    userRepository = userRepository,
                    passwordExecutor = passwordExecutor,
                    credentialAuthService = credentialAuth,
                    accountProfileService = accountProfiles,
                    authConfig = authConfig,
                    emailLinker = emailLinker,
                    transactionRunner = transactionRunner,
                    clock = clock,
                    idGenerator = idGenerator,
                    supportsUserIdentityProvider = supportsUserIdentityProvider,
                    webPushRepository = webPushRepository,
                )
            val apiKeys =
                ApiKeyService(
                    accountRepository = accountRepository,
                    apiKeyRepository = apiKeyRepository,
                    credentialAuthService = credentialAuth,
                    transactionRunner = transactionRunner,
                    clock = clock,
                    idGenerator = idGenerator,
                )
            val preferences =
                UserPreferencesService(
                    accountRepository = accountRepository,
                    preferencesRepository = preferencesRepository,
                    clock = clock,
                )
            return AuthServiceComponents(
                authConfig = authConfig,
                emailLinker = emailLinker,
                clock = clock,
                credentialAuth = credentialAuth,
                localAuth = localAuth,
                accountProfiles = accountProfiles,
                accountManagement = accountManagement,
                apiKeys = apiKeys,
                preferences = preferences,
            )
        }

        const val PROVIDER_UNCLAIMED = app.hononeko.miru.persistence.model.PROVIDER_UNCLAIMED
        const val PROVIDER_NONE = app.hononeko.miru.persistence.model.PROVIDER_NONE
        const val SYSTEM_NOAUTH_ADMIN_ID = app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
        const val SYSTEM_NOAUTH_ADMIN_USERNAME = app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
        const val MIN_USERNAME_LENGTH = 3
        const val MAX_USERNAME_LENGTH = 64
        const val MAX_DISPLAY_NAME_LENGTH = 100
        const val MAX_LINKED_MEDIA_USER_IDS = 50
        const val DEFAULT_MAX_CONCURRENT_PASSWORD_HASHES = 4
        const val MIN_PASSWORD_LENGTH = PasswordPolicy.MIN_LENGTH
        const val MAX_API_KEY_NAME_LENGTH = 100
        const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
        const val DEFAULT_SESSION_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        const val DEFAULT_LAST_SEEN_TOUCH_THRESHOLD_MS = 60_000L
        const val DEFAULT_PRINCIPAL_CACHE_TTL_MS = 15_000L
        const val DEFAULT_HA_PRINCIPAL_CACHE_TTL_MS = 5_000L
        const val DEFAULT_PRINCIPAL_CACHE_MAX_ENTRIES = 1_024
    }
}
