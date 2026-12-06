package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.ServerInstanceRuntime
import app.hononeko.miru.adapter.plex.DiscoveredPlexServer
import app.hononeko.miru.adapter.plex.PlexOAuthClient
import app.hononeko.miru.adapter.plex.PlexPinPollResult
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.PlexConnectionOptionDto
import app.hononeko.miru.http.PlexConnectionStatus
import app.hononeko.miru.http.PlexDiscoveredServerDto
import app.hononeko.miru.http.PlexDiscoveredServersResponse
import app.hononeko.miru.http.PlexOAuthPinStatus
import app.hononeko.miru.http.PlexOAuthPollResponse
import app.hononeko.miru.http.PlexOAuthStartResponse
import app.hononeko.miru.http.PlexSelectServerResponse
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.findActiveStoredServer
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

private const val MAX_PIN_SESSIONS = 64
private const val MAX_PIN_SESSIONS_PER_ADMIN = 4
private const val PIN_SESSION_TTL_MS = 15 * 60 * 1000L
private const val PLEX_OAUTH_START_SCOPE = "plex-oauth-start"
private const val DEFAULT_OWNER_ACCOUNT_ID = "default"

/**
 * Coordinates Plex PIN OAuth, server discovery, encrypted credential storage, and live runtime hot-reload.
 *
 * Raw Plex OAuth tokens and per-server access tokens remain strictly in server memory or AES-256-GCM
 * encrypted database storage and are never returned in HTTP DTOs or logs.
 */
