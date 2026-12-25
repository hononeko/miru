package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.BackoffPolicy
import app.hononeko.miru.adapter.ConnectionState
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerNotificationSource
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.http.DEFAULT_SHARED_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.adapter.http.validateHttpOriginBeforeCredentials
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.logging.kv
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.io.EOFException
import java.io.IOException
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val SSE_EVENT_BUFFER_CAPACITY = 256
private const val EVENTS_SSE_PATH = "/api/events"
private const val MAX_SSE_LINE_CHARS = 65_536L
private const val MAX_SSE_FRAME_CHARS = 262_144
private val DEFAULT_SSE_READ_TIMEOUT: Duration = 60.seconds

/** Creates a hardened Ktor [HttpClient] configured for long-lived Navidrome SSE streams. */
fun createNavidromeSseClient(
    engine: HttpClientEngine? = null,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient =
    createHardenedMediaServerHttpClient(engine = engine, connectTimeoutMs = DEFAULT_SHARED_CONNECT_TIMEOUT_MS) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = DEFAULT_SHARED_CONNECT_TIMEOUT_MS
            requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
            socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        }
        if (allowedOrigins != null) {
            install(ServerOriginGuard) {
                this.allowedOrigins = allowedOrigins
            }
        }
    }

/** Single parsed Server-Sent Event frame (`event:` + `data:`). */
data class NavidromeSseFrame(
    val event: String,
    val data: String,
)

/** Exception signalling that Navidrome rejected the SSE JWT with HTTP 401/403. */
internal class NavidromeSseAuthRejectedException(
    val statusCode: Int,
    message: String,
) : RuntimeException(message)

/**
 * Pure parser converting Navidrome `/api/events` SSE frames (`scanStatus`, `refreshResource`,
 * `serverStart`, `nowPlayingCount` — plus snake_case aliases) into canonical [MediaServerEvent]s.
 */
object NavidromeSseParser {
    fun parse(
        frame: NavidromeSseFrame,
        defaultSectionId: String? = null,
    ): List<MediaServerEvent> =
        when (frame.event.trim().lowercase()) {
            "scanstatus", "scan_progress" -> parseScanProgress(frame.data, defaultSectionId)
            "refreshresource", "refresh_resource" -> parseRefreshResource(frame.data, defaultSectionId)
            "serverstart", "server_start" -> parseServerStart(frame.data)
            "nowplayingcount", "now_playing_count" -> parseNowPlayingCount(frame.data)
            else -> emptyList()
        }

    private fun parseScanProgress(
        data: String,
        defaultSectionId: String?,
    ): List<MediaServerEvent> {
        val dto = Either.catch { MiruJson.decodeFromString<NavidromeScanProgressEventDto>(data) }.getOrNull()
            ?: return emptyList()
        val subtitle =
            buildList {
                dto.count?.let { add("$it items") }
                dto.folderCount?.let { add("$it folders") }
            }.joinToString(", ").ifEmpty { null }
        val activity =
            MediaServerEvent.ActivityEvent(
                uuid = "navidrome-scan",
                event = if (dto.scanning) "started" else "ended",
                type = "library.scan",
                title = "Navidrome library scan",
                subtitle = subtitle,
                progress = if (dto.scanning) null else 100.0,
            )
        return if (dto.scanning) {
            listOf(activity)
        } else {
            listOf(
                activity,
                MediaServerEvent.TimelineEvent(
                    itemId = "scan",
                    sectionId = defaultSectionId,
                    itemType = null,
                    title = "scan_complete",
                    metadataState = "finished",
                ),
            )
        }
    }

