package app.hononeko.miru.http

import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.ServerIntegrationConfigItem
import app.hononeko.miru.service.ServerIntegrationConfigResult
import app.hononeko.miru.service.ServerIntegrationConfigService
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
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
    )

fun ServerIntegrationConfigResult.toResponse(): ServerIntegrationsConfigResponse =
    ServerIntegrationsConfigResponse(servers = servers.map { it.toDto() })

fun Route.serverIntegrationRoutes(
    serverIntegrationConfigService: ServerIntegrationConfigService,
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
            }
        }
    }
}
