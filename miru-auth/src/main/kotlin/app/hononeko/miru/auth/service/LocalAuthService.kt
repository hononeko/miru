package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.PasswordPolicy
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.isLoginAccount
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import app.hononeko.miru.persistence.repository.WebPushRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Handles local authentication flows: env-driven admin bootstrap, first-run admin setup,
 * auth provider discovery, username/password login, and self-service password change.
 */
class LocalAuthService(
    private val accountRepository: AuthAccountRepository,
    private val sessionRepository: AuthSessionRepository,
    private val passwordExecutor: PasswordHashExecutor,
    private val sessionIssuer: SessionIssuer,
    private val credentialAuthService: CredentialAuthService,
    private val authConfig: AuthConfig,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val webPushRepository: WebPushRepository? = null,
) {
    private val logger = LoggerFactory.getLogger(LocalAuthService::class.java)
    private val setupMutex = Mutex()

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

                val passwordHash = passwordExecutor.hash(adminPassword)
                val now = clock()
                val promoted =
                    promoteSystemNoAuthAdminToLocalIfPresent(
                        accountRepository = accountRepository,
                        username = validated.username,
                        usernameNormalized = validated.usernameNormalized,
                        email = null,
                        passwordHash = passwordHash,
                        nowMs = now,
                    ).bind()
                if (promoted != null) {
                    credentialAuthService.invalidateAccountCacheOnly(promoted.id)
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
                    accountRepository.insert(record).map {}.bind()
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
                    val passwordHash = passwordExecutor.hash(password)
                    transactionRunner
                        .withTransaction {
                            either {
                                ensure(accountRepository.countLoginAccounts().bind() == 0L) {
                                    MiruError.Conflict("First-run setup is only available before the first account exists")
                                }
                                val existingByUsername =
                                    accountRepository.findByNormalizedUsername(validated.usernameNormalized).bind()
                                ensure(existingByUsername == null) {
                                    MiruError.Conflict("Username '${validated.username}' already exists")
                                }

                                val now = clock()
                                val promoted =
                                    promoteSystemNoAuthAdminToLocalIfPresent(
                                        accountRepository = accountRepository,
                                        username = validated.username,
                                        usernameNormalized = validated.usernameNormalized,
                                        email = validated.email,
                                        passwordHash = passwordHash,
                                        nowMs = now,
                                    ).bind()
                                if (promoted != null) {
                                    credentialAuthService.invalidateAccountCacheOnly(promoted.id)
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
            sessionIssuer.issueSession(created, linkedMediaUserIds = linkedMediaUserIds).bind()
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
            val isLocalLoginAccount =
                account != null &&
                    account.isLoginAccount() &&
                    account.authProvider.equals("LOCAL", ignoreCase = true)

            if (!isLocalLoginAccount) {
                passwordExecutor.verify(password, passwordExecutor.dummyPasswordHash)
                raise(MiruError.Unauthorized("Invalid username or password"))
            }

            val passwordMatches = passwordExecutor.verify(password, account.passwordHash)
            ensure(passwordMatches) {
                MiruError.Unauthorized("Invalid username or password")
            }
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }

            val linkedMediaUserIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
            sessionIssuer.issueSession(account, linkedMediaUserIds).bind()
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

            val matches = passwordExecutor.verify(currentPassword, account.passwordHash)
            ensure(matches) {
                MiruError.Unauthorized("Current password is incorrect")
            }

            val newHash = passwordExecutor.hash(newPassword)
            val (updated, loginResult) =
                transactionRunner
                    .withTransaction("auth_change_own_password") {
                        val updatedAccount =
                            accountRepository
                                .updatePasswordHash(account.id, newHash, clock())
                                .bind()
                                ?: raise(MiruError.NotFound(resource = "Account", id = account.id))

                        sessionRepository.deleteByAccountId(account.id).map {}.bind()
                        webPushRepository?.deleteSubscriptionsForAccount(account.id)?.map {}?.bind()

                        val refreshedSession =
                            if (principal.authSource == AuthSource.SESSION_COOKIE) {
                                val linkedIds = accountRepository.findLinkedMediaUserIds(account.id).bind()
                                sessionIssuer.issueSession(updatedAccount, linkedIds).bind()
                            } else {
                                null
                            }
                        updatedAccount to refreshedSession
                    }.bind()

            credentialAuthService.invalidateAccountSessions(account.id)
            logger.info("Password changed for local account '{}'", updated.username)
            loginResult
        }
}
