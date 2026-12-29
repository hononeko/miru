package app.hononeko.miru.service

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.config.WebPushConfig
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.WebPushDisabledReason
import app.hononeko.miru.notification.engine.WebPushCrypto
import app.hononeko.miru.notification.WebPushUrlSafety
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.model.WebPushSubscriptionRecord
import app.hononeko.miru.persistence.model.WebPushVapidConfigRecord
import app.hononeko.miru.persistence.repository.WebPushRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.util.UUID

private val logger = LoggerFactory.getLogger(WebPushService::class.java)
private const val VAPID_AAD_RECORD_ID = "singleton"
private const val MAX_USER_AGENT_LENGTH = 200
private const val MAX_SUBSCRIPTIONS_PER_ACCOUNT = 16
private const val MAX_CONSECUTIVE_DELIVERY_FAILURES = 10
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

@Serializable
private data class StoredWebPushKeys(
    val p256dh: String,
    val auth: String,
)

data class WebPushSubscriptionSummary(
    val id: String,
    val endpointHash: String,
    val userAgent: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastSuccessAtMs: Long?,
)

data class WebPushAccountConfig(
    val enabled: Boolean,
    val vapidPublicKey: String?,
    val subscriptions: List<WebPushSubscriptionSummary>,
    val disabledReason: WebPushDisabledReason? = null,
)

data class ResolvedWebPushTarget(
    val subscriptionId: String,
    val endpoint: String,
    val publicKey: ECPublicKey,
    val authSecret: ByteArray,
    val endpointHash: String = TokenCrypto.sha256Hex(endpoint),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ResolvedWebPushTarget) return false
        return subscriptionId == other.subscriptionId &&
            endpoint == other.endpoint &&
            endpointHash == other.endpointHash &&
            publicKey == other.publicKey &&
            authSecret.contentEquals(other.authSecret)
    }

    override fun hashCode(): Int {
        var result = subscriptionId.hashCode()
        result = 31 * result + endpoint.hashCode()
        result = 31 * result + endpointHash.hashCode()
        result = 31 * result + publicKey.hashCode()
        result = 31 * result + authSecret.contentHashCode()
        return result
    }

    override fun toString(): String = "ResolvedWebPushTarget(subscriptionId=$subscriptionId, endpoint=***)"
}

data class WebPushDeliveryBundle(
    val subject: String,
    val vapidPublicKey: String,
    val vapidPrivateKey: ECPrivateKey,
    val targets: List<ResolvedWebPushTarget>,
) {
    override fun toString(): String =
        "WebPushDeliveryBundle(subject=$subject, vapidPublicKey=$vapidPublicKey, targetCount=${targets.size})"
}

/**
 * Manages singleton VAPID key provisioning, encrypted per-account Web Push subscriptions, and
 * decrypted delivery bundles for [app.hononeko.miru.notification.engine.WebPushDispatcher].
 */
