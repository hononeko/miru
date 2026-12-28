package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MediaUserLinkMode
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.RoleMode
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.PROVIDER_NONE
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
import app.hononeko.miru.persistence.model.isLoginAccount
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

private const val NO_AUTH_CACHE_KEY = "noauth-admin"

data class CredentialCacheConfig(
    val lastSeenTouchThresholdMs: Long = AuthService.DEFAULT_LAST_SEEN_TOUCH_THRESHOLD_MS,
    val principalCacheTtlMs: Long = AuthService.DEFAULT_PRINCIPAL_CACHE_TTL_MS,
    val principalCacheMaxEntries: Int = AuthService.DEFAULT_PRINCIPAL_CACHE_MAX_ENTRIES,
    val principalCacheActive: () -> Boolean = { true },
) {
    init {
        require(lastSeenTouchThresholdMs >= 0L) { "lastSeenTouchThresholdMs must be >= 0" }
        require(principalCacheTtlMs >= 0L) { "principalCacheTtlMs must be >= 0" }
        require(principalCacheMaxEntries >= 0) { "principalCacheMaxEntries must be >= 0" }
    }
}

/**
 * Handles hot-path credential verification (session cookies, API keys, and no-auth admin resolution),
 * single-flight principal caching, debounced activity writes, logout, and cache invalidation.
 */
