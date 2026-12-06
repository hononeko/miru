package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.ServerInstanceRuntime
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerAdapter
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient
import app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectPollOutcome
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.JellyfinConnectionStatus
import app.hononeko.miru.http.JellyfinQuickConnectPollResponse
import app.hononeko.miru.http.JellyfinQuickConnectStartResponse
import app.hononeko.miru.http.JellyfinQuickConnectStatus
import app.hononeko.miru.persistence.model.MediaServerRecord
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

/**
 * Coordinates Jellyfin Quick Connect onboarding, administrator verification, API key creation,
 * temporary session logout, AES-256-GCM credential persistence, reconnect cleanup, and live
 * [ServerInstanceRuntime] hot-reload.
 */
@Suppress("LongParameterList")
class JellyfinQuickConnectService(
    private val jellyfinConfig: JellyfinConfig,
    private val encryptionKey: String?,
    private val quickConnectClient: JellyfinQuickConnectClient,
    private val mediaServerRepository: MediaServerRepository,
    private val runtimeManager: ServerInstanceRuntime,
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
        val machineId: String,
        val serverName: String,
        val serverVersion: String?,
        val deviceId: String,
        val startedAtMs: Long,
        val expiresAtMs: Long,
        var status: JellyfinQuickConnectStatus = JellyfinQuickConnectStatus.PENDING,
        var message: String? = null,
        var cachedResponse: JellyfinQuickConnectPollResponse? = null,
        val mutex: Mutex = Mutex(),
    ) {
        override fun toString(): String =
            "PendingAttempt(attemptId=$attemptId, ownerAccountId=$ownerAccountId, " +
                "secret=${if (secret != null) "***" else "null"}, " +
                "code=***, baseUrl=$baseUrl, machineId=$machineId, status=$status)"
    }

    private val attemptsMutex = Mutex()
    private val attempts = linkedMapOf<String, PendingAttempt>()

    suspend fun getConnectionStatus(): Either<MiruError, JellyfinConnectionStatus> =
        either {
            val encryptionKeyConfigured = CredentialCrypto.isValidKey(encryptionKey)
            val allServers = mediaServerRepository.findAll().bind()
            val storedServer =
                allServers.firstOrNull { server ->
                    server.serverType.equals(JellyfinMediaServerAdapter.PROVIDER_NAME, ignoreCase = true) &&
                        !server.encryptedToken.isNullOrBlank()
                }

            val source =
                when {
                    jellyfinConfig.isConfigured -> CredentialSource.ENV_OVERRIDE
                    storedServer != null -> CredentialSource.STORED_ENCRYPTED
                    else -> CredentialSource.NOT_CONFIGURED
                }

            if (source == CredentialSource.NOT_CONFIGURED) {
                return@either JellyfinConnectionStatus(
                    configured = false,
                    credentialSource = CredentialSource.NOT_CONFIGURED,
                    encryptionKeyConfigured = encryptionKeyConfigured,
                    reachable = false,
                    statusMessage = "No Jellyfin server configured",
                )
            }

            val activeUrl =
                runtimeManager.currentBaseUrl()
                    ?: if (source == CredentialSource.ENV_OVERRIDE) jellyfinConfig.baseUrl else storedServer?.baseUrl
            val matchingDbServer =
                storedServer
                    ?: runtimeManager.currentMachineId()?.let { mid ->
                        allServers.firstOrNull { it.machineId == mid }
                    }
                    ?: allServers.firstOrNull { server ->
                        server.serverType.equals(JellyfinMediaServerAdapter.PROVIDER_NAME, ignoreCase = true) &&
                            activeUrl != null &&
                            server.baseUrl.trimEnd('/') == activeUrl.trimEnd('/')
                    }

            if (source == CredentialSource.STORED_ENCRYPTED && !encryptionKeyConfigured) {
                return@either JellyfinConnectionStatus(
                    configured = true,
                    credentialSource = source,
                    encryptionKeyConfigured = false,
                    serverName = storedServer?.name,
                    machineId = storedServer?.machineId,
                    baseUrl = activeUrl,
                    externalUrl = storedServer?.externalUrl,
                    reachable = false,
                    statusMessage = "MIRU_ENCRYPTION_KEY must be configured (>= 32 chars) to decrypt stored credentials",
                )
            }

            if (!runtimeManager.isConfigured()) {
                return@either JellyfinConnectionStatus(
                    configured = true,
                    credentialSource = source,
                    encryptionKeyConfigured = encryptionKeyConfigured,
                    serverName = matchingDbServer?.name,
                    machineId = matchingDbServer?.machineId ?: runtimeManager.currentMachineId(),
                    baseUrl = activeUrl,
                    externalUrl = matchingDbServer?.externalUrl,
                    reachable = false,
                    statusMessage = "Jellyfin adapter is not active",
                )
            }

            runtimeManager.adapter.checkHealth().fold(
                ifRight = { identity ->
                    val statusRecord =
                        matchingDbServer
                            ?: allServers.firstOrNull { it.machineId == identity.machineIdentifier }
                    JellyfinConnectionStatus(
                        configured = true,
                        credentialSource = source,
                        encryptionKeyConfigured = encryptionKeyConfigured,
                        serverName = identity.friendlyName,
                        machineId = identity.machineIdentifier,
                        baseUrl = activeUrl,
                        externalUrl = statusRecord?.externalUrl,
                        version = identity.version,
                        reachable = true,
                        statusMessage =
                            if (source == CredentialSource.ENV_OVERRIDE) {
                                "Connected via environment variables (ENV_OVERRIDE)"
                            } else {
                                "Connected via stored encrypted credentials"
                            },
                    )
                },
                ifLeft = { healthError ->
                    JellyfinConnectionStatus(
                        configured = true,
                        credentialSource = source,
                        encryptionKeyConfigured = encryptionKeyConfigured,
                        serverName = matchingDbServer?.name,
                        machineId = matchingDbServer?.machineId ?: runtimeManager.currentMachineId(),
                        baseUrl = activeUrl,
                        externalUrl = matchingDbServer?.externalUrl,
                        reachable = false,
                        statusMessage = healthError.message,
                    )
                },
            )
        }

    suspend fun startQuickConnect(
        rawBaseUrl: String,
        rawExternalUrl: String? = null,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, JellyfinQuickConnectStartResponse> =
        either {
            probeRateLimiter.checkAndRecord(JELLYFIN_QC_START_SCOPE, ownerAccountId).bind()
            CredentialCrypto.validateKey(encryptionKey).bind()
            val normalizedUrl =
                MediaServerUrlSafety
                    .validateAndResolveBaseUrl(
                        rawUrl = rawBaseUrl,
                        fieldName = "baseUrl",
                        provider = JellyfinMediaServerAdapter.PROVIDER_NAME,
                        dnsResolver = dnsResolver,
                    ).bind()
            val normalizedExternalUrl = MediaServerExternalUrl.validate(rawExternalUrl).bind()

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
                        machineId = serverInfo.id,
                        serverName = serverInfo.serverName,
                        serverVersion = serverInfo.version,
                        deviceId = deviceId,
                        startedAtMs = startedAtMs,
                        expiresAtMs = expiresAtMs,
                    )
            }

            JellyfinQuickConnectStartResponse(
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
    ): Either<MiruError, JellyfinQuickConnectPollResponse> =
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

                if (attempt.status != JellyfinQuickConnectStatus.PENDING) {
                    return@either terminalResponse(attempt)
                }

                val nowMs = clock()
                if (nowMs >= attempt.expiresAtMs || attempt.secret.isNullOrBlank()) {
                    return@either markExpired(attempt)
                }

                val secret = attempt.secret ?: return@either markExpired(attempt)
                when (quickConnectClient.checkQuickConnect(attempt.baseUrl, secret, attempt.deviceId).bind()) {
                    JellyfinQuickConnectPollOutcome.Pending ->
                        JellyfinQuickConnectPollResponse(
                            attemptId = attempt.attemptId,
                            status = JellyfinQuickConnectStatus.PENDING,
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
    ): Either<MiruError, JellyfinQuickConnectPollResponse> =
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
    ): Either<MiruError, JellyfinQuickConnectPollResponse> =
        either {
            val encryptedToken =
                CredentialCrypto
                    .encrypt(
                        plaintext = newApiKey,
                        encryptionKey = validEncryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = attempt.machineId,
                    ).bind()
            val allServers = mediaServerRepository.findAll().bind()
            val existingSameServer =
                allServers.firstOrNull { it.machineId == attempt.machineId }
                    ?: mediaServerRepository.findByMachineId(attempt.machineId).bind()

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

            val nowMs = clock()
            val savedRecord =
                mediaServerRepository
                    .upsert(
                        MediaServerRecord(
                            id = existingSameServer?.id ?: idGenerator(),
                            name = attempt.serverName,
                            serverType = JellyfinMediaServerAdapter.PROVIDER_NAME,
                            machineId = attempt.machineId,
                            baseUrl = attempt.baseUrl,
                            externalUrl = attempt.externalUrl,
                            encryptedToken = encryptedToken,
                            clientIdentifier = attempt.deviceId,
                            createdAtMs = existingSameServer?.createdAtMs ?: nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()

            // Clear stored tokens on any other Jellyfin server records so switching servers never boots the old server on restart.
            allServers
                .filter { other ->
                    other.id != savedRecord.id &&
                        other.serverType.equals(JellyfinMediaServerAdapter.PROVIDER_NAME, ignoreCase = true) &&
                        !other.encryptedToken.isNullOrBlank()
                }.forEach { other ->
                    mediaServerRepository
                        .updateCredentials(
                            id = other.id,
                            name = other.name,
                            baseUrl = other.baseUrl,
                            encryptedToken = null,
                            clientIdentifier = other.clientIdentifier,
                            updatedAtMs = nowMs,
                        ).bind()
                }

            val envOverrideActive = jellyfinConfig.isConfigured
            val hotReloaded =
                if (envOverrideActive) {
                    false
                } else {
                    runtimeManager.reloadFromStoredCredentials().bind()
                }
            val credentialSource =
                if (envOverrideActive) {
                    CredentialSource.ENV_OVERRIDE
                } else {
                    CredentialSource.STORED_ENCRYPTED
                }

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
            attempt.status = JellyfinQuickConnectStatus.AUTHORIZED
            attempt.message = null
            JellyfinQuickConnectPollResponse(
                attemptId = attempt.attemptId,
                status = JellyfinQuickConnectStatus.AUTHORIZED,
                expiresAtMs = attempt.expiresAtMs,
                serverName = savedRecord.name,
                serverVersion = attempt.serverVersion,
                machineId = savedRecord.machineId,
                baseUrl = savedRecord.baseUrl,
                hotReloaded = hotReloaded,
                envOverrideActive = envOverrideActive,
                credentialSource = credentialSource,
            ).also { attempt.cachedResponse = it }
        }

    private fun markExpired(attempt: PendingAttempt): JellyfinQuickConnectPollResponse {
        attempt.secret = null
        attempt.status = JellyfinQuickConnectStatus.EXPIRED
        attempt.message = EXPIRED_MESSAGE
        return terminalResponse(attempt).also { attempt.cachedResponse = it }
    }

    private fun markNotAdmin(
        attempt: PendingAttempt,
        message: String,
    ): JellyfinQuickConnectPollResponse {
        attempt.secret = null
        attempt.status = JellyfinQuickConnectStatus.NOT_ADMIN
        attempt.message = message
        return terminalResponse(attempt).also { attempt.cachedResponse = it }
    }

    private fun markFailed(
        attempt: PendingAttempt,
        message: String,
    ): JellyfinQuickConnectPollResponse {
        attempt.secret = null
        attempt.status = JellyfinQuickConnectStatus.FAILED
        attempt.message = message
        return terminalResponse(attempt).also { attempt.cachedResponse = it }
    }

    private fun terminalResponse(attempt: PendingAttempt): JellyfinQuickConnectPollResponse =
        attempt.cachedResponse
            ?: JellyfinQuickConnectPollResponse(
                attemptId = attempt.attemptId,
                status = attempt.status,
                expiresAtMs = attempt.expiresAtMs,
                message = attempt.message,
            )

    private suspend fun resolveDeviceId(): Either<MiruError, String> =
        either {
            val fromConfig = jellyfinConfig.clientIdentifier?.trim()?.takeIf { it.isNotEmpty() }
            if (fromConfig != null) return@either fromConfig

            val fromDb =
                mediaServerRepository
                    .findAll()
                    .bind()
                    .firstOrNull {
                        it.serverType.equals(JellyfinMediaServerAdapter.PROVIDER_NAME, ignoreCase = true) &&
                            !it.clientIdentifier.isNullOrBlank()
                    }?.clientIdentifier
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            fromDb ?: "miru-${idGenerator()}"
        }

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
                attempt.status != JellyfinQuickConnectStatus.PENDING &&
                    nowMs > attempt.expiresAtMs + EXPIRED_ATTEMPT_RETENTION_MS
            if (ageExceeded || expiredAfterTtl) {
                attempt.secret = null
                iterator.remove()
            }
        }
    }
}