    private fun parseRefreshResource(
        data: String,
        defaultSectionId: String?,
    ): List<MediaServerEvent> {
        val dto = Either.catch { MiruJson.decodeFromString<NavidromeRefreshResourceEventDto>(data) }.getOrNull()
            ?: return emptyList()
        val events = mutableListOf<MediaServerEvent>()
        dto.artist.orEmpty().forEach { id ->
            events +=
                MediaServerEvent.TimelineEvent(
                    itemId = "artist:$id",
                    sectionId = defaultSectionId,
                    itemType = LibraryItemType.ARTIST,
                    metadataState = "updated",
                )
        }
        dto.album.orEmpty().forEach { id ->
            events +=
                MediaServerEvent.TimelineEvent(
                    itemId = "album:$id",
                    sectionId = defaultSectionId,
                    itemType = LibraryItemType.ALBUM,
                    metadataState = "updated",
                )
        }
        dto.song.orEmpty().forEach { id ->
            events +=
                MediaServerEvent.TimelineEvent(
                    itemId = "track:$id",
                    sectionId = defaultSectionId,
                    itemType = LibraryItemType.TRACK,
                    metadataState = "updated",
                )
        }
        val hasWildcardAll =
            when (val allElem = dto.all) {
                is JsonPrimitive -> allElem.isString && allElem.content.isNotBlank()
                is JsonArray -> allElem.isNotEmpty()
                else -> false
            }
        if (events.isEmpty() && hasWildcardAll) {
            events +=
                MediaServerEvent.TimelineEvent(
                    itemId = "*",
                    sectionId = defaultSectionId,
                    itemType = null,
                    metadataState = "updated",
                )
        }
        return events
    }

    private fun parseServerStart(data: String): List<MediaServerEvent> {
        val dto = Either.catch { MiruJson.decodeFromString<NavidromeServerStartEventDto>(data) }.getOrNull()
            ?: return emptyList()
        return listOf(
            MediaServerEvent.ActivityEvent(
                uuid = "navidrome-server-start",
                event = "started",
                type = "server.start",
                title = "Navidrome server started",
                subtitle = dto.version?.trim()?.takeIf { it.isNotEmpty() },
            ),
        )
    }

    private fun parseNowPlayingCount(data: String): List<MediaServerEvent> {
        Either.catch { MiruJson.decodeFromString<NavidromeNowPlayingCountEventDto>(data) }.getOrNull()
            ?: return emptyList()
        return listOf(
            MediaServerEvent.PlayingEvent(
                sessionKey = "navidrome-now-playing-count",
                state = PlaybackState.PLAYING,
            ),
        )
    }
}

/** Opens a single Navidrome `/api/events` SSE stream. */
fun interface NavidromeSseConnector {
    suspend fun connect(
        onConnected: suspend () -> Unit,
        onFrame: suspend (NavidromeSseFrame) -> Unit,
    )
}

