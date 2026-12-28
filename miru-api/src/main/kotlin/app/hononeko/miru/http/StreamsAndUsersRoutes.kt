package app.hononeko.miru.http

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.service.AuthInvalidationEvent
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.http.auth.MiruAuthContext
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.http.auth.RequestCredentialIdentity
import app.hononeko.miru.http.auth.extractRequestCredentialIdentity
import app.hononeko.miru.http.auth.miruAuthContextOrNull
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.http.auth.revalidateCallPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.service.MediaServerStatusService
import app.hononeko.miru.analytics.service.StreamsAndUsersService
import app.hononeko.miru.session.SessionEvent
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import io.ktor.http.HttpMethod
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.method
import io.ktor.server.routing.patch
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.sse.ServerSSESession
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.slf4j.LoggerFactory
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("app.hononeko.miru.http.StreamsAndUsersRoutes")
private val DEFAULT_SSE_KEEPALIVE_INTERVAL = 15.seconds
private val ResolvedSseServerIdKey = AttributeKey<String>("ResolvedSseServerId")

private class SseServerIdValidationPluginConfig {
    var streamsAndUsersService: StreamsAndUsersService? = null
}

private val SseServerIdValidationPlugin =
    createRouteScopedPlugin(
        name = "MiruSseServerIdValidationPlugin",
        createConfiguration = ::SseServerIdValidationPluginConfig,
    ) {
        val service = requireNotNull(pluginConfig.streamsAndUsersService) { "streamsAndUsersService must be configured" }
        onCall { call ->
            if (call.isHandled) {
                return@onCall
            }
            val rawServerId = call.request.queryParameters["serverId"] ?: return@onCall
            service.resolveRequiredServerId(rawServerId).fold(
                ifLeft = { error ->
                    call.respondError(error)
                    return@onCall
                },
                ifRight = { canonicalId ->
                    call.attributes.put(ResolvedSseServerIdKey, canonicalId)
                },
            )
        }
    }

fun Route.streamsAndUsersRoutes(
    streamsAndUsersService: StreamsAndUsersService,
    sessionEvents: SharedFlow<SessionEvent>? = null,
    keepaliveInterval: Duration = DEFAULT_SSE_KEEPALIVE_INTERVAL,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    mediaServerRegistry: MediaServerRegistry? = null,
    mediaServerStatusService: MediaServerStatusService? = null,
    userNotificationBus: UserNotificationBus? = null,
) {
    val sessionEventFrames = sessionEvents?.let { SessionEventFrames(it, streamsAndUsersService, application) }
    val heartbeatFrames = HeartbeatFrames(keepaliveInterval, application)
    val serverStatusFrames =
        if (mediaServerRegistry != null && mediaServerStatusService != null) {
            ServerStatusFrames(mediaServerRegistry, mediaServerStatusService, application)
        } else {
            null
        }
    val userNotificationFrames = userNotificationBus?.let { UserNotificationFrames(it, application) }
    application.ensureSseShutdownJob()
    requireAuth {
        registerStreamsRoutes(
            streamsAndUsersService = streamsAndUsersService,
            sessionEventFrames = sessionEventFrames,
            heartbeatFrames = heartbeatFrames,
            serverStatusFrames = serverStatusFrames,
            userNotificationFrames = userNotificationFrames,
            leadershipState = leadershipState,
        )

        route("/api/v1/users") {
            get("/{id}") {
                val userId = call.parameters["id"].orEmpty()
                val serverId = call.request.queryParameters["serverId"]
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        streamsAndUsersService.getUserDetail(principal, userId, serverId = serverId).bind().toResponse()
                    }
                call.respondEither(result)
            }
        }
    }

    requireAdmin {
        route("/api/v1/users") {
            get {
                val qp = call.request.queryParameters
                val serverId = qp["serverId"]
                val merged = qp["merged"]?.lowercase() != "false"
                val includeStatsRaw = qp["includeStats"]
                val externalUserId = qp["externalUserId"]
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        val includeStats = parseBooleanQueryParam("includeStats", includeStatsRaw, defaultValue = true).bind()
                        streamsAndUsersService
                            .listUsers(
                                principal = principal,
                                serverId = serverId,
                                merged = merged,
                                includeStats = includeStats,
                                externalUserId = externalUserId,
                            ).bind()
                            .toResponse()
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = "Updating user profiles is temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                patch("/{id}") {
                    val userId = call.parameters["id"].orEmpty()
                    val body = call.receive<JsonObject>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val displayName = body.requiredDisplayName().bind()
                            streamsAndUsersService.updateUserDisplayName(principal, userId, displayName).bind().toResponse()
                        }
                    call.respondEither(result)
                }

                put("/{id}/tracking") {
                    val userId = call.parameters["id"].orEmpty()
                    val body = call.receive<JsonObject>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val trackingIgnored = body.requiredTrackingIgnored().bind()
                            streamsAndUsersService.updateUserTrackingIgnored(principal, userId, trackingIgnored).bind().toResponse()
                        }
                    call.respondEither(result)
                }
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

