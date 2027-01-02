package app.hononeko.miru.service

import app.hononeko.miru.adapter.RemoteCompanionCheckResult
import app.hononeko.miru.adapter.RemoteCompanionEventPushWriteRequest
import app.hononeko.miru.adapter.RemoteCompanionPluginInstallation
import app.hononeko.miru.adapter.RemoteCompanionPluginSnapshot
import app.hononeko.miru.adapter.RemoteIssueTrackerConnectionSummary
import app.hononeko.miru.adapter.RemoteIssueTrackerUpsertRequest
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerCompanionPluginCapability
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.Locale

private const val COMPANION_MAX_BASE_URL_LENGTH = 512
private const val COMPANION_MAX_ENDPOINT_LABEL_LENGTH = 120
private const val COMPANION_DEFAULT_TRACKER_NAME = "Miru"
private const val COMPANION_SHORT_ID_PREFIX = 8
private const val COMPANION_DISCONNECT_CLEANUP_TIMEOUT_MS = 3_000L
private const val COMPANION_SOURCE_LOCK_STRIPES = 64

data class ConflictingActiveIssueTracker(
    val id: String,
    val name: String,
    val pluginId: String,
    val capabilityId: String,
)

data class ServerCompanionIssueTrackerStatus(
    val connectionId: String,
    val name: String,
    val enabled: Boolean,
    val isActiveTracker: Boolean,
    val baseUrl: String,
    val endpointId: String? = null,
    val endpointMatches: Boolean = false,
    val matchByEmail: Boolean = false,
    val relayComments: Boolean = false,
    val showTrackerMessages: Boolean = false,
    val lastCheckOk: Boolean? = null,
    val lastCheckMessage: String? = null,
    val lastCheckAtMs: Long? = null,
)

data class ServerCompanionEventPushStatus(
    val configured: Boolean,
    val enabled: Boolean,
    val miruBaseUrl: String? = null,
    val endpointId: String? = null,
    val endpointMatches: Boolean = false,
    val pushCatalogEvents: Boolean = true,
    val pushSessionEvents: Boolean = true,
    val allowPrivateUrls: Boolean = true,
    val secretConfigured: Boolean = false,
    val envManaged: Boolean = false,
    val envManagedFields: List<String> = emptyList(),
)

data class ServerCompanionPluginStatus(
    val sourceType: String,
    val sourceInstanceId: String,
    val supportsCompanionPlugin: Boolean,
    val pluginId: String? = null,
    val pluginApiSupported: Boolean = true,
    val scopedReadOnlyKey: Boolean = false,
    val encryptionKeyConfigured: Boolean = false,
    val recommendedAuthMode: InboundWebhookAuthMode = InboundWebhookAuthMode.BEARER_TOKEN,
    val pluginInstalled: Boolean = false,
    val pluginEnabled: Boolean = false,
    val pluginVersion: String? = null,
    val installationId: String? = null,
    val trackerCapabilityAvailable: Boolean = false,
    val connectionCheckSupported: Boolean = false,
    val reportingEnabledOnServer: Boolean? = null,
    val paired: Boolean = false,
    val issueTrackerPaired: Boolean = false,
    val eventPushPaired: Boolean = false,
    val endpoint: InboundWebhookEndpointItem? = null,
    val issueTracker: ServerCompanionIssueTrackerStatus? = null,
    val eventPush: ServerCompanionEventPushStatus? = null,
    val conflictingActiveTracker: ConflictingActiveIssueTracker? = null,
    val probeError: String? = null,
)

data class PairServerCompanionPluginCommand(
    val miruBaseUrl: String,
    val configureIssueTracker: Boolean = true,
    val configureEventPush: Boolean = true,
    val pushCatalogEvents: Boolean = true,
    val pushSessionEvents: Boolean = true,
    val matchByEmail: Boolean = true,
    val relayComments: Boolean = true,
    val showTrackerMessages: Boolean = true,
    val allowPrivateUrls: Boolean = true,
    val replaceExistingTracker: Boolean = false,
    val sendTest: Boolean = true,
)

data class PairServerCompanionPluginResult(
    val status: ServerCompanionPluginStatus,
    val trackerTestResult: RemoteCompanionCheckResult? = null,
    val trackerTestError: String? = null,
    val eventPushTestResult: RemoteCompanionCheckResult? = null,
    val eventPushTestError: String? = null,
)

data class TestServerCompanionPluginResult(
    val status: ServerCompanionPluginStatus,
    val trackerTestResult: RemoteCompanionCheckResult? = null,
    val trackerTestError: String? = null,
    val eventPushTestResult: RemoteCompanionCheckResult? = null,
    val eventPushTestError: String? = null,
)

data class UnpairServerCompanionPluginResult(
    val unpaired: Boolean,
    val remoteCleanupWarning: String? = null,
)

/**
 * Coordinates one-click companion plugin detection, pairing, live verification, and unpairing
 * for media servers exposing [ServerCompanionPluginCapability] (starting with Silo's
 * `hononeko.miru` companion plugin for bidirectional `issue_tracker.v1` + `event_push`).
 */
