package app.hononeko.miru.http

import app.hononeko.miru.adapter.RemoteWebhookTestResult
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.AutoConfigureServerWebhookCommand
import app.hononeko.miru.service.AutoConfiguredServerWebhookResult
import app.hononeko.miru.service.RemoveServerInboundWebhookResult
import app.hononeko.miru.service.ServerCompanionPluginService
import app.hononeko.miru.service.ServerInboundWebhookService
import app.hononeko.miru.service.ServerInboundWebhookStatus
import app.hononeko.miru.service.ServerInboundWebhookTestResult
import app.hononeko.miru.service.ServerIntegrationConfigItem
import app.hononeko.miru.service.ServerIntegrationConfigResult
import app.hononeko.miru.service.ServerIntegrationConfigService
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

private const val SERVER_INTEGRATIONS_LEADER_ONLY_DETAIL =
    "Media server integration settings updates are only accepted by the active leader instance."

@Serializable
data class ServerIntegrationConfigDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String,
    val hasExternalUrl: Boolean,
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
    val supportsRequests: Boolean = false,
    val requestsEnabled: Boolean = false,
    val requestsAccessMode: String? = null,
    val requestsEffectiveDecisions: List<String> = emptyList(),
    val requestsSupportedDecisions: List<String> = emptyList(),
    val cachedRequestCount: Long = 0L,
    val requestsLastSyncedAtMs: Long? = null,
    val requestsLastError: String? = null,
    val supportsIssues: Boolean = false,
    val issuesEnabled: Boolean = false,
    val issuesAccessMode: String? = null,
    val cachedIssueCount: Long = 0L,
    val issuesLastSyncedAtMs: Long? = null,
    val issuesLastError: String? = null,
    val updatedAtMs: Long? = null,
    val usesManagedRealtimeKey: Boolean = false,
    val supportsInboundWebhookAutoConfig: Boolean = false,
    val supportsCompanionPlugin: Boolean = false,
)

@Serializable
data class ServerIntegrationsConfigResponse(
    val servers: List<ServerIntegrationConfigDto>,
)

@Serializable
data class UpdateServerIntegrationConfigRequest(
    val requestsEnabled: Boolean? = null,
    val issuesEnabled: Boolean? = null,
    val showExternalUrlToViewers: Boolean? = null,
)

@Serializable
data class RemoteWebhookTestResultDto(
    val ok: Boolean,
    val httpStatus: Int? = null,
    val durationMs: Long? = null,
    val message: String? = null,
)

@Serializable
data class ServerInboundWebhookStatusResponse(
    val sourceType: String,
    val sourceInstanceId: String,
    val supportsAutoConfig: Boolean,
    val requiresHttpsUrl: Boolean,
    val encryptionKeyConfigured: Boolean,
    val scopedReadOnlyKey: Boolean = false,
    val classifierKey: String,
    val endpoint: InboundWebhookEndpointDto? = null,
    val managedRemotely: Boolean,
)

@Serializable
data class AutoConfigureServerInboundWebhookRequest(
    val miruBaseUrl: String,
    val includeLibraryCatalog: Boolean = false,
    val sendTest: Boolean = true,
)

@Serializable
data class AutoConfigureServerInboundWebhookResponse(
    val endpoint: InboundWebhookEndpointDto,
    val testResult: RemoteWebhookTestResultDto? = null,
    val testError: String? = null,
)

@Serializable
data class TestServerInboundWebhookResponse(
    val endpoint: InboundWebhookEndpointDto,
    val testResult: RemoteWebhookTestResultDto,
)

@Serializable
data class RemoveServerInboundWebhookResponse(
    val removed: Boolean,
    val remoteCleanupWarning: String? = null,
)

fun RemoteWebhookTestResult.toDto(): RemoteWebhookTestResultDto =
    RemoteWebhookTestResultDto(
        ok = ok,
        httpStatus = httpStatus,
        durationMs = durationMs,
        message = message,
    )

