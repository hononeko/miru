package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.PasswordPolicy
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AuthSessionRecord
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_ID
import app.hononeko.miru.persistence.model.SYSTEM_NOAUTH_ADMIN_USERNAME
import app.hononeko.miru.persistence.model.isNoAuth
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.AuthSessionRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

private const val RESERVED_USERNAME_PREFIX = "__miru_"
private val USERNAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

class AuthInvalidationBus {
    private val listeners = CopyOnWriteArrayList<(AuthInvalidationEvent) -> Unit>()

    fun addListener(listener: (AuthInvalidationEvent) -> Unit): () -> Unit {
        listeners += listener
        return { listeners -= listener }
    }

    fun emit(event: AuthInvalidationEvent) {
        for (listener in listeners) {
            listener(event)
        }
    }
}

class PasswordHashExecutor(
    private val passwordHasher: PasswordHasher,
    maxConcurrentPasswordHashes: Int = AuthService.DEFAULT_MAX_CONCURRENT_PASSWORD_HASHES,
) {
    init {
        require(maxConcurrentPasswordHashes >= 1) { "maxConcurrentPasswordHashes must be >= 1" }
    }

    private val semaphore = Semaphore(maxConcurrentPasswordHashes)

    val dummyPasswordHash: String by lazy {
        passwordHasher.hash("miru-constant-time-dummy-password")
    }

    suspend fun hash(password: String): String =
        semaphore.withPermit {
            withContext(Dispatchers.Default) {
                passwordHasher.hash(password)
            }
        }

    suspend fun verify(
        password: String,
        encodedHash: String,
    ): Boolean =
        semaphore.withPermit {
            withContext(Dispatchers.Default) {
                passwordHasher.verify(password, encodedHash)
            }
        }
}

class SessionIssuer(
    private val sessionRepository: AuthSessionRepository,
    private val authConfig: AuthConfig,
    private val sessionTtlMs: Long = AuthService.DEFAULT_SESSION_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String,
) {
    suspend fun issueSession(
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
            sessionRepository.insert(session).map {}.bind()
            val signedToken = TokenCrypto.signSessionToken(rawToken, authConfig.sessionSecret)
            LoginResult(
                principal = account.toPrincipal(linkedMediaUserIds, AuthSource.SESSION_COOKIE),
                signedToken = signedToken,
                expiresAtMs = expiresAtMs,
            )
        }
}

internal data class ValidatedCredentials(
    val username: String,
    val usernameNormalized: String,
    val email: String?,
)

internal fun AuthAccountRecord.toPrincipal(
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

internal fun parseRole(raw: String): MiruRole =
    when (raw.uppercase()) {
        "ADMIN" -> MiruRole.ADMIN
        else -> MiruRole.USER
    }

internal fun parseExplicitRole(raw: String): MiruRole? =
    when (raw.trim().uppercase()) {
        "ADMIN" -> MiruRole.ADMIN
        "USER" -> MiruRole.USER
        else -> null
    }

internal fun validateCredentials(
    username: String,
    password: String,
    email: String?,
): Either<MiruError.ValidationError, ValidatedCredentials> =
    either {
        val trimmedUsername = username.trim()
        val trimmedEmail = email?.trim()?.takeIf { it.isNotEmpty() }
        val errors = linkedMapOf<String, String>()

        val invalidLength = trimmedUsername.length !in AuthService.MIN_USERNAME_LENGTH..AuthService.MAX_USERNAME_LENGTH
        if (invalidLength || !USERNAME_REGEX.matches(trimmedUsername)) {
            errors["username"] =
                "must be ${AuthService.MIN_USERNAME_LENGTH}-${AuthService.MAX_USERNAME_LENGTH} " +
                "characters matching [A-Za-z0-9._-]"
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

internal fun sanitizeImportedDisplayName(raw: String?): String? =
    raw
        ?.filterNot { it.isISOControl() }
        ?.trim()
        ?.take(AuthService.MAX_DISPLAY_NAME_LENGTH)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

internal fun validateOptionalDisplayName(raw: String?): Either<MiruError.ValidationError, String?> =
    either {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
        validateExplicitDisplayName(trimmed).bind()
    }

internal fun validateExplicitDisplayName(raw: String): Either<MiruError.ValidationError, String> =
    either {
        val trimmed = raw.trim()
        val errors = linkedMapOf<String, String>()
        if (trimmed.isEmpty()) {
            errors["displayName"] = "must not be blank; use clearDisplayName to clear"
        } else if (trimmed.length > AuthService.MAX_DISPLAY_NAME_LENGTH) {
            errors["displayName"] = "must be at most ${AuthService.MAX_DISPLAY_NAME_LENGTH} characters"
        } else if (trimmed.any { it.isISOControl() }) {
            errors["displayName"] = "must not contain control characters"
        }
        ensure(errors.isEmpty()) {
            MiruError.ValidationError("Invalid display name", fieldErrors = errors)
        }
        trimmed
    }

internal fun normalizeAndValidateLinkedMediaUserIds(
    linkedMediaUserIds: Collection<String>,
): Either<MiruError.ValidationError, Set<String>> =
    either {
        ensure(linkedMediaUserIds.size <= AuthService.MAX_LINKED_MEDIA_USER_IDS) {
            MiruError.ValidationError(
                message = "linkedMediaUserIds may contain at most ${AuthService.MAX_LINKED_MEDIA_USER_IDS} entries",
                fieldErrors =
                    mapOf(
                        "linkedMediaUserIds" to "must contain at most ${AuthService.MAX_LINKED_MEDIA_USER_IDS} entries",
                    ),
            )
        }
        linkedMediaUserIds.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

internal suspend fun promoteSystemNoAuthAdminToLocalIfPresent(
    accountRepository: AuthAccountRepository,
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