@Suppress("TooManyFunctions")
class ServerCompanionPluginService(
    private val mediaServerRepository: MediaServerRepository,
    private val adapterResolver: ServerAdapterResolver,
    private val inboundWebhookService: InboundWebhookService,
    private val isScopedReadOnlyKeyProvider: suspend (sourceType: String, sourceInstanceId: String) -> Boolean = { _, _ ->
        false
    },
    private val reportedIssuesEnabled: Boolean = true,
) {
    private val logger = LoggerFactory.getLogger(ServerCompanionPluginService::class.java)
    private val sourceLockStripes = Array(COMPANION_SOURCE_LOCK_STRIPES) { Mutex() }

    private suspend fun <T> withSourceLock(
        sourceType: String,
        sourceInstanceId: String,
        block: suspend () -> T,
    ): T {
        val lockKey = "${sourceType.trim().lowercase(Locale.ROOT)}:${sourceInstanceId.trim()}"
        val stripe = Math.floorMod(lockKey.hashCode(), sourceLockStripes.size)
        return sourceLockStripes[stripe].withLock { block() }
    }

    suspend fun getStatus(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, ServerCompanionPluginStatus> =
        either {
            principal.requireAdmin().bind()
            val (server, companion) = resolveServerAndOptionalCapability(sourceType, sourceInstanceId).bind()
            val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
            val localEndpoint = findLocalCompanionEndpoint(principal, normalizedType, server.id).bind()
            val encConfigured = inboundWebhookService.isEncryptionKeyConfigured
            val recommendedMode = recommendedAuthMode(encConfigured)

            if (companion == null) {
                return@either ServerCompanionPluginStatus(
                    sourceType = normalizedType,
                    sourceInstanceId = server.id,
                    supportsCompanionPlugin = false,
                    encryptionKeyConfigured = encConfigured,
                    recommendedAuthMode = recommendedMode,
                    endpoint = localEndpoint,
                )
            }

            val knownScopedKey = isScopedReadOnlyKeyProvider(normalizedType, server.id)
            companion.inspectCompanionPlugin().fold(
                ifLeft = { err ->
                    buildStatusFromProbeFailure(
                        normalizedType = normalizedType,
                        serverId = server.id,
                        companion = companion,
                        localEndpoint = localEndpoint,
                        encConfigured = encConfigured,
                        recommendedMode = recommendedMode,
                        knownScopedKey = knownScopedKey,
                        error = err,
                    )
                },
                ifRight = { snapshot ->
                    buildStatusFromSnapshot(
                        normalizedType = normalizedType,
                        serverId = server.id,
                        localEndpoint = localEndpoint,
                        encConfigured = encConfigured,
                        recommendedMode = recommendedMode,
                        snapshot = snapshot,
                    )
                },
            )
        }

    suspend fun pair(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
        command: PairServerCompanionPluginCommand,
    ): Either<MiruError, PairServerCompanionPluginResult> =
        either {
            principal.requireAdmin().bind()
            ensure(!command.configureIssueTracker || reportedIssuesEnabled) {
                MiruFeature.REPORTED_ISSUES.disabledError()
            }
            withSourceLock(sourceType, sourceInstanceId) {
                either {
                    val (server, companion) = resolveServerAndRequiredCapability(sourceType, sourceInstanceId).bind()
                    val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
                    val normalizedBaseUrl = validateCompanionMiruBaseUrl(command.miruBaseUrl).bind()
                    val allowedTopics = buildDesiredTopics(command).bind()

                    val snapshot = companion.inspectCompanionPlugin().bind()
                    val installation = validateRemotePreconditions(server, snapshot, command).bind()

                    val previousLocal = findLocalCompanionEndpoint(principal, normalizedType, server.id).bind()
                    val targetAuthMode = recommendedAuthMode(inboundWebhookService.isEncryptionKeyConfigured)
                    val prepared =
                        prepareLocalEndpoint(
                            principal = principal,
                            server = server,
                            normalizedType = normalizedType,
                            companion = companion,
                            previousLocal = previousLocal,
                            targetAuthMode = targetAuthMode,
                            allowedTopics = allowedTopics,
                            normalizedBaseUrl = normalizedBaseUrl,
                        ).bind()

                    val remoteOutcome =
                        applyRemotePairing(
                            server = server,
                            companion = companion,
                            snapshot = snapshot,
                            installation = installation,
                            previousLocal = previousLocal,
                            prepared = prepared,
                            normalizedBaseUrl = normalizedBaseUrl,
                            command = command,
                        ).fold(
                            ifLeft = { err ->
                                rollbackLocalEndpoint(principal, prepared)
                                raise(err)
                            },
                            ifRight = { it },
                        )

                    if (prepared.replacedEndpointId != null) {
                        inboundWebhookService.deleteEndpoint(principal, prepared.replacedEndpointId).onLeft { err ->
                            logger.warn(
                                "Could not remove replaced companion inbound endpoint {} {} {}",
                                kv("serverId", server.id),
                                kv("endpointId", prepared.replacedEndpointId),
                                kv("error", err.message),
                            )
                        }
                    }

                    logger.info(
                        "Paired companion plugin {} {} {} {} {}",
                        kv("event", "server_companion_plugin_paired"),
                        kv("actor", principal.username),
                        kv("serverId", server.id),
                        kv("pluginId", companion.pluginId),
                        kv("endpointId", prepared.endpoint.id),
                    )

                    val testOutcome =
                        if (command.sendTest) {
                            runPairingTests(
                                companion = companion,
                                installation = installation,
                                trackerConnectionId = remoteOutcome.trackerConnectionId,
                                eventPushWrite = remoteOutcome.eventPushWrite,
                            )
                        } else {
                            CompanionTestsOutcome()
                        }

                    val refreshedStatus = getStatus(principal, normalizedType, server.id).bind()
                    PairServerCompanionPluginResult(
                        status = refreshedStatus,
                        trackerTestResult = testOutcome.trackerResult,
                        trackerTestError = testOutcome.trackerError,
                        eventPushTestResult = testOutcome.eventPushResult,
                        eventPushTestError = testOutcome.eventPushError,
                    )
                }
            }.bind()
        }

    suspend fun testPairing(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, TestServerCompanionPluginResult> =
        either {
            principal.requireAdmin().bind()
            val (server, companion) = resolveServerAndRequiredCapability(sourceType, sourceInstanceId).bind()
            val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
            val localEndpoint = findLocalCompanionEndpoint(principal, normalizedType, server.id).bind()
            val snapshot = companion.inspectCompanionPlugin().bind()
            val installation = snapshot.installation
            val rawMiruConn = selectMiruTrackerConnection(snapshot, localEndpoint?.id)
            val miruConn = if (reportedIssuesEnabled) rawMiruConn else null
            val eventPush = installation?.eventPushConfig?.takeIf { it.enabled }

            if (miruConn == null && eventPush == null) {
                if (rawMiruConn != null && !reportedIssuesEnabled) {
                    raise(
                        MiruError.Conflict(
                            "Reported issues are disabled by server configuration; issue tracker pairing cannot be tested",
                        ),
                    )
                }
                raise(
                    MiruError.NotFound(
                        resource = "Paired companion plugin configuration for ${server.name}",
                        id = server.id,
                    ),
                )
            }

            val eventPushProbe =
                if (installation != null && eventPush != null && installation.connectionCheckSupported) {
                    RemoteCompanionEventPushWriteRequest(
                        enabled = true,
                        miruBaseUrl = eventPush.miruBaseUrl,
                        endpointId = eventPush.endpointId,
                        webhookSecret = null,
                        authMode = eventPush.authMode,
                        pushCatalogEvents = eventPush.pushCatalogEvents,
                        pushSessionEvents = eventPush.pushSessionEvents,
                        allowPrivateUrls = eventPush.allowPrivateUrls,
                    )
                } else {
                    null
                }

            val outcome =
                runPairingTests(
                    companion = companion,
                    installation = installation,
                    trackerConnectionId = miruConn?.id,
                    eventPushWrite = eventPushProbe,
                )

            val refreshedStatus = getStatus(principal, normalizedType, server.id).bind()
            TestServerCompanionPluginResult(
                status = refreshedStatus,
                trackerTestResult = outcome.trackerResult,
                trackerTestError = outcome.trackerError,
                eventPushTestResult = outcome.eventPushResult,
                eventPushTestError = outcome.eventPushError,
            )
        }

    suspend fun unpair(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, UnpairServerCompanionPluginResult> =
        either {
            principal.requireAdmin().bind()
            withSourceLock(sourceType, sourceInstanceId) {
                either {
                    val (server, companion) = resolveServerAndOptionalCapability(sourceType, sourceInstanceId).bind()
                    val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
                    val localEndpoints =
                        inboundWebhookService
                            .findEndpointsBySource(principal, normalizedType, server.id)
                            .bind()
                            .filter(::isCompanionPluginEndpoint)
                    val localIds = localEndpoints.mapTo(HashSet()) { it.id }

                    val warnings = mutableListOf<String>()
                    var removedRemote = false
                    if (companion != null) {
                        removedRemote =
                            teardownRemoteCompanion(
                                server = server,
                                companion = companion,
                                localEndpointIds = localIds,
                                warnings = warnings,
                            )
                    }

                    ensure(localEndpoints.isNotEmpty() || removedRemote) {
                        MiruError.NotFound(
                            resource = "Paired companion plugin for ${server.name}",
                            id = server.id,
                        )
                    }

                    for (endpoint in localEndpoints) {
                        inboundWebhookService.deleteEndpoint(principal, endpoint.id).bind()
                    }

                    logger.info(
                        "Unpaired companion plugin {} {} {} {}",
                        kv("event", "server_companion_plugin_unpaired"),
                        kv("actor", principal.username),
                        kv("serverId", server.id),
                        kv("removedEndpoints", localEndpoints.size),
                    )
                    UnpairServerCompanionPluginResult(
                        unpaired = true,
                        remoteCleanupWarning = warnings.takeIf { it.isNotEmpty() }?.joinToString(" "),
                    )
                }
            }.bind()
        }

    /**
     * Best-effort cleanup invoked right before a media server is disconnected while its adapter
     * and credentials are still live.
     */
    suspend fun cleanupCompanionPairingForDisconnect(
        sourceType: String,
        sourceInstanceId: String,
    ) {
        withSourceLock(sourceType, sourceInstanceId) {
            val normalizedType = sourceType.trim().lowercase(Locale.ROOT)
            val normalizedId = sourceInstanceId.trim()
            val endpoints =
                inboundWebhookService
                    .findEndpointsBySourceInternal(normalizedType, normalizedId)
                    .getOrNull()
                    .orEmpty()
                    .filter(::isCompanionPluginEndpoint)
            if (endpoints.isEmpty()) return@withSourceLock

            val companion = adapterResolver.adapterForServer(normalizedId)?.companionPlugin
            if (companion != null) {
                val localIds = endpoints.mapTo(HashSet()) { it.id }
                val completed =
                    withTimeoutOrNull(COMPANION_DISCONNECT_CLEANUP_TIMEOUT_MS) {
                        val serverRecord = mediaServerRepository.findById(normalizedId).getOrNull()
                        if (serverRecord != null) {
                            val warnings = mutableListOf<String>()
                            teardownRemoteCompanion(serverRecord, companion, localIds, warnings)
                            if (warnings.isNotEmpty()) {
                                logger.warn(
                                    "Remote companion cleanup warnings on disconnect {} {}",
                                    kv("serverId", normalizedId),
                                    kv("warnings", warnings.joinToString("; ")),
                                )
                            }
                        }
                        true
                    }
                if (completed == null) {
                    logger.warn(
                        "Timed out cleaning up companion plugin on disconnect {}",
                        kv("serverId", normalizedId),
                    )
                }
            }

            for (endpoint in endpoints) {
                inboundWebhookService.deleteEndpointInternal(endpoint.id).onLeft { err ->
                    logger.warn(
                        "Could not delete companion inbound endpoint on disconnect {} {} {}",
                        kv("serverId", normalizedId),
                        kv("endpointId", endpoint.id),
                        kv("error", err.message),
                    )
                }
            }
        }
    }

    private data class PreparedLocalEndpoint(
        val endpoint: InboundWebhookEndpointItem,
        val secret: String,
        val createdNew: Boolean,
        val rollbackSnapshot: InboundWebhookEndpointRecord? = null,
        val replacedEndpointId: String? = null,
    )

    private data class AppliedRemotePairing(
        val trackerConnectionId: String? = null,
        val eventPushWrite: RemoteCompanionEventPushWriteRequest? = null,
    )

    private data class CompanionTestsOutcome(
        val trackerResult: RemoteCompanionCheckResult? = null,
        val trackerError: String? = null,
        val eventPushResult: RemoteCompanionCheckResult? = null,
        val eventPushError: String? = null,
    )

    @Suppress("LongParameterList")
    private fun buildStatusFromProbeFailure(
        normalizedType: String,
        serverId: String,
        companion: ServerCompanionPluginCapability,
        localEndpoint: InboundWebhookEndpointItem?,
        encConfigured: Boolean,
        recommendedMode: InboundWebhookAuthMode,
        knownScopedKey: Boolean,
        error: MiruError,
    ): ServerCompanionPluginStatus {
        val isScoped =
            (error is MiruError.UpstreamAuthError && error.reason == UpstreamAuthReason.INSUFFICIENT_SCOPE) ||
                knownScopedKey
        val isUnsupported =
            error is MiruError.UpstreamUnavailable && error.reason == UpstreamFailureReason.UNSUPPORTED_CAPABILITY
        return ServerCompanionPluginStatus(
            sourceType = normalizedType,
            sourceInstanceId = serverId,
            supportsCompanionPlugin = true,
            pluginId = companion.pluginId,
            pluginApiSupported = !isUnsupported,
            scopedReadOnlyKey = isScoped,
            encryptionKeyConfigured = encConfigured,
            recommendedAuthMode = recommendedMode,
            endpoint = localEndpoint,
            probeError = if (isScoped || isUnsupported) null else error.message,
        )
    }

    @Suppress("LongParameterList")
    private fun buildStatusFromSnapshot(
        normalizedType: String,
        serverId: String,
        localEndpoint: InboundWebhookEndpointItem?,
        encConfigured: Boolean,
        recommendedMode: InboundWebhookAuthMode,
        snapshot: RemoteCompanionPluginSnapshot,
    ): ServerCompanionPluginStatus {
        val installation = snapshot.installation
        val miruConn = selectMiruTrackerConnection(snapshot, localEndpoint?.id)
        val activeTrackerId = snapshot.issueSettings?.activeTrackerConnectionId
        val miruIsActive = miruConn != null && activeTrackerId == miruConn.id
        val conflicting =
            if (activeTrackerId != null && activeTrackerId != miruConn?.id) {
                snapshot.trackerConnections
                    .firstOrNull { it.id == activeTrackerId }
                    ?.let { conn ->
                        ConflictingActiveIssueTracker(
                            id = conn.id,
                            name = conn.name,
                            pluginId = conn.pluginId,
                            capabilityId = conn.capabilityId,
                        )
                    }
            } else {
                null
            }

        val trackerStatus =
            miruConn?.let { conn ->
                ServerCompanionIssueTrackerStatus(
                    connectionId = conn.id,
                    name = conn.name,
                    enabled = conn.enabled,
                    isActiveTracker = miruIsActive,
                    baseUrl = conn.baseUrl,
                    endpointId = conn.endpointId,
                    endpointMatches =
                        localEndpoint != null &&
                            conn.endpointId.equals(localEndpoint.id, ignoreCase = true),
                    matchByEmail = conn.matchByEmail,
                    relayComments = conn.relayComments,
                    showTrackerMessages = conn.showTrackerMessages,
                    lastCheckOk = conn.lastCheckOk,
                    lastCheckMessage = conn.lastCheckMessage,
                    lastCheckAtMs = conn.lastCheckAtMs,
                )
            }

        val eventPushStatus =
            installation?.let { inst ->
                val cfg = inst.eventPushConfig
                ServerCompanionEventPushStatus(
                    configured = cfg != null && (cfg.enabled || !cfg.endpointId.isNullOrBlank()),
                    enabled = cfg?.enabled == true,
                    miruBaseUrl = cfg?.miruBaseUrl,
                    endpointId = cfg?.endpointId,
                    endpointMatches =
                        localEndpoint != null &&
                            cfg?.endpointId.equals(localEndpoint.id, ignoreCase = true),
                    pushCatalogEvents = cfg?.pushCatalogEvents ?: true,
                    pushSessionEvents = cfg?.pushSessionEvents ?: true,
                    allowPrivateUrls = cfg?.allowPrivateUrls ?: true,
                    secretConfigured = cfg?.secretConfigured == true,
                    envManaged = inst.envManagedEventPushFields.isNotEmpty(),
                    envManagedFields = inst.envManagedEventPushFields,
                )
            }

        val issueTrackerPaired =
            trackerStatus != null &&
                trackerStatus.enabled &&
                trackerStatus.isActiveTracker &&
                (localEndpoint == null || trackerStatus.endpointMatches)
        val eventPushPaired =
            eventPushStatus != null &&
                eventPushStatus.enabled &&
                (localEndpoint == null || eventPushStatus.endpointMatches)

        return ServerCompanionPluginStatus(
            sourceType = normalizedType,
            sourceInstanceId = serverId,
            supportsCompanionPlugin = true,
            pluginId = snapshot.pluginId,
            pluginApiSupported = true,
            scopedReadOnlyKey = false,
            encryptionKeyConfigured = encConfigured,
            recommendedAuthMode = recommendedMode,
            pluginInstalled = installation != null,
            pluginEnabled = installation?.enabled == true,
            pluginVersion = installation?.version?.takeIf(String::isNotEmpty),
            installationId = installation?.installationId,
            trackerCapabilityAvailable = reportedIssuesEnabled && snapshot.trackerCapabilityAvailable,
            connectionCheckSupported = installation?.connectionCheckSupported == true,
            reportingEnabledOnServer = snapshot.issueSettings?.reportingEnabled,
            paired = localEndpoint != null && (issueTrackerPaired || eventPushPaired),
            issueTrackerPaired = issueTrackerPaired,
            eventPushPaired = eventPushPaired,
            endpoint = localEndpoint,
            issueTracker = trackerStatus,
            eventPush = eventPushStatus,
            conflictingActiveTracker = conflicting,
        )
    }

    private fun validateRemotePreconditions(
        server: MediaServerRecord,
        snapshot: RemoteCompanionPluginSnapshot,
        command: PairServerCompanionPluginCommand,
    ): Either<MiruError, RemoteCompanionPluginInstallation> =
        either {
            val installation =
                snapshot.installation
                    ?: raise(
                        MiruError.Conflict(
                            "The Miru Companion plugin (${snapshot.pluginId}) is not installed on ${server.name}. " +
                                "Install it from your Silo Plugins settings first.",
                        ),
                    )
            ensure(installation.enabled) {
                MiruError.Conflict(
                    "The Miru Companion plugin (${snapshot.pluginId}) is installed on ${server.name} but disabled. " +
                        "Enable it in Silo before pairing.",
                )
            }
            if (command.configureIssueTracker) {
                ensure(snapshot.trackerCapabilityAvailable) {
                    MiruError.Conflict(
                        "${server.name} does not expose the Miru issue tracker capability. " +
                            "Ensure ${snapshot.pluginId} is enabled and up to date.",
                    )
                }
                val activeId = snapshot.issueSettings?.activeTrackerConnectionId
                val miruConn = selectMiruTrackerConnection(snapshot, preferredEndpointId = null)
                if (activeId != null && activeId != miruConn?.id && !command.replaceExistingTracker) {
                    val other = snapshot.trackerConnections.firstOrNull { it.id == activeId }
                    val otherLabel = other?.let { "'${it.name}' (${it.pluginId})" } ?: "another issue tracker"
                    raise(
                        MiruError.Conflict(
                            "${server.name} currently routes reported issues to $otherLabel. " +
                                "Confirm replacing the active tracker, or disable issue tracker pairing to configure event push only.",
                        ),
                    )
                }
            }
            if (command.configureEventPush && installation.envManagedEventPushFields.isNotEmpty()) {
                val fields = installation.envManagedEventPushFields.joinToString(", ")
                raise(
                    MiruError.Conflict(
                        "Event push settings ($fields) on ${server.name} are managed by environment configuration. " +
                            "Update them in Silo's environment or uncheck Event Push to pair issue tracking only.",
                    ),
                )
            }
            installation
        }

    @Suppress("LongParameterList")
    private suspend fun prepareLocalEndpoint(
        principal: MiruPrincipal,
        server: MediaServerRecord,
        normalizedType: String,
        companion: ServerCompanionPluginCapability,
        previousLocal: InboundWebhookEndpointItem?,
        targetAuthMode: InboundWebhookAuthMode,
        allowedTopics: List<InboundWebhookTopic>,
        normalizedBaseUrl: String,
    ): Either<MiruError, PreparedLocalEndpoint> =
        either {
            val externalTag = "$COMPANION_PLUGIN_EXTERNAL_ID_PREFIX${companion.pluginId}"
            if (previousLocal != null && previousLocal.authMode == targetAuthMode) {
                val updated =
                    inboundWebhookService
                        .reconfigureEndpointWithFreshSecret(
                            principal = principal,
                            endpointId = previousLocal.id,
                            allowedTopics = allowedTopics,
                            externalWebhookId = externalTag,
                            receiverBaseUrl = normalizedBaseUrl,
                        ).bind()
                PreparedLocalEndpoint(
                    endpoint = updated.rotated.endpoint,
                    secret = updated.rotated.secret,
                    createdNew = false,
                    rollbackSnapshot = updated.previousRecord,
                )
            } else {
                val created =
                    inboundWebhookService
                        .createEndpoint(
                            principal = principal,
                            command =
                                CreateInboundWebhookCommand(
                                    name = "${server.name} (Companion Plugin)".take(COMPANION_MAX_ENDPOINT_LABEL_LENGTH),
                                    classifierKey = companion.classifierKey,
                                    sourceType = normalizedType,
                                    sourceInstanceId = server.id,
                                    allowedTopics = allowedTopics,
                                    authMode = targetAuthMode,
                                    hmacScheme = InboundWebhookHmacScheme.MIRU_V1,
                                    externalWebhookId = externalTag,
                                    receiverBaseUrl = normalizedBaseUrl,
                                    enabled = true,
                                ),
                        ).bind()
                PreparedLocalEndpoint(
                    endpoint = created.endpoint,
                    secret = created.secret,
                    createdNew = true,
                    replacedEndpointId = previousLocal?.id,
                )
            }
        }

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun applyRemotePairing(
        server: MediaServerRecord,
        companion: ServerCompanionPluginCapability,
        snapshot: RemoteCompanionPluginSnapshot,
        installation: RemoteCompanionPluginInstallation,
        previousLocal: InboundWebhookEndpointItem?,
        prepared: PreparedLocalEndpoint,
        normalizedBaseUrl: String,
        command: PairServerCompanionPluginCommand,
    ): Either<MiruError, AppliedRemotePairing> =
        either {
            val existingMiruConn = selectMiruTrackerConnection(snapshot, previousLocal?.id ?: prepared.endpoint.id)
            var createdTracker: RemoteIssueTrackerConnectionSummary? = null
            var trackerConnId: String? = null

            if (command.configureIssueTracker) {
                val trackerReq =
                    RemoteIssueTrackerUpsertRequest(
                        name =
                            existingMiruConn?.name
                                ?: pickTrackerName(snapshot.trackerConnections.map { it.name }, prepared.endpoint.id),
                        baseUrl = normalizedBaseUrl,
                        apiKey = prepared.secret,
                        endpointId = prepared.endpoint.id,
                        authMode = prepared.endpoint.authMode,
                        allowPrivateUrls = command.allowPrivateUrls,
                        matchByEmail = command.matchByEmail,
                        relayComments = command.relayComments,
                        showTrackerMessages = command.showTrackerMessages,
                    )
                val savedTracker =
                    if (existingMiruConn != null) {
                        companion.updateIssueTrackerConnection(existingMiruConn.id, existingMiruConn.etag, trackerReq).bind()
                    } else {
                        companion.createIssueTrackerConnection(trackerReq).bind().also { createdTracker = it }
                    }
                trackerConnId = savedTracker.id

                val settings = snapshot.issueSettings
                if (settings != null && settings.activeTrackerConnectionId != savedTracker.id) {
                    companion.setActiveIssueTracker(settings.etag, savedTracker.id).onLeft { err ->
                        createdTracker?.let { created ->
                            companion.deleteIssueTrackerConnection(created.id, created.etag).onLeft { cleanupErr ->
                                logger.warn(
                                    "Failed rolling back newly created Silo issue tracker {} {} {}",
                                    kv("serverId", server.id),
                                    kv("connectionId", created.id),
                                    kv("error", cleanupErr.message),
                                )
                            }
                        }
                        raise(err)
                    }
                }
            } else if (existingMiruConn != null &&
                previousLocal != null &&
                existingMiruConn.endpointId.equals(previousLocal.id, ignoreCase = true)
            ) {
                val settings = snapshot.issueSettings
                if (settings != null && settings.activeTrackerConnectionId == existingMiruConn.id) {
                    companion.setActiveIssueTracker(settings.etag, null).map {}.bind()
                }
                companion.deleteIssueTrackerConnection(existingMiruConn.id, existingMiruConn.etag).bind()
            }

            var eventPushWrite: RemoteCompanionEventPushWriteRequest? = null
            if (command.configureEventPush) {
                val writeReq =
                    RemoteCompanionEventPushWriteRequest(
                        enabled = true,
                        miruBaseUrl = normalizedBaseUrl,
                        endpointId = prepared.endpoint.id,
                        webhookSecret = prepared.secret,
                        authMode = prepared.endpoint.authMode,
                        pushCatalogEvents = command.pushCatalogEvents,
                        pushSessionEvents = command.pushSessionEvents,
                        allowPrivateUrls = command.allowPrivateUrls,
                    )
                companion.updateEventPushConfig(installation.installationId, writeReq).onLeft { err ->
                    createdTracker?.let { created ->
                        companion.deleteIssueTrackerConnection(created.id, created.etag).onLeft { cleanupErr ->
                            logger.warn(
                                "Failed rolling back newly created Silo issue tracker after event_push failure {} {} {}",
                                kv("serverId", server.id),
                                kv("connectionId", created.id),
                                kv("error", cleanupErr.message),
                            )
                        }
                    }
                    raise(err)
                }
                eventPushWrite = writeReq
            } else if (shouldDisableManagedEventPush(installation, previousLocal)) {
                companion
                    .updateEventPushConfig(
                        installation.installationId,
                        RemoteCompanionEventPushWriteRequest(enabled = false, clearSecret = true),
                    ).bind()
            }

            AppliedRemotePairing(
                trackerConnectionId = trackerConnId,
                eventPushWrite = eventPushWrite,
            )
        }

    private suspend fun rollbackLocalEndpoint(
        principal: MiruPrincipal,
        prepared: PreparedLocalEndpoint,
    ) {
        if (prepared.createdNew) {
            inboundWebhookService.deleteEndpoint(principal, prepared.endpoint.id).onLeft { err ->
                logger.warn(
                    "Failed rolling back newly created companion endpoint {} {}",
                    kv("endpointId", prepared.endpoint.id),
                    kv("error", err.message),
                )
            }
        } else if (prepared.rollbackSnapshot != null) {
            inboundWebhookService.restoreEndpointSnapshot(prepared.rollbackSnapshot).onLeft { err ->
                logger.warn(
                    "Failed restoring companion endpoint snapshot {} {}",
                    kv("endpointId", prepared.endpoint.id),
                    kv("error", err.message),
                )
            }
        }
    }

    private suspend fun runPairingTests(
        companion: ServerCompanionPluginCapability,
        installation: RemoteCompanionPluginInstallation?,
        trackerConnectionId: String?,
        eventPushWrite: RemoteCompanionEventPushWriteRequest?,
    ): CompanionTestsOutcome {
        var trackerRes: RemoteCompanionCheckResult? = null
        var trackerErr: String? = null
        if (trackerConnectionId != null) {
            companion.testIssueTrackerConnection(trackerConnectionId).fold(
                ifLeft = { err -> trackerErr = err.message },
                ifRight = { res -> trackerRes = res },
            )
        }

        var eventPushRes: RemoteCompanionCheckResult? = null
        var eventPushErr: String? = null
        if (installation != null && eventPushWrite != null && installation.connectionCheckSupported) {
            companion.testEventPushConfig(installation.installationId, eventPushWrite).fold(
                ifLeft = { err -> eventPushErr = err.message },
                ifRight = { res -> eventPushRes = res },
            )
        }

        return CompanionTestsOutcome(
            trackerResult = trackerRes,
            trackerError = trackerErr,
            eventPushResult = eventPushRes,
            eventPushError = eventPushErr,
        )
    }

    private suspend fun teardownRemoteCompanion(
        server: MediaServerRecord,
        companion: ServerCompanionPluginCapability,
        localEndpointIds: Set<String>,
        warnings: MutableList<String>,
    ): Boolean {
        val snapshot =
            companion.inspectCompanionPlugin().fold(
                ifLeft = { err ->
                    warnings += "Could not inspect ${server.name} to clean up companion plugin settings: ${err.message}"
                    return false
                },
                ifRight = { it },
            )
        var removedAnything = false

        val miruConns =
            snapshot.trackerConnections.filter { conn ->
                conn.pluginId == companion.pluginId &&
                    conn.capabilityId == companion.capabilityId &&
                    (localEndpointIds.isEmpty() || conn.endpointId in localEndpointIds)
            }
        val issueSettings = snapshot.issueSettings
        for (conn in miruConns) {
            if (issueSettings != null && issueSettings.activeTrackerConnectionId == conn.id) {
                companion.setActiveIssueTracker(issueSettings.etag, null).onLeft { err ->
                    warnings += "Could not clear active issue tracker in ${server.name}: ${err.message}"
                }
            }
            companion.deleteIssueTrackerConnection(conn.id, conn.etag).fold(
                ifLeft = { err ->
                    warnings += "Could not delete issue tracker '${conn.name}' in ${server.name}: ${err.message}"
                },
                ifRight = { removedAnything = true },
            )
        }

        val installation = snapshot.installation
        val eventPush = installation?.eventPushConfig
        val eventPushMatches =
            eventPush != null &&
                eventPush.enabled &&
                (localEndpointIds.isEmpty() || eventPush.endpointId in localEndpointIds)
        if (installation != null && eventPushMatches) {
            if (installation.envManagedEventPushFields.isNotEmpty()) {
                warnings +=
                    "Event push settings in ${server.name} are environment-managed; update them in Silo's environment."
            } else {
                companion
                    .updateEventPushConfig(
                        installation.installationId,
                        RemoteCompanionEventPushWriteRequest(enabled = false, clearSecret = true),
                    ).fold(
                        ifLeft = { err ->
                            warnings += "Could not disable event push in ${server.name}: ${err.message}"
                        },
                        ifRight = { removedAnything = true },
                    )
            }
        }
        return removedAnything
    }

    private fun selectMiruTrackerConnection(
        snapshot: RemoteCompanionPluginSnapshot,
        preferredEndpointId: String?,
    ): RemoteIssueTrackerConnectionSummary? {
        val matchingPlugin =
            snapshot.trackerConnections.filter {
                it.pluginId == snapshot.pluginId && it.capabilityId == snapshot.capabilityId
            }
        if (matchingPlugin.isEmpty()) return null
        if (preferredEndpointId != null) {
            matchingPlugin
                .firstOrNull { it.endpointId.equals(preferredEndpointId, ignoreCase = true) }
                ?.let { return it }
        }
        val activeId = snapshot.issueSettings?.activeTrackerConnectionId
        if (activeId != null) {
            matchingPlugin.firstOrNull { it.id == activeId }?.let { return it }
        }
        return matchingPlugin.first()
    }

    private fun shouldDisableManagedEventPush(
        installation: RemoteCompanionPluginInstallation,
        previousLocal: InboundWebhookEndpointItem?,
    ): Boolean {
        val localId = previousLocal?.id ?: return false
        val currentCfg = installation.eventPushConfig ?: return false
        return installation.envManagedEventPushFields.isEmpty() &&
            currentCfg.enabled &&
            currentCfg.endpointId.equals(localId, ignoreCase = true)
    }

    private fun buildDesiredTopics(
        command: PairServerCompanionPluginCommand,
    ): Either<MiruError.ValidationError, List<InboundWebhookTopic>> =
        either {
            val topics =
                buildList {
                    if (command.configureIssueTracker && reportedIssuesEnabled) {
                        add(InboundWebhookTopic.REPORTED_ISSUES)
                    }
                    if (command.configureEventPush) {
                        if (command.pushCatalogEvents) {
                            add(InboundWebhookTopic.LIBRARY_CATALOG)
                        }
                        if (command.pushSessionEvents) {
                            add(InboundWebhookTopic.LIVE_SESSIONS)
                        }
                    }
                }
            ensure(topics.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Select at least one companion capability (issue tracker or event push) to pair.",
                )
            }
            topics
        }

    private fun recommendedAuthMode(encryptionKeyConfigured: Boolean): InboundWebhookAuthMode =
        if (encryptionKeyConfigured) InboundWebhookAuthMode.HMAC_SHA256 else InboundWebhookAuthMode.BEARER_TOKEN

    private suspend fun findLocalCompanionEndpoint(
        principal: MiruPrincipal,
        normalizedType: String,
        serverId: String,
    ): Either<MiruError, InboundWebhookEndpointItem?> =
        inboundWebhookService
            .findEndpointsBySource(principal, normalizedType, serverId)
            .map { list -> list.firstOrNull(::isCompanionPluginEndpoint) }

    private suspend fun resolveServerAndOptionalCapability(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, Pair<MediaServerRecord, ServerCompanionPluginCapability?>> =
        either {
            val normalizedType = sourceType.trim().lowercase(Locale.ROOT)
            val normalizedId = sourceInstanceId.trim()
            ensure(normalizedType.isNotEmpty() && normalizedId.isNotEmpty()) {
                MiruError.ValidationError("sourceType and sourceInstanceId are required")
            }
            val server =
                mediaServerRepository.findById(normalizedId).bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = normalizedId))
            ensure(server.serverType.equals(normalizedType, ignoreCase = true)) {
                MiruError.NotFound(resource = "Media server ($normalizedType)", id = normalizedId)
            }
            val adapter = adapterResolver.adapterForServer(server.id)
            server to adapter?.companionPlugin
        }

    private suspend fun resolveServerAndRequiredCapability(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, Pair<MediaServerRecord, ServerCompanionPluginCapability>> =
        either {
            val (server, companion) = resolveServerAndOptionalCapability(sourceType, sourceInstanceId).bind()
            ensure(companion != null) {
                MiruError.ValidationError(
                    message = "Server '${server.name}' (${server.serverType}) does not support companion plugin pairing",
                )
            }
            server to companion
        }

    private fun validateCompanionMiruBaseUrl(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim().trimEnd('/')
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Miru base URL is required",
                    fieldErrors =
                        mapOf(
                            "miruBaseUrl" to
                                "Enter the URL Silo can use to reach Miru (for example, http://miru:8080 or https://miru.example.com).",
                        ),
                )
            }
            ensure(trimmed.length <= COMPANION_MAX_BASE_URL_LENGTH) {
                MiruError.ValidationError(
                    message = "Miru base URL must be $COMPANION_MAX_BASE_URL_LENGTH characters or fewer",
                    fieldErrors = mapOf("miruBaseUrl" to "Base URL must be $COMPANION_MAX_BASE_URL_LENGTH characters or fewer."),
                )
            }
            ensure(!trimmed.contains('?') && !trimmed.contains('#')) {
                MiruError.ValidationError(
                    message = "Miru base URL must not include a query string or fragment",
                    fieldErrors = mapOf("miruBaseUrl" to "Remove any '?' query string or '#' fragment from the URL."),
                )
            }
            val parsed =
                Either.catch { URI(trimmed) }.getOrNull()
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Miru base URL is not a valid URL",
                            fieldErrors = mapOf("miruBaseUrl" to "Enter a valid http:// or https:// URL."),
                        ),
                    )
            val scheme = parsed.scheme?.lowercase(Locale.ROOT)
            ensure(scheme == "http" || scheme == "https") {
                MiruError.ValidationError(
                    message = "Miru base URL must start with http:// or https://",
                    fieldErrors = mapOf("miruBaseUrl" to "URL must start with http:// or https://."),
                )
            }
            ensure(!parsed.host.isNullOrBlank() && parsed.userInfo == null) {
                MiruError.ValidationError(
                    message = "Miru base URL must include a valid host without embedded credentials",
                    fieldErrors = mapOf("miruBaseUrl" to "Enter a valid host without embedded username or password."),
                )
            }
            trimmed
        }

    private fun pickTrackerName(
        existingNames: List<String>,
        endpointId: String,
    ): String {
        val taken = existingNames.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        if (COMPANION_DEFAULT_TRACKER_NAME.lowercase(Locale.ROOT) !in taken) {
            return COMPANION_DEFAULT_TRACKER_NAME
        }
        return "$COMPANION_DEFAULT_TRACKER_NAME (${endpointId.take(COMPANION_SHORT_ID_PREFIX)})"
    }
}
