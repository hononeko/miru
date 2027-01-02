package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.AuthCacheInvalidationMessage
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ApiKeyAuthContext
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountAvatarRecord
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.SessionAuthContext
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private class FakeAccountRepo : AuthAccountRepository {
    val accounts = linkedMapOf<String, AuthAccountRecord>()
    val links = linkedMapOf<String, Set<String>>()

    override suspend fun insert(account: AuthAccountRecord) = Either.Right(account.also { accounts[it.id] = it })

    override suspend fun insertIfAbsent(account: AuthAccountRecord) = Either.Right(accounts.putIfAbsent(account.id, account) == null)

    override suspend fun findById(id: String) = Either.Right(accounts[id])

    override suspend fun findAvatarById(id: String): Either<MiruError.PersistenceError, AuthAccountAvatarRecord?> = Either.Right(null)

    override suspend fun findProfilesByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> = Either.Right(emptyMap())

    override suspend fun findAllAccountProfiles(): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> =
        Either.Right(emptyMap())

    override suspend fun findByNormalizedUsername(usernameNormalized: String) =
        Either.Right(accounts.values.firstOrNull { it.usernameNormalized == usernameNormalized })

    override suspend fun findByProviderAndSubject(authProvider: String, externalSubject: String) =
        Either.Right(accounts.values.firstOrNull { it.authProvider == authProvider && it.externalSubject == externalSubject })

    override suspend fun updateOidcProfile(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> = Either.Right(accounts[id])

    override suspend fun findAll() = Either.Right(accounts.values.toList())

    override suspend fun count() = Either.Right(accounts.size.toLong())

    override suspend fun countLoginAccounts() = Either.Right(accounts.size.toLong())

    override suspend fun countAdmins() = Either.Right(accounts.values.count { it.role == "ADMIN" }.toLong())

    override suspend fun countActiveAdmins() = Either.Right(accounts.values.count { it.role == "ADMIN" && !it.disabled }.toLong())

    override suspend fun findPrimaryActiveLoginAdmin(preferredNormalizedUsername: String?) = Either.Right(accounts.values.firstOrNull())

    override suspend fun activateUnclaimedAccount(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        role: String,
        updatedAtMs: Long,
    ) = Either.Right(accounts[id])

    override suspend fun promoteNoAuthToLocal(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        updatedAtMs: Long,
    ) = Either.Right(accounts[id])

    override suspend fun promoteNoAuthToOidc(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        externalSubject: String,
        mediaUserLinkMode: String,
        updatedAtMs: Long,
    ) = Either.Right(accounts[id])

    override suspend fun updatePasswordHash(id: String, passwordHash: String, updatedAtMs: Long) = Either.Right(accounts[id])

    override suspend fun updateAccount(
        id: String,
        role: String,
        disabled: Boolean,
        passwordHash: String?,
        roleMode: String?,
        updatedAtMs: Long,
        selfLinkLocked: Boolean?,
    ) = Either.Right(accounts[id])

    override suspend fun delete(id: String) = Either.Right(accounts.remove(id) != null)

    override suspend fun findLinkedMediaUserIds(accountId: String) = Either.Right(links[accountId].orEmpty())

    override suspend fun findLinkedMediaUserLinks(accountId: String) =
        Either.Right(
            links[accountId].orEmpty().map { mu ->
                app.hononeko.miru.persistence.model.MediaUserLinkRecord(
                    accountId = accountId,
                    mediaUserId = mu,
                    serverId = null,
                    linkSource = app.hononeko.miru.auth.MediaUserLinkSource.ADMIN_MANUAL,
                    createdAtMs = 0L,
                )
            },
        )

    override suspend fun findAllMediaUserLinks() =
        Either.Right(links.flatMap { (acc, mus) -> mus.map { it to acc } }.toMap())

    override suspend fun findAllMediaUserLinkRecords() =
        Either.Right(
            links.flatMap { (acc, mus) ->
                mus.map { mu ->
                    app.hononeko.miru.persistence.model.MediaUserLinkRecord(
                        accountId = acc,
                        mediaUserId = mu,
                        serverId = null,
                        linkSource = app.hononeko.miru.auth.MediaUserLinkSource.ADMIN_MANUAL,
                        createdAtMs = 0L,
                    )
                }
            },
        )

    override suspend fun findAccountIdByMediaUserId(mediaUserId: String) =
        Either.Right(links.entries.firstOrNull { mediaUserId in it.value }?.key)

    override suspend fun findAccountIdsByMediaUserIds(mediaUserIds: Collection<String>) =
        Either.Right(mediaUserIds.mapNotNull { mu -> links.entries.firstOrNull { mu in it.value }?.key?.let { mu to it } }.toMap())

    override suspend fun replaceLinkedMediaUserIds(accountId: String, mediaUserIds: Set<String>, createdAtMs: Long, linkMode: String?) =
        Either.Right(Unit).also { links[accountId] = mediaUserIds }

    override suspend fun replaceLinkedMediaUserIdsIfAuto(accountId: String, mediaUserIds: Set<String>, createdAtMs: Long) =
        Either.Right(true).also { links[accountId] = mediaUserIds }

    override suspend fun addSelfVerifiedMediaUserLink(
        accountId: String,
        mediaUserId: String,
        serverId: String,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome> {
        links[accountId] = links[accountId].orEmpty() + mediaUserId
        return Either.Right(app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome.Linked)
    }

    override suspend fun updateMediaUserLinkMode(id: String, linkMode: String, updatedAtMs: Long) = Either.Right(accounts[id])

    override suspend fun updateProfile(id: String, displayName: DisplayNameMutation, avatar: AvatarMutation, updatedAtMs: Long) =
        Either.Right(accounts[id])

    override suspend fun setDisplayNameIfUnset(id: String, displayName: String, updatedAtMs: Long) = Either.Right(false)
}

private class FakeSessionRepo(
    private val accountRepo: FakeAccountRepo,
) : AuthSessionRepository {
    val sessions = linkedMapOf<String, AuthSessionRecord>()
    val contextLookups = AtomicInteger(0)

    override suspend fun insert(session: AuthSessionRecord) = Either.Right(session.also { sessions[it.tokenHash] = it })

    override suspend fun findByTokenHash(tokenHash: String) = Either.Right(sessions[tokenHash])

    override suspend fun findSessionAuthContextByTokenHash(tokenHash: String): Either<MiruError.PersistenceError, SessionAuthContext?> {
        contextLookups.incrementAndGet()
        val session = sessions[tokenHash] ?: return Either.Right(null)
        val account = accountRepo.accounts[session.accountId] ?: return Either.Right(null)
        return Either.Right(SessionAuthContext(session, account, accountRepo.links[account.id].orEmpty()))
    }

    override suspend fun touchLastSeen(id: String, lastSeenAtMs: Long) = Either.Right(true)

    override suspend fun deleteByTokenHash(tokenHash: String) = Either.Right(sessions.remove(tokenHash) != null)

    override suspend fun deleteByAccountId(accountId: String): Either<MiruError.PersistenceError, Int> {
        val before = sessions.size
        sessions.entries.removeIf { it.value.accountId == accountId }
        return Either.Right(before - sessions.size)
    }

    override suspend fun deleteExpired(nowMs: Long) = Either.Right(0)
}

private class FakeApiKeyRepo(
    private val accountRepo: FakeAccountRepo,
) : ApiKeyRepository {
    val keys = linkedMapOf<String, ApiKeyRecord>()

    override suspend fun insert(apiKey: ApiKeyRecord) = Either.Right(apiKey.also { keys[it.keyHash] = it })

    override suspend fun findByKeyHash(keyHash: String) = Either.Right(keys[keyHash])

    override suspend fun findApiKeyAuthContextByKeyHash(keyHash: String): Either<MiruError.PersistenceError, ApiKeyAuthContext?> {
        val key = keys[keyHash] ?: return Either.Right(null)
        val account = accountRepo.accounts[key.accountId] ?: return Either.Right(null)
        return Either.Right(ApiKeyAuthContext(key, account, accountRepo.links[account.id].orEmpty()))
    }

    override suspend fun findById(id: String) = Either.Right(keys.values.firstOrNull { it.id == id })

    override suspend fun findAll(accountId: String?) = Either.Right(keys.values.toList())

    override suspend fun updateLastUsed(id: String, lastUsedAtMs: Long) = Either.Right(true)

    override suspend fun revoke(id: String, revokedAtMs: Long) = Either.Right(true)

    override suspend fun delete(id: String) = Either.Right(true)
}

private class EmptyUserRepo : UserRepository {
    override suspend fun upsert(user: UserRecord) = Either.Right(user)

    override suspend fun updateLastSeen(id: String, lastSeenAtMs: Long, updatedAtMs: Long) = Either.Right(true)

    override suspend fun updateAlias(id: String, alias: String?, updatedAtMs: Long): Either<MiruError.PersistenceError, UserRecord?> =
        Either.Right(null)

    override suspend fun setAliasIfUnset(id: String, alias: String, updatedAtMs: Long) = Either.Right(false)

    override suspend fun updateTrackingIgnored(
        id: String,
        ignored: Boolean,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> = Either.Right(null)

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, UserRecord?> = Either.Right(null)

    override suspend fun findByIds(ids: Collection<String>) = Either.Right(emptyList<UserRecord>())

    override suspend fun findByExternalId(serverId: String, externalUserId: String): Either<MiruError.PersistenceError, UserRecord?> =
        Either.Right(null)

    override suspend fun findByServer(serverId: String) = Either.Right(emptyList<UserRecord>())

    override suspend fun findAll() = Either.Right(emptyList<UserRecord>())
}

class AuthRemoteInvalidationTest :
    FunSpec({
        test("applyRemoteInvalidation clears targeted entries and fires local bus events, while invalidateAllCacheOnly stays silent") {
            val cacheActive = AtomicBoolean(true)
            val accountRepo = FakeAccountRepo()
            val sessionRepo = FakeSessionRepo(accountRepo)
            val apiKeyRepo = FakeApiKeyRepo(accountRepo)
            val secret = TestCredentials.sessionSecret()
            val password = TestCredentials.password()
            val authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = secret)
            val authService =
                AuthService(
                    accountRepository = accountRepo,
                    sessionRepository = sessionRepo,
                    apiKeyRepository = apiKeyRepo,
                    userRepository = EmptyUserRepo(),
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                    authConfig = authConfig,
                    principalCacheActive = { cacheActive.get() },
                    principalCacheTtlMs = AuthService.DEFAULT_HA_PRINCIPAL_CACHE_TTL_MS,
                )

            val events = CopyOnWriteArrayList<AuthInvalidationEvent>()
            val unregisterListener = authService.addInvalidationListener { events += it }

            val admin = authService.setupInitialAdmin(TestCredentials.username("admin"), password).shouldBeRight()
            val apiKey = authService.createApiKey(admin.principal.accountId, "k1", MiruRole.ADMIN).shouldBeRight()
            val sessionHash = TokenCrypto.sha256Hex(TokenCrypto.verifySignedSessionToken(admin.signedToken, secret)!!)
            val apiKeyHash = TokenCrypto.sha256Hex(apiKey.rawKey)

            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.authenticateApiKey(apiKey.rawKey).shouldBeRight()
            authService.principalCacheSize() shouldBe 2

            // invalidateAllCacheOnly clears cache WITHOUT firing AllInvalidated to SSE subscribers.
            authService.invalidateAllCacheOnly()
            authService.principalCacheSize() shouldBe 0
            events.shouldBeEmpty()

            // Cache bypasses completely while health flag is false (fail-closed).
            cacheActive.set(false)
            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.principalCacheSize() shouldBe 0
            val lookupsWhileBypassed = sessionRepo.contextLookups.get()
            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            sessionRepo.contextLookups.get() shouldBe lookupsWhileBypassed + 1

            cacheActive.set(true)
            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.authenticateApiKey(apiKey.rawKey).shouldBeRight()
            authService.principalCacheSize() shouldBe 2

            // CredentialRevoked (SESSION) removes only the session entry and emits CredentialRevoked.
            authService.applyRemoteInvalidation(AuthCacheInvalidationMessage.CredentialRevoked("SESSION", sessionHash))
            authService.principalCacheSize() shouldBe 1
            events.last() shouldBe AuthInvalidationEvent.CredentialRevoked(CachedCredentialKind.SESSION, sessionHash)

            // CredentialRevoked (API_KEY) removes the API key entry.
            authService.applyRemoteInvalidation(AuthCacheInvalidationMessage.CredentialRevoked("API_KEY", apiKeyHash))
            authService.principalCacheSize() shouldBe 0
            events.last() shouldBe AuthInvalidationEvent.CredentialRevoked(CachedCredentialKind.API_KEY, apiKeyHash)

            // AccountSessionsRevoked, AccountChanged, AccountLinksChanged, unknown kind, and AllInvalidated.
            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.applyRemoteInvalidation(AuthCacheInvalidationMessage.AccountSessionsRevoked(admin.principal.accountId))
            authService.principalCacheSize() shouldBe 0
            events.last() shouldBe AuthInvalidationEvent.AccountSessionsRevoked(admin.principal.accountId)

            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.applyRemoteInvalidation(AuthCacheInvalidationMessage.AccountChanged(admin.principal.accountId))
            authService.principalCacheSize() shouldBe 0
            events.last() shouldBe AuthInvalidationEvent.AccountChanged(admin.principal.accountId)

            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.applyRemoteInvalidation(AuthCacheInvalidationMessage.AccountLinksChanged(admin.principal.accountId))
            authService.principalCacheSize() shouldBe 0
            events.last() shouldBe AuthInvalidationEvent.AccountChanged(admin.principal.accountId)

            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.applyRemoteInvalidation(AuthCacheInvalidationMessage.CredentialRevoked("BOGUS", "xyz"))
            authService.principalCacheSize() shouldBe 0
            events.last() shouldBe AuthInvalidationEvent.AllInvalidated

            authService.authenticateCookie(admin.signedToken).shouldBeRight()
            authService.applyRemoteInvalidation(AuthCacheInvalidationMessage.AllInvalidated)
            authService.principalCacheSize() shouldBe 0
            events.last() shouldBe AuthInvalidationEvent.AllInvalidated
            unregisterListener()
        }
    })