fun ServerInboundWebhookStatus.toResponse(): ServerInboundWebhookStatusResponse =
    ServerInboundWebhookStatusResponse(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        supportsAutoConfig = supportsAutoConfig,
        requiresHttpsUrl = requiresHttpsUrl,
        encryptionKeyConfigured = encryptionKeyConfigured,
        scopedReadOnlyKey = scopedReadOnlyKey,
        classifierKey = classifierKey,
        endpoint = endpoint?.toDto(),
        managedRemotely = managedRemotely,
    )

fun AutoConfiguredServerWebhookResult.toResponse(): AutoConfigureServerInboundWebhookResponse =
    AutoConfigureServerInboundWebhookResponse(
        endpoint = endpoint.toDto(),
        testResult = testResult?.toDto(),
        testError = testError,
    )

fun ServerInboundWebhookTestResult.toResponse(): TestServerInboundWebhookResponse =
    TestServerInboundWebhookResponse(
        endpoint = endpoint.toDto(),
        testResult = testResult.toDto(),
    )

fun RemoveServerInboundWebhookResult.toResponse(): RemoveServerInboundWebhookResponse =
    RemoveServerInboundWebhookResponse(
        removed = removed,
        remoteCleanupWarning = remoteCleanupWarning,
    )

fun ServerIntegrationConfigItem.toDto(): ServerIntegrationConfigDto =
    ServerIntegrationConfigDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        serverId = serverId,
        hasExternalUrl = hasExternalUrl,
        externalUrl = externalUrl,
        showExternalUrlToViewers = showExternalUrlToViewers,
        supportsRequests = supportsRequests,
        requestsEnabled = requestsEnabled,
        requestsAccessMode = requestsAccessMode?.name,
        requestsEffectiveDecisions = requestsEffectiveDecisions.map { it.wireValue }.sorted(),
        requestsSupportedDecisions = requestsSupportedDecisions.map { it.wireValue }.sorted(),
        cachedRequestCount = cachedRequestCount,
        requestsLastSyncedAtMs = requestsLastSyncedAtMs,
        requestsLastError = requestsLastError,
        supportsIssues = supportsIssues,
        issuesEnabled = issuesEnabled,
        issuesAccessMode = issuesAccessMode?.name,
        cachedIssueCount = cachedIssueCount,
        issuesLastSyncedAtMs = issuesLastSyncedAtMs,
        issuesLastError = issuesLastError,
        updatedAtMs = updatedAtMs,
        usesManagedRealtimeKey = usesManagedRealtimeKey,
        supportsInboundWebhookAutoConfig = supportsInboundWebhookAutoConfig,
        supportsCompanionPlugin = supportsCompanionPlugin,
    )

fun ServerIntegrationConfigResult.toResponse(): ServerIntegrationsConfigResponse =
    ServerIntegrationsConfigResponse(servers = servers.map { it.toDto() })

