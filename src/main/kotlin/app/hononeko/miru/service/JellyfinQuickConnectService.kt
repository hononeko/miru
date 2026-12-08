package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerAdapter
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectPollOutcome
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.webhook.WebhookUrlSafety
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID

private val quickConnectServiceLogger =
    LoggerFactory.getLogger("app.hononeko.miru.service.JellyfinQuickConnectService")

private const val MAX_ATTEMPTS = 64
private const val MAX_ATTEMPTS_PER_ADMIN = 4
private const val QUICK_CONNECT_TTL_MS = 10 * 60 * 1000L
private const val EXPIRED_ATTEMPT_RETENTION_MS = 15 * 60 * 1000L
private const val MAX_ATTEMPT_ID_LENGTH = 128
private const val JELLYFIN_QC_START_SCOPE = "jellyfin-quick-connect"
private const val DEFAULT_OWNER_ACCOUNT_ID = "default"
private const val EXPIRED_MESSAGE = "Quick Connect code expired. Start again to generate a new code."
private const val NOT_ADMIN_MESSAGE = "Quick Connect must be approved by a Jellyfin administrator account."

enum class JellyfinQuickConnectState {
    PENDING,
    AUTHORIZED,
    EXPIRED,
    NOT_ADMIN,
    FAILED,
}

data class JellyfinQuickConnectStartResult(
    val attemptId: String,
    val code: String,
    val serverName: String,
    val serverVersion: String? = null,
    val expiresAtMs: Long,
) {
    override fun toString(): String =
        "JellyfinQuickConnectStartResult(attemptId=$attemptId, code=***, serverName=$serverName, " +
            "serverVersion=$serverVersion, expiresAtMs=$expiresAtMs)"
}

data class JellyfinQuickConnectPollResult(
    val attemptId: String,
    val status: JellyfinQuickConnectState,
    val expiresAtMs: Long,
    val message: String? = null,
    val serverId: String? = null,
    val slug: String? = null,
    val serverName: String? = null,
    val serverVersion: String? = null,
    val machineId: String? = null,
    val baseUrl: String? = null,
    val hotReloaded: Boolean? = null,
    val credentialSource: CredentialSource? = null,
)

/**
 * Coordinates Jellyfin Quick Connect onboarding, administrator verification, API key creation,
 * temporary session logout, AES-256-GCM credential persistence, reconnect cleanup, and live
 * [ServerInstanceRuntime] hot-reload.
 */