private fun JsonObject.requiredTrackingIgnored(): Either<MiruError.ValidationError, Boolean> {
    val value = this["trackingIgnored"]
    val invalid = { reason: String ->
        MiruError.ValidationError("Invalid tracking update", mapOf("trackingIgnored" to reason)).left()
    }
    val parsed = (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    return when {
        value == null -> invalid("is required and must be a boolean")
        parsed != null -> parsed.right()
        else -> invalid("must be a boolean")
    }
}

@Suppress("LongMethod", "LongParameterList")
private suspend fun ServerSSESession.streamEventsSse(
    principal: MiruPrincipal,
    streamsAndUsersService: StreamsAndUsersService,
    sessionEventFrames: SessionEventFrames?,
    heartbeatFrames: HeartbeatFrames,
    serverStatusFrames: ServerStatusFrames? = null,
    userNotificationFrames: UserNotificationFrames? = null,
    afterNotificationId: String? = null,
    shutdownJob: Job,
    serverId: String? = null,
    authContext: MiruAuthContext? = null,
    credentialIdentity: RequestCredentialIdentity? = null,
    revalidatePrincipal: (suspend () -> Either<MiruError, MiruPrincipal>)? = null,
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
            ifRight = { it.toResponse() },
        )

    val initialNotificationCursor = userNotificationFrames?.currentCursor()
    val snapshotEvent =
        ServerSentEvent(
            data = MiruJson.encodeToString(snapshot),
            event = "snapshot",
            // Only advance the client's SSE id cursor on a fresh connection; on reconnect/reload,
            // keep the previous cursor until each replayed user_notification frame is delivered.
            id = if (afterNotificationId == null) initialNotificationCursor else null,
        )
    if (shutdownJob.isCompleted || !trySendEvent(snapshotEvent)) {
        return
    }

    coroutineScope {
        var eventsJob: Job? = null
        var pingJob: Job? = null
        var serverStatusJob: Job? = null
        var notificationsJob: Job? = null
        val closed = AtomicBoolean(false)
        val cancelStream = {
            if (closed.compareAndSet(false, true)) {
                eventsJob?.cancel()
                pingJob?.cancel()
                serverStatusJob?.cancel()
                notificationsJob?.cancel()
            }
        }
        val unregisterAuthListener =
            authContext?.authService?.addInvalidationListener { event ->
                if (shouldTerminateSseOnInvalidation(event, principal, credentialIdentity)) {
                    cancelStream()
                }
            }

        try {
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
                    heartbeatFrames.frames.collect { heartbeatEvent ->
                        if (revalidatePrincipal != null && !isPrincipalStillAuthorized(principal, revalidatePrincipal)) {
                            cancelStream()
                            return@collect
                        }
                        if (!trySendEvent(heartbeatEvent)) {
                            cancelStream()
                            return@collect
                        }
                    }
                }

            val canObserveServers = principal.isAdmin() || principal.linkedMediaUserIds.isNotEmpty()
            if (serverStatusFrames != null && canObserveServers) {
                serverStatusJob =
                    launch {
                        var lastSentServers: List<MediaServerSummaryDto>? = null
                        var scopeResolved = false
                        var resolvedAllowedServerIds: Set<String>? = null
                        serverStatusFrames.snapshots
                            .onSubscription {
                                serverStatusFrames.allowedServerIdsFor(principal, serverId).fold(
                                    ifLeft = { error ->
                                        logger.warn("Failed to resolve SSE server scope: {}", error.message)
                                    },
                                    ifRight = { allowed ->
                                        resolvedAllowedServerIds = allowed
                                        scopeResolved = true
                                        val initial = serverStatusFrames.currentForScope(allowed)
                                        lastSentServers = initial
                                        if (!trySendEvent(serverStatusFrames.encodeEvent(initial))) {
                                            cancelStream()
                                        }
                                    },
                                )
                            }.collect { statusSnap ->
                                val (scoped, event) =
                                    if (scopeResolved) {
                                        serverStatusFrames.resolveVisibleServersForScope(statusSnap, resolvedAllowedServerIds)
                                    } else {
                                        val allowed =
                                            serverStatusFrames.allowedServerIdsFor(principal, serverId).fold(
                                                ifLeft = { error ->
                                                    logger.warn("Failed to resolve SSE server scope: {}", error.message)
                                                    return@collect
                                                },
                                                ifRight = { it },
                                            )
                                        resolvedAllowedServerIds = allowed
                                        scopeResolved = true
                                        serverStatusFrames.resolveVisibleServersForScope(statusSnap, allowed)
                                    }
                                if (scoped != lastSentServers) {
                                    lastSentServers = scoped
                                    if (!trySendEvent(event)) {
                                        cancelStream()
                                    }
                                }
                            }
                    }
            }

            if (userNotificationFrames != null) {
                val replayCursor = afterNotificationId ?: initialNotificationCursor
                notificationsJob =
                    launchUserNotificationsJob(
                        session = this@streamEventsSse,
                        userNotificationFrames = userNotificationFrames,
                        principal = principal,
                        replayCursor = replayCursor,
                        cancelStream = cancelStream,
                    )
            }

            if (closed.get()) {
                eventsJob.cancel()
                pingJob.cancel()
                serverStatusJob?.cancel()
                notificationsJob?.cancel()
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
        } finally {
            unregisterAuthListener?.invoke()
        }
    }
}

