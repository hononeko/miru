package app.hononeko.miru.http

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.service.MediaServerStatusService
import arrow.core.Either
import arrow.core.raise.either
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
import java.util.concurrent.ConcurrentHashMap

private const val SERVER_STATUS_BUFFER_CAPACITY = 16
private const val MAX_SCOPED_MEMO_ENTRIES = 64
private val serverStatusFramesLogger = LoggerFactory.getLogger("app.hononeko.miru.http.ServerStatusFrames")

/**
 * Snapshot of all public media server summaries built once per status transition, shared across SSE
 * subscribers. Unfiltered admins reuse the pre-encoded [adminEvent]; scoped users or `serverId`-filtered
 * streams memoize filtered lists and pre-encoded SSE events per distinct allowed server-ID set.
 */
data class ServerStatusSnapshot(
    val servers: List<MediaServerSummaryDto>,
    val adminEvent: ServerSentEvent,
) {
    private val scopedCache = ConcurrentHashMap<Set<String>, Pair<List<MediaServerSummaryDto>, ServerSentEvent>>()

    fun scopedResultFor(
        allowedServerIds: Set<String>?,
        encode: (List<MediaServerSummaryDto>) -> ServerSentEvent,
    ): Pair<List<MediaServerSummaryDto>, ServerSentEvent> {
        if (allowedServerIds == null) {
            return servers to adminEvent
        }
        val key = if (allowedServerIds.isEmpty()) emptySet() else allowedServerIds.toSet()
        scopedCache[key]?.let { return it }
        val filtered = if (key.isEmpty()) emptyList() else servers.filter { it.id in key }
        val computed = filtered to encode(filtered)
        if (scopedCache.size < MAX_SCOPED_MEMO_ENTRIES) {
            return scopedCache.putIfAbsent(key, computed) ?: computed
        }
        return computed
    }
}

class ServerStatusFrames(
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

    /**
     * Resolves the immutable set of media server IDs visible to [principal] (optionally narrowed by
     * [serverId]). Returns `null` for unfiltered admins so callers reuse [ServerStatusSnapshot.adminEvent].
     */
    suspend fun allowedServerIdsFor(
        principal: MiruPrincipal,
        serverId: String? = null,
    ): Either<MiruError, Set<String>?> =
        either {
            if (principal.isAdmin()) {
                return@either serverId?.let(::setOf)
            }
            val allowed = mediaServerStatusService.resolveAllowedServerIdsFor(principal).bind()
            when {
                allowed == null -> serverId?.let(::setOf)
                serverId == null -> allowed
                serverId in allowed -> setOf(serverId)
                else -> emptySet()
            }
        }

    suspend fun currentFor(
        principal: MiruPrincipal,
        serverId: String? = null,
    ): List<MediaServerSummaryDto>? {
        val allowed =
            allowedServerIdsFor(principal, serverId).fold(
                ifLeft = { error ->
                    serverStatusFramesLogger.warn("Failed to build scoped server status for SSE: {}", error.message)
                    return null
                },
                ifRight = { it },
            )
        return currentForScope(allowed)
    }

    suspend fun currentForScope(allowedServerIds: Set<String>?): List<MediaServerSummaryDto> =
        if (allowedServerIds != null && allowedServerIds.isEmpty()) {
            emptyList()
        } else {
            mediaServerStatusService.listPublicServers(allowedServerIds = allowedServerIds).servers.map { it.toDto() }
        }

    suspend fun resolveVisibleServers(
        snapshot: ServerStatusSnapshot,
        principal: MiruPrincipal,
        serverId: String? = null,
    ): Pair<List<MediaServerSummaryDto>, ServerSentEvent>? {
        val allowed =
            allowedServerIdsFor(principal, serverId).fold(
                ifLeft = { error ->
                    serverStatusFramesLogger.warn("Failed to build scoped server status for SSE: {}", error.message)
                    return null
                },
                ifRight = { it },
            )
        return resolveVisibleServersForScope(snapshot, allowed)
    }

    fun resolveVisibleServersForScope(
        snapshot: ServerStatusSnapshot,
        allowedServerIds: Set<String>?,
    ): Pair<List<MediaServerSummaryDto>, ServerSentEvent> = snapshot.scopedResultFor(allowedServerIds, ::encodeEvent)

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
}
