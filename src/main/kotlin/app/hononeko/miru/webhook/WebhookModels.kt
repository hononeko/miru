package app.hononeko.miru.webhook

import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.WebhookEventType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

@Serializable
data class WebhookServerPayload(
    val id: String,
    val name: String? = null,
    val externalUrl: String? = null,
)

@Serializable
data class WebhookUserPayload(
    val id: String,
    val username: String,
    val displayName: String? = null,
)

@Serializable
data class WebhookSessionPayload(
    val sessionKey: String,
    val sessionId: String? = null,
    val state: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String? = null,
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val transcodeVideoCodec: String? = null,
    val hwTranscode: Boolean = false,
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val bandwidthKbps: Int? = null,
)

@Serializable
data class WebhookPayload(
    val schemaVersion: Int = SCHEMA_VERSION,
    val event: String,
    val eventId: String,
    val timestamp: String,
    val server: WebhookServerPayload? = null,
    val user: WebhookUserPayload? = null,
    val session: WebhookSessionPayload? = null,
    val details: JsonObject = JsonObject(emptyMap()),
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

fun buildTestWebhookPayload(
    server: WebhookServerPayload?,
    nowMs: Long,
    eventId: String = UUID.randomUUID().toString(),
): WebhookPayload =
    WebhookPayload(
        event = WebhookEventType.TEST_EVENT_KEY,
        eventId = eventId,
        timestamp = Instant.ofEpochMilli(nowMs).toString(),
        server = server,
        details =
            buildJsonObject {
                put("message", "Test webhook delivery from Miru")
            },
    )

fun ServerSummary.toWebhookServerPayload(): WebhookServerPayload =
    WebhookServerPayload(
        id = id,
        name = name,
        externalUrl = externalUrl,
    )

fun ActiveSessionRecord.toWebhookSessionPayload(): WebhookSessionPayload =
    WebhookSessionPayload(
        sessionKey = sessionKey,
        sessionId = sessionId,
        state = state,
        mediaType = media.mediaType,
        title = media.title,
        grandparentTitle = media.grandparentTitle,
        streamDecision = streamTech.streamDecision,
        videoDecision = streamTech.videoDecision,
        audioDecision = streamTech.audioDecision,
        videoResolution = streamTech.videoResolution,
        videoCodec = streamTech.videoCodec,
        transcodeVideoCodec = streamTech.transcodeVideoCodec,
        hwTranscode = streamTech.hwTranscode,
        playerName = player.playerName,
        playerPlatform = player.playerPlatform,
        bandwidthKbps = streamTech.bandwidthKbps,
    )

fun toWatchedWebhookSessionPayload(
    session: ActiveSessionRecord,
    history: PlaybackHistoryRecord,
): WebhookSessionPayload =
    WebhookSessionPayload(
        sessionKey = session.sessionKey,
        sessionId = session.sessionId,
        state = "stopped",
        mediaType = history.media.mediaType,
        title = history.media.title,
        grandparentTitle = history.media.grandparentTitle,
        streamDecision = history.streamTech.streamDecision,
        videoDecision = history.streamTech.videoDecision,
        audioDecision = history.streamTech.audioDecision,
        videoResolution = history.streamTech.videoResolution,
        videoCodec = history.streamTech.videoCodec,
        transcodeVideoCodec = history.streamTech.transcodeVideoCodec,
        hwTranscode = history.streamTech.hwTranscode,
        playerName = history.player.playerName,
        playerPlatform = history.player.playerPlatform,
        bandwidthKbps = history.streamTech.bandwidthKbps,
    )

fun UserRecord.toWebhookUserPayload(): WebhookUserPayload =
    WebhookUserPayload(
        id = id,
        username = username,
        displayName = shownName,
    )