private fun CoroutineScope.launchUserNotificationsJob(
    session: ServerSSESession,
    userNotificationFrames: UserNotificationFrames,
    principal: MiruPrincipal,
    replayCursor: String?,
    cancelStream: () -> Unit,
): Job =
    launch {
        val replayedIds = HashSet<String>()
        userNotificationFrames.frames
            .onSubscription {
                for (replayed in userNotificationFrames.replayFor(principal, replayCursor)) {
                    replayedIds.add(replayed.id)
                    if (!session.trySendEvent(replayed.event)) {
                        cancelStream()
                        return@onSubscription
                    }
                }
            }.collect { frame ->
                if (frame.isVisibleTo(principal) && frame.id !in replayedIds && !session.trySendEvent(frame.event)) {
                    cancelStream()
                }
            }
    }

private fun shouldTerminateSseOnInvalidation(
    event: AuthInvalidationEvent,
    principal: MiruPrincipal,
    credentialIdentity: RequestCredentialIdentity?,
): Boolean =
    when (event) {
        AuthInvalidationEvent.AllInvalidated -> true
        is AuthInvalidationEvent.AccountChanged -> event.accountId == principal.accountId
        is AuthInvalidationEvent.AccountSessionsRevoked ->
            event.accountId == principal.accountId && principal.authSource == AuthSource.SESSION_COOKIE
        is AuthInvalidationEvent.CredentialRevoked ->
            credentialIdentity != null &&
                credentialIdentity.kind == event.kind &&
                credentialIdentity.credentialHash == event.credentialHash
    }