class KtorNavidromeSseConnector(
    private val httpClient: HttpClient,
    private val authSession: NavidromeAuthSession,
    private val readTimeout: Duration = DEFAULT_SSE_READ_TIMEOUT,
) : NavidromeSseConnector {
    private val eventsUrl: String = "${authSession.normalizedBaseUrl}$EVENTS_SSE_PATH"
    private val allowedOrigins: Set<ServerOrigin> = navidromeAllowedRestOrigins(authSession.normalizedBaseUrl)

    private data class SseLineRead(
        val line: String?,
    )

    override suspend fun connect(
        onConnected: suspend () -> Unit,
        onFrame: suspend (NavidromeSseFrame) -> Unit,
    ) {
        validateHttpOriginBeforeCredentials(eventsUrl, allowedOrigins)?.let { violation ->
            throw IllegalStateException(authSession.sanitize(violation.message.orEmpty()))
        }
        val initialLease =
            authSession.currentJwtLease().fold(
                ifLeft = { err -> throw mapJwtError(err) },
                ifRight = { it },
            )
        val needsRetry =
            openAndStream(
                lease = initialLease,
                allowUnauthorizedRetry = true,
                onConnected = onConnected,
                onFrame = onFrame,
            )
        if (needsRetry) {
            val refreshedLease =
                authSession.refreshJwtAfterUnauthorized(initialLease).fold(
                    ifLeft = { err -> throw mapJwtError(err) },
                    ifRight = { it },
                )
            openAndStream(
                lease = refreshedLease,
                allowUnauthorizedRetry = false,
                onConnected = onConnected,
                onFrame = onFrame,
            )
        }
    }

    private suspend fun openAndStream(
        lease: NavidromeJwtLease,
        allowUnauthorizedRetry: Boolean,
        onConnected: suspend () -> Unit,
        onFrame: suspend (NavidromeSseFrame) -> Unit,
    ): Boolean {
        var retryWithFreshJwt = false
        httpClient
            .prepareGet(eventsUrl) {
                header(HttpHeaders.Accept, ContentType.Text.EventStream.toString())
                header(HttpHeaders.CacheControl, "no-cache")
                header(NAVIDROME_AUTH_HEADER, "Bearer ${lease.jwt}")
            }.execute { response ->
                if (response.status == HttpStatusCode.Unauthorized && allowUnauthorizedRetry) {
                    retryWithFreshJwt = true
                    return@execute
                }
                if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                    if (response.status == HttpStatusCode.Unauthorized) {
                        authSession.invalidateJwt(lease.jwt)
                    }
                    throw NavidromeSseAuthRejectedException(
                        statusCode = response.status.value,
                        message = "Navidrome rejected SSE connection (HTTP ${response.status.value})",
                    )
                }
                if (!response.status.isSuccess()) {
                    throw IllegalStateException("Navidrome SSE returned HTTP ${response.status.value}")
                }
                validateEventStreamResponse(response)
                authSession.captureRotatedToken(response, usedJwt = lease.jwt, usedGeneration = lease.generation)
                onConnected()
                streamFrames(response, onFrame)
            }
        return retryWithFreshJwt
    }

    private fun validateEventStreamResponse(response: HttpResponse) {
        val contentType = response.contentType()
        if (contentType == null || !contentType.match(ContentType.Text.EventStream)) {
            val actual = contentType?.withoutParameters()?.toString() ?: "missing"
            throw IllegalStateException("Navidrome SSE returned unexpected Content-Type '$actual'")
        }
    }

    private suspend fun streamFrames(
        response: HttpResponse,
        onFrame: suspend (NavidromeSseFrame) -> Unit,
    ) {
        val channel = response.bodyAsChannel()
        var currentEvent: String? = null
        val dataLines = mutableListOf<String>()
        var frameChars = 0
        var frameOverflowed = false
        while (true) {
            val lineRead =
                try {
                    withTimeoutOrNull(readTimeout) {
                        SseLineRead(channel.readLineStrict(MAX_SSE_LINE_CHARS))
                    }
                } catch (_: EOFException) {
                    // Stream closed mid-line: discard incomplete trailing frame per WHATWG SSE spec.
                    break
                } ?: throw IOException("Navidrome SSE stream timed out after $readTimeout")
            val line = lineRead.line ?: break
            if (line.isEmpty()) {
                if (!frameOverflowed) {
                    dispatchFrame(currentEvent, dataLines, onFrame)
                }
                currentEvent = null
                dataLines.clear()
                frameChars = 0
                frameOverflowed = false
            } else if (!line.startsWith(":")) {
                val colon = line.indexOf(':')
                val field = if (colon >= 0) line.substring(0, colon) else line
                val rawVal = if (colon >= 0) line.substring(colon + 1) else ""
                val value = if (rawVal.startsWith(" ")) rawVal.substring(1) else rawVal
                when (field) {
                    "event" -> currentEvent = value
                    "data" -> {
                        frameChars += value.length
                        if (frameChars <= MAX_SSE_FRAME_CHARS) {
                            dataLines += value
                        } else {
                            frameOverflowed = true
                            dataLines.clear()
                        }
                    }
                }
            }
        }
        // Per WHATWG SSE spec, do not dispatch an incomplete trailing frame on EOF without a blank-line terminator.
    }

    private fun mapJwtError(err: MiruError): Exception =
        if (err is MiruError.UpstreamAuthError) {
            NavidromeSseAuthRejectedException(
                statusCode = HttpStatusCode.Unauthorized.value,
                message = authSession.sanitize(err.message),
            )
        } else {
            IOException(authSession.sanitize(err.message))
        }

    private suspend fun dispatchFrame(
        eventName: String?,
        dataLines: List<String>,
        onFrame: suspend (NavidromeSseFrame) -> Unit,
    ) {
        if (dataLines.isEmpty()) return
        onFrame(
            NavidromeSseFrame(
                event = eventName?.ifBlank { "message" } ?: "message",
                data = dataLines.joinToString("\n"),
            ),
        )
    }
}

/**
 * [MediaServerNotificationSource] consuming Navidrome's `/api/events` SSE endpoint
 * with exponential [BackoffPolicy], [ConnectionState] transitions, and strict token redaction.
 */
