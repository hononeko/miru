package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.ApiKeyRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.UUID

private const val DAYS_7 = 7L
private const val DAYS_30 = 30L
private const val DAYS_90 = 90L
private const val DAYS_365 = 365L

/**
 * Manages programmatic API keys (listing, creation, revocation, and transactional rotation).
 */
class ApiKeyService(
    private val accountRepository: AuthAccountRepository,
    private val apiKeyRepository: ApiKeyRepository,
    private val credentialAuthService: CredentialAuthService,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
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
            if (trimmedName.isEmpty() || trimmedName.length > AuthService.MAX_API_KEY_NAME_LENGTH) {
                errors["name"] = "must be between 1 and ${AuthService.MAX_API_KEY_NAME_LENGTH} characters"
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
            apiKeyRepository.insert(record).map {}.bind()
            CreatedApiKey(record = record, rawKey = rawKey)
        }

    suspend fun revokeApiKey(id: String): Either<MiruError, Unit> =
        either {
            val existing =
                apiKeyRepository.findById(id).bind()
                    ?: raise(MiruError.NotFound(resource = "ApiKey", id = id))
            if (existing.revokedAtMs == null) {
                apiKeyRepository.revoke(id, clock()).map {}.bind()
            }
            credentialAuthService.invalidateCredential(CachedCredentialKind.API_KEY, existing.keyHash)
        }

    /**
     * Atomically issues a replacement key and revokes the previous key within a database transaction.
     * Also performs compensating deletion if revocation fails under a non-transactional test runner.
     */
    suspend fun rotateApiKey(
        id: String,
        expiresAtMs: Long? = null,
        expiresIn: String? = null,
    ): Either<MiruError, CreatedApiKey> =
        either {
            val now = clock()
            val errors = linkedMapOf<String, String>()
            val resolvedExpiresAtMs = resolveApiKeyExpiration(now, expiresAtMs, expiresIn, errors)
            ensure(errors.isEmpty()) {
                MiruError.ValidationError("Invalid API key rotation request", fieldErrors = errors)
            }

            val (existingKeyHash, created) =
                transactionRunner
                    .withTransaction("auth_rotate_api_key") {
                        val existing =
                            apiKeyRepository.findById(id).bind()
                                ?: raise(MiruError.NotFound(resource = "ApiKey", id = id))
                        ensure(existing.revokedAtMs == null) {
                            MiruError.Conflict("Revoked API keys cannot be rotated; create a new key instead")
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
                        apiKeyRepository.insert(record).map {}.bind()
                        apiKeyRepository.revoke(existing.id, now).fold(
                            ifLeft = { err ->
                                apiKeyRepository.delete(record.id).fold(ifLeft = {}, ifRight = {})
                                raise(err)
                            },
                            ifRight = {},
                        )
                        existing.keyHash to CreatedApiKey(record = record, rawKey = rawKey)
                    }.bind()

            credentialAuthService.invalidateCredential(CachedCredentialKind.API_KEY, existingKeyHash)
            created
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
                "7d" -> nowMs + DAYS_7 * AuthService.MILLIS_PER_DAY
                "30d" -> nowMs + DAYS_30 * AuthService.MILLIS_PER_DAY
                "90d" -> nowMs + DAYS_90 * AuthService.MILLIS_PER_DAY
                "365d" -> nowMs + DAYS_365 * AuthService.MILLIS_PER_DAY
                else -> {
                    errors["expiresIn"] = "must be one of: 7d, 30d, 90d, 365d, never"
                    null
                }
            }
        return expiresAtMs ?: presetExpiresAtMs
    }
}
