package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.decodeFromJsonElement
import org.slf4j.LoggerFactory
import java.util.Locale

private const val MILLIS_PER_SECOND = 1_000L

sealed interface SiloWsParseResult {
    data class Hello(
        val requiresSubscribe: Boolean,
    ) : SiloWsParseResult

    data class SessionLifecycle(
        val event: MediaServerEvent.PlayingEvent,
    ) : SiloWsParseResult

    /** Cue from `snapshot` on `sessions` or `sessions.replaced` to re-read `GET /api/v2/admin/sessions`. */
    data object SessionsRefreshCue : SiloWsParseResult

    data class CatalogChanged(
        val event: MediaServerEvent.TimelineEvent,
    ) : SiloWsParseResult

    data object AccessChanged : SiloWsParseResult

    data class ServerError(
        val code: String?,
        val message: String?,
    ) : SiloWsParseResult

    data object Ignored : SiloWsParseResult
}

/**
 * Parses raw Silo `/api/v2/events/ws` JSON text frames into typed notification outcomes.
 */
object SiloNotificationParser {
    private val logger = LoggerFactory.getLogger(SiloNotificationParser::class.java)

    private const val PROVIDER = SiloMediaServerAdapter.PROVIDER_NAME
    const val CHANNEL_SESSIONS = "sessions"
    const val CHANNEL_CATALOG = "catalog"

    private const val TYPE_HELLO = "hello"
    private const val TYPE_SUBSCRIBED = "subscribed"
    private const val TYPE_SNAPSHOT = "snapshot"
    private const val TYPE_EVENT = "event"
    private const val TYPE_ACCESS_CHANGED = "access_changed"
    private const val TYPE_ERROR = "error"

    private const val EVENT_SESSIONS_REPLACED = "sessions.replaced"
    private const val EVENT_SESSION_STARTED = "session.started"
    private const val EVENT_SESSION_PAUSED = "session.paused"
    private const val EVENT_SESSION_RESUMED = "session.resumed"
    private const val EVENT_SESSION_STOPPED = "session.stopped"
    private const val EVENT_CATALOG_ITEM_CHANGED = "catalog.item.changed"

    fun parse(frame: String): Either<MiruError, SiloWsParseResult> {
        val envelope =
            try {
                MiruJson.decodeFromString<SiloWsInboundFrame>(frame)
            } catch (e: SerializationException) {
                return malformed(e)
            } catch (e: IllegalArgumentException) {
                return malformed(e)
            }

        return when (envelope.type?.trim()?.lowercase(Locale.ROOT)) {
            TYPE_HELLO ->
                SiloWsParseResult
                    .Hello(
                        requiresSubscribe = envelope.requiredAction?.trim().equals("subscribe", ignoreCase = true),
                    ).right()

            TYPE_ACCESS_CHANGED -> SiloWsParseResult.AccessChanged.right()

            TYPE_SNAPSHOT ->
                if (envelope.channel?.trim().equals(CHANNEL_SESSIONS, ignoreCase = true)) {
                    SiloWsParseResult.SessionsRefreshCue.right()
                } else {
                    SiloWsParseResult.Ignored.right()
                }

            TYPE_EVENT -> parseEvent(envelope)

            TYPE_ERROR ->
                SiloWsParseResult
                    .ServerError(
                        code = envelope.code?.trim()?.takeIf { it.isNotEmpty() },
                        message = envelope.message?.trim()?.takeIf { it.isNotEmpty() },
                    ).right()

            TYPE_SUBSCRIBED -> SiloWsParseResult.Ignored.right()

            else -> SiloWsParseResult.Ignored.right()
        }
    }

    private fun parseEvent(envelope: SiloWsInboundFrame): Either<MiruError, SiloWsParseResult> {
        val channel = envelope.channel?.trim()?.lowercase(Locale.ROOT)
        val eventName = envelope.event?.trim()?.lowercase(Locale.ROOT)
        return when (channel) {
            CHANNEL_SESSIONS -> parseSessionEvent(eventName, envelope)
            CHANNEL_CATALOG -> parseCatalogEvent(eventName, envelope)
            else -> SiloWsParseResult.Ignored.right()
        }
    }