@Suppress("LongParameterList")
class JellyfinQuickConnectService(
    private val encryptionKey: String?,
    private val quickConnectClient: JellyfinQuickConnectClient,
    private val mediaServerRepository: MediaServerRepository,
    private val onboarding: MediaServerOnboardingService,
    private val defaultClientIdentifier: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
) {
    private data class PendingAttempt(
        val attemptId: String,
        val ownerAccountId: String,
        var secret: String?,
        val code: String,
        val baseUrl: String,
        val externalUrl: String? = null,
        val slug: String? = null,
        val machineId: String,
        val serverName: String,
        val serverVersion: String?,
        val deviceId: String,
        val startedAtMs: Long,
        val expiresAtMs: Long,
        var status: JellyfinQuickConnectState = JellyfinQuickConnectState.PENDING,
        var message: String? = null,
        var cachedResponse: JellyfinQuickConnectPollResult? = null,
        val mutex: Mutex = Mutex(),
    ) {
        override fun toString(): String =
            "PendingAttempt(attemptId=$attemptId, ownerAccountId=$ownerAccountId, " +
                "secret=${if (secret != null) "***" else "null"}, " +
                "code=***, baseUrl=$baseUrl, machineId=$machineId, status=$status)"
    }

    private val attemptsMutex = Mutex()
    private val attempts = linkedMapOf<String, PendingAttempt>()

    suspend fun startQuickConnect(
        rawBaseUrl: String,
        rawExternalUrl: String? = null,
        rawSlug: String? = null,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, JellyfinQuickConnectStartResult> =
        either {
            probeRateLimiter.checkAndRecord(JELLYFIN_QC_START_SCOPE, ownerAccountId).bind()
            onboarding.validateEncryptionKey().bind()
            val normalizedUrl =
                MediaServerUrlSafety
                    .validateAndResolveBaseUrl(
                        rawUrl = rawBaseUrl,
                        fieldName = "baseUrl",
                        provider = JellyfinMediaServerAdapter.PROVIDER_NAME,
                        dnsResolver = dnsResolver,
                    ).bind()
            val normalizedExternalUrl = MediaServerExternalUrl.validate(rawExternalUrl).bind()
            val normalizedSlug = rawSlug?.let { MediaServerSlug.validate(it).bind() }

            val serverInfo = quickConnectClient.fetchPublicSystemInfo(normalizedUrl).bind()
            val quickConnectEnabled = quickConnectClient.isQuickConnectEnabled(normalizedUrl).bind()
            ensure(quickConnectEnabled) {
                MiruError.Conflict(
                    "Quick Connect is disabled on this Jellyfin server. " +
                        "Enable it in Jellyfin Dashboard -> General -> Enable Quick Connect.",
                )
            }

            val deviceId = resolveDeviceId().bind()
            val startedAtMs = clock()
            val initiated = quickConnectClient.initiateQuickConnect(normalizedUrl, deviceId).bind()
            val attemptId = idGenerator()
            val expiresAtMs = startedAtMs + QUICK_CONNECT_TTL_MS

            attemptsMutex.withLock {
                pruneExpiredLocked(startedAtMs)
                evictOwnOverflowLocked(ownerAccountId)
                ensure(attempts.size < MAX_ATTEMPTS) {
                    MiruError.TooManyRequests(
                        message = "Too many concurrent Jellyfin Quick Connect sessions are active; please retry shortly",
                        retryAfterSeconds = 60L,
                    )
                }
                attempts[attemptId] =
                    PendingAttempt(
                        attemptId = attemptId,
                        ownerAccountId = ownerAccountId,
                        secret = initiated.secret,
                        code = initiated.code,
                        baseUrl = normalizedUrl,
                        externalUrl = normalizedExternalUrl,
                        slug = normalizedSlug,
                        machineId = serverInfo.id,
                        serverName = serverInfo.serverName,
                        serverVersion = serverInfo.version,
                        deviceId = deviceId,
                        startedAtMs = startedAtMs,
                        expiresAtMs = expiresAtMs,
                    )
            }

            JellyfinQuickConnectStartResult(
                attemptId = attemptId,
                code = initiated.code,
                serverName = serverInfo.serverName,
                serverVersion = serverInfo.version,
                expiresAtMs = expiresAtMs,
            )
        }

    suspend fun pollQuickConnect(
        attemptId: String,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, JellyfinQuickConnectPollResult> =
        either {
            val trimmedId = attemptId.trim()
            ensure(trimmedId.isNotEmpty() && trimmedId.length <= MAX_ATTEMPT_ID_LENGTH && !trimmedId.any { it.isWhitespace() }) {
                MiruError.ValidationError(
                    message = "Invalid Quick Connect attempt identifier",
                    fieldErrors = mapOf("attemptId" to "must be a valid non-empty attempt identifier"),
                )
            }

            val attempt =
                attemptsMutex.withLock {
                    pruneExpiredLocked(clock())
                    attempts[trimmedId]?.takeIf { it.ownerAccountId == ownerAccountId }
                } ?: raise(MiruError.NotFound(resource = "Jellyfin Quick Connect attempt", id = trimmedId))

            attempt.mutex.withLock {
                attempt.cachedResponse?.let { return@either it }

                if (attempt.status != JellyfinQuickConnectState.PENDING) {
                    return@either terminalResponse(attempt)
                }

                val nowMs = clock()
                if (nowMs >= attempt.expiresAtMs || attempt.secret.isNullOrBlank()) {
                    return@either markExpired(attempt)
                }

                val secret = attempt.secret ?: return@either markExpired(attempt)
                when (quickConnectClient.checkQuickConnect(attempt.baseUrl, secret, attempt.deviceId).bind()) {
                    JellyfinQuickConnectPollOutcome.Pending ->
                        JellyfinQuickConnectPollResult(
                            attemptId = attempt.attemptId,
                            status = JellyfinQuickConnectState.PENDING,
                            expiresAtMs = attempt.expiresAtMs,
                        )

                    JellyfinQuickConnectPollOutcome.Expired ->
                        markExpired(attempt)

                    JellyfinQuickConnectPollOutcome.Authenticated ->
                        completeAuthorizationLocked(attempt, secret).bind()
                }
            }
        }

    private suspend fun completeAuthorizationLocked(
        attempt: PendingAttempt,
        secret: String,
    ): Either<MiruError, JellyfinQuickConnectPollResult> =
        either {
            val validEncryptionKey = CredentialCrypto.validateKey(encryptionKey).bind()
            val authSession =
                quickConnectClient.authenticateWithQuickConnect(attempt.baseUrl, secret, attempt.deviceId).fold(
                    ifLeft = {
                        return@either markFailed(
                            attempt = attempt,
                            message = "Failed to authenticate Quick Connect session with Jellyfin.",
                        )
                    },
                    ifRight = { it },
                )

            try {
                if (!authSession.isAdministrator) {
                    val userSuffix = authSession.userName?.let { " ('$it' is not an administrator)" }.orEmpty()
                    return@either markNotAdmin(
                        attempt = attempt,
                        message = "$NOT_ADMIN_MESSAGE$userSuffix",
                    )
                }

                // Jellyfin answers the create request with no body, and its key list has no usable id,
                // while DateCreated depends on Jellyfin's clock and how it serializes dates. So Miru
                // finds its new key as the "Miru" key that was not in the list before it asked for one.
                val keysBefore =
                    quickConnectClient.listApiKeys(
                        baseUrl = attempt.baseUrl,
                        accessToken = authSession.accessToken,
                        deviceId = attempt.deviceId,
                    ).fold(
                        ifLeft = {
                            return@either markFailed(
                                attempt = attempt,
                                message = "Failed to list the API keys on Jellyfin.",
                            )
                        },
                        ifRight = { it },
                    )

                val createResult =
                    quickConnectClient.createApiKey(
                        baseUrl = attempt.baseUrl,
                        accessToken = authSession.accessToken,
                        deviceId = attempt.deviceId,
                        appName = JellyfinQuickConnectClient.MIRU_APP_NAME,
                    )
                if (createResult.isLeft()) {
                    return@either markFailed(
                        attempt = attempt,
                        message = "Failed to create a Miru API key on Jellyfin.",
                    )
                }

                val keysAfter =
                    quickConnectClient.listApiKeys(
                        baseUrl = attempt.baseUrl,
                        accessToken = authSession.accessToken,
                        deviceId = attempt.deviceId,
                    ).fold(
                        ifLeft = {
                            return@either markFailed(
                                attempt = attempt,
                                message = "Failed to retrieve the newly created Miru API key from Jellyfin.",
                            )
                        },
                        ifRight = { it },
                    )

                val tokensBefore = keysBefore.mapTo(HashSet()) { it.accessToken }
                val newMiruKeys =
                    keysAfter.filter { key ->
                        key.appName == JellyfinQuickConnectClient.MIRU_APP_NAME && key.accessToken !in tokensBefore
                    }
                quickConnectServiceLogger.debug(
                    "Jellyfin API keys: {} before creating Miru's key, {} after, {} new Miru key(s)",
                    keysBefore.size,
                    keysAfter.size,
                    newMiruKeys.size,
                )
                if (newMiruKeys.size > 1) {
                    // Only possible if another client created a "Miru" key at the same moment
                    quickConnectServiceLogger.warn(
                        "{} new Miru API keys appeared on Jellyfin at once; using the newest",
                        newMiruKeys.size,
                    )
                }
                val createdKey =
                    newMiruKeys.maxByOrNull { it.dateCreatedMs ?: Long.MIN_VALUE }
                        ?: return@either markFailed(
                            attempt = attempt,
                            message = "Miru API key was not found after creation on Jellyfin.",
                        )

                persistAndReloadAuthorizedServer(
                    attempt = attempt,
                    newApiKey = createdKey.accessToken,
                    validEncryptionKey = validEncryptionKey,
                ).bind()
            } finally {
                quickConnectClient.logoutSessionBestEffort(
                    baseUrl = attempt.baseUrl,
                    accessToken = authSession.accessToken,
                    deviceId = attempt.deviceId,
                )
            }
        }

    private suspend fun persistAndReloadAuthorizedServer(
        attempt: PendingAttempt,
        newApiKey: String,
        validEncryptionKey: String,
    ): Either<MiruError, JellyfinQuickConnectPollResult> =
        either {
            val existingSameServer = mediaServerRepository.findByMachineId(attempt.machineId).bind()
            val previousKeyToDelete =
                existingSameServer
                    ?.takeIf {
                        it.serverType.equals(JellyfinMediaServerAdapter.PROVIDER_NAME, ignoreCase = true) &&
                            !it.encryptedToken.isNullOrBlank()
                    }?.encryptedToken
                    ?.let { encrypted ->
                        CredentialCrypto
                            .decrypt(
                                encrypted = encrypted,
                                encryptionKey = validEncryptionKey,
                                purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                                recordId = existingSameServer.machineId,
                            ).getOrNull()
                    }
                    ?.takeIf { it.isNotBlank() && it != newApiKey }

            val activated =
                onboarding
                    .persistAndActivate(
                        PersistServerCommand(
                            serverType = JellyfinMediaServerAdapter.PROVIDER_NAME,
                            machineId = attempt.machineId,
                            serverName = attempt.serverName,
                            baseUrl = attempt.baseUrl,
                            externalUrl = attempt.externalUrl,
                            explicitSlug = attempt.slug,
                            plaintextToken = newApiKey,
                            clientIdentifier = attempt.deviceId,
                        ),
                    ).fold(
                        ifLeft = { err ->
                            quickConnectClient.deleteApiKeyBestEffort(
                                baseUrl = attempt.baseUrl,
                                workingApiKey = newApiKey,
                                keyToDelete = newApiKey,
                                deviceId = attempt.deviceId,
                            )
                            raise(err)
                        },
                        ifRight = { it },
                    )

            if (previousKeyToDelete != null) {
                val previousBaseUrl = existingSameServer.baseUrl.trim().takeIf { it.isNotEmpty() }
                if (previousBaseUrl != null && WebhookUrlSafety.isSameOrigin(previousBaseUrl, attempt.baseUrl)) {
                    quickConnectClient.deleteApiKeyBestEffort(
                        baseUrl = attempt.baseUrl,
                        workingApiKey = newApiKey,
                        keyToDelete = previousKeyToDelete,
                        deviceId = attempt.deviceId,
                    )
                } else if (previousBaseUrl != null) {
                    // Origin changed: never transmit the previous server's stored API key to the new URL.
                    quickConnectClient.deleteApiKeyBestEffort(
                        baseUrl = previousBaseUrl,
                        workingApiKey = previousKeyToDelete,
                        keyToDelete = previousKeyToDelete,
                        deviceId = existingSameServer.clientIdentifier ?: attempt.deviceId,
                    )
                }
            }

            attempt.secret = null
            attempt.status = JellyfinQuickConnectState.AUTHORIZED
            attempt.message = null
            JellyfinQuickConnectPollResult(
                attemptId = attempt.attemptId,
                status = JellyfinQuickConnectState.AUTHORIZED,
                expiresAtMs = attempt.expiresAtMs,
                serverId = activated.record.id,
                slug = activated.record.slug,
                serverName = activated.record.name,
                serverVersion = attempt.serverVersion,
                machineId = activated.record.machineId,
                baseUrl = activated.record.baseUrl,
                hotReloaded = activated.hotReloaded,
                credentialSource = activated.credentialSource,
            ).also { attempt.cachedResponse = it }
        }

    private fun markExpired(attempt: PendingAttempt): JellyfinQuickConnectPollResult {
        attempt.secret = null
        attempt.status = JellyfinQuickConnectState.EXPIRED
        attempt.message = EXPIRED_MESSAGE
        return terminalResponse(attempt).also { attempt.cachedResponse = it }
    }

    private fun markNotAdmin(
        attempt: PendingAttempt,
        message: String,
    ): JellyfinQuickConnectPollResult {
        attempt.secret = null
        attempt.status = JellyfinQuickConnectState.NOT_ADMIN
        attempt.message = message
        return terminalResponse(attempt).also { attempt.cachedResponse = it }
    }

    private fun markFailed(
        attempt: PendingAttempt,
        message: String,
    ): JellyfinQuickConnectPollResult {
        attempt.secret = null
        attempt.status = JellyfinQuickConnectState.FAILED
        attempt.message = message
        return terminalResponse(attempt).also { attempt.cachedResponse = it }
    }

    private fun terminalResponse(attempt: PendingAttempt): JellyfinQuickConnectPollResult =
        attempt.cachedResponse
            ?: JellyfinQuickConnectPollResult(
                attemptId = attempt.attemptId,
                status = attempt.status,
                expiresAtMs = attempt.expiresAtMs,
                message = attempt.message,
            )

    private suspend fun resolveDeviceId(): Either<MiruError, String> =
        onboarding.resolveClientIdentifier(JellyfinMediaServerAdapter.PROVIDER_NAME, defaultClientIdentifier)

    private fun evictOwnOverflowLocked(ownerAccountId: String) {
        val ownKeys =
            attempts.entries
                .filter { it.value.ownerAccountId == ownerAccountId }
                .map { it.key }
        val overflow = ownKeys.size - (MAX_ATTEMPTS_PER_ADMIN - 1)
        if (overflow > 0) {
            ownKeys.take(overflow).forEach { attempts.remove(it) }
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = attempts.entries.iterator()
        while (iterator.hasNext()) {
            val attempt = iterator.next().value
            val ageExceeded = nowMs - attempt.startedAtMs > EXPIRED_ATTEMPT_RETENTION_MS
            val expiredAfterTtl =
                attempt.status != JellyfinQuickConnectState.PENDING &&
                    nowMs > attempt.expiresAtMs + EXPIRED_ATTEMPT_RETENTION_MS
            if (ageExceeded || expiredAfterTtl) {
                attempt.secret = null
                iterator.remove()
            }
        }
    }
}
