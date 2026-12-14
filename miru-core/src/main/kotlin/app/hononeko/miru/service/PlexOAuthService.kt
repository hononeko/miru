package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.DiscoveredPlexServer
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.PlexOAuthClientPort
import app.hononeko.miru.adapter.PlexPinPollResult
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerSlug
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MAX_PIN_SESSIONS = 64
private const val MAX_PIN_SESSIONS_PER_ADMIN = 4
private const val PIN_SESSION_TTL_MS = 15 * 60 * 1000L
private const val PLEX_OAUTH_START_SCOPE = "plex-oauth-start"
private const val DEFAULT_OWNER_ACCOUNT_ID = "default"

enum class PlexOAuthPinState {
    PENDING,
    AUTHORIZED,
    EXPIRED,
}

data class PlexOAuthStartResult(
    val pinId: Long,
    val authUrl: String,
    val expiresAtMs: Long,
)

data class PlexOAuthPollResult(
    val pinId: Long,
    val status: PlexOAuthPinState,
    val expiresAtMs: Long,
)

data class PlexConnectionOption(
    val uri: String,
    val protocol: String,
    val local: Boolean,
    val relay: Boolean,
    val ipv6: Boolean,
)

data class PlexDiscoveredServerItem(
    val name: String,
    val machineId: String,
    val productVersion: String? = null,
    val platform: String? = null,
    val owned: Boolean,
    val presence: Boolean,
    val connections: List<PlexConnectionOption>,
)

data class PlexDiscoveredServersResult(
    val pinId: Long,
    val servers: List<PlexDiscoveredServerItem>,
)

data class PlexDiscoveredLibrariesResult(
    val pinId: Long,
    val machineId: String,
    val serverName: String,
    val baseUrl: String,
    val supportsLibraries: Boolean,
    val librariesFetchUnavailable: Boolean,
    val libraries: List<DiscoveredServerLibrary>,
    val existingExcludedSectionKeys: List<String> = emptyList(),
)

data class PlexSelectServerResult(
    val serverId: String,
    val slug: String,
    val saved: Boolean,
    val hotReloaded: Boolean,
    val serverName: String,
    val machineId: String,
    val baseUrl: String,
    val credentialSource: CredentialSource,
    val excludedLibraryCount: Int = 0,
)

/**
 * Coordinates Plex PIN OAuth, server discovery, encrypted credential storage, and live runtime hot-reload.
 *
 * Raw Plex OAuth tokens and per-server access tokens remain strictly in server memory or AES-256-GCM
 * encrypted database storage and are never returned in HTTP DTOs or logs.
 */