    private fun parseSessionEvent(
        eventName: String?,
        envelope: SiloWsInboundFrame,
    ): Either<MiruError, SiloWsParseResult> {
        if (eventName == EVENT_SESSIONS_REPLACED) {
            return SiloWsParseResult.SessionsRefreshCue.right()
        }
        val stateFromEventName =
            when (eventName) {
                EVENT_SESSION_STARTED, EVENT_SESSION_RESUMED -> PlaybackState.PLAYING
                EVENT_SESSION_PAUSED -> PlaybackState.PAUSED
                EVENT_SESSION_STOPPED -> PlaybackState.STOPPED
                else -> return SiloWsParseResult.Ignored.right()
            }
        val data = envelope.data ?: return SiloWsParseResult.SessionsRefreshCue.right()
        val payload =
            try {
                MiruJson.decodeFromJsonElement<SiloWsSessionLifecycleDataDto>(data)
            } catch (e: SerializationException) {
                logger.debug("Malformed Silo session lifecycle payload: {}", e.message)
                return malformed(e)
            } catch (e: IllegalArgumentException) {
                logger.debug("Invalid Silo session lifecycle payload: {}", e.message)
                return malformed(e)
            }

        val sessionKey =
            payload.sessionId?.trim()?.takeIf { it.isNotEmpty() }
                ?: payload.session?.sessionId?.trim()?.takeIf { it.isNotEmpty() }
                ?: return SiloWsParseResult.SessionsRefreshCue.right()

        val state =
            when (payload.state?.trim()?.lowercase(Locale.ROOT)) {
                "playing" -> PlaybackState.PLAYING
                "paused" -> PlaybackState.PAUSED
                "stopped" -> PlaybackState.STOPPED
                else -> stateFromEventName
            }

        val ratingKey =
            payload.session?.mediaItemId?.trim()?.takeIf { it.isNotEmpty() }
                ?: payload.session?.mediaFileId?.trim()?.takeIf { it.isNotEmpty() }
                ?: payload.history?.mediaItemId?.trim()?.takeIf { it.isNotEmpty() }
                ?: payload.history?.mediaFileId?.trim()?.takeIf { it.isNotEmpty() }

        val viewOffsetMs =
            (payload.session?.positionSeconds ?: payload.history?.positionSeconds)
                ?.let { (it * MILLIS_PER_SECOND).toLong().coerceAtLeast(0L) }

        val clientIdentifier = payload.session?.deviceId?.trim()?.takeIf { it.isNotEmpty() }

        return SiloWsParseResult
            .SessionLifecycle(
                MediaServerEvent.PlayingEvent(
                    sessionKey = sessionKey,
                    ratingKey = ratingKey,
                    state = state,
                    viewOffsetMs = viewOffsetMs,
                    clientIdentifier = clientIdentifier,
                ),
            ).right()
    }

    private fun parseCatalogEvent(
        eventName: String?,
        envelope: SiloWsInboundFrame,
    ): Either<MiruError, SiloWsParseResult> {
        if (eventName != EVENT_CATALOG_ITEM_CHANGED) {
            return SiloWsParseResult.Ignored.right()
        }
        val data = envelope.data ?: return SiloWsParseResult.Ignored.right()
        return try {
            val changed = MiruJson.decodeFromJsonElement<SiloWsCatalogItemChangedDto>(data)
            val contentId = changed.contentId?.trim()?.takeIf { it.isNotEmpty() }
            val libraryId = changed.libraryId?.trim()?.takeIf { it.isNotEmpty() }
            if (contentId == null && libraryId == null) {
                SiloWsParseResult.Ignored.right()
            } else {
                SiloWsParseResult
                    .CatalogChanged(
                        MediaServerEvent.TimelineEvent(
                            itemId = contentId ?: libraryId.orEmpty(),
                            sectionId = libraryId,
                            metadataState = changed.change?.trim()?.takeIf { it.isNotEmpty() },
                        ),
                    ).right()
            }
        } catch (e: SerializationException) {
            logger.debug("Malformed Silo catalog change payload: {}", e.message)
            SiloWsParseResult.Ignored.right()
        } catch (e: IllegalArgumentException) {
            logger.debug("Invalid Silo catalog change payload: {}", e.message)
            SiloWsParseResult.Ignored.right()
        }
    }

    private fun malformed(e: Exception): Either<MiruError, SiloWsParseResult> =
        MiruError
            .UpstreamUnavailable(
                provider = PROVIDER,
                message = "Malformed Silo WebSocket frame",
                cause = e,
            ).left()
}