class WebPushService(
    private val repository: WebPushRepository,
    private val config: WebPushConfig,
    private val encryptionKey: String?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val isWebPushPolicyEnabled: suspend () -> Either<MiruError, Boolean> = { Either.Right(true) },
) {
    private data class CachedVapidKeys(
        val publicKey: String,
        val privateKey: ECPrivateKey,
    )

    private val vapidMutex = Mutex()

    @Volatile
    private var cachedVapidKeys: CachedVapidKeys? = null

    val isEnvEnabled: Boolean
        get() = config.enabled

    val isEncryptionKeyConfigured: Boolean
        get() = CredentialCrypto.isValidKey(encryptionKey)

    val subject: String
        get() = config.subject

    val isEnvironmentAvailable: Boolean
        get() = isEnvEnabled && isEncryptionKeyConfigured

    val isAvailable: Boolean
        get() = isEnvironmentAvailable

    suspend fun disabledReason(): WebPushDisabledReason? =
        when {
            !config.enabled -> WebPushDisabledReason.ENV_DISABLED
            !CredentialCrypto.isValidKey(encryptionKey) -> WebPushDisabledReason.ENCRYPTION_KEY_MISSING
            else ->
                isWebPushPolicyEnabled().fold(
                    ifLeft = { err ->
                        logger.warn(
                            "Failed to read notification policy for Web Push availability; failing closed: {}",
                            err.message,
                        )
                        WebPushDisabledReason.ADMIN_POLICY_DISABLED
                    },
                    ifRight = { enabled ->
                        if (enabled) null else WebPushDisabledReason.ADMIN_POLICY_DISABLED
                    },
                )
        }

    fun invalidateCache() {
        cachedVapidKeys = null
    }

    suspend fun ensureVapidProvisioned(): Either<MiruError, Unit> =
        either {
            if (!isEnvironmentAvailable) return@either
            val unused = getOrProvisionVapidKeys().bind()
            check(unused.publicKey.isNotEmpty())
        }

    suspend fun getAccountConfig(
        principal: MiruPrincipal,
        allowProvision: Boolean = true,
    ): Either<MiruError, WebPushAccountConfig> =
        either {
            val accountId = principal.interactiveAccountIdOrNull()
                ?: return@either WebPushAccountConfig(
                    enabled = false,
                    vapidPublicKey = null,
                    subscriptions = emptyList(),
                    disabledReason = disabledReason(),
                )
            val subscriptions =
                repository
                    .listSubscriptionsForAccount(accountId)
                    .bind()
                    .map { it.toSummary() }
            val reason = disabledReason()
            if (reason != null) {
                return@either WebPushAccountConfig(
                    enabled = false,
                    vapidPublicKey = null,
                    subscriptions = subscriptions,
                    disabledReason = reason,
                )
            }
            val vapid =
                if (allowProvision) {
                    getOrProvisionVapidKeys().bind()
                } else {
                    getExistingVapidKeys().bind()
                        ?: return@either WebPushAccountConfig(
                            enabled = false,
                            vapidPublicKey = null,
                            subscriptions = subscriptions,
                            disabledReason = null,
                        )
                }
            WebPushAccountConfig(
                enabled = true,
                vapidPublicKey = vapid.publicKey,
                subscriptions = subscriptions,
                disabledReason = null,
            )
        }

    suspend fun subscribe(
        principal: MiruPrincipal,
        endpoint: String,
        p256dh: String,
        auth: String,
        userAgent: String? = null,
    ): Either<MiruError, WebPushSubscriptionSummary> =
        either {
            val reason = disabledReason()
            ensure(reason == null) {
                MiruError.Conflict(reason.toConflictMessage())
            }
            val accountId =
                principal.interactiveAccountIdOrNull()
                    ?: raise(MiruError.Forbidden("Web Push subscriptions are only available to interactive user sessions"))

            val validatedEndpoint = WebPushUrlSafety.validateEndpointSyntax(endpoint).bind()
            val unusedPubKey = WebPushCrypto.decodeSubscriberPublicKey(p256dh).bind()
            val unusedAuthSecret = WebPushCrypto.decodeSubscriberAuthSecret(auth).bind()

            // Ensure VAPID keys exist before accepting a subscription.
            val unusedVapid = getOrProvisionVapidKeys().bind()
            check(unusedPubKey.algorithm.isNotEmpty() && unusedAuthSecret.isNotEmpty() && unusedVapid.publicKey.isNotEmpty())

            val endpointHash = TokenCrypto.sha256Hex(validatedEndpoint)
            val existing = repository.findSubscriptionByEndpointHash(accountId, endpointHash).bind()
            val subId = existing?.id ?: idGenerator()
            val keysJson = MiruJson.encodeToString(StoredWebPushKeys(p256dh = p256dh.trim(), auth = auth.trim()))
            // Bind GCM AAD to immutable (accountId, endpointHash) so concurrent upserts for the
            // same device never mismatch a randomly generated row id.
            val encryptedKeys =
                CredentialCrypto
                    .encrypt(
                        plaintext = keysJson,
                        encryptionKey = encryptionKey,
                        purpose = CredentialPurpose.WEB_PUSH_SUBSCRIPTION_KEYS,
                        recordId = subscriptionKeysAadId(accountId, endpointHash),
                    ).bind()

            val nowMs = clock()
            val saved =
                repository
                    .upsertSubscription(
                        WebPushSubscriptionRecord(
                            id = subId,
                            accountId = accountId,
                            endpoint = validatedEndpoint,
                            endpointHash = endpointHash,
                            encryptedKeys = encryptedKeys,
                            userAgent = sanitizeUserAgent(userAgent),
                            createdAtMs = existing?.createdAtMs ?: nowMs,
                            updatedAtMs = nowMs,
                            lastSuccessAtMs = existing?.lastSuccessAtMs,
                            failureCount = 0,
                        ),
                    ).bind()

            repository.trimAccountSubscriptions(accountId, MAX_SUBSCRIPTIONS_PER_ACCOUNT).onLeft { err ->
                logger.warn("Failed to trim excess Web Push subscriptions for account '{}': {}", accountId, err.message)
            }
            saved.toSummary()
        }

    suspend fun unsubscribeByEndpoint(
        principal: MiruPrincipal,
        endpoint: String,
    ): Either<MiruError, Boolean> =
        either {
            val accountId =
                principal.interactiveAccountIdOrNull()
                    ?: raise(MiruError.Forbidden("Web Push subscriptions are only available to interactive user sessions"))
            val trimmed = endpoint.trim()
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid push subscription endpoint",
                    fieldErrors = mapOf("endpoint" to "must not be blank"),
                )
            }
            val endpointHash = TokenCrypto.sha256Hex(trimmed)
            repository.deleteSubscriptionByEndpointHash(accountId, endpointHash).bind()
        }

    suspend fun deleteSubscription(
        principal: MiruPrincipal,
        subscriptionId: String,
    ): Either<MiruError, Unit> =
        either {
            val accountId =
                principal.interactiveAccountIdOrNull()
                    ?: raise(MiruError.Forbidden("Web Push subscriptions are only available to interactive user sessions"))
            val cleanId = subscriptionId.trim()
            ensure(cleanId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid subscription ID",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            val deleted = repository.deleteSubscription(accountId, cleanId).bind()
            ensure(deleted) { MiruError.NotFound("WebPushSubscription", cleanId) }
        }

    /**
     * Resolves VAPID signing keys and decrypted subscription targets for [accountId], or returns
     * `null` when Web Push is unavailable or the account has no registered subscriptions.
     */
    suspend fun resolveDeliveryBundle(accountId: String): Either<MiruError, WebPushDeliveryBundle?> =
        either {
            if (disabledReason() != null) return@either null
            val records = repository.listSubscriptionsForAccount(accountId).bind()
            if (records.isEmpty()) return@either null

            val vapid = getOrProvisionVapidKeys().bind()
            val targets =
                records.mapNotNull { record ->
                    decryptSubscriptionTarget(record)
                }
            if (targets.isEmpty()) return@either null

            WebPushDeliveryBundle(
                subject = config.subject,
                vapidPublicKey = vapid.publicKey,
                vapidPrivateKey = vapid.privateKey,
                targets = targets,
            )
        }

    suspend fun recordDeliverySuccess(subscriptionId: String) {
        repository.recordDeliverySuccess(subscriptionId, clock()).onLeft { err ->
            logger.debug("Failed to record Web Push delivery success for '{}': {}", subscriptionId, err.message)
        }
    }

    suspend fun pruneGoneSubscription(subscriptionId: String) {
        repository.deleteSubscriptionById(subscriptionId).onLeft { err ->
            logger.warn("Failed to prune gone Web Push subscription '{}': {}", subscriptionId, err.message)
        }
    }

    suspend fun recordDeliveryFailure(subscriptionId: String) {
        val nextCount =
            repository.recordDeliveryFailure(subscriptionId, clock()).fold(
                ifLeft = { err ->
                    logger.debug("Failed to record Web Push failure for '{}': {}", subscriptionId, err.message)
                    return
                },
                ifRight = { it },
            )
        if (nextCount != null && nextCount >= MAX_CONSECUTIVE_DELIVERY_FAILURES) {
            logger.info(
                "Pruning Web Push subscription '{}' after {} consecutive delivery failures",
                subscriptionId,
                nextCount,
            )
            pruneGoneSubscription(subscriptionId)
        }
    }

    private suspend fun getExistingVapidKeys(): Either<MiruError, CachedVapidKeys?> {
        cachedVapidKeys?.let { return Either.Right(it) }
        return either {
            val existing = repository.getVapidConfig().bind() ?: return@either null
            val decryptedPrivate =
                CredentialCrypto
                    .decrypt(
                        encrypted = existing.encryptedPrivateKey,
                        encryptionKey = encryptionKey,
                        purpose = CredentialPurpose.WEB_PUSH_VAPID_PRIVATE_KEY,
                        recordId = VAPID_AAD_RECORD_ID,
                    ).bind()
            val privateKey = WebPushCrypto.decodeVapidPrivateKey(decryptedPrivate).bind()
            CachedVapidKeys(publicKey = existing.publicKey, privateKey = privateKey).also {
                cachedVapidKeys = it
            }
        }
    }

    private suspend fun getOrProvisionVapidKeys(): Either<MiruError, CachedVapidKeys> {
        cachedVapidKeys?.let { return Either.Right(it) }
        return vapidMutex.withLock {
            cachedVapidKeys?.let { return@withLock Either.Right(it) }
            either {
                val existing = repository.getVapidConfig().bind()
                val record =
                    if (existing != null) {
                        existing
                    } else {
                        val generated = WebPushCrypto.generateVapidKeyPair()
                        val encryptedPrivateKey =
                            CredentialCrypto
                                .encrypt(
                                    plaintext = generated.privateKeyPkcs8Base64Url,
                                    encryptionKey = encryptionKey,
                                    purpose = CredentialPurpose.WEB_PUSH_VAPID_PRIVATE_KEY,
                                    recordId = VAPID_AAD_RECORD_ID,
                                ).bind()
                        val nowMs = clock()
                        val candidate =
                            WebPushVapidConfigRecord(
                                publicKey = generated.publicKeyBase64Url,
                                encryptedPrivateKey = encryptedPrivateKey,
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            )
                        val inserted = repository.insertVapidConfigIfAbsent(candidate).bind()
                        if (inserted) {
                            candidate
                        } else {
                            repository.getVapidConfig().bind()
                                ?: raise(MiruError.InternalError("Failed to read persisted Web Push VAPID configuration"))
                        }
                    }

                val decryptedPrivate =
                    CredentialCrypto
                        .decrypt(
                            encrypted = record.encryptedPrivateKey,
                            encryptionKey = encryptionKey,
                            purpose = CredentialPurpose.WEB_PUSH_VAPID_PRIVATE_KEY,
                            recordId = VAPID_AAD_RECORD_ID,
                        ).bind()
                val privateKey = WebPushCrypto.decodeVapidPrivateKey(decryptedPrivate).bind()
                CachedVapidKeys(publicKey = record.publicKey, privateKey = privateKey).also {
                    cachedVapidKeys = it
                }
            }
        }
    }

    private fun decryptSubscriptionTarget(record: WebPushSubscriptionRecord): ResolvedWebPushTarget? {
        val decryptedJson =
            CredentialCrypto
                .decrypt(
                    encrypted = record.encryptedKeys,
                    encryptionKey = encryptionKey,
                    purpose = CredentialPurpose.WEB_PUSH_SUBSCRIPTION_KEYS,
                    recordId = subscriptionKeysAadId(record.accountId, record.endpointHash),
                ).fold(
                    ifLeft = { err ->
                        logger.warn("Skipping unreadable Web Push subscription '{}': {}", record.id, err.message)
                        return null
                    },
                    ifRight = { it },
                )
        val keys =
            Either
                .catch { MiruJson.decodeFromString<StoredWebPushKeys>(decryptedJson) }
                .fold(
                    ifLeft = {
                        logger.warn("Skipping malformed Web Push keys for subscription '{}'", record.id)
                        return null
                    },
                    ifRight = { it },
                )
        val publicKey =
            WebPushCrypto.decodeSubscriberPublicKey(keys.p256dh).fold(
                ifLeft = {
                    logger.warn("Skipping invalid P-256 key for Web Push subscription '{}'", record.id)
                    return null
                },
                ifRight = { it },
            )
        val authSecret =
            WebPushCrypto.decodeSubscriberAuthSecret(keys.auth).fold(
                ifLeft = {
                    logger.warn("Skipping invalid auth secret for Web Push subscription '{}'", record.id)
                    return null
                },
                ifRight = { it },
            )
        return ResolvedWebPushTarget(
            subscriptionId = record.id,
            endpoint = record.endpoint,
            publicKey = publicKey,
            authSecret = authSecret,
            endpointHash = record.endpointHash,
        )
    }
}

