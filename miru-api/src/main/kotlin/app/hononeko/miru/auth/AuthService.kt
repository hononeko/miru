package app.hononeko.miru.auth

import app.hononeko.miru.artwork.AvatarImageValidator
import app.hononeko.miru.auth.oidc.OidcAuthService.Companion.PROVIDER_OIDC
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.AccountResponse
import app.hononeko.miru.http.LinkedMediaUserDto
import app.hononeko.miru.http.PrincipalResponse
import app.hononeko.miru.http.UpdateProfileRequest
import app.hononeko.miru.http.UpdateUserPreferencesRequest
import app.hononeko.miru.http.UserPreferencesResponse
import app.hononeko.miru.http.toResponse
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.isUniqueConstraintError
import app.hononeko.miru.persistence.withBackgroundWritePriority
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.PROVIDER_NONE
import app.hononeko.miru.persistence.model.PROVIDER_UNCLAIMED
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.isLoginAccount
import app.hononeko.miru.persistence.model.isNoAuth
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class LoginResult(
    val principal: MiruPrincipal,
    val signedToken: String,
    val expiresAtMs: Long,
) {
    override fun toString(): String =
        "LoginResult(principal=$principal, signedToken=***, expiresAtMs=$expiresAtMs)"
}

data class AccountWithLinks(
    val account: AuthAccountRecord,
    val linkedMediaUserIds: Set<String>,
)

data class CreatedApiKey(
    val record: ApiKeyRecord,
    val rawKey: String,
) {
    override fun toString(): String =
        "CreatedApiKey(record=$record, rawKey=***)"
}

data class AuthProvidersInfo(
    val authMode: String,
    val localEnabled: Boolean,
    val oidcEnabled: Boolean,
    val oidcDisplayName: String,
    val oidcLoginUrl: String?,
    val oidcLogoutUrl: String?,
    val setupRequired: Boolean,
)

sealed interface AuthInvalidationEvent {
    data class CredentialRevoked(
        val kind: CachedCredentialKind,
        val credentialHash: String,
    ) : AuthInvalidationEvent

    data class AccountSessionsRevoked(
        val accountId: String,
    ) : AuthInvalidationEvent

    data class AccountChanged(
        val accountId: String,
    ) : AuthInvalidationEvent

    data object AllInvalidated : AuthInvalidationEvent
}