fun Route.serverIntegrationRoutes(
    serverIntegrationConfigService: ServerIntegrationConfigService,
    serverInboundWebhookService: ServerInboundWebhookService? = null,
    serverCompanionPluginService: ServerCompanionPluginService? = null,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        route("/api/v1/admin/integrations/servers") {
            get {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        serverIntegrationConfigService.listServerConfigs(principal).bind().toResponse()
                    }
                call.respondEither(result)
            }

            if (serverInboundWebhookService != null) {
                get("/{sourceType}/{sourceInstanceId}/inbound-webhook") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val sourceType = call.parameters["sourceType"].orEmpty()
                            val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                            serverInboundWebhookService
                                .getStatus(principal, sourceType, sourceInstanceId)
                                .bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }
            }

            if (serverCompanionPluginService != null) {
                serverCompanionPluginReadRoutes(serverCompanionPluginService)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = SERVER_INTEGRATIONS_LEADER_ONLY_DETAIL,
            ) {
                put("/{sourceType}/{sourceInstanceId}") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            val sourceType = call.parameters["sourceType"].orEmpty()
                            val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                            val request = call.receive<UpdateServerIntegrationConfigRequest>()
                            serverIntegrationConfigService
                                .updateServerConfig(
                                    principal = principal,
                                    sourceType = sourceType,
                                    sourceInstanceId = sourceInstanceId,
                                    requestsEnabled = request.requestsEnabled,
                                    issuesEnabled = request.issuesEnabled,
                                    showExternalUrlToViewers = request.showExternalUrlToViewers,
                                ).bind()
                                .toDto()
                        }
                    call.respondEither(result)
                }

                if (serverInboundWebhookService != null) {
                    serverInboundWebhookMutationRoutes(
                        serverInboundWebhookService = serverInboundWebhookService,
                        probeRateLimiter = probeRateLimiter,
                    )
                }

                if (serverCompanionPluginService != null) {
                    serverCompanionPluginMutationRoutes(
                        serverCompanionPluginService = serverCompanionPluginService,
                        probeRateLimiter = probeRateLimiter,
                    )
                }
            }
        }
    }
}

private fun Route.serverInboundWebhookMutationRoutes(
    serverInboundWebhookService: ServerInboundWebhookService,
    probeRateLimiter: AdminProbeRateLimiter,
) {
    post("/{sourceType}/{sourceInstanceId}/inbound-webhook/auto-configure") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                probeRateLimiter.checkAndRecord("server-webhook-autoconfig", principal.accountId).bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                val request = call.receive<AutoConfigureServerInboundWebhookRequest>()
                serverInboundWebhookService
                    .autoConfigure(
                        principal = principal,
                        sourceType = sourceType,
                        sourceInstanceId = sourceInstanceId,
                        command =
                            AutoConfigureServerWebhookCommand(
                                miruBaseUrl = request.miruBaseUrl,
                                includeLibraryCatalog = request.includeLibraryCatalog,
                                sendTest = request.sendTest,
                            ),
                    ).bind()
                    .toResponse()
            }
        call.respondEither(result, successStatus = HttpStatusCode.Created)
    }

    put("/{sourceType}/{sourceInstanceId}/inbound-webhook") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                probeRateLimiter.checkAndRecord("server-webhook-autoconfig", principal.accountId).bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                val request = call.receive<AutoConfigureServerInboundWebhookRequest>()
                serverInboundWebhookService
                    .reconfigure(
                        principal = principal,
                        sourceType = sourceType,
                        sourceInstanceId = sourceInstanceId,
                        command =
                            AutoConfigureServerWebhookCommand(
                                miruBaseUrl = request.miruBaseUrl,
                                includeLibraryCatalog = request.includeLibraryCatalog,
                                sendTest = request.sendTest,
                            ),
                    ).bind()
                    .toResponse()
            }
        call.respondEither(result)
    }

    post("/{sourceType}/{sourceInstanceId}/inbound-webhook/test") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                probeRateLimiter.checkAndRecord("server-webhook-test", principal.accountId).bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                serverInboundWebhookService
                    .testConfiguredWebhook(principal, sourceType, sourceInstanceId)
                    .bind()
                    .toResponse()
            }
        call.respondEither(result)
    }

    post("/{sourceType}/{sourceInstanceId}/inbound-webhook/rotate-secret") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                serverInboundWebhookService
                    .rotateConfiguredWebhookSecret(principal, sourceType, sourceInstanceId)
                    .bind()
                    .toDto()
            }
        call.respondEither(result)
    }

    delete("/{sourceType}/{sourceInstanceId}/inbound-webhook") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val sourceType = call.parameters["sourceType"].orEmpty()
                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                serverInboundWebhookService
                    .removeConfiguredWebhook(principal, sourceType, sourceInstanceId)
                    .bind()
                    .toResponse()
            }
        call.respondEither(result)
    }
}