class CredentialAuthService(
    private val accountRepository: AuthAccountRepository,
    private val sessionRepository: AuthSessionRepository,
    private val apiKeyRepository: ApiKeyRepository,
    private val authConfig: AuthConfig,
    private val sessionIssuer: SessionIssuer,
    private val invalidationBus: AuthInvalidationBus = AuthInvalidationBus(),
    private val cacheConfig: CredentialCacheConfig = CredentialCacheConfig(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val activityTouchScope: CoroutineScope? = null,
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

    private val logger = LoggerFactory.getLogger(CredentialAuthService::class.java)
    private val noAuthBootstrapMutex = Mutex()
    private val principalCache =
        BoundedPrincipalCache(
            ttlMs = cacheConfig.principalCacheTtlMs,
            maxEntries = cacheConfig.principalCacheMaxEntries,
            isCacheActive = cacheConfig.principalCacheActive,
        )
    private val inFlightAuthLookups =
        ConcurrentHashMap<InFlightAuthKey, CompletableDeferred<Either<MiruError, MiruPrincipal>>>()
    private val activeActivityTouches = ConcurrentHashMap.newKeySet<ActivityTouchKey>()

    fun addInvalidationListener(listener: (AuthInvalidationEvent) -> Unit): () -> Unit =
        invalidationBus.addListener(listener)

    fun invalidateAccount(accountId: String) {
        principalCache.invalidateByAccountId(accountId)
        invalidationBus.emit(AuthInvalidationEvent.AccountChanged(accountId))
    }

    fun invalidateAccountCacheOnly(accountId: String) {
        principalCache.invalidateByAccountId(accountId)
    }

    fun invalidateAccountSessions(accountId: String) {
        principalCache.invalidateSessionsByAccountId(accountId)
        invalidationBus.emit(AuthInvalidationEvent.AccountSessionsRevoked(accountId))
    }

    fun invalidateCredential(
        kind: CachedCredentialKind,
        credentialHash: String,
    ) {
        principalCache.invalidateByKey(kind, credentialHash)
        invalidationBus.emit(AuthInvalidationEvent.CredentialRevoked(kind, credentialHash))
    }

    fun evictExpiredSessions(nowMs: Long = clock()) {
        principalCache.evictExpired(nowMs)
    }

    fun invalidateAll() {
        principalCache.invalidateAll()
        invalidationBus.emit(AuthInvalidationEvent.AllInvalidated)
    }

    /** Clears all cached principals without emitting [AuthInvalidationEvent.AllInvalidated] to SSE subscribers. */
    fun invalidateAllCacheOnly() {
        principalCache.invalidateAll()
    }

    /**
     * Applies a cross-replica invalidation message locally (clearing cached principals and firing
     * local SSE invalidation listeners) without re-publishing upstream.
     */
    fun applyRemoteInvalidation(message: AuthCacheInvalidationMessage) {
        when (message) {
            is AuthCacheInvalidationMessage.CredentialRevoked -> {
                val kind = CachedCredentialKind.entries.firstOrNull { it.name.equals(message.kind, ignoreCase = true) }
                if (kind == null) {
                    invalidateAll()
                } else {
                    invalidateCredential(kind, message.credentialHash)
                }
            }
            is AuthCacheInvalidationMessage.AccountSessionsRevoked -> invalidateAccountSessions(message.accountId)
            is AuthCacheInvalidationMessage.AccountChanged -> invalidateAccount(message.accountId)
            is AuthCacheInvalidationMessage.AccountLinksChanged -> invalidateAccount(message.accountId)
            AuthCacheInvalidationMessage.AllInvalidated -> invalidateAll()
        }
    }

    fun principalCacheSize(): Int = principalCache.size()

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
            sessionIssuer.issueSession(account, linkedMediaUserIds).bind()
        }

    suspend fun logout(signedToken: String?): Either<MiruError, Unit> =
        either {
            if (signedToken.isNullOrBlank()) {
                return@either
            }
            val rawToken =
                TokenCrypto.verifySignedSessionToken(signedToken, authConfig.sessionSecret)
                    ?: return@either
            val tokenHash = TokenCrypto.sha256Hex(rawToken)
            sessionRepository.deleteByTokenHash(tokenHash).map {}.bind()
            invalidateCredential(CachedCredentialKind.SESSION, tokenHash)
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
                                cacheExpiresAtMs = now + cacheConfig.principalCacheTtlMs,
                                lastActivityAtMs = now,
                            ),
                        expectedGeneration = generation,
                    )
                    principal
                }
            }.bind()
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
                        touchThresholdMs = cacheConfig.lastSeenTouchThresholdMs,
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
                    sessionRepository.deleteByTokenHash(tokenHash).map {}.bind()
                    raise(MiruError.Unauthorized("Session expired"))
                }

                PrincipalCacheLookup.Miss -> Unit
            }

            val generation = principalCache.currentGeneration()
            coalescePrincipalMiss(CachedCredentialKind.SESSION, tokenHash, generation) {
                loadAndCacheSessionPrincipal(tokenHash, now, generation)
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
                        touchThresholdMs = cacheConfig.lastSeenTouchThresholdMs,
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
                loadAndCacheApiKeyPrincipal(keyHash, now, generation)
            }.bind()
        }

    private suspend fun loadAndCacheSessionPrincipal(
        tokenHash: String,
        now: Long,
        generation: Long,
    ): Either<MiruError, MiruPrincipal> =
        either {
            val context =
                sessionRepository.findSessionAuthContextByTokenHash(tokenHash).bind()
                    ?: raise(MiruError.Unauthorized("Session not found"))

            if (context.session.expiresAtMs <= now) {
                sessionRepository.deleteByTokenHash(tokenHash).map {}.bind()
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

            val shouldTouch =
                BoundedPrincipalCache.shouldPersistActivity(
                    lastActivityAtMs = context.session.lastSeenAtMs,
                    nowMs = now,
                    thresholdMs = cacheConfig.lastSeenTouchThresholdMs,
                )
            val effectiveLastSeenAtMs =
                if (shouldTouch) {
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
                        cacheExpiresAtMs = now + cacheConfig.principalCacheTtlMs,
                        lastActivityAtMs = effectiveLastSeenAtMs,
                    ),
                expectedGeneration = generation,
            )
            principal
        }

    private suspend fun loadAndCacheApiKeyPrincipal(
        keyHash: String,
        now: Long,
        generation: Long,
    ): Either<MiruError, MiruPrincipal> =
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

            val shouldTouch =
                BoundedPrincipalCache.shouldPersistActivity(
                    lastActivityAtMs = context.apiKey.lastUsedAtMs,
                    nowMs = now,
                    thresholdMs = cacheConfig.lastSeenTouchThresholdMs,
                )
            val effectiveLastUsedAtMs =
                if (shouldTouch) {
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
            val effectiveRole = if (accountRole == MiruRole.USER) MiruRole.USER else keyRole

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
                        cacheExpiresAtMs = now + cacheConfig.principalCacheTtlMs,
                        lastActivityAtMs = effectiveLastUsedAtMs,
                    ),
                expectedGeneration = generation,
            )
            principal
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
}