private fun subscriptionKeysAadId(
    accountId: String,
    endpointHash: String,
): String = "$accountId:$endpointHash"

fun WebPushDisabledReason?.toConflictMessage(): String =
    when (this) {
        WebPushDisabledReason.ENV_DISABLED ->
            "Web Push notifications are disabled via WEB_PUSH_ENABLED=false"
        WebPushDisabledReason.ENCRYPTION_KEY_MISSING ->
            "Web Push notifications require MIRU_ENCRYPTION_KEY to be configured"
        WebPushDisabledReason.ADMIN_POLICY_DISABLED ->
            "Web Push notifications are disabled by server notification policy"
        null -> "Web Push notifications are disabled on this Miru instance"
    }

private fun WebPushSubscriptionRecord.toSummary(): WebPushSubscriptionSummary =
    WebPushSubscriptionSummary(
        id = id,
        endpointHash = endpointHash,
        userAgent = userAgent,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        lastSuccessAtMs = lastSuccessAtMs,
    )

private fun sanitizeUserAgent(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val cleaned =
        buildString(raw.length) {
            var lastWasSpace = true
            for (ch in raw) {
                if (ch.code < ASCII_SPACE || ch.code == ASCII_DEL || ch.isWhitespace()) {
                    if (!lastWasSpace) {
                        append(' ')
                        lastWasSpace = true
                    }
                } else {
                    append(ch)
                    lastWasSpace = false
                }
            }
        }.trim()
    return cleaned.takeIf { it.isNotEmpty() }?.take(MAX_USER_AGENT_LENGTH)
}