@Suppress("LongParameterList")
class PlexOAuthService(
    private val oauthClient: PlexOAuthClientPort,
    private val onboarding: MediaServerOnboardingService,
    private val defaultClientIdentifier: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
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
        var status: PlexOAuthPinState,
        var authToken: String? = null,
        var servers: List<DiscoveredPlexServer> = emptyList(),
    ) {
        override fun toString(): String =
            "PinSession(pinId=$pinId, ownerAccountId=$ownerAccountId, status=$status, clientIdentifier=$clientIdentifier, " +
                "authToken=${if (authToken != null) "***" else "null"}, servers=${servers.size})"
    }

    private val sessionsMutex = Mutex()
    private val sessions = linkedMapOf<Long, PinSession>()

    suspend fun startOAuth(ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID): Either<MiruError, PlexOAuthStartResult> =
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
                        status = PlexOAuthPinState.PENDING,
                    )
            }

            PlexOAuthStartResult(
                pinId = pinStart.pinId,
                authUrl = pinStart.authUrl,
                expiresAtMs = effectiveExpiresAtMs,
            )
        }

    suspend fun pollOAuth(
        pinId: Long,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, PlexOAuthPollResult> =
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
            if (currentStatus == PlexOAuthPinState.AUTHORIZED) {
                return@either PlexOAuthPollResult(
                    pinId = pinId,
                    status = PlexOAuthPinState.AUTHORIZED,
                    expiresAtMs = currentExpiry,
                )
            }
            if (currentStatus == PlexOAuthPinState.EXPIRED || currentExpiry <= clock()) {
                sessionsMutex.withLock {
                    sessions[pinId]?.takeIf { it.ownerAccountId == ownerAccountId }?.status = PlexOAuthPinState.EXPIRED
                }
                return@either PlexOAuthPollResult(
                    pinId = pinId,
                    status = PlexOAuthPinState.EXPIRED,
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
                            session.status = PlexOAuthPinState.AUTHORIZED
                            session.authToken = pollResult.authToken
                        }

                        is PlexPinPollResult.Pending -> {
                            session.status = PlexOAuthPinState.PENDING
                            session.expiresAtMs = pollResult.expiresAtMs
                        }

                        PlexPinPollResult.Expired -> {
                            session.status = PlexOAuthPinState.EXPIRED
                        }
                    }
                    PlexOAuthPollResult(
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
    ): Either<MiruError, PlexDiscoveredServersResult> =
        either {
            val (resolvedPinId, authToken, clientIdentifier) = resolveAuthorizedSession(pinId, ownerAccountId).bind()
            val discovered = oauthClient.fetchResources(authToken = authToken, clientIdentifier = clientIdentifier).bind()

            sessionsMutex.withLock {
                sessions[resolvedPinId]?.takeIf { it.ownerAccountId == ownerAccountId }?.servers = discovered
            }

            PlexDiscoveredServersResult(
                pinId = resolvedPinId,
                servers = discovered.map { it.toDto() },
            )
        }

    private data class ResolvedPlexSelection(
        val resolvedPinId: Long,
        val selectedServer: DiscoveredPlexServer,
        val validatedUri: String,
        val normalizedExternalUrl: String?,
        val explicitSlug: String?,
        val plaintextToken: String,
        val clientIdentifier: String,
        val excludedSectionKeys: Set<String>?,
    ) {
        override fun toString(): String =
            "ResolvedPlexSelection(resolvedPinId=$resolvedPinId, machineId=${selectedServer.machineId}, " +
                "validatedUri=$validatedUri, explicitSlug=$explicitSlug, plaintextToken=***)"
    }

    @Suppress("LongParameterList")
    suspend fun probeServerLibraries(
        pinId: Long?,
        machineId: String,
        connectionUri: String,
        externalUrl: String? = null,
        slug: String? = null,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, PlexDiscoveredLibrariesResult> =
        either {
            val resolved =
                resolveSelectionTarget(
                    pinId = pinId,
                    machineId = machineId,
                    connectionUri = connectionUri,
                    externalUrl = externalUrl,
                    slug = slug,
                    excludedSectionKeys = null,
                    ownerAccountId = ownerAccountId,
                ).bind()

            val probed =
                onboarding
                    .probeLibrariesForServer(
                        serverType = "plex",
                        machineId = resolved.selectedServer.machineId,
                        serverName = resolved.selectedServer.name,
                        baseUrl = resolved.validatedUri,
                        token = resolved.plaintextToken,
                        clientIdentifier = resolved.clientIdentifier,
                        explicitSlug = resolved.explicitSlug,
                    ).bind()

            PlexDiscoveredLibrariesResult(
                pinId = resolved.resolvedPinId,
                machineId = resolved.selectedServer.machineId,
                serverName = resolved.selectedServer.name,
                baseUrl = resolved.validatedUri,
                supportsLibraries = probed.supportsLibraries,
                librariesFetchUnavailable = probed.librariesFetchUnavailable,
                libraries = probed.libraries,
                existingExcludedSectionKeys = probed.existingExcludedSectionKeys,
            )
        }

    @Suppress("LongParameterList")
    suspend fun selectServer(
        pinId: Long?,
        machineId: String,
        connectionUri: String,
        externalUrl: String? = null,
        slug: String? = null,
        excludedSectionKeys: List<String>? = null,
        ownerAccountId: String = DEFAULT_OWNER_ACCOUNT_ID,
    ): Either<MiruError, PlexSelectServerResult> =
        either {
            val resolved =
                resolveSelectionTarget(
                    pinId = pinId,
                    machineId = machineId,
                    connectionUri = connectionUri,
                    externalUrl = externalUrl,
                    slug = slug,
                    excludedSectionKeys = excludedSectionKeys,
                    ownerAccountId = ownerAccountId,
                ).bind()

            persistAndActivateSelection(resolved).bind()
        }

    @Suppress("LongParameterList")
    private suspend fun resolveSelectionTarget(
        pinId: Long?,
        machineId: String,
        connectionUri: String,
        externalUrl: String?,
        slug: String?,
        excludedSectionKeys: List<String>?,
        ownerAccountId: String,
    ): Either<MiruError, ResolvedPlexSelection> =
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
            val normalizedSlug =
                slug?.let { rawSlug ->
                    MediaServerSlug.validate(rawSlug).fold(
                        ifLeft = { err ->
                            validationErrors.putAll(err.fieldErrors)
                            null
                        },
                        ifRight = { it },
                    )
                }
            val normalizedExcluded =
                excludedSectionKeys?.let { keys ->
                    validateExcludedSectionKeys(keys).fold(
                        ifLeft = { err ->
                            validationErrors.putAll(err.fieldErrors)
                            null
                        },
                        ifRight = { it },
                    )
                }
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
            onboarding.validateEncryptionKey().map {}.bind()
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

            ResolvedPlexSelection(
                resolvedPinId = resolvedPinId,
                selectedServer = selectedServer,
                validatedUri = validatedUri,
                normalizedExternalUrl = normalizedExternalUrl,
                explicitSlug = normalizedSlug,
                plaintextToken = tokenToStore,
                clientIdentifier = clientIdentifier,
                excludedSectionKeys = normalizedExcluded,
            )
        }

    private suspend fun persistAndActivateSelection(
        resolved: ResolvedPlexSelection,
    ): Either<MiruError, PlexSelectServerResult> =
        either {
            val activated =
                onboarding
                    .persistAndActivate(
                        PersistServerCommand(
                            serverType = "plex",
                            machineId = resolved.selectedServer.machineId,
                            serverName = resolved.selectedServer.name,
                            baseUrl = resolved.validatedUri,
                            externalUrl = resolved.normalizedExternalUrl,
                            explicitSlug = resolved.explicitSlug,
                            plaintextToken = resolved.plaintextToken,
                            clientIdentifier = resolved.clientIdentifier,
                            excludedSectionKeys = resolved.excludedSectionKeys,
                        ),
                    ).bind()

            sessionsMutex.withLock {
                sessions.remove(resolved.resolvedPinId)
            }

            PlexSelectServerResult(
                serverId = activated.record.id,
                slug = activated.record.slug,
                saved = true,
                hotReloaded = activated.hotReloaded,
                serverName = activated.record.name,
                machineId = activated.record.machineId,
                baseUrl = activated.record.baseUrl,
                credentialSource = activated.credentialSource,
                excludedLibraryCount = activated.excludedLibraryCount,
            )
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

                ensure(session.status != PlexOAuthPinState.EXPIRED && session.expiresAtMs > nowMs) {
                    session.status = PlexOAuthPinState.EXPIRED
                    MiruError.Conflict("Plex OAuth PIN session has expired; start a new sign-in flow")
                }

                val token = session.authToken?.takeIf { it.isNotBlank() }
                ensure(session.status == PlexOAuthPinState.AUTHORIZED && token != null) {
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
        onboarding.resolveClientIdentifier("plex", defaultClientIdentifier)

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = sessions.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val session = entry.value
            val ageExceeded = nowMs - session.createdAtMs > PIN_SESSION_TTL_MS
            val expiredAfterUse = session.status == PlexOAuthPinState.EXPIRED && nowMs > session.expiresAtMs + PIN_SESSION_TTL_MS
            if (ageExceeded || expiredAfterUse) {
                iterator.remove()
            }
        }
    }

    private fun DiscoveredPlexServer.toDto(): PlexDiscoveredServerItem =
        PlexDiscoveredServerItem(
            name = name,
            machineId = machineId,
            productVersion = productVersion,
            platform = platform,
            owned = owned,
            presence = presence,
            connections =
                connections.map { conn ->
                    PlexConnectionOption(
                        uri = conn.uri,
                        protocol = conn.protocol,
                        local = conn.local,
                        relay = conn.relay,
                        ipv6 = conn.ipv6,
                    )
                },
        )
}
