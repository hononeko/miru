package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.authenticated
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.ensureSseShutdownJob
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.StreamsAndUsersService
import app.hononeko.miru.session.SessionEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.route
import io.ktor.server.sse.ServerSSESession
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("app.hononeko.miru.http.StreamsAndUsersRoutes")
private val DEFAULT_SSE_KEEPALIVE_INTERVAL = 15.seconds

fun Route.streamsAndUsersRoutes(
    authService: AuthService,
    authMode: AuthMode,
    streamsAndUsersService: StreamsAndUsersService,
    sessionEvents: SharedFlow<SessionEvent>? = null,
    keepaliveInterval: Duration = DEFAULT_SSE_KEEPALIVE_INTERVAL,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    mediaServerRegistry: MediaServerRegistry? = null,
) {
    val sessionEventFrames = sessionEvents?.let { SessionEventFrames(it, streamsAndUsersService, application) }
    val serverStatusFrames = mediaServerRegistry?.let { ServerStatusFrames(it, application) }
    application.ensureSseShutdownJob()
    authenticated(authService = authService, authMode = authMode) {
        route("/api/v1/streams") {
            get {
                val serverId = call.request.queryParameters["serverId"]
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        streamsAndUsersService.listActiveStreams(principal, serverId = serverId).bind()
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = "Live stream events are temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                sse("/events") {
                    val sseShutdownJob = application.ensureSseShutdownJob()
                    if (sseShutdownJob.isCompleted) {
                        return@sse
                    }
                    val serverId = call.request.queryParameters["serverId"]?.trim()?.takeIf { it.isNotEmpty() }
                    val principal =
                        call.requireMiruPrincipal().fold(
                            ifLeft = { error ->
                                logger.debug("Unauthorized SSE connection attempt: {}", error.message)
                                return@sse
                            },
                            ifRight = { it },
                        )
                    streamEventsSse(
                        principal = principal,
                        streamsAndUsersService = streamsAndUsersService,
                        sessionEventFrames = sessionEventFrames,
                        serverStatusFrames = serverStatusFrames,
                        keepaliveInterval = keepaliveInterval,
                        shutdownJob = sseShutdownJob,
                        serverId = serverId,
                    )
                }
            }
        }

        route("/api/v1/users") {
            get("/{id}") {
                val userId = call.parameters["id"].orEmpty()
                val serverId = call.request.queryParameters["serverId"]
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        streamsAndUsersService.getUserDetail(principal, userId, serverId = serverId).bind()
                    }
                call.respondEither(result)
            }
        }
    }

    authenticated(authService = authService, authMode = authMode, requiredRole = MiruRole.ADMIN) {
        route("/api/v1/users") {
            get {
                val serverId = call.request.queryParameters["serverId"]
                val merged = call.request.queryParameters["merged"]?.lowercase() != "false"
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        streamsAndUsersService.listUsers(principal, serverId = serverId, merged = merged).bind()
                    }
                call.respondEither(result)
            }

            patch("/{id}") {
                val userId = call.parameters["id"].orEmpty()
                val body = call.receive<JsonObject>()
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val displayName = body.requiredDisplayName().bind()
                        streamsAndUsersService.updateUserDisplayName(principal, userId, displayName).bind()
                    }
                call.respondEither(result)
            }
        }
    }
}

/**
 * The display name of an update user request. It must be there, as a string or null, so that a request that leaves it
 * out (or misspells it) does not clear the name.
 */
private fun JsonObject.requiredDisplayName(): Either<MiruError.ValidationError, String?> {
    val value = this["displayName"]
    val invalid = { reason: String -> MiruError.ValidationError("Invalid user update", mapOf("displayName" to reason)).left() }
    return when {
        value == null -> invalid("is required; send null to clear it")
        value is JsonNull -> null.right()
        value is JsonPrimitive && value.isString -> value.content.right()
        else -> invalid("must be a string or null")
    }
}

private suspend fun ServerSSESession.streamEventsSse(
    principal: MiruPrincipal,
    streamsAndUsersService: StreamsAndUsersService,
    sessionEventFrames: SessionEventFrames?,
    serverStatusFrames: ServerStatusFrames? = null,
    keepaliveInterval: Duration,
    shutdownJob: Job,
    serverId: String? = null,
    clock: () -> Long = System::currentTimeMillis,
) {
    if (shutdownJob.isCompleted) {
        return
    }
    val snapshot =
        streamsAndUsersService.listActiveStreams(principal, serverId = serverId).fold(
            ifLeft = { error ->
                logger.warn("Failed to build initial stream snapshot for SSE: {}", error.message)
                return
            },
            ifRight = { it },
        )

    if (shutdownJob.isCompleted || !trySendEvent(ServerSentEvent(data = MiruJson.encodeToString(snapshot), event = "snapshot"))) {
        return
    }

    coroutineScope {
        lateinit var eventsJob: Job
        lateinit var pingJob: Job
        var serverStatusJob: Job? = null
        val cancelStream = {
            eventsJob.cancel()
            pingJob.cancel()
            serverStatusJob?.cancel()
        }

        eventsJob =
            launch {
                if (sessionEventFrames == null) {
                    awaitCancellation()
                } else {
                    sessionEventFrames.frames.collect { frame ->
                        // Frames are shared by every client, so this check is what keeps each one to its own streams.
                        if (frame.isVisibleTo(principal, serverId) && !trySendEvent(frame.event)) {
                            cancelStream()
                        }
                    }
                }
            }

        pingJob =
            launch {
                while (isActive) {
                    delay(keepaliveInterval)
                    val heartbeat = HeartbeatEventDto(serverTimeMs = clock())
                    if (!trySendEvent(ServerSentEvent(data = MiruJson.encodeToString(heartbeat), event = "heartbeat"))) {
                        cancelStream()
                        break
                    }
                }
            }

        val canObserveServers = principal.isAdmin() || principal.linkedMediaUserIds.isNotEmpty()
        if (serverStatusFrames != null && canObserveServers) {
            serverStatusJob =
                launch {
                    var lastSentServers: List<MediaServerSummaryDto>? = null
                    serverStatusFrames.snapshots
                        .onSubscription {
                            val initial = serverStatusFrames.currentFor(principal, serverId)
                            if (initial != null) {
                                lastSentServers = initial
                                if (!trySendEvent(serverStatusFrames.encodeEvent(initial))) {
                                    cancelStream()
                                }
                            }
                        }.collect { statusSnap ->
                            val (scoped, event) =
                                serverStatusFrames.resolveVisibleServers(statusSnap, principal, serverId)
                                    ?: return@collect
                            if (scoped != lastSentServers) {
                                lastSentServers = scoped
                                if (!trySendEvent(event)) {
                                    cancelStream()
                                }
                            }
                        }
                }
        }

        val shutdownWatcher =
            launch {
                shutdownJob.join()
                cancelStream()
            }

        try {
            eventsJob.join()
        } finally {
            shutdownWatcher.cancel()
            cancelStream()
        }
    }
}

private suspend fun ServerSSESession.trySendEvent(event: ServerSentEvent): Boolean =
    try {
        send(event)
        true
    } catch (ex: CancellationException) {
        throw ex
    } catch (_: IOException) {
        false
    } catch (_: IllegalStateException) {
        false
    }
