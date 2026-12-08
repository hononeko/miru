package app.hononeko.miru.http

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.service.MediaServerStatusService
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.shareIn
import org.slf4j.LoggerFactory

private const val SERVER_STATUS_BUFFER_CAPACITY = 16
private val serverStatusFramesLogger = LoggerFactory.getLogger("app.hononeko.miru.http.ServerStatusFrames")

/**
 * Snapshot of all public media server summaries built once per status transition, shared across SSE
 * subscribers. Unfiltered admins reuse the pre-encoded [adminEvent]; scoped users or `serverId`-filtered
 * streams resolve only their visible servers.
 */
internal data class ServerStatusSnapshot(
    val servers: List<MediaServerSummaryDto>,
    val adminEvent: ServerSentEvent,
)

internal class ServerStatusFrames(
    mediaServerRegistry: MediaServerRegistry,
    private val mediaServerStatusService: MediaServerStatusService,
    scope: CoroutineScope,
) {
    val snapshots: SharedFlow<ServerStatusSnapshot> =
        mediaServerRegistry.serverStatusChanges
            .mapNotNull { buildSnapshot() }
            .distinctUntilChanged { old, new -> old.servers == new.servers }
            .buffer(SERVER_STATUS_BUFFER_CAPACITY, BufferOverflow.DROP_OLDEST)
            .shareIn(scope, SharingStarted.WhileSubscribed(), replay = 0)

    suspend fun currentFor(
        principal: MiruPrincipal,
        serverId: String? = null,
    ): List<MediaServerSummaryDto>? {
        val response =
            mediaServerStatusService.listPublicServersFor(principal).fold(
                ifLeft = { error ->
                    serverStatusFramesLogger.warn("Failed to build scoped server status for SSE: {}", error.message)
                    return null
                },
                ifRight = { it },
            )
        return filterByServerId(response.servers.map { it.toDto() }, serverId)
    }

    suspend fun resolveVisibleServers(
        snapshot: ServerStatusSnapshot,
        principal: MiruPrincipal,
        serverId: String? = null,
    ): Pair<List<MediaServerSummaryDto>, ServerSentEvent>? {
        if (principal.isAdmin() && serverId == null) {
            return snapshot.servers to snapshot.adminEvent
        }
        val scoped =
            if (principal.isAdmin()) {
                filterByServerId(snapshot.servers, serverId)
            } else {
                currentFor(principal, serverId) ?: return null
            }
        return scoped to encodeEvent(scoped)
    }

    fun encodeEvent(servers: List<MediaServerSummaryDto>): ServerSentEvent =
        ServerSentEvent(
            event = "server_status",
            data = MiruJson.encodeToString(MediaServersResponse(servers = servers)),
        )

    private suspend fun buildSnapshot(): ServerStatusSnapshot? =
        try {
            val servers = mediaServerStatusService.listPublicServers().servers.map { it.toDto() }
            ServerStatusSnapshot(servers = servers, adminEvent = encodeEvent(servers))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            serverStatusFramesLogger.warn("Failed to build SSE server_status snapshot: {}", e.message)
            null
        }

    private fun filterByServerId(
        servers: List<MediaServerSummaryDto>,
        serverId: String?,
    ): List<MediaServerSummaryDto> =
        if (serverId == null) servers else servers.filter { it.id == serverId }
}
