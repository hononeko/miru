package app.hononeko.miru.http

import app.hononeko.miru.adapter.RemoteCompanionCheckResult
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.service.ConflictingActiveIssueTracker
import app.hononeko.miru.service.PairServerCompanionPluginCommand
import app.hononeko.miru.service.PairServerCompanionPluginResult
import app.hononeko.miru.service.ServerCompanionEventPushStatus
import app.hononeko.miru.service.ServerCompanionIssueTrackerStatus
import app.hononeko.miru.service.ServerCompanionPluginService
import app.hononeko.miru.service.ServerCompanionPluginStatus
import app.hononeko.miru.service.TestServerCompanionPluginResult
import app.hononeko.miru.service.UnpairServerCompanionPluginResult
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

@Serializable
data class RemoteCompanionCheckResultDto(
    val ok: Boolean,
    val message: String? = null,
)

@Serializable
data class ConflictingActiveIssueTrackerDto(
    val id: String,
    val name: String,
    val pluginId: String,
    val capabilityId: String,
)

@Serializable
data class ServerCompanionIssueTrackerStatusDto(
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

@Serializable
data class ServerCompanionEventPushStatusDto(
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

@Serializable
data class ServerCompanionPluginStatusResponse(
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
    val endpoint: InboundWebhookEndpointDto? = null,
    val issueTracker: ServerCompanionIssueTrackerStatusDto? = null,
    val eventPush: ServerCompanionEventPushStatusDto? = null,
    val conflictingActiveTracker: ConflictingActiveIssueTrackerDto? = null,
    val probeError: String? = null,
)

@Serializable
data class PairServerCompanionPluginRequest(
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

@Serializable
data class PairServerCompanionPluginResponse(
    val status: ServerCompanionPluginStatusResponse,
    val trackerTestResult: RemoteCompanionCheckResultDto? = null,
    val trackerTestError: String? = null,
    val eventPushTestResult: RemoteCompanionCheckResultDto? = null,
    val eventPushTestError: String? = null,
)

@Serializable
data class TestServerCompanionPluginResponse(
    val status: ServerCompanionPluginStatusResponse,
    val trackerTestResult: RemoteCompanionCheckResultDto? = null,
    val trackerTestError: String? = null,
    val eventPushTestResult: RemoteCompanionCheckResultDto? = null,
    val eventPushTestError: String? = null,
)

@Serializable
data class UnpairServerCompanionPluginResponse(
    val unpaired: Boolean,
    val remoteCleanupWarning: String? = null,
)

fun RemoteCompanionCheckResult.toDto(): RemoteCompanionCheckResultDto =
    RemoteCompanionCheckResultDto(ok = ok, message = message)

fun ConflictingActiveIssueTracker.toDto(): ConflictingActiveIssueTrackerDto =
    ConflictingActiveIssueTrackerDto(
        id = id,
        name = name,
        pluginId = pluginId,
        capabilityId = capabilityId,
    )

fun ServerCompanionIssueTrackerStatus.toDto(): ServerCompanionIssueTrackerStatusDto =
    ServerCompanionIssueTrackerStatusDto(
        connectionId = connectionId,
        name = name,
        enabled = enabled,
        isActiveTracker = isActiveTracker,
        baseUrl = baseUrl,
        endpointId = endpointId,
        endpointMatches = endpointMatches,
        matchByEmail = matchByEmail,
        relayComments = relayComments,
        showTrackerMessages = showTrackerMessages,
        lastCheckOk = lastCheckOk,
        lastCheckMessage = lastCheckMessage,
        lastCheckAtMs = lastCheckAtMs,
    )

fun ServerCompanionEventPushStatus.toDto(): ServerCompanionEventPushStatusDto =
    ServerCompanionEventPushStatusDto(
        configured = configured,
        enabled = enabled,
        miruBaseUrl = miruBaseUrl,
        endpointId = endpointId,
        endpointMatches = endpointMatches,
        pushCatalogEvents = pushCatalogEvents,
        pushSessionEvents = pushSessionEvents,
        allowPrivateUrls = allowPrivateUrls,
        secretConfigured = secretConfigured,
        envManaged = envManaged,
        envManagedFields = envManagedFields,
    )

fun ServerCompanionPluginStatus.toResponse(): ServerCompanionPluginStatusResponse =
    ServerCompanionPluginStatusResponse(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        supportsCompanionPlugin = supportsCompanionPlugin,
        pluginId = pluginId,
        pluginApiSupported = pluginApiSupported,
        scopedReadOnlyKey = scopedReadOnlyKey,
        encryptionKeyConfigured = encryptionKeyConfigured,
        recommendedAuthMode = recommendedAuthMode,
        pluginInstalled = pluginInstalled,
        pluginEnabled = pluginEnabled,
        pluginVersion = pluginVersion,
        installationId = installationId,
        trackerCapabilityAvailable = trackerCapabilityAvailable,
        connectionCheckSupported = connectionCheckSupported,
        reportingEnabledOnServer = reportingEnabledOnServer,
        paired = paired,
        issueTrackerPaired = issueTrackerPaired,
        eventPushPaired = eventPushPaired,
        endpoint = endpoint?.toDto(),
        issueTracker = issueTracker?.toDto(),
        eventPush = eventPush?.toDto(),
        conflictingActiveTracker = conflictingActiveTracker?.toDto(),
        probeError = probeError,
    )

fun PairServerCompanionPluginResult.toResponse(): PairServerCompanionPluginResponse =
    PairServerCompanionPluginResponse(
        status = status.toResponse(),
        trackerTestResult = trackerTestResult?.toDto(),
        trackerTestError = trackerTestError,
        eventPushTestResult = eventPushTestResult?.toDto(),
        eventPushTestError = eventPushTestError,
    )

fun TestServerCompanionPluginResult.toResponse(): TestServerCompanionPluginResponse =
    TestServerCompanionPluginResponse(
        status = status.toResponse(),
        trackerTestResult = trackerTestResult?.toDto(),
        trackerTestError = trackerTestError,
        eventPushTestResult = eventPushTestResult?.toDto(),
        eventPushTestError = eventPushTestError,
    )

fun UnpairServerCompanionPluginResult.toResponse(): UnpairServerCompanionPluginResponse =
    UnpairServerCompanionPluginResponse(
        unpaired = unpaired,
        remoteCleanupWarning = remoteCleanupWarning,
    )

internal fun Route.serverCompanionPluginReadRoutes(
    serverCompanionPluginService: ServerCompanionPluginService,
) {
    get("/{sourceType}/{sourceInstanceId}/companion-plugin") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                serverCompanionPluginService
                    .getStatus(principal, sourceType, sourceInstanceId)
                    .bind()
                    .toResponse()
            }
        call.respondEither(result)
    }
}

internal fun Route.serverCompanionPluginMutationRoutes(
    serverCompanionPluginService: ServerCompanionPluginService,
    probeRateLimiter: AdminProbeRateLimiter,
) {
    post("/{sourceType}/{sourceInstanceId}/companion-plugin/pair") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                probeRateLimiter.checkAndRecord("server-companion-pair", principal.accountId).bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                val request = call.receive<PairServerCompanionPluginRequest>()
                serverCompanionPluginService
                    .pair(
                        principal = principal,
                        sourceType = sourceType,
                        sourceInstanceId = sourceInstanceId,
                        command =
                            PairServerCompanionPluginCommand(
                                miruBaseUrl = request.miruBaseUrl,
                                configureIssueTracker = request.configureIssueTracker,
                                configureEventPush = request.configureEventPush,
                                pushCatalogEvents = request.pushCatalogEvents,
                                pushSessionEvents = request.pushSessionEvents,
                                matchByEmail = request.matchByEmail,
                                relayComments = request.relayComments,
                                showTrackerMessages = request.showTrackerMessages,
                                allowPrivateUrls = request.allowPrivateUrls,
                                replaceExistingTracker = request.replaceExistingTracker,
                                sendTest = request.sendTest,
                            ),
                    ).bind()
                    .toResponse()
            }
        call.respondEither(result)
    }

    post("/{sourceType}/{sourceInstanceId}/companion-plugin/test") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                probeRateLimiter.checkAndRecord("server-companion-test", principal.accountId).bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                serverCompanionPluginService
                    .testPairing(principal, sourceType, sourceInstanceId)
                    .bind()
                    .toResponse()
            }
        call.respondEither(result)
    }

    delete("/{sourceType}/{sourceInstanceId}/companion-plugin") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                serverCompanionPluginService
                    .unpair(principal, sourceType, sourceInstanceId)
                    .bind()
                    .toResponse()
            }
        call.respondEither(result)
    }
}