class NavidromeNotificationListener(
    private val connector: NavidromeSseConnector,
    private val scope: CoroutineScope,
    private val backoff: BackoffPolicy = BackoffPolicy(),
    private val random: Random = Random.Default,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val sanitizer: (String) -> String = { UrlRedactor.sanitizeErrorText(it) },
    private val defaultSectionIdProvider: () -> String? = { null },
) : MediaServerNotificationSource {
    private val logger = LoggerFactory.getLogger(NavidromeNotificationListener::class.java)
    private val lock = Any()
    private var job: Job? = null

    private val _events =
        MutableSharedFlow<MediaServerEvent>(
            extraBufferCapacity = SSE_EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    override val events: SharedFlow<MediaServerEvent> = _events.asSharedFlow()

    private val _reconnected =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val reconnected: Flow<Unit> = _reconnected.asSharedFlow()

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _state.asStateFlow()

    private val wakeupChannel = Channel<Unit>(Channel.CONFLATED)

    override fun wakeUp() {
        if (_state.value is ConnectionState.Backoff) {
            wakeupChannel.trySend(Unit)
        }
    }

    override fun start(): Job =
        synchronized(lock) {
            job?.takeIf { it.isActive }
                ?: scope.launch(CoroutineName("navidrome-sse-listener")) { runLoop() }.also { job = it }
        }

    override suspend fun stop() {
        val current = synchronized(lock) { job.also { job = null } }
        current?.cancelAndJoin()
        val stillStopped = synchronized(lock) { job == null }
        if (stillStopped) {
            transition(ConnectionState.Stopped, reason = "stopped")
        }
    }

    private suspend fun runLoop() {
        var failures = 0
        var everConnected = false
        while (currentCoroutineContext().isActive) {
            transition(ConnectionState.Connecting(failures + 1), reason = "connecting")
            var connectedAt: TimeMark? = null

            val failure =
                Either
                    .catch {
                        connector.connect(
                            onConnected = {
                                connectedAt = timeSource.markNow()
                                transition(ConnectionState.Connected, reason = "connected")
                                if (everConnected) {
                                    _reconnected.tryEmit(Unit)
                                }
                                everConnected = true
                            },
                            onFrame = { frame ->
                                NavidromeSseParser.parse(frame, defaultSectionIdProvider()).forEach { event ->
                                    _events.tryEmit(event)
                                }
                            },
                        )
                    }.fold(
                        ifLeft = { err ->
                            if (err is CancellationException) throw err
                            err
                        },
                        ifRight = { null },
                    )

            currentCoroutineContext().ensureActive()

            val authFailure = failure is NavidromeSseAuthRejectedException
            // Base stability solely on connection duration (not receivedFrame) so an immediate
            // serverStart hello followed by instant disconnect still backs off exponentially.
            val stable = connectedAt?.let { it.elapsedNow() >= backoff.resetAfter } == true
            failures = if (stable) 1 else failures + 1
            val delay = if (authFailure) backoff.max else backoff.delayFor(failures, random)
            val reason =
                sanitizer(
                    failure?.message?.takeIf { it.isNotBlank() }
                        ?: failure?.let { it::class.simpleName }
                        ?: "SSE stream closed",
                )

            if (authFailure) {
                logger.error(
                    "Navidrome SSE authentication failed {} {}",
                    kv("navidrome.sse.state", "auth_error"),
                    kv("reason", reason),
                )
            }

            while (wakeupChannel.tryReceive().isSuccess) {
                // drain stale wakeups
            }
            transition(ConnectionState.Backoff(failures, delay), reason = reason)
            val woken = withTimeoutOrNull(delay) { wakeupChannel.receive() } != null
            if (woken) {
                failures = 0
            }
        }
    }

    private fun transition(
        state: ConnectionState,
        reason: String,
    ) {
        _state.value = state
        val name =
            when (state) {
                is ConnectionState.Disconnected -> "disconnected"
                is ConnectionState.Connecting -> "connecting"
                is ConnectionState.Connected -> "connected"
                is ConnectionState.Backoff -> "backoff"
                is ConnectionState.Stopped -> "stopped"
            }
        val attempt =
            when (state) {
                is ConnectionState.Connecting -> state.attempt
                is ConnectionState.Backoff -> state.attempt
                else -> null
            }
        val delayMs = (state as? ConnectionState.Backoff)?.delay?.inWholeMilliseconds
        val event = if (state is ConnectionState.Backoff && attempt != 0) logger.atWarn() else logger.atInfo()
        event
            .setMessage("Navidrome SSE state change {} {} {} {}")
            .addArgument(kv("navidrome.sse.state", name))
            .addArgument(kv("attempt", attempt))
            .addArgument(kv("delayMs", delayMs))
            .addArgument(kv("reason", sanitizer(reason)))
            .log()
    }
}