@Suppress("LongParameterList", "TooManyFunctions")
class AuthService(
    private val accountRepository: AuthAccountRepository,
    private val sessionRepository: AuthSessionRepository,
    private val apiKeyRepository: ApiKeyRepository,
    private val userRepository: UserRepository,
    private val passwordHasher: PasswordHasher,
    private val authConfig: AuthConfig,
    private val sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val preferencesRepository: UserPreferencesRepository? = null,
    private val emailLinker: EmailMediaUserLinker? = null,
    private val maxConcurrentPasswordHashes: Int = DEFAULT_MAX_CONCURRENT_PASSWORD_HASHES,
    private val lastSeenTouchThresholdMs: Long = DEFAULT_LAST_SEEN_TOUCH_THRESHOLD_MS,
    private val principalCacheTtlMs: Long = DEFAULT_PRINCIPAL_CACHE_TTL_MS,
    private val principalCacheMaxEntries: Int = DEFAULT_PRINCIPAL_CACHE_MAX_ENTRIES,
    principalCacheActive: () -> Boolean = { true },
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val activityTouchScope: CoroutineScope? = null,
    private val supportsUserIdentityProvider: suspend (serverId: String) -> Boolean = { true },
) {
    private data class InFlightAuthKey(
        val kind: CachedCredentialKind,
        val hash: String,
        val generation: Long,
    )

    private data class ActivityTouchKey(
        val kind: CachedCredentialKind,
        val credentialId: String,
    )

    private val principalCache =
        BoundedPrincipalCache(
            ttlMs = principalCacheTtlMs,
            maxEntries = principalCacheMaxEntries,
            isCacheActive = principalCacheActive,
        )
    private val inFlightAuthLookups =
        ConcurrentHashMap<InFlightAuthKey, CompletableDeferred<Either<MiruError, MiruPrincipal>>>()
    private val activeActivityTouches = ConcurrentHashMap.newKeySet<ActivityTouchKey>()

    init {
        require(maxConcurrentPasswordHashes >= 1) { "maxConcurrentPasswordHashes must be >= 1" }
        require(lastSeenTouchThresholdMs >= 0L) { "lastSeenTouchThresholdMs must be >= 0" }
        require(principalCacheTtlMs >= 0L) { "principalCacheTtlMs must be >= 0" }
        require(principalCacheMaxEntries >= 0) { "principalCacheMaxEntries must be >= 0" }
        emailLinker?.addOnLinksChangedListener { accountId ->
            invalidateAccount(accountId)
        }
    }

    private val logger = LoggerFactory.getLogger(AuthService::class.java)
    private val setupMutex = Mutex()
    private val noAuthBootstrapMutex = Mutex()
    private val passwordHashSemaphore = Semaphore(maxConcurrentPasswordHashes)
    private val invalidationListeners = CopyOnWriteArrayList<(AuthInvalidationEvent) -> Unit>()

    fun addInvalidationListener(listener: (AuthInvalidationEvent) -> Unit): () -> Unit {
        invalidationListeners += listener
        return { invalidationListeners -= listener }
    }

    private fun emitInvalidation(event: AuthInvalidationEvent) {
        for (listener in invalidationListeners) {
            listener(event)
        }
    }
    private val dummyPasswordHash: String by lazy {
        passwordHasher.hash("miru-constant-time-dummy-password")
    }

    /**
     * Resolves the active persisted `ADMIN` principal for `AUTH_MODE=none`.
     *
     * Prefers an existing active login `ADMIN` (`LOCAL`/`OIDC`) so switching `LOCAL`/`OIDC` -> `NONE` -> `LOCAL`/`OIDC`
     * is lossless; otherwise idempotently bootstraps and returns the dedicated persisted `system-noauth-admin` row.
     */
    suspend fun resolveNoAuthAdmin(): Either<MiruError, MiruPrincipal> =
        either {
            val now = clock()
            when (
                val cached =
                    principalCache.getAndClaimActivityUpdate(
                        kind = CachedCredentialKind.NO_AUTH,
                        hash = NO_AUTH_CACHE_KEY,
                        nowMs = now,
                        touchThresholdMs = Long.MAX_VALUE,
                    )
            ) {
                is PrincipalCacheLookup.Hit -> return@either cached.entry.principal
                is PrincipalCacheLookup.ExpiredCredential, PrincipalCacheLookup.Miss -> Unit
            }

            val generation = principalCache.currentGeneration()
            coalescePrincipalMiss(CachedCredentialKind.NO_AUTH, NO_AUTH_CACHE_KEY, generation) {
                either {
                    val preferredUsername = authConfig.adminUsername?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    val existingLoginAdmin = accountRepository.findPrimaryActiveLoginAdmin(preferredUsername).bind()
                    val account = existingLoginAdmin ?: ensureSystemNoAuthAdminAccount().bind()
                    val linkedMediaUserIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
                    val principal = account.toPrincipal(linkedMediaUserIds, AuthSource.NO_AUTH)

                    principalCache.putIfGeneration(
                        entry =
                            CachedAuthEntry(
                                kind = CachedCredentialKind.NO_AUTH,
                                credentialHash = NO_AUTH_CACHE_KEY,
                                credentialId = account.id,
                                accountId = account.id,
                                principal = principal,
                                credentialExpiresAtMs = null,
                                cachedAtMs = now,
                                cacheExpiresAtMs = now + principalCacheTtlMs,
                                lastActivityAtMs = now,
                            ),
                        expectedGeneration = generation,
                    )
                    principal
                }
            }.bind()
        }

    private suspend fun ensureSystemNoAuthAdminAccount(): Either<MiruError, AuthAccountRecord> =
        either {
            val existing = accountRepository.findById(SYSTEM_NOAUTH_ADMIN_ID).bind()
            if (existing != null) {
                return@either existing
            }
            noAuthBootstrapMutex.withLock {
                val rechecked = accountRepository.findById(SYSTEM_NOAUTH_ADMIN_ID).bind()
                if (rechecked != null) {
                    return@withLock rechecked
                }
                val now = clock()
                val systemAdmin =
                    AuthAccountRecord(
                        id = SYSTEM_NOAUTH_ADMIN_ID,
                        username = SYSTEM_NOAUTH_ADMIN_USERNAME,
                        usernameNormalized = SYSTEM_NOAUTH_ADMIN_USERNAME,
                        email = null,
                        passwordHash = "",
                        role = MiruRole.ADMIN.name,
                        disabled = false,
                        authProvider = PROVIDER_NONE,
                        externalSubject = null,
                        mediaUserLinkMode = MediaUserLinkMode.MANUAL.name,
                        roleMode = RoleMode.MANUAL.name,
                        emailVerified = null,
                        displayName = null,
                        createdAtMs = now,
                        updatedAtMs = now,
                    )
                val inserted = accountRepository.insertIfAbsent(systemAdmin).bind()
                if (inserted) {
                    logger.info("Bootstrapped persisted system no-auth admin account '{}'", SYSTEM_NOAUTH_ADMIN_ID)
                }
                accountRepository.findById(SYSTEM_NOAUTH_ADMIN_ID).bind()
                    ?: raise(MiruError.InternalError("Failed to resolve system no-auth admin account after bootstrap"))
            }
        }

    suspend fun bootstrapAdminIfConfigured(): Either<MiruError, Boolean> =
        either {
            val adminUsername = authConfig.adminUsername
            val adminPassword = authConfig.adminPassword
            if (!authConfig.localLoginEnabled || adminUsername.isNullOrBlank() || adminPassword.isNullOrBlank()) {
                return@either false
            }

            setupMutex.withLock {
                val existingAdmins = accountRepository.countAdmins().bind()
                if (existingAdmins > 0L) {
                    return@either false
                }

                val validated = validateCredentials(adminUsername, adminPassword, email = null).bind()
                val existingByUsername = accountRepository.findByNormalizedUsername(validated.usernameNormalized).bind()
                ensure(existingByUsername == null) {
                    MiruError.Conflict("Username '${validated.username}' already exists")
                }

                val passwordHash = hashPassword(adminPassword)
                val now = clock()
                val promoted =
                    promoteSystemNoAuthAdminToLocalIfPresent(
                        username = validated.username,
                        usernameNormalized = validated.usernameNormalized,
                        email = null,
                        passwordHash = passwordHash,
                        nowMs = now,
                    ).bind()
                if (promoted != null) {
                    principalCache.invalidateByAccountId(promoted.id)
                    logger.info("Promoted system no-auth admin account in-place to local admin '{}'", validated.username)
                } else {
                    val record =
                        AuthAccountRecord(
                            id = idGenerator(),
                            username = validated.username,
                            usernameNormalized = validated.usernameNormalized,
                            email = null,
                            passwordHash = passwordHash,
                            role = MiruRole.ADMIN.name,
                            disabled = false,
                            createdAtMs = now,
                            updatedAtMs = now,
                        )
                    accountRepository.insert(record).bind()
                    logger.info("Bootstrapped initial local admin account '{}'", validated.username)
                }
                true
            }
        }

    /**
     * Anyone who can reach Miru can complete first-run setup, so it is only open before the first login account exists.
     * Unclaimed profiles do not block first-run setup if an instance starts in AUTH_MODE=NONE and later enables LOCAL.
     * An instance that loses its last admin, for example when SSO groups change, must not open it again.
     */
    suspend fun isSetupRequired(): Either<MiruError, Boolean> =
        either {
            authConfig.localLoginEnabled && accountRepository.countLoginAccounts().bind() == 0L
        }

    suspend fun getAuthProviders(): Either<MiruError, AuthProvidersInfo> =
        either {
            val setupRequired = isSetupRequired().bind()
            val oidcEnabled = authConfig.oidcEnabled
            AuthProvidersInfo(
                authMode = authConfig.mode.name.lowercase(),
                localEnabled = authConfig.localLoginEnabled,
                oidcEnabled = oidcEnabled,
                oidcDisplayName = authConfig.oidc.displayName,
                oidcLoginUrl = if (oidcEnabled) "/api/v1/auth/oidc/login" else null,
                oidcLogoutUrl = if (oidcEnabled) "/api/v1/auth/oidc/logout" else null,
                setupRequired = setupRequired,
            )
        }

    suspend fun setupInitialAdmin(
        username: String,
        password: String,
        email: String? = null,
    ): Either<MiruError, LoginResult> =
        either {
            ensure(authConfig.localLoginEnabled) {
                MiruError.Conflict("Local authentication is disabled")
            }

            val (created, linkedMediaUserIds) =
                setupMutex.withLock {
                    ensure(accountRepository.countLoginAccounts().bind() == 0L) {
                        MiruError.Conflict("First-run setup is only available before the first account exists")
                    }
                    val validated = validateCredentials(username, password, email).bind()
                    val passwordHash = hashPassword(password)
                    transactionRunner
                        .withTransaction {
                            either {
                                ensure(accountRepository.countLoginAccounts().bind() == 0L) {
                                    MiruError.Conflict("First-run setup is only available before the first account exists")
                                }

                                val existingByUsername = accountRepository.findByNormalizedUsername(validated.usernameNormalized).bind()
                                ensure(existingByUsername == null) {
                                    MiruError.Conflict("Username '${validated.username}' already exists")
                                }

                                val now = clock()
                                val promoted =
                                    promoteSystemNoAuthAdminToLocalIfPresent(
                                        username = validated.username,
                                        usernameNormalized = validated.usernameNormalized,
                                        email = validated.email,
                                        passwordHash = passwordHash,
                                        nowMs = now,
                                    ).bind()
                                if (promoted != null) {
                                    principalCache.invalidateByAccountId(promoted.id)
                                    val links = accountRepository.findLinkedMediaUserIds(promoted.id).bind()
                                    promoted to links
                                } else {
                                    val account =
                                        AuthAccountRecord(
                                            id = idGenerator(),
                                            username = validated.username,
                                            usernameNormalized = validated.usernameNormalized,
                                            email = validated.email,
                                            passwordHash = passwordHash,
                                            role = MiruRole.ADMIN.name,
                                            disabled = false,
                                            createdAtMs = now,
                                            updatedAtMs = now,
                                        )
                                    accountRepository.insert(account).bind() to emptySet()
                                }
                            }
                        }.bind()
                        .bind()
                }

            logger.info("Created initial admin account '{}' via first-run setup", created.username)
            issueSession(created, linkedMediaUserIds = linkedMediaUserIds).bind()
        }

    private suspend fun promoteSystemNoAuthAdminToLocalIfPresent(
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        nowMs: Long,
    ): Either<MiruError, AuthAccountRecord?> =
        either {
            val existing = accountRepository.findById(SYSTEM_NOAUTH_ADMIN_ID).bind()
            if (existing == null || !existing.isNoAuth()) {
                return@either null
            }
            accountRepository
                .promoteNoAuthToLocal(
                    id = SYSTEM_NOAUTH_ADMIN_ID,
                    username = username,
                    usernameNormalized = usernameNormalized,
                    email = email,
                    passwordHash = passwordHash,
                    updatedAtMs = nowMs,
                ).mapLeft { err ->
                    if (isUniqueConstraintError(err)) {
                        MiruError.Conflict("Username '$username' already exists")
                    } else {
                        err
                    }
                }.bind()
        }

    suspend fun login(
        username: String,
        password: String,
    ): Either<MiruError, LoginResult> =
        either {
            ensure(authConfig.localLoginEnabled) {
                MiruError.Conflict("Local authentication is disabled")
            }

            val normalized = username.trim().lowercase()
            val account = accountRepository.findByNormalizedUsername(normalized).bind()

            if (account == null || !account.isLoginAccount() || !account.authProvider.equals("LOCAL", ignoreCase = true)) {
                verifyPassword(password, dummyPasswordHash)
                raise(MiruError.Unauthorized("Invalid username or password"))
            }

            val passwordMatches = verifyPassword(password, account.passwordHash)
            ensure(passwordMatches) {
                MiruError.Unauthorized("Invalid username or password")
            }
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val linkedMediaUserIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            issueSession(account, linkedMediaUserIds).bind()
        }

    suspend fun issueSessionForAccount(
        account: AuthAccountRecord,
        linkedMediaUserIds: Set<String>,
    ): Either<MiruError, LoginResult> =
        either {
            ensure(account.isLoginAccount()) {
                MiruError.Unauthorized("Non-login accounts cannot sign in")
            }
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }
            issueSession(account, linkedMediaUserIds).bind()
        }

    fun invalidateAccount(accountId: String) {
        principalCache.invalidateByAccountId(accountId)
        emitInvalidation(AuthInvalidationEvent.AccountChanged(accountId))
    }

    fun evictExpiredSessions(nowMs: Long = clock()) {
        principalCache.evictExpired(nowMs)
    }

    fun invalidateAll() {
        principalCache.invalidateAll()
        emitInvalidation(AuthInvalidationEvent.AllInvalidated)
    }

    fun principalCacheSize(): Int = principalCache.size()

    suspend fun logout(signedToken: String?): Either<MiruError, Unit> =
        either {
            if (signedToken.isNullOrBlank()) {
                return@either
            }
            val rawToken =
                TokenCrypto.verifySignedSessionToken(signedToken, authConfig.sessionSecret)
                    ?: return@either
            val tokenHash = TokenCrypto.sha256Hex(rawToken)
            sessionRepository.deleteByTokenHash(tokenHash).bind()
            principalCache.invalidateByKey(CachedCredentialKind.SESSION, tokenHash)
            emitInvalidation(AuthInvalidationEvent.CredentialRevoked(CachedCredentialKind.SESSION, tokenHash))
        }

    suspend fun authenticateCookie(signedToken: String): Either<MiruError, MiruPrincipal> =
        either {
            val rawToken =
                TokenCrypto.verifySignedSessionToken(signedToken, authConfig.sessionSecret)
                    ?: raise(MiruError.Unauthorized("Invalid session token"))

            val tokenHash = TokenCrypto.sha256Hex(rawToken)
            val now = clock()

            when (
                val cached =
                    principalCache.getAndClaimActivityUpdate(
                        kind = CachedCredentialKind.SESSION,
                        hash = tokenHash,
                        nowMs = now,
                        touchThresholdMs = lastSeenTouchThresholdMs,
                    )
            ) {
                is PrincipalCacheLookup.Hit -> {
                    if (cached.shouldPersistActivity) {
                        dispatchOrPersistActivityWrite(
                            kind = CachedCredentialKind.SESSION,
                            credentialId = cached.entry.credentialId,
                            hash = tokenHash,
                        ) {
                            sessionRepository.touchLastSeen(cached.entry.credentialId, now)
                        }.bind()
                    }
                    return@either cached.entry.principal
                }

                is PrincipalCacheLookup.ExpiredCredential -> {
                    sessionRepository.deleteByTokenHash(tokenHash).bind()
                    raise(MiruError.Unauthorized("Session expired"))
                }

                PrincipalCacheLookup.Miss -> Unit
            }

            val generation = principalCache.currentGeneration()
            coalescePrincipalMiss(CachedCredentialKind.SESSION, tokenHash, generation) {
                either {
                    val context =
                        sessionRepository.findSessionAuthContextByTokenHash(tokenHash).bind()
                            ?: raise(MiruError.Unauthorized("Session not found"))

                    if (context.session.expiresAtMs <= now) {
                        sessionRepository.deleteByTokenHash(tokenHash).bind()
                        raise(MiruError.Unauthorized("Session expired"))
                    }

                    if (!context.account.isLoginAccount()) {
                        principalCache.invalidateByAccountId(context.account.id)
                        raise(MiruError.Unauthorized("Non-login accounts cannot authenticate"))
                    }
                    if (context.account.disabled) {
                        principalCache.invalidateByAccountId(context.account.id)
                        raise(MiruError.Unauthorized("Account is disabled"))
                    }

                    val effectiveLastSeenAtMs =
                        if (BoundedPrincipalCache.shouldPersistActivity(context.session.lastSeenAtMs, now, lastSeenTouchThresholdMs)) {
                            dispatchOrPersistMissActivityWrite(
                                kind = CachedCredentialKind.SESSION,
                                credentialId = context.session.id,
                                hash = tokenHash,
                            ) {
                                sessionRepository.touchLastSeen(context.session.id, now)
                            }.bind()
                            now
                        } else {
                            context.session.lastSeenAtMs
                        }

                    val principal = context.account.toPrincipal(context.linkedMediaUserIds, AuthSource.SESSION_COOKIE)
                    principalCache.putIfGeneration(
                        entry =
                            CachedAuthEntry(
                                kind = CachedCredentialKind.SESSION,
                                credentialHash = tokenHash,
                                credentialId = context.session.id,
                                accountId = context.account.id,
                                principal = principal,
                                credentialExpiresAtMs = context.session.expiresAtMs,
                                cachedAtMs = now,
                                cacheExpiresAtMs = now + principalCacheTtlMs,
                                lastActivityAtMs = effectiveLastSeenAtMs,
                            ),
                        expectedGeneration = generation,
                    )
                    principal
                }
            }.bind()
        }

    suspend fun authenticateApiKey(rawKey: String): Either<MiruError, MiruPrincipal> =
        either {
            val trimmed = rawKey.trim()
            ensure(trimmed.isNotEmpty()) {
                MiruError.Unauthorized("Missing API key")
            }

            val keyHash = TokenCrypto.sha256Hex(trimmed)
            val now = clock()

            when (
                val cached =
                    principalCache.getAndClaimActivityUpdate(
                        kind = CachedCredentialKind.API_KEY,
                        hash = keyHash,
                        nowMs = now,
                        touchThresholdMs = lastSeenTouchThresholdMs,
                    )
            ) {
                is PrincipalCacheLookup.Hit -> {
                    if (cached.shouldPersistActivity) {
                        dispatchOrPersistActivityWrite(
                            kind = CachedCredentialKind.API_KEY,
                            credentialId = cached.entry.credentialId,
                            hash = keyHash,
                        ) {
                            apiKeyRepository.updateLastUsed(cached.entry.credentialId, now)
                        }.bind()
                    }
                    return@either cached.entry.principal
                }

                is PrincipalCacheLookup.ExpiredCredential -> {
                    raise(MiruError.Unauthorized("API key has expired"))
                }

                PrincipalCacheLookup.Miss -> Unit
            }

            val generation = principalCache.currentGeneration()
            coalescePrincipalMiss(CachedCredentialKind.API_KEY, keyHash, generation) {
                either {
                    val context =
                        apiKeyRepository.findApiKeyAuthContextByKeyHash(keyHash).bind()
                            ?: raise(MiruError.Unauthorized("Invalid API key"))

                    ensure(context.apiKey.revokedAtMs == null) {
                        MiruError.Unauthorized("API key has been revoked")
                    }
                    val expiresAtMs = context.apiKey.expiresAtMs
                    ensure(expiresAtMs == null || expiresAtMs > now) {
                        MiruError.Unauthorized("API key has expired")
                    }
                    if (!context.account.isLoginAccount()) {
                        principalCache.invalidateByAccountId(context.account.id)
                        raise(MiruError.Unauthorized("Non-login accounts cannot authenticate"))
                    }
                    if (context.account.disabled) {
                        principalCache.invalidateByAccountId(context.account.id)
                        raise(MiruError.Unauthorized("Account is disabled"))
                    }

                    val effectiveLastUsedAtMs =
                        if (BoundedPrincipalCache.shouldPersistActivity(context.apiKey.lastUsedAtMs, now, lastSeenTouchThresholdMs)) {
                            dispatchOrPersistMissActivityWrite(
                                kind = CachedCredentialKind.API_KEY,
                                credentialId = context.apiKey.id,
                                hash = keyHash,
                            ) {
                                apiKeyRepository.updateLastUsed(context.apiKey.id, now)
                            }.bind()
                            now
                        } else {
                            context.apiKey.lastUsedAtMs
                        }

                    val accountRole = parseRole(context.account.role)
                    val keyRole = parseRole(context.apiKey.role)
                    val effectiveRole =
                        if (accountRole == MiruRole.USER) {
                            MiruRole.USER
                        } else {
                            keyRole
                        }

                    val principal =
                        MiruPrincipal(
                            accountId = context.account.id,
                            username = context.account.username,
                            email = context.account.email,
                            role = effectiveRole,
                            linkedMediaUserIds = context.linkedMediaUserIds,
                            authSource = AuthSource.API_KEY,
                            authProvider = context.account.authProvider,
                            displayName = context.account.displayName,
                            avatarSourceServerId = context.account.avatarSourceServerId,
                            avatarUpdatedAtMs = context.account.avatarUpdatedAtMs,
                        )
                    principalCache.putIfGeneration(
                        entry =
                            CachedAuthEntry(
                                kind = CachedCredentialKind.API_KEY,
                                credentialHash = keyHash,
                                credentialId = context.apiKey.id,
                                accountId = context.account.id,
                                principal = principal,
                                credentialExpiresAtMs = context.apiKey.expiresAtMs,
                                cachedAtMs = now,
                                cacheExpiresAtMs = now + principalCacheTtlMs,
                                lastActivityAtMs = effectiveLastUsedAtMs,
                            ),
                        expectedGeneration = generation,
                    )
                    principal
                }
            }.bind()
        }

    private suspend fun coalescePrincipalMiss(
        kind: CachedCredentialKind,
        hash: String,
        generation: Long,
        load: suspend () -> Either<MiruError, MiruPrincipal>,
    ): Either<MiruError, MiruPrincipal> {
        if (!principalCache.enabled) {
            return load()
        }
        val key = InFlightAuthKey(kind = kind, hash = hash, generation = generation)
        while (true) {
            val mine = CompletableDeferred<Either<MiruError, MiruPrincipal>>()
            val running = inFlightAuthLookups.putIfAbsent(key, mine)
            if (running != null) {
                try {
                    return running.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            return try {
                val result = load()
                mine.complete(result)
                result
            } catch (e: Throwable) {
                mine.completeExceptionally(e)
                throw e
            } finally {
                inFlightAuthLookups.remove(key, mine)
            }
        }
    }

    private suspend fun dispatchOrPersistActivityWrite(
        kind: CachedCredentialKind,
        credentialId: String,
        hash: String,
        block: suspend () -> Either<MiruError.PersistenceError, Boolean>,
    ): Either<MiruError, Unit> {
        val scope = activityTouchScope ?: return persistActivityWrite(kind, hash, block)
        launchActivityTouch(scope, kind, credentialId, hash, block)
        return Either.Right(Unit)
    }

    private suspend fun dispatchOrPersistMissActivityWrite(
        kind: CachedCredentialKind,
        credentialId: String,
        hash: String,
        block: suspend () -> Either<MiruError.PersistenceError, Boolean>,
    ): Either<MiruError, Unit> {
        val scope = activityTouchScope ?: return block().map {}
        launchActivityTouch(scope, kind, credentialId, hash, block)
        return Either.Right(Unit)
    }

    private fun launchActivityTouch(
        scope: CoroutineScope,
        kind: CachedCredentialKind,
        credentialId: String,
        hash: String,
        block: suspend () -> Either<MiruError.PersistenceError, Boolean>,
    ) {
        val touchKey = ActivityTouchKey(kind = kind, credentialId = credentialId)
        if (!activeActivityTouches.add(touchKey)) return
        scope.launch {
            try {
                when (val result = withBackgroundWritePriority { block() }) {
                    is Either.Left -> {
                        principalCache.invalidateByKey(kind, hash)
                        logger.debug("Async auth activity touch failed for {}: {}", kind, result.value.message)
                    }
                    is Either.Right -> {
                        if (!result.value) {
                            principalCache.invalidateByKey(kind, hash)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                principalCache.invalidateByKey(kind, hash)
                logger.debug("Async auth activity touch threw for {}: {}", kind, e.message)
            } finally {
                activeActivityTouches.remove(touchKey)
            }
        }
    }

    private suspend inline fun persistActivityWrite(
        kind: CachedCredentialKind,
        hash: String,
        crossinline block: suspend () -> Either<MiruError.PersistenceError, Boolean>,
    ): Either<MiruError, Unit> =
        when (val result = block()) {
            is Either.Left -> {
                principalCache.invalidateByKey(kind, hash)
                result
            }
            is Either.Right -> {
                if (!result.value) {
                    principalCache.invalidateByKey(kind, hash)
                    val message =
                        when (kind) {
                            CachedCredentialKind.SESSION -> "Session not found"
                            CachedCredentialKind.API_KEY -> "API key has been revoked or expired"
                            CachedCredentialKind.NO_AUTH -> "Authentication required"
                        }
                    Either.Left(MiruError.Unauthorized(message))
                } else {
                    Either.Right(Unit)
                }
            }
        }

    /** The `/auth/me` view of [principal]: its own display name and avatar, else those of its linked media users. */
    suspend fun resolvePrincipalResponse(principal: MiruPrincipal): Either<MiruError, PrincipalResponse> =
        either {
            val orderedProfiles =
                if (principal.linkedMediaUserIds.isNotEmpty()) {
                    userRepository
                        .findByIds(principal.linkedMediaUserIds)
                        .bind()
                        .sortedWith(ViewerIdentityResolver.stableProfileComparator)
                } else {
                    emptyList()
                }

            val resolvedDisplayName = ViewerIdentityResolver.resolveDisplayName(principal.displayName, orderedProfiles)
            val avatarUrl = ViewerIdentityResolver.accountAvatarUrl(principal.accountId, principal.avatarUpdatedAtMs)
            val linkedMediaUsers =
                orderedProfiles.map { profile ->
                    LinkedMediaUserDto(
                        id = profile.id,
                        serverId = profile.serverId,
                        username = profile.username,
                        displayName = profile.shownName,
                    )
                }

            principal.toResponse(
                avatarUrl = avatarUrl,
                resolvedDisplayName = resolvedDisplayName,
                linkedMediaUsers = linkedMediaUsers,
            )
        }

    /** Whether local username/password login and account creation are enabled. */
    val localLoginEnabled: Boolean
        get() = authConfig.localLoginEnabled

    /** Whether SSO sign-in links AUTO accounts to media users by email (OIDC enabled and OIDC_AUTO_LINK_BY_EMAIL on). */
    val emailLinkingEnabled: Boolean
        get() = emailLinker?.enabled ?: (authConfig.oidcEnabled && authConfig.oidc.autoLinkByEmail)

    suspend fun listAccounts(): Either<MiruError, List<AccountWithLinks>> =
        transactionRunner.withReadTransaction("auth_list_accounts") {
            val allAccounts = accountRepository.findAll().bind()
            val hasActiveLoginAdmin =
                allAccounts.any { it.isLoginAccount() && parseRole(it.role) == MiruRole.ADMIN && !it.disabled }
            val accounts =
                allAccounts.filter { account ->
                    !account.isNoAuth() || (authConfig.mode == AuthMode.NONE && !hasActiveLoginAdmin)
                }
            if (accounts.isEmpty()) {
                return@withReadTransaction emptyList()
            }
            val linksByMediaUser = accountRepository.findAllMediaUserLinks().bind()
            val linksByAccountId = HashMap<String, MutableSet<String>>()
            for ((mediaUserId, accountId) in linksByMediaUser) {
                linksByAccountId.getOrPut(accountId) { linkedSetOf() }.add(mediaUserId)
            }
            accounts.map { account ->
                AccountWithLinks(
                    account = account,
                    linkedMediaUserIds = linksByAccountId[account.id]?.toSet().orEmpty(),
                )
            }
        }

    suspend fun listAccountResponses(): Either<MiruError, List<AccountResponse>> =
        transactionRunner.withReadTransaction("auth_list_account_responses") {
            listAccounts().bind().map { toAccountResponse(it).bind() }
        }

    fun toAccountResponse(accountWithLinks: AccountWithLinks): Either<MiruError, AccountResponse> =
        either {
            val account = accountWithLinks.account
            val avatarUrl = ViewerIdentityResolver.accountAvatarUrl(account.id, account.avatarUpdatedAtMs)
            accountWithLinks.toResponse(avatarUrl = avatarUrl)
        }

    suspend fun createAccount(
        username: String,
        password: String,
        email: String? = null,
        role: MiruRole = MiruRole.USER,
        linkedMediaUserIds: Set<String> = emptySet(),
        displayName: String? = null,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val validated = validateCredentials(username, password, email).bind()
            val validatedDisplayName = validateOptionalDisplayName(displayName).bind()
            val normalizedLinks = normalizeAndValidateLinkedMediaUserIds(linkedMediaUserIds).bind()
            // Hash password before opening the DB transaction so CPU-bound Argon2id never holds a DB connection.
            val passwordHash = hashPassword(password)

            val created =
                transactionRunner
                    .withTransaction("auth_create_account") {
                        validateMediaUserLinks(normalizedLinks, excludingAccountId = null).bind()

                        val existing = accountRepository.findByNormalizedUsername(validated.usernameNormalized).bind()
                        ensure(existing == null) {
                            MiruError.Conflict("Username '${validated.username}' already exists")
                        }

                        val now = clock()
                        val account =
                            AuthAccountRecord(
                                id = idGenerator(),
                                username = validated.username,
                                usernameNormalized = validated.usernameNormalized,
                                email = validated.email,
                                passwordHash = passwordHash,
                                role = role.name,
                                disabled = false,
                                displayName = validatedDisplayName,
                                createdAtMs = now,
                                updatedAtMs = now,
                            )
                        accountRepository.insert(account).bind()
                        val stored =
                            if (normalizedLinks.isNotEmpty()) {
                                replaceLinksOrConflict(account.id, normalizedLinks, now).bind()
                                // Linking can give the account the name of a media user it links.
                                accountRepository.findById(account.id).bind() ?: account
                            } else {
                                account
                            }
                        AccountWithLinks(account = stored, linkedMediaUserIds = normalizedLinks)
                    }.bind()
            autoImportAvatarBestEffort(created, profileImport)
        }

    /**
     * Creates a non-login `UNCLAIMED` viewer profile linking one or more media users across servers.
     * Works in all auth modes (`LOCAL`, `OIDC`, `NONE`).
     */
    suspend fun createUnclaimedProfile(
        displayName: String,
        linkedMediaUserIds: Collection<String>,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val validatedDisplayName = validateExplicitDisplayName(displayName).bind()
            val normalizedLinks = normalizeAndValidateLinkedMediaUserIds(linkedMediaUserIds).bind()
            ensure(normalizedLinks.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one media user must be linked to an unclaimed profile",
                    fieldErrors = mapOf("linkedMediaUserIds" to "must contain at least one media user"),
                )
            }

            val created =
                transactionRunner
                    .withTransaction("auth_create_unclaimed_profile") {
                        validateMediaUserLinks(normalizedLinks, excludingAccountId = null).bind()

                        val now = clock()
                        val id = idGenerator()
                        val syntheticUsername = nextSyntheticUnclaimedUsername(id).bind()
                        val account =
                            AuthAccountRecord(
                                id = id,
                                username = syntheticUsername,
                                usernameNormalized = syntheticUsername.lowercase(),
                                email = null,
                                passwordHash = "",
                                role = MiruRole.USER.name,
                                disabled = true,
                                authProvider = PROVIDER_UNCLAIMED,
                                externalSubject = null,
                                mediaUserLinkMode = MediaUserLinkMode.MANUAL.name,
                                roleMode = RoleMode.MANUAL.name,
                                emailVerified = null,
                                displayName = validatedDisplayName,
                                createdAtMs = now,
                                updatedAtMs = now,
                            )
                        accountRepository.insert(account).bind()
                        replaceLinksOrConflict(account.id, normalizedLinks, now).bind()
                        val stored = accountRepository.findById(account.id).bind() ?: account
                        AccountWithLinks(account = stored, linkedMediaUserIds = normalizedLinks)
                    }.bind()
            autoImportAvatarBestEffort(created, profileImport)
        }

    private suspend fun nextSyntheticUnclaimedUsername(accountId: String): Either<MiruError, String> =
        either {
            val sanitized =
                accountId
                    .filter { it.isLetterOrDigit() }
                    .lowercase()
                    .take(SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH)
                    .ifEmpty { UUID.randomUUID().toString().replace("-", "").take(SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH) }
            val candidate = "$UNCLAIMED_USERNAME_PREFIX$sanitized"
            val existing = accountRepository.findByNormalizedUsername(candidate).bind()
            if (existing == null) {
                candidate
            } else {
                val fallback =
                    "$UNCLAIMED_USERNAME_PREFIX" +
                        UUID.randomUUID().toString().replace("-", "").take(SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH)
                fallback
            }
        }

    /**
     * Atomically promotes an `UNCLAIMED` profile in-place to a `LOCAL` login account, preserving its
     * ID, display name, avatar, and linked media users.
     */
    suspend fun activateUnclaimedProfile(
        id: String,
        username: String,
        password: String,
        email: String? = null,
        role: String = MiruRole.USER.name,
    ): Either<MiruError, AccountWithLinks> =
        either {
            ensure(authConfig.localLoginEnabled) {
                MiruError.Conflict("Local authentication is disabled")
            }

            val validated = validateCredentials(username, password, email).bind()
            val parsedRole =
                parseExplicitRole(role)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid account activation request",
                            fieldErrors = mapOf("role" to "must be 'ADMIN' or 'USER'"),
                        ),
                    )
            // Hash outside DB transaction so CPU-bound Argon2id never holds a DB connection.
            val passwordHash = hashPassword(password)

            val activated =
                transactionRunner
                    .withTransaction("auth_activate_unclaimed_profile") {
                        val target =
                            accountRepository.findById(id).bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = id))
                        ensure(target.isUnclaimed()) {
                            MiruError.Conflict("Account '${target.username}' is not an unclaimed profile")
                        }
                        val existingByUsername =
                            accountRepository.findByNormalizedUsername(validated.usernameNormalized).bind()
                        ensure(existingByUsername == null || existingByUsername.id == id) {
                            MiruError.Conflict("Username '${validated.username}' already exists")
                        }

                        val updated =
                            accountRepository
                                .activateUnclaimedAccount(
                                    id = id,
                                    username = validated.username,
                                    usernameNormalized = validated.usernameNormalized,
                                    email = validated.email,
                                    passwordHash = passwordHash,
                                    role = parsedRole.name,
                                    updatedAtMs = clock(),
                                ).mapLeft { err ->
                                    if (isUniqueConstraintError(err)) {
                                        MiruError.Conflict("Username '${validated.username}' already exists")
                                    } else {
                                        err
                                    }
                                }.bind()
                                ?: raise(MiruError.Conflict("Account is no longer an unclaimed profile"))
                        val links = accountRepository.findLinkedMediaUserIds(id).bind()
                        AccountWithLinks(account = updated, linkedMediaUserIds = links)
                    }.bind()

            principalCache.invalidateByAccountId(id)
            emitInvalidation(AuthInvalidationEvent.AccountChanged(id))
            logger.info("Activated unclaimed profile '{}' as local account '{}'", id, activated.account.username)
            activated
        }

    /**
     * Atomically merges an `UNCLAIMED` profile into an existing real (`LOCAL` or `OIDC`) Miru account.
     * Moves all linked media users onto the target (rejecting same-server conflicts unless
     * [replaceConflictingServerLinks] is true), switches target link mode to `MANUAL`, carries over
     * display name and avatar when target has none, and deletes the source unclaimed row.
     */
    suspend fun mergeUnclaimedProfile(
        sourceId: String,
        targetAccountId: String,
        replaceConflictingServerLinks: Boolean = false,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val trimmedTargetId = targetAccountId.trim()
            ensure(trimmedTargetId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid merge request",
                    fieldErrors = mapOf("targetAccountId" to "must not be blank"),
                )
            }
            ensure(sourceId != trimmedTargetId) {
                MiruError.ValidationError(
                    message = "Cannot merge a profile into itself",
                    fieldErrors = mapOf("targetAccountId" to "must be a different account"),
                )
            }

            val (merged, hadTargetPreviousLinks) =
                transactionRunner
                    .withTransaction("auth_merge_unclaimed_profile") {
                        val source =
                            accountRepository.findById(sourceId).bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = sourceId))
                        ensure(source.isUnclaimed()) {
                            MiruError.Conflict("Only unclaimed profiles can be merged")
                        }
                        val target =
                            accountRepository.findById(trimmedTargetId).bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = trimmedTargetId))
                        ensure(!target.isUnclaimed()) {
                            MiruError.Conflict("Target account must be a real Miru account, not an unclaimed profile")
                        }

                        val sourceLinks = accountRepository.findLinkedMediaUserIds(source.id).bind()
                        val targetLinks = accountRepository.findLinkedMediaUserIds(target.id).bind()
                        val mergedLinks =
                            computeMergedMediaUserLinks(
                                sourceLinks = sourceLinks,
                                targetLinks = targetLinks,
                                replaceConflictingServerLinks = replaceConflictingServerLinks,
                            ).bind()

                        val carriedDisplayName =
                            if (target.displayName.isNullOrBlank() && !source.displayName.isNullOrBlank()) {
                                DisplayNameMutation.Set(source.displayName)
                            } else {
                                DisplayNameMutation.Keep
                            }
                        val sourceAvatar =
                            if (!target.hasCustomAvatar && source.hasCustomAvatar) {
                                accountRepository.findAvatarById(source.id).bind()
                            } else {
                                null
                            }
                        val now = clock()
                        val carriedAvatar =
                            if (sourceAvatar != null) {
                                AvatarMutation.Set(
                                    bytes = sourceAvatar.bytes,
                                    contentType = sourceAvatar.contentType,
                                    sourceServerId = sourceAvatar.sourceServerId,
                                    avatarUpdatedAtMs = now,
                                )
                            } else {
                                AvatarMutation.Keep
                            }

                        if (sourceLinks.isNotEmpty()) {
                            accountRepository.replaceLinkedMediaUserIds(source.id, emptySet(), now).bind()
                        }
                        replaceLinksOrConflict(
                            accountId = target.id,
                            mediaUserIds = mergedLinks,
                            createdAtMs = now,
                            linkMode = MediaUserLinkMode.MANUAL.name,
                        ).bind()
                        if (carriedDisplayName != DisplayNameMutation.Keep || carriedAvatar != AvatarMutation.Keep) {
                            accountRepository
                                .updateProfile(
                                    id = target.id,
                                    displayName = carriedDisplayName,
                                    avatar = carriedAvatar,
                                    updatedAtMs = now,
                                ).bind()
                        }
                        accountRepository.delete(source.id).bind()

                        val updatedTarget = accountRepository.findById(target.id).bind() ?: target
                        AccountWithLinks(account = updatedTarget, linkedMediaUserIds = mergedLinks) to targetLinks.isNotEmpty()
                    }.bind()

            principalCache.invalidateByAccountId(sourceId)
            principalCache.invalidateByAccountId(trimmedTargetId)
            emitInvalidation(AuthInvalidationEvent.AccountChanged(sourceId))
            emitInvalidation(AuthInvalidationEvent.AccountChanged(trimmedTargetId))
            logger.info("Merged unclaimed profile '{}' into account '{}'", sourceId, merged.account.username)
            if (!hadTargetPreviousLinks) autoImportAvatarBestEffort(merged, profileImport) else merged
        }

    private suspend fun computeMergedMediaUserLinks(
        sourceLinks: Set<String>,
        targetLinks: Set<String>,
        replaceConflictingServerLinks: Boolean,
    ): Either<MiruError, Set<String>> =
        either {
            val allIds = sourceLinks + targetLinks
            if (allIds.isEmpty()) return@either emptySet()
            val usersById = userRepository.findByIds(allIds).bind().associateBy { it.id }
            val sourceServerIds = sourceLinks.mapNotNull { usersById[it]?.serverId }.toSet()
            val conflictingTargetLinks =
                targetLinks.filter { targetLinkId ->
                    val serverId = usersById[targetLinkId]?.serverId
                    serverId != null && serverId in sourceServerIds && targetLinkId !in sourceLinks
                }
            if (conflictingTargetLinks.isNotEmpty() && !replaceConflictingServerLinks) {
                val conflictingServers =
                    conflictingTargetLinks
                        .mapNotNull { usersById[it]?.serverId }
                        .distinct()
                        .sorted()
                raise(
                    MiruError.Conflict(
                        "Target account already has linked media user(s) on server(s): " +
                            "${conflictingServers.joinToString(", ")}. " +
                            "Set replaceConflictingServerLinks=true to replace them.",
                    ),
                )
            }
            val retainedTargetLinks = targetLinks - conflictingTargetLinks.toSet()
            retainedTargetLinks + sourceLinks
        }

    suspend fun changeOwnPassword(
        principal: MiruPrincipal,
        currentPassword: String,
        newPassword: String,
    ): Either<MiruError, LoginResult?> =
        either {
            ensure(authConfig.localLoginEnabled) {
                MiruError.Conflict("Local authentication is disabled")
            }

            val errors = linkedMapOf<String, String>()
            if (currentPassword.isEmpty()) {
                errors["currentPassword"] = "must not be blank"
            }
            PasswordPolicy.validationError(newPassword)?.let { message ->
                errors["newPassword"] = message
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid password change request", fieldErrors = errors)
            }

            val account =
                accountRepository.findById(principal.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = principal.accountId))
            ensure(account.authProvider.equals("LOCAL", ignoreCase = true)) {
                MiruError.Conflict("Password change is only supported for local accounts")
            }
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val matches = verifyPassword(currentPassword, account.passwordHash)
            ensure(matches) {
                MiruError.Unauthorized("Current password is incorrect")
            }

            val newHash = hashPassword(newPassword)
            val (updated, loginResult) =
                transactionRunner
                    .withTransaction("auth_change_own_password") {
                        val updatedAccount =
                            accountRepository
                                .updatePasswordHash(account.id, newHash, clock())
                                .bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

                        sessionRepository.deleteByAccountId(account.id).bind()

                        val refreshedSession =
                            if (principal.authSource == AuthSource.SESSION_COOKIE) {
                                val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
                                issueSession(updatedAccount, linkedIds).bind()
                            } else {
                                null
                            }
                        updatedAccount to refreshedSession
                    }.bind()

            principalCache.invalidateSessionsByAccountId(account.id)
            emitInvalidation(AuthInvalidationEvent.AccountSessionsRevoked(account.id))
            logger.info("Password changed for local account '{}'", updated.username)
            loginResult
        }

    /** Sets or clears the caller's own display name or avatar; importing from a server is for admins. */
    suspend fun updateOwnProfile(
        principal: MiruPrincipal,
        request: UpdateProfileRequest,
    ): Either<MiruError, PrincipalResponse> =
        either {
            val hasChange = request.displayName != null || request.clearDisplayName || request.clearAvatar
            ensure(hasChange) {
                MiruError.ValidationError(
                    message = "At least one profile field must be provided",
                )
            }

            val account =
                accountRepository.findById(principal.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = principal.accountId))
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val mutations =
                resolveProfileMutations(
                    accountId = account.id,
                    displayName = request.displayName,
                    clearDisplayName = request.clearDisplayName,
                    clearAvatar = request.clearAvatar,
                    importDisplayNameFromServerId = null,
                    importAvatarFromServerId = null,
                ).bind()

            val updated =
                accountRepository
                    .updateProfile(
                        id = account.id,
                        displayName = mutations.displayName,
                        avatar = mutations.avatar,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

            principalCache.invalidateByAccountId(account.id)
            val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            resolvePrincipalResponse(updated.toPrincipal(linkedIds, principal.authSource)).bind()
        }

    suspend fun uploadOwnAvatar(
        principal: MiruPrincipal,
        bytes: ByteArray,
        declaredContentType: String? = null,
    ): Either<MiruError, PrincipalResponse> =
        either {
            val validated = AvatarImageValidator.validate(bytes, declaredContentType).bind()
            val account =
                accountRepository.findById(principal.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = principal.accountId))
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val now = clock()
            val updated =
                accountRepository
                    .updateProfile(
                        id = account.id,
                        avatar =
                            AvatarMutation.Set(
                                bytes = validated.bytes,
                                contentType = validated.contentType,
                                sourceServerId = null,
                                avatarUpdatedAtMs = now,
                            ),
                        updatedAtMs = now,
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

            principalCache.invalidateByAccountId(account.id)
            val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            resolvePrincipalResponse(updated.toPrincipal(linkedIds, principal.authSource)).bind()
        }

    suspend fun deleteOwnAvatar(principal: MiruPrincipal): Either<MiruError, PrincipalResponse> =
        either {
            val account =
                accountRepository.findById(principal.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = principal.accountId))
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val updated =
                accountRepository
                    .updateProfile(
                        id = account.id,
                        avatar = AvatarMutation.Clear,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

            principalCache.invalidateByAccountId(account.id)
            val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            resolvePrincipalResponse(updated.toPrincipal(linkedIds, principal.authSource)).bind()
        }

    @Suppress("LongParameterList")
    suspend fun updateAccount(
        id: String,
        actingAccountId: String,
        role: String? = null,
        roleMode: RoleMode? = null,
        disabled: Boolean? = null,
        password: String? = null,
        displayName: String? = null,
        clearDisplayName: Boolean = false,
        clearAvatar: Boolean = false,
        importDisplayNameFromServerId: String? = null,
        importAvatarFromServerId: String? = null,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val hasCoreChange = role != null || roleMode != null || disabled != null || password != null
            val hasProfileChange =
                displayName != null ||
                    clearDisplayName ||
                    clearAvatar ||
                    importDisplayNameFromServerId != null ||
                    importAvatarFromServerId != null
            ensure(hasCoreChange || hasProfileChange) {
                MiruError.ValidationError("At least one field must be provided")
            }

            val corePlan = validateAccountCorePlan(role, roleMode, disabled, password).bind()
            // Resolve any external profile imports and hash passwords before opening the DB transaction.
            val profileMutations =
                if (hasProfileChange) {
                    resolveProfileMutations(
                        accountId = id,
                        displayName = displayName,
                        clearDisplayName = clearDisplayName,
                        clearAvatar = clearAvatar,
                        importDisplayNameFromServerId = importDisplayNameFromServerId,
                        importAvatarFromServerId = importAvatarFromServerId,
                        profileImport = profileImport,
                    ).bind()
                } else {
                    ProfileMutations(DisplayNameMutation.Keep, AvatarMutation.Keep)
                }
            val newPasswordHash = password?.let { hashPassword(it) }

            val updatedWithLinks =
                transactionRunner
                    .withTransaction("auth_update_account") {
                        val target =
                            accountRepository.findById(id).bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = id))
                        val resolvedCore = resolveAccountCoreUpdate(id, actingAccountId, target, corePlan).bind()

                        val now = clock()
                        var latest = target
                        if (hasCoreChange) {
                            latest =
                                accountRepository
                                    .updateAccount(
                                        id = id,
                                        role = resolvedCore.nextRole.name,
                                        disabled = resolvedCore.nextDisabled,
                                        passwordHash = newPasswordHash,
                                        roleMode = resolvedCore.nextRoleMode?.name,
                                        updatedAtMs = now,
                                    ).bind()
                                    ?: raise(MiruError.NotFound(resource = "Account", id = id))
                        }
                        if (profileMutations.displayName != DisplayNameMutation.Keep || profileMutations.avatar != AvatarMutation.Keep) {
                            latest =
                                accountRepository
                                    .updateProfile(
                                        id = id,
                                        displayName = profileMutations.displayName,
                                        avatar = profileMutations.avatar,
                                        updatedAtMs = now,
                                    ).bind()
                                    ?: raise(MiruError.NotFound(resource = "Account", id = id))
                        }

                        val revokesSessions = resolvedCore.nextDisabled || resolvedCore.roleDowngraded || newPasswordHash != null
                        if (hasCoreChange && revokesSessions) {
                            sessionRepository.deleteByAccountId(id).bind()
                        }

                        val links = accountRepository.findLinkedMediaUserIds(id).bind()
                        AccountWithLinks(account = latest, linkedMediaUserIds = links)
                    }.bind()

            principalCache.invalidateByAccountId(id)
            if (hasCoreChange) {
                emitInvalidation(AuthInvalidationEvent.AccountChanged(id))
            }
            updatedWithLinks
        }

    private fun validateAccountCorePlan(
        role: String?,
        roleMode: RoleMode?,
        disabled: Boolean?,
        password: String?,
    ): Either<MiruError.ValidationError, AccountCorePlan> =
        either {
            val errors = linkedMapOf<String, String>()
            val parsedRole =
                role?.let { raw ->
                    parseExplicitRole(raw).also { parsed ->
                        if (parsed == null) {
                            errors["role"] = "must be 'ADMIN' or 'USER'"
                        }
                    }
                }
            if (role != null && roleMode == RoleMode.AUTO) {
                errors["roleMode"] = "cannot be 'AUTO' when a role is given"
            }
            if (password != null) {
                PasswordPolicy.validationError(password)?.let { message ->
                    errors["password"] = message
                }
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid account update request", fieldErrors = errors)
            }
            AccountCorePlan(parsedRole = parsedRole, roleMode = roleMode, disabled = disabled, password = password)
        }

    private suspend fun resolveAccountCoreUpdate(
        id: String,
        actingAccountId: String,
        target: AuthAccountRecord,
        plan: AccountCorePlan,
    ): Either<MiruError, ResolvedAccountCoreUpdate> =
        either {
            if (target.isUnclaimed()) {
                val hasCoreMutation =
                    plan.parsedRole != null ||
                        plan.roleMode != null ||
                        plan.disabled != null ||
                        plan.password != null
                ensure(!hasCoreMutation) {
                    MiruError.Conflict(
                        "Unclaimed profiles cannot change role, enabled status, or password; activate the profile first",
                    )
                }
                return@either ResolvedAccountCoreUpdate(
                    nextRole = MiruRole.USER,
                    nextRoleMode = null,
                    nextDisabled = true,
                    roleDowngraded = false,
                )
            }

            if (target.isNoAuth()) {
                val hasCoreMutation =
                    plan.parsedRole != null ||
                        plan.roleMode != null ||
                        plan.disabled != null ||
                        plan.password != null
                ensure(!hasCoreMutation) {
                    MiruError.Conflict(
                        "The no-auth admin account cannot change role, enabled status, or password",
                    )
                }
                return@either ResolvedAccountCoreUpdate(
                    nextRole = MiruRole.ADMIN,
                    nextRoleMode = null,
                    nextDisabled = false,
                    roleDowngraded = false,
                )
            }

            if (plan.password != null) {
                ensure(target.authProvider.equals("LOCAL", ignoreCase = true)) {
                    MiruError.Conflict("Password reset is only supported for local accounts")
                }
            }

            ensure(plan.roleMode != RoleMode.AUTO || target.authProvider.equals(PROVIDER_OIDC, ignoreCase = true)) {
                MiruError.Conflict("Only SSO accounts can take their role from groups")
            }

            val currentRole = parseRole(target.role)
            val nextRole = plan.parsedRole ?: currentRole
            val nextRoleMode = plan.roleMode ?: RoleMode.MANUAL.takeIf { plan.parsedRole != null }
            // The groups may take the admin role away at the next sign-in.
            val handsRoleToGroups = nextRoleMode == RoleMode.AUTO && RoleMode.fromStored(target.roleMode) != RoleMode.AUTO
            val nextDisabled = plan.disabled ?: target.disabled

            if (id == actingAccountId) {
                ensure(nextRole == MiruRole.ADMIN) {
                    MiruError.Conflict("Cannot demote your own account")
                }
                ensure(!handsRoleToGroups) {
                    MiruError.Conflict("Cannot hand the role of your own account to its groups")
                }
                ensure(!nextDisabled) {
                    MiruError.Conflict("Cannot disable your own account")
                }
            }

            val isTargetActiveAdmin = currentRole == MiruRole.ADMIN && !target.disabled
            val losingActiveAdmin = isTargetActiveAdmin && (nextRole != MiruRole.ADMIN || nextDisabled || handsRoleToGroups)
            if (losingActiveAdmin) {
                val activeAdmins = accountRepository.countActiveAdmins().bind()
                ensure(activeAdmins > 1L) {
                    MiruError.Conflict("Cannot demote or disable the last active admin account")
                }
            }

            ResolvedAccountCoreUpdate(
                nextRole = nextRole,
                nextRoleMode = nextRoleMode,
                nextDisabled = nextDisabled,
                roleDowngraded = currentRole == MiruRole.ADMIN && nextRole != MiruRole.ADMIN,
            )
        }

    /**
     * Copies the display name and/or avatar of the account's linked media user on [serverId] into the
     * account itself, as an admin import does, for imports Miru makes on its own (see [AccountProfileAutoImporter]).
     */
    suspend fun importProfileFromServer(
        accountId: String,
        serverId: String,
        importDisplayName: Boolean,
        importAvatar: Boolean,
        profileImport: ProfileImportSources,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val mutations =
                resolveProfileMutations(
                    accountId = accountId,
                    displayName = null,
                    clearDisplayName = false,
                    clearAvatar = false,
                    importDisplayNameFromServerId = serverId.takeIf { importDisplayName },
                    importAvatarFromServerId = serverId.takeIf { importAvatar },
                    profileImport = profileImport,
                ).bind()
            val updated =
                accountRepository
                    .updateProfile(
                        id = accountId,
                        displayName = mutations.displayName,
                        avatar = mutations.avatar,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
            principalCache.invalidateByAccountId(accountId)
            AccountWithLinks(account = updated, linkedMediaUserIds = accountRepository.findLinkedMediaUserIds(accountId).bind())
        }

    suspend fun uploadAccountAvatar(
        id: String,
        bytes: ByteArray,
        declaredContentType: String? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val validated = AvatarImageValidator.validate(bytes, declaredContentType).bind()
            val now = clock()
            val updated =
                accountRepository
                    .updateProfile(
                        id = id,
                        avatar =
                            AvatarMutation.Set(
                                bytes = validated.bytes,
                                contentType = validated.contentType,
                                sourceServerId = null,
                                avatarUpdatedAtMs = now,
                            ),
                        updatedAtMs = now,
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = id))
            principalCache.invalidateByAccountId(id)
            val links = accountRepository.findLinkedMediaUserIds(id).bind()
            AccountWithLinks(account = updated, linkedMediaUserIds = links)
        }

    suspend fun deleteAccountAvatar(id: String): Either<MiruError, AccountWithLinks> =
        either {
            val updated =
                accountRepository
                    .updateProfile(
                        id = id,
                        avatar = AvatarMutation.Clear,
                        updatedAtMs = clock(),
                    ).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = id))
            principalCache.invalidateByAccountId(id)
            val links = accountRepository.findLinkedMediaUserIds(id).bind()
            AccountWithLinks(account = updated, linkedMediaUserIds = links)
        }

    suspend fun deleteAccount(
        id: String,
        actingAccountId: String,
    ): Either<MiruError, Unit> =
        either {
            ensure(id != actingAccountId) {
                MiruError.Conflict("Cannot delete your own account")
            }
            transactionRunner
                .withTransaction("auth_delete_account") {
                    val target =
                        accountRepository.findById(id).bind()
                            ?: raise(MiruError.NotFound(resource = "Account", id = id))
                    if (target.isLoginAccount() && parseRole(target.role) == MiruRole.ADMIN && !target.disabled) {
                        val activeAdminCount = accountRepository.countActiveAdmins().bind()
                        ensure(activeAdminCount > 1L) {
                            MiruError.Conflict("Cannot delete the last remaining active admin account")
                        }
                    }
                    val deleted = accountRepository.delete(id).bind()
                    ensure(deleted) {
                        MiruError.NotFound(resource = "Account", id = id)
                    }
                }.bind()
            principalCache.invalidateByAccountId(id)
            emitInvalidation(AuthInvalidationEvent.AccountChanged(id))
        }

    /**
     * Replaces the account's linked media users with an admin's choice and switches the account to
     * [MediaUserLinkMode.MANUAL], so SSO sign-in never relinks it by email afterwards.
     */
    suspend fun setLinkedMediaUsers(
        accountId: String,
        mediaUserIds: Set<String>,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val normalizedLinks = normalizeAndValidateLinkedMediaUserIds(mediaUserIds).bind()
            val (updated, hadPreviousLinks) =
                transactionRunner
                    .withTransaction("auth_set_linked_media_users") {
                        val account =
                            accountRepository.findById(accountId).bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
                        val previousLinks = accountRepository.findLinkedMediaUserIds(accountId).bind()
                        validateMediaUserLinks(normalizedLinks, excludingAccountId = accountId).bind()
                        val now = clock()
                        val manual = MediaUserLinkMode.MANUAL.name
                        replaceLinksOrConflict(accountId, normalizedLinks, now, linkMode = manual).bind()
                        // Linking can give the account the name of a media user it links, so return it as stored now.
                        AccountWithLinks(
                            account =
                                accountRepository.findById(accountId).bind()
                                    ?: account.copy(mediaUserLinkMode = manual, updatedAtMs = now),
                            linkedMediaUserIds = normalizedLinks,
                        ) to previousLinks.isNotEmpty()
                    }.bind()
            principalCache.invalidateByAccountId(accountId)
            emitInvalidation(AuthInvalidationEvent.AccountChanged(accountId))
            if (!hadPreviousLinks) autoImportAvatarBestEffort(updated, profileImport) else updated
        }

    /**
     * Sets how the account's linked media users are maintained. [MediaUserLinkMode.AUTO] applies only to SSO
     * accounts and relinks the account right away from the email its last sign-in recorded; an account with no
     * recorded verification keeps its links until its next sign-in.
     */
    suspend fun setMediaUserLinkMode(
        accountId: String,
        mode: MediaUserLinkMode,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, AccountWithLinks> =
        either {
            val account =
                accountRepository.findById(accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
            ensure(mode == MediaUserLinkMode.MANUAL || account.authProvider.equals(PROVIDER_OIDC, ignoreCase = true)) {
                MiruError.Conflict("Automatic media user linking by email is only available for SSO accounts")
            }
            val hadPreviousLinks = accountRepository.findLinkedMediaUserIds(accountId).bind().isNotEmpty()
            val updated =
                accountRepository.updateMediaUserLinkMode(accountId, mode.name, clock()).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
            principalCache.invalidateByAccountId(accountId)
            emitInvalidation(AuthInvalidationEvent.AccountChanged(accountId))
            val links =
                if (mode == MediaUserLinkMode.AUTO && emailLinker != null) {
                    emailLinker.relink(updated).bind()
                } else {
                    accountRepository.findLinkedMediaUserIds(accountId).bind()
                }
            // Reload so any media-user alias moved onto the account during AUTO relinking is returned.
            val reloaded = accountRepository.findById(accountId).bind() ?: updated
            val result = AccountWithLinks(account = reloaded, linkedMediaUserIds = links)
            if (mode == MediaUserLinkMode.AUTO && !hadPreviousLinks) {
                autoImportAvatarBestEffort(result, profileImport)
            } else {
                result
            }
        }

    /**
     * Best-effort one-time avatar import when an account without an avatar is first linked to media user(s).
     * Never fails the linking call if the upstream media server is unreachable or has no avatar.
     */
    private suspend fun autoImportAvatarBestEffort(
        accountWithLinks: AccountWithLinks,
        profileImport: ProfileImportSources?,
    ): AccountWithLinks {
        val artworkProxy = profileImport?.artworkProxyService ?: return accountWithLinks
        if (accountWithLinks.account.hasCustomAvatar || accountWithLinks.linkedMediaUserIds.isEmpty()) {
            return accountWithLinks
        }
        val candidate =
            userRepository
                .findByIds(accountWithLinks.linkedMediaUserIds)
                .getOrNull()
                ?.filter { !it.thumbUrl.isNullOrBlank() }
                ?.minWithOrNull(ViewerIdentityResolver.stableProfileComparator)
                ?: return accountWithLinks

        return importProfileFromServer(
            accountId = accountWithLinks.account.id,
            serverId = candidate.serverId,
            importDisplayName = false,
            importAvatar = true,
            profileImport = ProfileImportSources(artworkProxyService = artworkProxy),
        ).fold(
            ifLeft = { err ->
                logger.warn(
                    "Could not auto-import avatar on initial link for account '{}': {}",
                    accountWithLinks.account.id,
                    err.message,
                )
                accountWithLinks
            },
            ifRight = { it },
        )
    }

    suspend fun listApiKeys(accountId: String? = null): Either<MiruError, List<ApiKeyRecord>> =
        apiKeyRepository.findAll(accountId)

    suspend fun createApiKey(
        accountId: String,
        name: String,
        role: MiruRole,
        expiresAtMs: Long? = null,
        expiresIn: String? = null,
    ): Either<MiruError, CreatedApiKey> =
        either {
            val trimmedName = name.trim()
            val errors = linkedMapOf<String, String>()
            if (trimmedName.isEmpty() || trimmedName.length > MAX_API_KEY_NAME_LENGTH) {
                errors["name"] = "must be between 1 and $MAX_API_KEY_NAME_LENGTH characters"
            }
            val now = clock()
            val resolvedExpiresAtMs = resolveApiKeyExpiration(now, expiresAtMs, expiresIn, errors)
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid API key request", fieldErrors = errors)
            }

            val account =
                accountRepository.findById(accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = accountId))
            ensure(!account.isUnclaimed()) {
                MiruError.Conflict("API keys cannot be created for unclaimed profiles")
            }
            ensure(!account.disabled) {
                MiruError.Conflict("API keys cannot be created for disabled accounts")
            }
            ensure(role != MiruRole.ADMIN || parseRole(account.role) == MiruRole.ADMIN) {
                MiruError.ValidationError(
                    message = "Cannot create an ADMIN API key for a non-admin account",
                    fieldErrors = mapOf("role" to "cannot exceed target account role"),
                )
            }

            val (rawKey, prefix) = TokenCrypto.generateApiKey()
            val record =
                ApiKeyRecord(
                    id = idGenerator(),
                    accountId = accountId,
                    name = trimmedName,
                    keyPrefix = prefix,
                    keyHash = TokenCrypto.sha256Hex(rawKey),
                    role = role.name,
                    lastUsedAtMs = null,
                    expiresAtMs = resolvedExpiresAtMs,
                    revokedAtMs = null,
                    createdAtMs = now,
                )
            apiKeyRepository.insert(record).bind()
            CreatedApiKey(record = record, rawKey = rawKey)
        }

    private fun resolveApiKeyExpiration(
        nowMs: Long,
        expiresAtMs: Long?,
        expiresIn: String?,
        errors: MutableMap<String, String>,
    ): Long? {
        if (expiresAtMs != null && expiresAtMs <= nowMs) {
            errors["expiresAtMs"] = "must be in the future"
        }
        val normalizedPreset = expiresIn?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (expiresAtMs != null && normalizedPreset != null) {
            errors["expiresAtMs"] = "must not be combined with expiresIn"
        }
        val presetExpiresAtMs =
            when (normalizedPreset) {
                null, "never" -> null
                "7d" -> nowMs + DAYS_7 * MILLIS_PER_DAY
                "30d" -> nowMs + DAYS_30 * MILLIS_PER_DAY
                "90d" -> nowMs + DAYS_90 * MILLIS_PER_DAY
                "365d" -> nowMs + DAYS_365 * MILLIS_PER_DAY
                else -> {
                    errors["expiresIn"] = "must be one of: 7d, 30d, 90d, 365d, never"
                    null
                }
            }
        return expiresAtMs ?: presetExpiresAtMs
    }

    suspend fun revokeApiKey(id: String): Either<MiruError, Unit> =
        either {
            val existing =
                apiKeyRepository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "ApiKey", id = id))
            if (existing.revokedAtMs == null) {
                apiKeyRepository.revoke(id, clock()).bind()
            }
            principalCache.invalidateByKey(CachedCredentialKind.API_KEY, existing.keyHash)
            emitInvalidation(AuthInvalidationEvent.CredentialRevoked(CachedCredentialKind.API_KEY, existing.keyHash))
        }

    suspend fun rotateApiKey(
        id: String,
        expiresAtMs: Long? = null,
        expiresIn: String? = null,
    ): Either<MiruError, CreatedApiKey> =
        either {
            val existing =
                apiKeyRepository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "ApiKey", id = id))
            ensure(existing.revokedAtMs == null) {
                MiruError.Conflict("Revoked API keys cannot be rotated; create a new key instead")
            }

            val now = clock()
            val errors = linkedMapOf<String, String>()
            val resolvedExpiresAtMs = resolveApiKeyExpiration(now, expiresAtMs, expiresIn, errors)
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid API key rotation request", fieldErrors = errors)
            }

            val account =
                accountRepository.findById(existing.accountId).bind()
                    ?: raise(MiruError.NotFound(resource = "Account", id = existing.accountId))
            ensure(!account.isUnclaimed()) {
                MiruError.Conflict("API keys cannot be rotated for unclaimed profiles")
            }
            ensure(!account.disabled) {
                MiruError.Conflict("API keys cannot be rotated for disabled accounts")
            }
            val role = parseRole(existing.role)
            ensure(role != MiruRole.ADMIN || parseRole(account.role) == MiruRole.ADMIN) {
                MiruError.ValidationError(
                    message = "Cannot rotate an ADMIN API key for a non-admin account",
                    fieldErrors = mapOf("role" to "cannot exceed target account role"),
                )
            }

            val (rawKey, prefix) = TokenCrypto.generateApiKey()
            val record =
                ApiKeyRecord(
                    id = idGenerator(),
                    accountId = existing.accountId,
                    name = existing.name,
                    keyPrefix = prefix,
                    keyHash = TokenCrypto.sha256Hex(rawKey),
                    role = role.name,
                    lastUsedAtMs = null,
                    expiresAtMs = resolvedExpiresAtMs,
                    revokedAtMs = null,
                    createdAtMs = now,
                )
            apiKeyRepository.insert(record).bind()
            val revoked = apiKeyRepository.revoke(existing.id, now)
            revoked.fold(
                ifLeft = { err ->
                    apiKeyRepository.delete(record.id)
                    raise(err)
                },
                ifRight = {
                    principalCache.invalidateByKey(CachedCredentialKind.API_KEY, existing.keyHash)
                    emitInvalidation(
                        AuthInvalidationEvent.CredentialRevoked(CachedCredentialKind.API_KEY, existing.keyHash),
                    )
                },
            )
            CreatedApiKey(record = record, rawKey = rawKey)
        }

    suspend fun getPreferences(principal: MiruPrincipal): Either<MiruError, UserPreferencesResponse> =
        either {
            if (preferencesRepository == null) {
                return@either defaultPreferencesResponse()
            }
            val stored = preferencesRepository.findByAccountId(principal.accountId).bind()
            stored?.toResponse() ?: defaultPreferencesResponse()
        }

    suspend fun updatePreferences(
        principal: MiruPrincipal,
        request: UpdateUserPreferencesRequest,
    ): Either<MiruError, UserPreferencesResponse> =
        either {
            val current = getPreferences(principal).bind()
            val validated = validatePreferences(request, current).bind()
            val now = clock()

            if (preferencesRepository != null) {
                val account = accountRepository.findById(principal.accountId).bind()
                if (account != null) {
                    val record =
                        UserPreferencesRecord(
                            accountId = account.id,
                            theme = validated.theme,
                            palette = validated.palette,
                            timeFormat = validated.timeFormat,
                            dateFormat = validated.dateFormat,
                            defaultStatsRange = validated.defaultStatsRange,
                            relativeTimestamps = validated.relativeTimestamps,
                            analyticsMetric = validated.analyticsMetric,
                            motionPreference = validated.motionPreference,
                            smoothLiveProgress = validated.smoothLiveProgress,
                            showDashboardHighlights = validated.showDashboardHighlights,
                            timeZone = validated.timeZone,
                            updatedAtMs = now,
                        )
                    return@either preferencesRepository.upsert(record).bind().toResponse()
                }
            }

            validated.copy(updatedAtMs = now)
        }

    private suspend fun issueSession(
        account: AuthAccountRecord,
        linkedMediaUserIds: Set<String>,
    ): Either<MiruError, LoginResult> =
        either {
            val now = clock()
            val rawToken = TokenCrypto.generateToken()
            val expiresAtMs = now + sessionTtlMs
            val session =
                AuthSessionRecord(
                    id = idGenerator(),
                    accountId = account.id,
                    tokenHash = TokenCrypto.sha256Hex(rawToken),
                    createdAtMs = now,
                    expiresAtMs = expiresAtMs,
                    lastSeenAtMs = now,
                )
            sessionRepository.insert(session).bind()
            val signedToken = TokenCrypto.signSessionToken(rawToken, authConfig.sessionSecret)
            LoginResult(
                principal = account.toPrincipal(linkedMediaUserIds, AuthSource.SESSION_COOKIE),
                signedToken = signedToken,
                expiresAtMs = expiresAtMs,
            )
        }

    private fun normalizeAndValidateLinkedMediaUserIds(
        linkedMediaUserIds: Collection<String>,
    ): Either<MiruError.ValidationError, Set<String>> =
        either {
            ensure(linkedMediaUserIds.size <= MAX_LINKED_MEDIA_USER_IDS) {
                MiruError.ValidationError(
                    message = "linkedMediaUserIds may contain at most $MAX_LINKED_MEDIA_USER_IDS entries",
                    fieldErrors = mapOf("linkedMediaUserIds" to "must contain at most $MAX_LINKED_MEDIA_USER_IDS entries"),
                )
            }
            linkedMediaUserIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }

    /**
     * Checks that every media user exists, that no two are on the same media server (a Miru account
     * stands for one person, who has one account on each media server), and that none of them is
     * already owned by a different Miru account.
     */
    private suspend fun validateMediaUserLinks(
        mediaUserIds: Set<String>,
        excludingAccountId: String?,
    ): Either<MiruError, Unit> =
        either {
            if (mediaUserIds.isEmpty()) return@either
            val usersById = userRepository.findByIds(mediaUserIds).bind().associateBy { it.id }
            val users =
                mediaUserIds.map { mediaUserId ->
                    usersById[mediaUserId]
                        ?: raise(MiruError.NotFound(resource = "MediaUser", id = mediaUserId))
                }
            for (serverId in users.map { it.serverId }.distinct()) {
                ensure(supportsUserIdentityProvider(serverId)) {
                    val offending =
                        users
                            .filter { it.serverId == serverId }
                            .sortedBy { it.username }
                            .joinToString(", ") { "'${it.username}'" }
                    MiruError.ValidationError(
                        message = "Cannot link media users from a server that does not support user identity",
                        fieldErrors =
                            mapOf(
                                "linkedMediaUserIds" to
                                    "cannot link $offending because their media server does not support individual user identity",
                            ),
                    )
                }
            }
            val sameServer = users.groupBy { it.serverId }.values.firstOrNull { it.size > 1 }
            ensure(sameServer == null) {
                val names = sameServer.sortedBy { it.username }.joinToString(" and ") { "'${it.username}'" }
                MiruError.ValidationError(
                    message = "A Miru account can be linked to only one media user on each media server",
                    fieldErrors = mapOf("linkedMediaUserIds" to "links $names, who are on the same media server"),
                )
            }
            val ownersByMediaUser = accountRepository.findAccountIdsByMediaUserIds(mediaUserIds).bind()
            val conflictEntry = ownersByMediaUser.entries.firstOrNull { (_, ownerId) -> ownerId != excludingAccountId }
            if (conflictEntry != null) {
                val (conflictingMediaUserId, ownerAccountId) = conflictEntry
                val conflictingUser = users.first { it.id == conflictingMediaUserId }
                val ownerAccount = accountRepository.findById(ownerAccountId).bind()
                val ownerLabel =
                    ownerAccount?.let {
                        if (it.isUnclaimed()) {
                            it.displayName?.takeIf { n -> n.isNotBlank() } ?: "Unclaimed profile"
                        } else if (it.isNoAuth()) {
                            it.displayName?.takeIf { n -> n.isNotBlank() } ?: "Admin"
                        } else {
                            it.username
                        }
                    } ?: ownerAccountId
                raise(
                    MiruError.Conflict(
                        "Media user '${conflictingUser.username}' is already linked to account '$ownerLabel'",
                    ),
                )
            }
        }

    private suspend fun replaceLinksOrConflict(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String? = null,
    ): Either<MiruError, Unit> =
        accountRepository.replaceLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs, linkMode).mapLeft { err ->
            if (isUniqueConstraintError(err)) {
                MiruError.Conflict("One or more media users are already linked to another account")
            } else {
                err
            }
        }

    private fun validateCredentials(
        username: String,
        password: String,
        email: String?,
    ): Either<MiruError.ValidationError, ValidatedCredentials> =
        either {
            val trimmedUsername = username.trim()
            val trimmedEmail = email?.trim()?.takeIf { it.isNotEmpty() }
            val errors = linkedMapOf<String, String>()

            if (trimmedUsername.length !in MIN_USERNAME_LENGTH..MAX_USERNAME_LENGTH ||
                !USERNAME_REGEX.matches(trimmedUsername)
            ) {
                errors["username"] =
                    "must be $MIN_USERNAME_LENGTH-$MAX_USERNAME_LENGTH characters matching [A-Za-z0-9._-]"
            } else if (trimmedUsername.equals(SYSTEM_NOAUTH_ADMIN_USERNAME, ignoreCase = true) ||
                trimmedUsername.startsWith(RESERVED_USERNAME_PREFIX, ignoreCase = true)
            ) {
                errors["username"] = "is reserved"
            }
            PasswordPolicy.validationError(password)?.let { message ->
                errors["password"] = message
            }

            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid account credentials",
                    fieldErrors = errors,
                )
            }

            ValidatedCredentials(
                username = trimmedUsername,
                usernameNormalized = trimmedUsername.lowercase(),
                email = trimmedEmail,
            )
        }

    @Suppress("LongParameterList")
    private suspend fun resolveProfileMutations(
        accountId: String,
        displayName: String?,
        clearDisplayName: Boolean,
        clearAvatar: Boolean,
        importDisplayNameFromServerId: String?,
        importAvatarFromServerId: String?,
        profileImport: ProfileImportSources? = null,
    ): Either<MiruError, ProfileMutations> =
        either {
            val errors = linkedMapOf<String, String>()
            if (clearDisplayName && (displayName != null || importDisplayNameFromServerId != null)) {
                errors["clearDisplayName"] = "cannot be combined with displayName or importDisplayNameFromServerId"
            }
            if (displayName != null && importDisplayNameFromServerId != null) {
                errors["displayName"] = "cannot be combined with importDisplayNameFromServerId"
            }
            if (clearAvatar && importAvatarFromServerId != null) {
                errors["clearAvatar"] = "cannot be combined with importAvatarFromServerId"
            }
            val validatedExplicitDisplayName =
                if (displayName != null && !clearDisplayName && importDisplayNameFromServerId == null) {
                    validateExplicitDisplayName(displayName).fold(
                        ifLeft = { err ->
                            errors.putAll(err.fieldErrors)
                            null
                        },
                        ifRight = { it },
                    )
                } else {
                    null
                }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid profile update request", fieldErrors = errors)
            }

            // Import what the server has now, not what the last scheduled user sync saw
            setOfNotNull(importDisplayNameFromServerId, importAvatarFromServerId)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { serverId -> profileImport?.syncServerUsers?.invoke(serverId) }

            val displayNameMutation: DisplayNameMutation =
                when {
                    clearDisplayName -> DisplayNameMutation.Set(null)
                    importDisplayNameFromServerId != null -> {
                        val linkedUser =
                            resolveLinkedUserForServer(
                                accountId = accountId,
                                serverId = importDisplayNameFromServerId,
                                fieldName = "importDisplayNameFromServerId",
                            ).bind()
                        val importedName =
                            sanitizeImportedDisplayName(linkedUser.displayName)
                                ?: sanitizeImportedDisplayName(linkedUser.username)
                                ?: raise(
                                    MiruError.ValidationError(
                                        message = "Linked user on server '${linkedUser.serverId}' has no display name or username",
                                        fieldErrors = mapOf("importDisplayNameFromServerId" to "no display name available"),
                                    ),
                                )
                        DisplayNameMutation.Set(importedName)
                    }
                    displayName != null -> DisplayNameMutation.Set(validatedExplicitDisplayName)
                    else -> DisplayNameMutation.Keep
                }

            val avatarMutation: AvatarMutation =
                when {
                    clearAvatar -> AvatarMutation.Clear
                    importAvatarFromServerId != null -> {
                        val linkedUser =
                            resolveLinkedUserForServer(
                                accountId = accountId,
                                serverId = importAvatarFromServerId,
                                fieldName = "importAvatarFromServerId",
                            ).bind()
                        val proxy =
                            profileImport?.artworkProxyService
                                ?: raise(
                                    MiruError.UpstreamUnavailable(
                                        provider = "media_server",
                                        message = "Artwork proxy service is not configured for avatar import",
                                    ),
                                )
                        val fetched =
                            proxy
                                .fetchMediaUserAvatarFromSource(linkedUser, preferredMaxBytes = AvatarImageValidator.MAX_AVATAR_BYTES)
                                .bind()
                        val validated =
                            AvatarImageValidator
                                .validate(fetched.bytes, maxBytes = AvatarImageValidator.MAX_IMPORTED_AVATAR_BYTES)
                                .bind()
                        AvatarMutation.Set(
                            bytes = validated.bytes,
                            contentType = validated.contentType,
                            sourceServerId = linkedUser.serverId,
                            avatarUpdatedAtMs = clock(),
                        )
                    }
                    else -> AvatarMutation.Keep
                }

            ProfileMutations(displayName = displayNameMutation, avatar = avatarMutation)
        }

    private suspend fun resolveLinkedUserForServer(
        accountId: String,
        serverId: String,
        fieldName: String,
    ): Either<MiruError, UserRecord> =
        either {
            val trimmedServerId = serverId.trim()
            ensure(trimmedServerId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid server id",
                    fieldErrors = mapOf(fieldName to "must not be blank"),
                )
            }
            val linkedIds = accountRepository.findLinkedMediaUserIds(accountId).bind()
            if (linkedIds.isEmpty()) {
                raise(MiruError.NotFound(resource = "Linked media user on server", id = trimmedServerId))
            }
            val linkedUsers = userRepository.findByIds(linkedIds).bind().sortedWith(ViewerIdentityResolver.stableProfileComparator)
            linkedUsers.firstOrNull { it.serverId == trimmedServerId }
                ?: raise(MiruError.NotFound(resource = "Linked media user on server", id = trimmedServerId))
        }

    /** A media server's name for a user, without control characters and cut to the display name limit. */
    private fun sanitizeImportedDisplayName(raw: String?): String? =
        raw
            ?.filterNot { it.isISOControl() }
            ?.trim()
            ?.take(MAX_DISPLAY_NAME_LENGTH)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun validateOptionalDisplayName(raw: String?): Either<MiruError.ValidationError, String?> =
        either {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
            validateExplicitDisplayName(trimmed).bind()
        }

    private fun validateExplicitDisplayName(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            val errors = linkedMapOf<String, String>()
            if (trimmed.isEmpty()) {
                errors["displayName"] = "must not be blank; use clearDisplayName to clear"
            } else if (trimmed.length > MAX_DISPLAY_NAME_LENGTH) {
                errors["displayName"] = "must be at most $MAX_DISPLAY_NAME_LENGTH characters"
            } else if (trimmed.any { it.isISOControl() }) {
                errors["displayName"] = "must not contain control characters"
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid display name", fieldErrors = errors)
            }
            trimmed
        }

    private fun AuthAccountRecord.toPrincipal(
        linkedMediaUserIds: Set<String>,
        authSource: AuthSource,
    ): MiruPrincipal =
        MiruPrincipal(
            accountId = id,
            username = username,
            email = email,
            role = parseRole(role),
            linkedMediaUserIds = linkedMediaUserIds,
            authSource = authSource,
            authProvider = authProvider,
            displayName = displayName,
            avatarSourceServerId = avatarSourceServerId,
            avatarUpdatedAtMs = avatarUpdatedAtMs,
        )

    private fun parseRole(raw: String): MiruRole =
        when (raw.uppercase()) {
            "ADMIN" -> MiruRole.ADMIN
            else -> MiruRole.USER
        }

    private fun parseExplicitRole(raw: String): MiruRole? =
        when (raw.trim().uppercase()) {
            "ADMIN" -> MiruRole.ADMIN
            "USER" -> MiruRole.USER
            else -> null
        }

    /** Returns [current] with the preferences given in [request]. */
    private fun validatePreferences(
        request: UpdateUserPreferencesRequest,
        current: UserPreferencesResponse,
    ): Either<MiruError.ValidationError, UserPreferencesResponse> =
        either {
            val theme = request.theme?.trim() ?: current.theme
            val palette = request.palette?.trim() ?: current.palette
            val timeFormat = request.timeFormat?.trim() ?: current.timeFormat
            val dateFormat = request.dateFormat?.trim() ?: current.dateFormat
            val defaultStatsRange = request.defaultStatsRange?.trim() ?: current.defaultStatsRange
            val analyticsMetric = request.analyticsMetric?.trim() ?: current.analyticsMetric
            val motionPreference = request.motionPreference?.trim() ?: current.motionPreference
            val errors = linkedMapOf<String, String>()

            if (theme !in ALLOWED_THEMES) {
                errors["theme"] = "must be one of: ${ALLOWED_THEMES.joinToString(", ")}"
            }
            if (palette !in ALLOWED_PALETTES) {
                errors["palette"] = "must be one of: ${ALLOWED_PALETTES.joinToString(", ")}"
            }
            if (timeFormat !in ALLOWED_TIME_FORMATS) {
                errors["timeFormat"] = "must be one of: ${ALLOWED_TIME_FORMATS.joinToString(", ")}"
            }
            if (dateFormat !in ALLOWED_DATE_FORMATS) {
                errors["dateFormat"] = "must be one of: ${ALLOWED_DATE_FORMATS.joinToString(", ")}"
            }
            if (defaultStatsRange !in ALLOWED_STATS_RANGES) {
                errors["defaultStatsRange"] = "must be one of: ${ALLOWED_STATS_RANGES.joinToString(", ")}"
            }
            if (analyticsMetric !in ALLOWED_ANALYTICS_METRICS) {
                errors["analyticsMetric"] = "must be one of: ${ALLOWED_ANALYTICS_METRICS.joinToString(", ")}"
            }
            if (motionPreference !in ALLOWED_MOTION_PREFERENCES) {
                errors["motionPreference"] = "must be one of: ${ALLOWED_MOTION_PREFERENCES.joinToString(", ")}"
            }
            val timeZone =
                when {
                    request.timeZone == null -> current.timeZone
                    request.timeZone.isBlank() -> null
                    else -> {
                        val trimmed = request.timeZone.trim()
                        val validIana =
                            if (trimmed in AVAILABLE_IANA_ZONE_IDS) {
                                runCatching { ZoneId.of(trimmed).id }.getOrNull()
                            } else {
                                null
                            }
                        if (validIana == null) {
                            errors["timeZone"] =
                                "must be a valid IANA time zone identifier (e.g. America/New_York, UTC)"
                        }
                        validIana
                    }
                }

            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid user preferences",
                    fieldErrors = errors,
                )
            }

            UserPreferencesResponse(
                theme = theme,
                palette = palette,
                timeFormat = timeFormat,
                dateFormat = dateFormat,
                defaultStatsRange = defaultStatsRange,
                relativeTimestamps = request.relativeTimestamps ?: current.relativeTimestamps,
                analyticsMetric = analyticsMetric,
                motionPreference = motionPreference,
                smoothLiveProgress = request.smoothLiveProgress ?: current.smoothLiveProgress,
                showDashboardHighlights = request.showDashboardHighlights ?: current.showDashboardHighlights,
                timeZone = timeZone,
            )
        }

    private fun defaultPreferencesResponse(): UserPreferencesResponse =
        UserPreferencesResponse(
            theme = DEFAULT_THEME,
            palette = DEFAULT_PALETTE,
            timeFormat = DEFAULT_TIME_FORMAT,
            dateFormat = DEFAULT_DATE_FORMAT,
            defaultStatsRange = DEFAULT_STATS_RANGE,
            relativeTimestamps = DEFAULT_RELATIVE_TIMESTAMPS,
            analyticsMetric = DEFAULT_ANALYTICS_METRIC,
            motionPreference = DEFAULT_MOTION_PREFERENCE,
            smoothLiveProgress = DEFAULT_SMOOTH_LIVE_PROGRESS,
            showDashboardHighlights = DEFAULT_SHOW_DASHBOARD_HIGHLIGHTS,
            timeZone = null,
            updatedAtMs = null,
        )

    private suspend fun hashPassword(password: String): String =
        passwordHashSemaphore.withPermit {
            withContext(Dispatchers.Default) {
                passwordHasher.hash(password)
            }
        }

    private suspend fun verifyPassword(
        password: String,
        encodedHash: String,
    ): Boolean =
        passwordHashSemaphore.withPermit {
            withContext(Dispatchers.Default) {
                passwordHasher.verify(password, encodedHash)
            }
        }

    private data class ValidatedCredentials(
        val username: String,
        val usernameNormalized: String,
        val email: String?,
    )

    private data class ProfileMutations(
        val displayName: DisplayNameMutation,
        val avatar: AvatarMutation,
    )

    private data class AccountCorePlan(
        val parsedRole: MiruRole?,
        val roleMode: RoleMode?,
        val disabled: Boolean?,
        val password: String?,
    )

    private data class ResolvedAccountCoreUpdate(
        val nextRole: MiruRole,
        val nextRoleMode: RoleMode?,
        val nextDisabled: Boolean,
        val roleDowngraded: Boolean,
    )

    companion object {
        const val PROVIDER_UNCLAIMED = app.hononeko.miru.persistence.model.PROVIDER_UNCLAIMED
        const val PROVIDER_NONE = app.hononeko.miru.persistence.model.PROVIDER_NONE
        const val SYSTEM_NOAUTH_ADMIN_ID = app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
        const val SYSTEM_NOAUTH_ADMIN_USERNAME = app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
        private const val NO_AUTH_CACHE_KEY = "noauth-admin"
        private const val RESERVED_USERNAME_PREFIX = "__miru_"
        private const val UNCLAIMED_USERNAME_PREFIX = "unclaimed-"
        private const val SYNTHETIC_UNCLAIMED_SUFFIX_LENGTH = 12
        const val MIN_USERNAME_LENGTH = 3
        const val MAX_USERNAME_LENGTH = 64
        const val MAX_DISPLAY_NAME_LENGTH = 100
        const val MAX_LINKED_MEDIA_USER_IDS = 50
        const val DEFAULT_MAX_CONCURRENT_PASSWORD_HASHES = 4
        const val MIN_PASSWORD_LENGTH = PasswordPolicy.MIN_LENGTH
        const val MAX_API_KEY_NAME_LENGTH = 100
        const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
        private const val DAYS_7 = 7L
        private const val DAYS_30 = 30L
        private const val DAYS_90 = 90L
        private const val DAYS_365 = 365L
        const val DEFAULT_SESSION_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        const val DEFAULT_LAST_SEEN_TOUCH_THRESHOLD_MS = 60_000L
        const val DEFAULT_PRINCIPAL_CACHE_TTL_MS = 15_000L
        const val DEFAULT_PRINCIPAL_CACHE_MAX_ENTRIES = 1_024
        const val DEFAULT_THEME = "system"
        const val DEFAULT_PALETTE = "hononeko"
        const val DEFAULT_TIME_FORMAT = "24h"
        const val DEFAULT_DATE_FORMAT = "iso"
        const val DEFAULT_STATS_RANGE = "30d"
        const val DEFAULT_RELATIVE_TIMESTAMPS = true
        const val DEFAULT_ANALYTICS_METRIC = "plays"
        const val DEFAULT_MOTION_PREFERENCE = "system"
        const val DEFAULT_SMOOTH_LIVE_PROGRESS = true
        const val DEFAULT_SHOW_DASHBOARD_HIGHLIGHTS = true
        val ALLOWED_THEMES = listOf("system", "dark", "light")
        val ALLOWED_PALETTES =
            listOf("hononeko", "monochrome", "oled-cobalt", "kintsugi", "catppuccin", "nord", "gruvbox", "rose-pine")
        val ALLOWED_TIME_FORMATS = listOf("24h", "12h")
        val ALLOWED_DATE_FORMATS = listOf("iso", "mdy", "dmy")
        val ALLOWED_STATS_RANGES = listOf("7d", "30d", "90d", "all")
        val ALLOWED_ANALYTICS_METRICS = listOf("plays", "duration")
        val ALLOWED_MOTION_PREFERENCES = listOf("system", "full", "reduced")
        private val AVAILABLE_IANA_ZONE_IDS: Set<String> = ZoneId.getAvailableZoneIds()
        private val USERNAME_REGEX = Regex("^[A-Za-z0-9._-]+$")
    }
}