private suspend fun isPrincipalStillAuthorized(
    initial: MiruPrincipal,
    revalidate: suspend () -> Either<MiruError, MiruPrincipal>,
): Boolean =
    revalidate().fold(
        ifLeft = { false },
        ifRight = { refreshed ->
            refreshed.accountId == initial.accountId &&
                refreshed.role == initial.role &&
                refreshed.linkedMediaUserIds == initial.linkedMediaUserIds
        },
    )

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

private fun Route.registerStreamsRoutes(
    streamsAndUsersService: StreamsAndUsersService,
    sessionEventFrames: SessionEventFrames?,
    heartbeatFrames: HeartbeatFrames,
    serverStatusFrames: ServerStatusFrames?,
    userNotificationFrames: UserNotificationFrames?,
    leadershipState: LeadershipState,
) {
    route("/api/v1/streams") {
        get {
            val qp = call.request.queryParameters
            val serverId = qp["serverId"]
            val sessionKey = qp["sessionKey"]
            val sessionId = qp["sessionId"]
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    streamsAndUsersService
                        .listActiveStreams(
                            principal = principal,
                            serverId = serverId,
                            sessionKey = sessionKey,
                            sessionId = sessionId,
                        ).bind()
                        .toResponse()
                }
            call.respondEither(result)
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = "Live stream events are temporarily unavailable while this instance is standing by " +
                "during a rolling update; please retry shortly.",
        ) {
            route("/events") {
                method(HttpMethod.Get) {
                    install(SseServerIdValidationPlugin) {
                        this.streamsAndUsersService = streamsAndUsersService
                    }
                    sse {
                    val sseShutdownJob = application.ensureSseShutdownJob()
                    if (sseShutdownJob.isCompleted) {
                        return@sse
                    }
                    val serverId = call.attributes.getOrNull(ResolvedSseServerIdKey)
                    val principal =
                        call.requireMiruPrincipal().fold(
                            ifLeft = { error ->
                                logger.debug("Unauthorized SSE connection attempt: {}", error.message)
                                return@sse
                            },
                            ifRight = { it },
                        )
                    val afterNotificationId =
                        call.request.headers["Last-Event-ID"]?.trim()?.takeIf { it.isNotEmpty() }
                            ?: call.request.queryParameters["afterNotificationId"]?.trim()?.takeIf { it.isNotEmpty() }
                    val authContext = application.miruAuthContextOrNull()
                    val credentialIdentity = authContext?.let { extractRequestCredentialIdentity(call, it) }
                    val revalidatePrincipal: (suspend () -> Either<MiruError, MiruPrincipal>)? =
                        authContext?.let { ctx -> { revalidateCallPrincipal(call, ctx) } }
                    streamEventsSse(
                        principal = principal,
                        streamsAndUsersService = streamsAndUsersService,
                        sessionEventFrames = sessionEventFrames,
                        heartbeatFrames = heartbeatFrames,
                        serverStatusFrames = serverStatusFrames,
                        userNotificationFrames = userNotificationFrames,
                        afterNotificationId = afterNotificationId,
                        shutdownJob = sseShutdownJob,
                        serverId = serverId,
                        authContext = authContext,
                        credentialIdentity = credentialIdentity,
                        revalidatePrincipal = revalidatePrincipal,
                    )
                    }
                }
            }
        }
    }
}

private fun parseBooleanQueryParam(
    name: String,
    raw: String?,
    defaultValue: Boolean,
): Either<MiruError.ValidationError, Boolean> {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return Either.Right(defaultValue)
    return when (trimmed.lowercase()) {
        "true" -> Either.Right(true)
        "false" -> Either.Right(false)
        else ->
            Either.Left(
                MiruError.ValidationError(
                    message = "Invalid query parameters",
                    fieldErrors = mapOf(name to "Must be a boolean (true or false)"),
                ),
            )
    }
}
