package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.JELLYFIN_MIRU_APP_NAME
import app.hononeko.miru.adapter.JELLYFIN_PROVIDER_NAME
import app.hononeko.miru.adapter.JellyfinQuickConnectClientPort
import app.hononeko.miru.adapter.JellyfinQuickConnectPollOutcome
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.ServerCredentialsCodec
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
    LIBRARIES_READY,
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
    val excludedLibraryCount: Int? = null,
    val supportsLibraries: Boolean? = null,
    val librariesFetchUnavailable: Boolean? = null,
    val libraries: List<DiscoveredServerLibrary>? = null,
    val existingExcludedSectionKeys: List<String>? = null,
)

/**
 * Coordinates Jellyfin Quick Connect onboarding, administrator verification, API key creation,
 * temporary session logout, optional pre-save library probing (`deferSave`), AES-256-GCM
 * credential persistence, reconnect cleanup, and live [ServerInstanceRuntime] hot-reload.
 */
@Suppress("LongParameterList")
class JellyfinQuickConnectService(
    private val encryptionKey: String?,
    private val quickConnectClient: JellyfinQuickConnectClientPort,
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
        val deferSave: Boolean = false,
        var status: JellyfinQuickConnectState = JellyfinQuickConnectState.PENDING,
        var message: String? = null,
        var pendingApiKey: String? = null,
        var supportsLibraries: Boolean = true,
        var librariesFetchUnavailable: Boolean = false,
        var discoveredLibraries: List<DiscoveredServerLibrary> = emptyList(),
        var existingExcludedSectionKeys: List<String> = emptyList(),
        var cachedResponse: JellyfinQuickConnectPollResult? = null,
        val mutex: Mutex = Mutex(),
    ) {
        override fun toString(): String =
            "PendingAttempt(attemptId=$attemptId, ownerAccountId=$ownerAccountId, " +
                "secret=${if (secret != null) "***" else "null"}, " +
                "pendingApiKey=${if (pendingApiKey != null) "***" else "null"}, " +
                "code=***, baseUrl=$baseUrl, machineId=$machineId, deferSave=$deferSave, status=$status)"
    }

    private val attemptsMutex = Mutex()
    private val attempts = linkedMapOf<String, PendingAttempt>()

    suspend fun startQuickConnect(
        rawBaseUrl: String,
        rawExternalUrl: String? = null,
        rawSlug: String? = null,
        deferSave: Boolean = false,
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
                        provider = JELLYFIN_PROVIDER_NAME,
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

            val evicted = mutableListOf<PendingAttempt>()
            val capacityError =
                attemptsMutex.withLock {
                    evicted += pruneExpiredLocked(startedAtMs)
                    evicted += evictOwnOverflowLocked(ownerAccountId)
                    if (attempts.size >= MAX_ATTEMPTS) {
                        MiruError.TooManyRequests(
                            message = "Too many concurrent Jellyfin Quick Connect sessions are active; please retry shortly",
                            retryAfterSeconds = 60L,
                        )
                    } else {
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
                                deferSave = deferSave,
                            )
                        null
                    }
                }
            revokeEvictedAttemptsBestEffort(evicted)
            if (capacityError != null) raise(capacityError)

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
            val trimmedId = validateAttemptId(attemptId).bind()
            val (attempt, evicted) = lookupOwnedAttempt(trimmedId, ownerAccountId)
            revokeEvictedAttemptsBestEffort(evicted)
            val resolvedAttempt =
                attempt ?: raise(MiruError.NotFound(resource = "Jellyfin Quick Connect attempt", id = trimmedId))

            resolvedAttempt.mutex.withLock {
                if (resolvedAttempt.status == JellyfinQuickConnectState.LIBRARIES_READY) {
                    if (clock() >= resolvedAttempt.expiresAtMs || resolvedAttempt.pendingApiKey.isNullOrBlank()) {
                        revokePendingApiKeyLocked(resolvedAttempt)
                        return@either markExpired(resolvedAttempt)
                    }
                    return@either librariesReadyResponse(resolvedAttempt)
                }

                resolvedAttempt.cachedResponse?.let { return@either it }

                if (resolvedAttempt.status != JellyfinQuickConnectState.PENDING) {
                    return@either terminalResponse(resolvedAttempt)
                }

                val nowMs = clock()
                if (nowMs >= resolvedAttempt.expiresAtMs || resolvedAttempt.secret.isNullOrBlank()) {
                    return@either markExpired(resolvedAttempt)
                }

                val secret = resolvedAttempt.secret ?: return@either markExpired(resolvedAttempt)
                when (quickConnectClient.checkQuickConnect(resolvedAttempt.baseUrl, secret, resolvedAttempt.deviceId).bind()) {
                    JellyfinQuickConnectPollOutcome.Pending ->
                        JellyfinQuickConnectPollResult(
                            attemptId = resolvedAttempt.attemptId,
                            status = JellyfinQuickConnectState.PENDING,
                            expiresAtMs = resolvedAttempt.expiresAtMs,
                        )

                    JellyfinQuickConnectPollOutcome.Expired ->
                        markExpired(resolvedAttempt)

                    JellyfinQuickConnectPollOutcome.Authenticated ->
                        completeAuthorizationLocked(resolvedAttempt, secret).bind()
                }
            }
        }

    suspend fun probeLibraries(
        attemptId: String,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, JellyfinQuickConnectPollResult> =
        either {
            val trimmedId = validateAttemptId(attemptId).bind()
            val (attempt, evicted) = lookupOwnedAttempt(trimmedId, ownerAccountId)
            revokeEvictedAttemptsBestEffort(evicted)
            val resolvedAttempt =
                attempt ?: raise(MiruError.NotFound(resource = "Jellyfin Quick Connect attempt", id = trimmedId))

            resolvedAttempt.mutex.withLock {
                if (resolvedAttempt.status == JellyfinQuickConnectState.EXPIRED || clock() >= resolvedAttempt.expiresAtMs) {
                    revokePendingApiKeyLocked(resolvedAttempt)
                    markExpired(resolvedAttempt)
                    raise(MiruError.Conflict(EXPIRED_MESSAGE))
                }
                val pendingKey = resolvedAttempt.pendingApiKey
                ensure(resolvedAttempt.status == JellyfinQuickConnectState.LIBRARIES_READY && !pendingKey.isNullOrBlank()) {
                    MiruError.Conflict("Jellyfin Quick Connect session is not ready for library discovery")
                }

                val probed =
                    onboarding
                        .probeLibrariesForServer(
                            serverType = JELLYFIN_PROVIDER_NAME,
                            machineId = resolvedAttempt.machineId,
                            serverName = resolvedAttempt.serverName,
                            baseUrl = resolvedAttempt.baseUrl,
                            token = pendingKey,
                            clientIdentifier = resolvedAttempt.deviceId,
                            explicitSlug = resolvedAttempt.slug,
                        ).bind()

                resolvedAttempt.supportsLibraries = probed.supportsLibraries
                resolvedAttempt.librariesFetchUnavailable = probed.librariesFetchUnavailable
                resolvedAttempt.discoveredLibraries = probed.libraries
                resolvedAttempt.existingExcludedSectionKeys = probed.existingExcludedSectionKeys
                librariesReadyResponse(resolvedAttempt)
            }
        }

    suspend fun completeQuickConnect(
        attemptId: String,
        excludedSectionKeys: List<String>? = null,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, JellyfinQuickConnectPollResult> =
        either {
            val trimmedId = validateAttemptId(attemptId).bind()
            val normalizedExcluded = excludedSectionKeys?.let { validateExcludedSectionKeys(it).bind() }
            val validEncryptionKey = CredentialCrypto.validateKey(encryptionKey).bind()

            val (attempt, evicted) = lookupOwnedAttempt(trimmedId, ownerAccountId)
            revokeEvictedAttemptsBestEffort(evicted)
            val resolvedAttempt =
                attempt ?: raise(MiruError.NotFound(resource = "Jellyfin Quick Connect attempt", id = trimmedId))

            resolvedAttempt.mutex.withLock {
                if (resolvedAttempt.status == JellyfinQuickConnectState.EXPIRED || clock() >= resolvedAttempt.expiresAtMs) {
                    revokePendingApiKeyLocked(resolvedAttempt)
                    markExpired(resolvedAttempt)
                    raise(MiruError.Conflict(EXPIRED_MESSAGE))
                }
                val pendingKey = resolvedAttempt.pendingApiKey
                ensure(resolvedAttempt.status == JellyfinQuickConnectState.LIBRARIES_READY && !pendingKey.isNullOrBlank()) {
                    MiruError.Conflict("Jellyfin Quick Connect session is not ready to save")
                }
                resolvedAttempt.pendingApiKey = null
                persistAndReloadAuthorizedServer(
                    attempt = resolvedAttempt,
                    newApiKey = pendingKey,
                    validEncryptionKey = validEncryptionKey,
                    excludedSectionKeys = normalizedExcluded,
                ).bind()
            }
        }

    suspend fun cancelQuickConnect(
        attemptId: String,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, Unit> =
        either {
            val trimmedId = validateAttemptId(attemptId).bind()
            val removed =
                attemptsMutex.withLock {
                    val existing = attempts[trimmedId]?.takeIf { it.ownerAccountId == ownerAccountId }
                    if (existing != null) attempts.remove(trimmedId)
                    existing
                }
            if (removed != null) {
                removed.mutex.withLock {
                    removed.secret = null
                    revokePendingApiKeyLocked(removed)
                    removed.status = JellyfinQuickConnectState.EXPIRED
                }
            }
        }

    /** Revokes any unconfirmed Jellyfin API keys held in memory during graceful shutdown. */
    suspend fun cleanupPendingAttempts() {
        val drained =
            attemptsMutex.withLock {
                val all = attempts.values.toList()
                attempts.clear()
                all
            }
        revokeEvictedAttemptsBestEffort(drained)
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

            val createdKey =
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
                            appName = JELLYFIN_MIRU_APP_NAME,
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
                            key.appName == JELLYFIN_MIRU_APP_NAME && key.accessToken !in tokensBefore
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
                    newMiruKeys.maxByOrNull { it.dateCreatedMs ?: Long.MIN_VALUE }
                        ?: return@either markFailed(
                            attempt = attempt,
                            message = "Miru API key was not found after creation on Jellyfin.",
                        )
                } finally {
                    quickConnectClient.logoutSessionBestEffort(
                        baseUrl = attempt.baseUrl,
                        accessToken = authSession.accessToken,
                        deviceId = attempt.deviceId,
                    )
                }

            if (!attempt.deferSave) {
                return@either persistAndReloadAuthorizedServer(
                    attempt = attempt,
                    newApiKey = createdKey.accessToken,
                    validEncryptionKey = validEncryptionKey,
                    excludedSectionKeys = null,
                ).bind()
            }

            stageDeferredLibrariesLocked(
                attempt = attempt,
                newApiKey = createdKey.accessToken,
                validEncryptionKey = validEncryptionKey,
            ).bind()
        }

    private suspend fun stageDeferredLibrariesLocked(
        attempt: PendingAttempt,
        newApiKey: String,
        validEncryptionKey: String,
    ): Either<MiruError, JellyfinQuickConnectPollResult> =
        either {
            val probed =
                onboarding
                    .probeLibrariesForServer(
                        serverType = JELLYFIN_PROVIDER_NAME,
                        machineId = attempt.machineId,
                        serverName = attempt.serverName,
                        baseUrl = attempt.baseUrl,
                        token = newApiKey,
                        clientIdentifier = attempt.deviceId,
                        explicitSlug = attempt.slug,
                    ).fold(
                        ifLeft = { err ->
                            quickConnectClient.deleteApiKeyBestEffort(
                                baseUrl = attempt.baseUrl,
                                workingApiKey = newApiKey,
                                keyToDelete = newApiKey,
                                deviceId = attempt.deviceId,
                            )
                            markFailed(attempt, err.message)
                            raise(err)
                        },
                        ifRight = { it },
                    )

            if (!probed.supportsLibraries) {
                return@either persistAndReloadAuthorizedServer(
                    attempt = attempt,
                    newApiKey = newApiKey,
                    validEncryptionKey = validEncryptionKey,
                    excludedSectionKeys = null,
                ).bind()
            }

            attempt.secret = null
            attempt.pendingApiKey = newApiKey
            attempt.supportsLibraries = probed.supportsLibraries
            attempt.librariesFetchUnavailable = probed.librariesFetchUnavailable
            attempt.discoveredLibraries = probed.libraries
            attempt.existingExcludedSectionKeys = probed.existingExcludedSectionKeys
            attempt.status = JellyfinQuickConnectState.LIBRARIES_READY
            attempt.message = null
            librariesReadyResponse(attempt)
        }

    private suspend fun persistAndReloadAuthorizedServer(
        attempt: PendingAttempt,
        newApiKey: String,
        validEncryptionKey: String,
        excludedSectionKeys: Set<String>?,
    ): Either<MiruError, JellyfinQuickConnectPollResult> =
        either {
            val existingSameServer = mediaServerRepository.findByMachineId(attempt.machineId).bind()
            val previousKeyToDelete =
                existingSameServer
                    ?.takeIf {
                        it.serverType.equals(JELLYFIN_PROVIDER_NAME, ignoreCase = true) &&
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
                            ?.let { decrypted ->
                                ServerCredentialsCodec.decode(decrypted).getOrNull()?.secretValue() ?: decrypted
                            }
                    }
                    ?.takeIf { it.isNotBlank() && it != newApiKey }

            val activated =
                onboarding
                    .persistAndActivate(
                        PersistServerCommand(
                            serverType = JELLYFIN_PROVIDER_NAME,
                            machineId = attempt.machineId,
                            serverName = attempt.serverName,
                            baseUrl = attempt.baseUrl,
                            externalUrl = attempt.externalUrl,
                            explicitSlug = attempt.slug,
                            plaintextToken = newApiKey,
                            clientIdentifier = attempt.deviceId,
                            excludedSectionKeys = excludedSectionKeys,
                        ),
                    ).fold(
                        ifLeft = { err ->
                            quickConnectClient.deleteApiKeyBestEffort(
                                baseUrl = attempt.baseUrl,
                                workingApiKey = newApiKey,
                                keyToDelete = newApiKey,
                                deviceId = attempt.deviceId,
                            )
                            markFailed(attempt, err.message)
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
            attempt.pendingApiKey = null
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
                excludedLibraryCount = activated.excludedLibraryCount,
            ).also { attempt.cachedResponse = it }
        }

    private fun validateAttemptId(attemptId: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmedId = attemptId.trim()
            ensure(trimmedId.isNotEmpty() && trimmedId.length <= MAX_ATTEMPT_ID_LENGTH && !trimmedId.any { it.isWhitespace() }) {
                MiruError.ValidationError(
                    message = "Invalid Quick Connect attempt identifier",
                    fieldErrors = mapOf("attemptId" to "must be a valid non-empty attempt identifier"),
                )
            }
            trimmedId
        }

    private suspend fun lookupOwnedAttempt(
        trimmedId: String,
        ownerAccountId: String,
    ): Pair<PendingAttempt?, List<PendingAttempt>> =
        attemptsMutex.withLock {
            val evicted = pruneExpiredLocked(clock())
            val found = attempts[trimmedId]?.takeIf { it.ownerAccountId == ownerAccountId }
            found to evicted
        }

    private suspend fun revokePendingApiKeyLocked(attempt: PendingAttempt) {
        val pendingKey = attempt.pendingApiKey ?: return
        attempt.pendingApiKey = null
        quickConnectClient.deleteApiKeyBestEffort(
            baseUrl = attempt.baseUrl,
            workingApiKey = pendingKey,
            keyToDelete = pendingKey,
            deviceId = attempt.deviceId,
        )
    }

    private suspend fun revokeEvictedAttemptsBestEffort(evicted: List<PendingAttempt>) {
        for (attempt in evicted) {
            attempt.mutex.withLock {
                attempt.secret = null
                revokePendingApiKeyLocked(attempt)
            }
        }
    }

    private fun librariesReadyResponse(attempt: PendingAttempt): JellyfinQuickConnectPollResult =
        JellyfinQuickConnectPollResult(
            attemptId = attempt.attemptId,
            status = JellyfinQuickConnectState.LIBRARIES_READY,
            expiresAtMs = attempt.expiresAtMs,
            serverName = attempt.serverName,
            serverVersion = attempt.serverVersion,
            machineId = attempt.machineId,
            baseUrl = attempt.baseUrl,
            supportsLibraries = attempt.supportsLibraries,
            librariesFetchUnavailable = attempt.librariesFetchUnavailable,
            libraries = attempt.discoveredLibraries,
            existingExcludedSectionKeys = attempt.existingExcludedSectionKeys,
        )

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
        onboarding.resolveClientIdentifier(JELLYFIN_PROVIDER_NAME, defaultClientIdentifier)

    private fun evictOwnOverflowLocked(ownerAccountId: String): List<PendingAttempt> {
        val ownKeys =
            attempts.entries
                .filter { it.value.ownerAccountId == ownerAccountId }
                .map { it.key }
        val overflow = ownKeys.size - (MAX_ATTEMPTS_PER_ADMIN - 1)
        if (overflow <= 0) return emptyList()
        return ownKeys.take(overflow).mapNotNull { attempts.remove(it) }
    }

    private fun pruneExpiredLocked(nowMs: Long): List<PendingAttempt> {
        val removed = mutableListOf<PendingAttempt>()
        val iterator = attempts.entries.iterator()
        while (iterator.hasNext()) {
            val attempt = iterator.next().value
            val ageExceeded = nowMs - attempt.startedAtMs > EXPIRED_ATTEMPT_RETENTION_MS
            val expiredAfterTtl =
                attempt.status != JellyfinQuickConnectState.PENDING &&
                    nowMs > attempt.expiresAtMs + EXPIRED_ATTEMPT_RETENTION_MS
            val readyExpired =
                attempt.status == JellyfinQuickConnectState.LIBRARIES_READY &&
                    nowMs >= attempt.expiresAtMs
            if (ageExceeded || expiredAfterTtl || readyExpired) {
                attempt.secret = null
                removed += attempt
                iterator.remove()
            }
        }
        return removed
    }
}