@Suppress("LongParameterList")
class PlexOAuthService(
    private val plexConfig: PlexConfig,
    private val oauthClient: PlexOAuthClient,
    private val mediaServerRepository: MediaServerRepository,
    private val runtimeManager: ServerInstanceRuntime,
    private val encryptionKey: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
) {
    private data class PinSession(
        val pinId: Long,
        val ownerAccountId: String,
        val code: String,
        val clientIdentifier: String,
        val createdAtMs: Long,
        var expiresAtMs: Long,
        var status: PlexOAuthPinStatus,
        var authToken: String? = null,
        var servers: List<DiscoveredPlexServer> = emptyList(),
    ) {
        override fun toString(): String =
            "PinSession(pinId=$pinId, ownerAccountId=$ownerAccountId, status=$status, clientIdentifier=$clientIdentifier, " +
                "authToken=${if (authToken != null) "***" else "null"}, servers=${servers.size})"
    }

    private val sessionsMutex = Mutex()
    private val selectMutex = Mutex()
    private val sessions = linkedMapOf<Long, PinSession>()

    suspend fun getConnectionStatus(): Either<MiruError, PlexConnectionStatus> =
        either {
            val encryptionKeyConfigured = CredentialCrypto.isValidKey(encryptionKey)
            val allServers = mediaServerRepository.findAll().bind()
            val storedServer = allServers.findActiveStoredServer("plex")

            val source =
                when {
                    plexConfig.isStaticConfigured -> CredentialSource.ENV_OVERRIDE
                    storedServer != null -> CredentialSource.STORED_ENCRYPTED
                    else -> CredentialSource.NOT_CONFIGURED
                }

            if (source == CredentialSource.NOT_CONFIGURED) {
                return@either PlexConnectionStatus(
                    configured = false,
                    credentialSource = CredentialSource.NOT_CONFIGURED,
                    encryptionKeyConfigured = encryptionKeyConfigured,
                    reachable = false,
                    statusMessage = "No Plex server configured",
                )
            }

            val activeUrl =
                runtimeManager.currentBaseUrl()
                    ?: if (source == CredentialSource.ENV_OVERRIDE) plexConfig.baseUrl else storedServer?.baseUrl
            val matchingDbServer =
                storedServer
                    ?: runtimeManager.currentMachineId()?.let { mid ->
                        allServers.firstOrNull { it.machineId == mid }
                    }
                    ?: allServers.firstOrNull { server ->
                        server.serverType.equals("plex", ignoreCase = true) &&
                            activeUrl != null &&
                            server.baseUrl.trimEnd('/') == activeUrl.trimEnd('/')
                    }

            if (source == CredentialSource.STORED_ENCRYPTED && !encryptionKeyConfigured) {
                return@either PlexConnectionStatus(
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
                return@either PlexConnectionStatus(
                    configured = true,
                    credentialSource = source,
                    encryptionKeyConfigured = encryptionKeyConfigured,
                    serverName = matchingDbServer?.name,
                    machineId = matchingDbServer?.machineId ?: runtimeManager.currentMachineId(),
                    baseUrl = activeUrl,
                    externalUrl = matchingDbServer?.externalUrl,
                    reachable = false,
                    statusMessage = "Plex adapter is not active",
                )
            }

            runtimeManager.adapter.checkHealth().fold(
                ifRight = { identity ->
                    val statusRecord =
                        matchingDbServer
                            ?: allServers.firstOrNull { it.machineId == identity.machineIdentifier }
                    PlexConnectionStatus(
                        configured = true,
                        credentialSource = source,
                        encryptionKeyConfigured = encryptionKeyConfigured,
                        serverName = identity.friendlyName,
                        machineId = identity.machineIdentifier,
                        baseUrl = activeUrl,
                        externalUrl = statusRecord?.externalUrl,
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
                    PlexConnectionStatus(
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

    suspend fun startOAuth(ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID): Either<MiruError, PlexOAuthStartResponse> =
        either {
            probeRateLimiter.checkAndRecord(PLEX_OAUTH_START_SCOPE, ownerAccountId).bind()
            val clientIdentifier = resolveClientIdentifier().bind()
            val pinStart = oauthClient.createPin(clientIdentifier).bind()
            val nowMs = clock()
            val effectiveExpiresAtMs = maxOf(pinStart.expiresAtMs, nowMs + 1_000L).coerceAtMost(nowMs + PIN_SESSION_TTL_MS)

            sessionsMutex.withLock {
                pruneExpiredLocked(nowMs)
                evictOwnOverflowLocked(ownerAccountId)
                ensure(sessions.size < MAX_PIN_SESSIONS) {
                    MiruError.TooManyRequests(
                        message = "Too many concurrent Plex OAuth sessions are active; please retry shortly",
                        retryAfterSeconds = 60L,
                    )
                }
                sessions[pinStart.pinId] =
                    PinSession(
                        pinId = pinStart.pinId,
                        ownerAccountId = ownerAccountId,
                        code = pinStart.code,
                        clientIdentifier = clientIdentifier,
                        createdAtMs = nowMs,
                        expiresAtMs = effectiveExpiresAtMs,
                        status = PlexOAuthPinStatus.PENDING,
                    )
            }

            PlexOAuthStartResponse(
                pinId = pinStart.pinId,
                authUrl = pinStart.authUrl,
                expiresAtMs = effectiveExpiresAtMs,
            )
        }

    suspend fun pollOAuth(
        pinId: Long,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, PlexOAuthPollResponse> =
        either {
            val snapshot =
                sessionsMutex.withLock {
                    val nowMs = clock()
                    pruneExpiredLocked(nowMs)
                    sessions[pinId]
                        ?.takeIf { it.ownerAccountId == ownerAccountId }
                        ?.let { Triple(it.code, it.clientIdentifier, it.status to it.expiresAtMs) }
                } ?: raise(MiruError.NotFound(resource = "Plex OAuth session", id = pinId.toString()))

            val (code, clientIdentifier, statusAndExpiry) = snapshot
            val (currentStatus, currentExpiry) = statusAndExpiry
            if (currentStatus == PlexOAuthPinStatus.AUTHORIZED) {
                return@either PlexOAuthPollResponse(
                    pinId = pinId,
                    status = PlexOAuthPinStatus.AUTHORIZED,
                    expiresAtMs = currentExpiry,
                )
            }
            if (currentStatus == PlexOAuthPinStatus.EXPIRED || currentExpiry <= clock()) {
                sessionsMutex.withLock {
                    sessions[pinId]?.takeIf { it.ownerAccountId == ownerAccountId }?.status = PlexOAuthPinStatus.EXPIRED
                }
                return@either PlexOAuthPollResponse(
                    pinId = pinId,
                    status = PlexOAuthPinStatus.EXPIRED,
                    expiresAtMs = currentExpiry,
                )
            }

            val pollResult = oauthClient.pollPin(pinId = pinId, code = code, clientIdentifier = clientIdentifier).bind()
            val updated =
                sessionsMutex.withLock {
                    val session =
                        sessions[pinId]?.takeIf { it.ownerAccountId == ownerAccountId }
                            ?: raise(MiruError.NotFound(resource = "Plex OAuth session", id = pinId.toString()))
                    when (pollResult) {
                        is PlexPinPollResult.Authorized -> {
                            session.status = PlexOAuthPinStatus.AUTHORIZED
                            session.authToken = pollResult.authToken
                        }

                        is PlexPinPollResult.Pending -> {
                            session.status = PlexOAuthPinStatus.PENDING
                            session.expiresAtMs = pollResult.expiresAtMs
                        }

                        PlexPinPollResult.Expired -> {
                            session.status = PlexOAuthPinStatus.EXPIRED
                        }
                    }
                    PlexOAuthPollResponse(
                        pinId = session.pinId,
                        status = session.status,
                        expiresAtMs = session.expiresAtMs,
                    )
                }
            updated
        }

    suspend fun discoverServers(
        pinId: Long,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, PlexDiscoveredServersResponse> =
        either {
            val (resolvedPinId, authToken, clientIdentifier) = resolveAuthorizedSession(pinId, ownerAccountId).bind()
            val discovered = oauthClient.fetchResources(authToken = authToken, clientIdentifier = clientIdentifier).bind()

            sessionsMutex.withLock {
                sessions[resolvedPinId]?.takeIf { it.ownerAccountId == ownerAccountId }?.servers = discovered
            }

            PlexDiscoveredServersResponse(
                pinId = resolvedPinId,
                servers = discovered.map { it.toDto() },
            )
        }

    suspend fun selectServer(
        pinId: Long?,
        machineId: String,
        connectionUri: String,
        externalUrl: String? = null,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, PlexSelectServerResponse> =
        either {
            val trimmedMachineId = machineId.trim()
            val validationErrors = linkedMapOf<String, String>()
            if (pinId == null || pinId <= 0L) {
                validationErrors["pinId"] = "must be a positive integer"
            }
            if (trimmedMachineId.isEmpty()) {
                validationErrors["machineId"] = "must not be blank"
            }
            val normalizedUri =
                MediaServerUrlSafety.validateBaseUrlSyntax(connectionUri, fieldName = "connectionUri").fold(
                    ifLeft = { err ->
                        validationErrors.putAll(err.fieldErrors)
                        ""
                    },
                    ifRight = { it },
                )
            val normalizedExternalUrl =
                MediaServerExternalUrl.validate(externalUrl).fold(
                    ifLeft = { err ->
                        validationErrors.putAll(err.fieldErrors)
                        null
                    },
                    ifRight = { it },
                )
            ensure(validationErrors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid Plex server selection parameters",
                    fieldErrors = validationErrors,
                )
            }

            val validatedUri =
                MediaServerUrlSafety
                    .validateAndResolveBaseUrl(
                        rawUrl = normalizedUri,
                        fieldName = "connectionUri",
                        provider = "plex",
                        dnsResolver = dnsResolver,
                    ).bind()

            val validPinId =
                pinId?.takeIf { it > 0L }
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid Plex server selection parameters",
                            fieldErrors = mapOf("pinId" to "must be a positive integer"),
                        ),
                    )
            val validEncryptionKey = CredentialCrypto.validateKey(encryptionKey).bind()
            val (resolvedPinId, authToken, clientIdentifier) = resolveAuthorizedSession(validPinId, ownerAccountId).bind()

            val cachedServers =
                sessionsMutex.withLock {
                    sessions[resolvedPinId]?.takeIf { it.ownerAccountId == ownerAccountId }?.servers.orEmpty()
                }
            val servers =
                if (cachedServers.isNotEmpty()) {
                    cachedServers
                } else {
                    val fetched = oauthClient.fetchResources(authToken = authToken, clientIdentifier = clientIdentifier).bind()
                    sessionsMutex.withLock {
                        sessions[resolvedPinId]?.takeIf { it.ownerAccountId == ownerAccountId }?.servers = fetched
                    }
                    fetched
                }

            val selectedServer =
                servers.firstOrNull { it.machineId == trimmedMachineId }
                    ?: raise(MiruError.NotFound(resource = "Plex server", id = trimmedMachineId))

            val matchesDiscoveredUri = selectedServer.connections.any { it.uri.trimEnd('/') == validatedUri }
            if (!matchesDiscoveredUri) {
                val verifiedMachineId = oauthClient.verifyServerIdentity(validatedUri).bind()
                ensure(verifiedMachineId == selectedServer.machineId) {
                    MiruError.ValidationError(
                        message = "Custom connection URI resolved to a different Plex server identity",
                        fieldErrors =
                            mapOf(
                                "connectionUri" to "server /identity machineIdentifier does not match the selected Plex server",
                            ),
                    )
                }
            }

            val tokenToStore =
                selectedServer.accessToken?.takeIf { it.isNotBlank() }
                    ?: authToken
            val encryptedToken =
                CredentialCrypto
                    .encrypt(
                        plaintext = tokenToStore,
                        encryptionKey = validEncryptionKey,
                        purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                        recordId = selectedServer.machineId,
                    ).bind()

            persistAndActivateSelection(
                resolvedPinId = resolvedPinId,
                selectedServer = selectedServer,
                normalizedUri = validatedUri,
                normalizedExternalUrl = normalizedExternalUrl,
                encryptedToken = encryptedToken,
                clientIdentifier = clientIdentifier,
            ).bind()
        }

    @Suppress("LongParameterList")
    private suspend fun persistAndActivateSelection(
        resolvedPinId: Long,
        selectedServer: DiscoveredPlexServer,
        normalizedUri: String,
        normalizedExternalUrl: String?,
        encryptedToken: String,
        clientIdentifier: String,
    ): Either<MiruError, PlexSelectServerResponse> =
        selectMutex.withLock {
            either {
                val nowMs = clock()
                val existing = mediaServerRepository.findByMachineId(selectedServer.machineId).bind()
                val savedRecord =
                    mediaServerRepository
                        .upsertExclusiveStoredCredentials(
                            MediaServerRecord(
                                id = existing?.id ?: idGenerator(),
                                name = selectedServer.name,
                                serverType = "plex",
                                machineId = selectedServer.machineId,
                                baseUrl = normalizedUri,
                                externalUrl = normalizedExternalUrl,
                                encryptedToken = encryptedToken,
                                clientIdentifier = clientIdentifier,
                                createdAtMs = existing?.createdAtMs ?: nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).bind()

                sessionsMutex.withLock {
                    sessions.remove(resolvedPinId)
                }

                if (plexConfig.isStaticConfigured) {
                    PlexSelectServerResponse(
                        saved = true,
                        hotReloaded = false,
                        envOverrideActive = true,
                        serverName = savedRecord.name,
                        machineId = savedRecord.machineId,
                        baseUrl = savedRecord.baseUrl,
                        credentialSource = CredentialSource.ENV_OVERRIDE,
                    )
                } else {
                    val reloaded = runtimeManager.reloadFromStoredCredentials().bind()
                    val activatedRecord =
                        if (reloaded) {
                            runtimeManager.currentMachineId()?.let { activeMachineId ->
                                mediaServerRepository.findByMachineId(activeMachineId).bind()
                            } ?: savedRecord
                        } else {
                            savedRecord
                        }
                    PlexSelectServerResponse(
                        saved = true,
                        hotReloaded = reloaded,
                        envOverrideActive = false,
                        serverName = activatedRecord.name,
                        machineId = activatedRecord.machineId,
                        baseUrl = activatedRecord.baseUrl,
                        credentialSource = CredentialSource.STORED_ENCRYPTED,
                    )
                }
            }
        }

    private suspend fun resolveAuthorizedSession(
        pinId: Long,
        ownerAccountId: String,
    ): Either<MiruError, Triple<Long, String, String>> =
        either {
            sessionsMutex.withLock {
                val nowMs = clock()
                pruneExpiredLocked(nowMs)

                val session =
                    sessions[pinId]?.takeIf { it.ownerAccountId == ownerAccountId }
                        ?: raise(MiruError.NotFound(resource = "Plex OAuth session", id = pinId.toString()))

                ensure(session.status != PlexOAuthPinStatus.EXPIRED && session.expiresAtMs > nowMs) {
                    session.status = PlexOAuthPinStatus.EXPIRED
                    MiruError.Conflict("Plex OAuth PIN session has expired; start a new sign-in flow")
                }

                val token = session.authToken?.takeIf { it.isNotBlank() }
                ensure(session.status == PlexOAuthPinStatus.AUTHORIZED && token != null) {
                    MiruError.Conflict("Plex OAuth PIN has not been authorized yet")
                }

                Triple(session.pinId, token, session.clientIdentifier)
            }
        }

    private fun evictOwnOverflowLocked(ownerAccountId: String) {
        val ownKeys =
            sessions.entries
                .filter { it.value.ownerAccountId == ownerAccountId }
                .map { it.key }
        val overflow = ownKeys.size - (MAX_PIN_SESSIONS_PER_ADMIN - 1)
        if (overflow > 0) {
            ownKeys.take(overflow).forEach { sessions.remove(it) }
        }
    }

    private suspend fun resolveClientIdentifier(): Either<MiruError, String> =
        either {
            val fromConfig = plexConfig.clientIdentifier?.trim()?.takeIf { it.isNotEmpty() }
            if (fromConfig != null) return@either fromConfig

            val fromDb =
                mediaServerRepository
                    .findAll()
                    .bind()
                    .firstOrNull { it.serverType.equals("plex", ignoreCase = true) && !it.clientIdentifier.isNullOrBlank() }
                    ?.clientIdentifier
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            fromDb ?: "miru-${idGenerator()}"
        }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val session = entry.value
            val ageExceeded = nowMs - session.createdAtMs > PIN_SESSION_TTL_MS
            val expiredAfterUse = session.status == PlexOAuthPinStatus.EXPIRED && nowMs > session.expiresAtMs + PIN_SESSION_TTL_MS
            if (ageExceeded || expiredAfterUse) {
                iterator.remove()
            }
        }
    }

    private fun DiscoveredPlexServer.toDto(): PlexDiscoveredServerDto =
        PlexDiscoveredServerDto(
            name = name,
            machineId = machineId,
            productVersion = productVersion,
            platform = platform,
            owned = owned,
            presence = presence,
            connections =
                connections.map { conn ->
                    PlexConnectionOptionDto(
                        uri = conn.uri,
                        protocol = conn.protocol,
                        local = conn.local,
                        relay = conn.relay,
                        ipv6 = conn.ipv6,
                    )
                },
        )
}
