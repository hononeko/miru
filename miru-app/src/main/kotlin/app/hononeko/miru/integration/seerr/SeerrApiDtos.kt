package app.hononeko.miru.integration.seerr

import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaRequest
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.ExternalMediaRequester
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.SeerrWebhookAgentSettings
import app.hononeko.miru.integration.SeerrWebhookCustomHeader
import arrow.core.Either
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import java.time.OffsetDateTime

internal val SeerrJson: Json =
    Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

internal val SeerrRequestJson: Json =
    Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

@Serializable
internal data class SeerrStatusDto(
    val version: String? = null,
)

@Serializable
internal data class SeerrErrorMessageDto(
    val message: String? = null,
)

@Serializable
internal data class SeerrWebhookCustomHeaderDto(
    val key: String = "",
    val value: String = "",
) {
    override fun toString(): String = "SeerrWebhookCustomHeaderDto(key=$key, value=***)"
}

@Serializable
internal data class SeerrWebhookAgentOptionsDto(
    val webhookUrl: String? = null,
    val authHeader: String? = null,
    val jsonPayload: JsonElement? = null,
    val customHeaders: List<SeerrWebhookCustomHeaderDto> = emptyList(),
    val supportVariables: Boolean = false,
) {
    override fun toString(): String =
        "SeerrWebhookAgentOptionsDto(webhookUrl=${if (webhookUrl.isNullOrBlank()) "" else "***"}, " +
            "authHeader=${if (authHeader.isNullOrBlank()) "" else "***"}, " +
            "hasJsonPayload=${jsonPayload != null && jsonPayload !is JsonNull}, " +
            "customHeaders=${customHeaders.size}, supportVariables=$supportVariables)"
}

@Serializable
internal data class SeerrWebhookAgentDto(
    val enabled: Boolean = false,
    val embedPoster: Boolean = false,
    val types: Int = 0,
    val options: SeerrWebhookAgentOptionsDto = SeerrWebhookAgentOptionsDto(),
) {
    override fun toString(): String =
        "SeerrWebhookAgentDto(enabled=$enabled, embedPoster=$embedPoster, types=$types, options=$options)"
}

@Serializable
internal data class SeerrWebhookAgentOptionsRequestDto(
    val webhookUrl: String = "",
    val authHeader: String = "",
    val jsonPayload: String = "{}",
    val customHeaders: List<SeerrWebhookCustomHeaderDto> = emptyList(),
    val supportVariables: Boolean = false,
) {
    override fun toString(): String =
        "SeerrWebhookAgentOptionsRequestDto(webhookUrl=${if (webhookUrl.isBlank()) "" else "***"}, " +
            "authHeader=${if (authHeader.isBlank()) "" else "***"}, " +
            "customHeaders=${customHeaders.size}, supportVariables=$supportVariables)"
}

@Serializable
internal data class SeerrWebhookAgentRequestDto(
    val enabled: Boolean = false,
    val embedPoster: Boolean = false,
    val types: Int = 0,
    val options: SeerrWebhookAgentOptionsRequestDto = SeerrWebhookAgentOptionsRequestDto(),
) {
    override fun toString(): String =
        "SeerrWebhookAgentRequestDto(enabled=$enabled, embedPoster=$embedPoster, types=$types, options=$options)"
}

internal fun SeerrWebhookAgentDto.toDomain(): SeerrWebhookAgentSettings {
    val decodedPayload =
        when (val raw = options.jsonPayload) {
            null, JsonNull -> ""
            is JsonPrimitive -> if (raw.isString) raw.content else raw.contentOrNull.orEmpty()
            is JsonObject -> raw.toString()
            else -> raw.toString()
        }
    return SeerrWebhookAgentSettings(
        enabled = enabled,
        embedPoster = embedPoster,
        types = types,
        webhookUrl = options.webhookUrl?.trim().orEmpty(),
        authHeader = options.authHeader?.trim().orEmpty(),
        jsonPayload = decodedPayload,
        customHeaders =
            options.customHeaders.mapNotNull { header ->
                val trimmedKey = header.key.trim()
                if (trimmedKey.isEmpty()) null else SeerrWebhookCustomHeader(key = trimmedKey, value = header.value)
            },
        supportVariables = options.supportVariables,
    )
}

internal fun SeerrWebhookAgentSettings.toRequestDto(doubleEncodeJsonPayload: Boolean = false): SeerrWebhookAgentRequestDto {
    val wirePayload =
        if (doubleEncodeJsonPayload) {
            SeerrRequestJson.encodeToString(String.serializer(), jsonPayload)
        } else {
            jsonPayload
        }
    return SeerrWebhookAgentRequestDto(
        enabled = enabled,
        embedPoster = embedPoster,
        types = types,
        options =
            SeerrWebhookAgentOptionsRequestDto(
                webhookUrl = webhookUrl,
                authHeader = authHeader,
                jsonPayload = wirePayload,
                customHeaders = customHeaders.map { SeerrWebhookCustomHeaderDto(key = it.key, value = it.value) },
                supportVariables = supportVariables,
            ),
    )
}

@Serializable
internal data class SeerrRequestsPageDto(
    val pageInfo: SeerrPageInfoDto? = null,
    val results: List<SeerrRequestDto> = emptyList(),
)

@Serializable
internal data class SeerrPageInfoDto(
    val pages: Int = 0,
    val pageSize: Int = 0,
    val results: Int = 0,
    val page: Int = 1,
)

@Serializable
internal data class SeerrRequestSeasonDto(
    val seasonNumber: Int? = null,
)

@Serializable
internal data class SeerrRequestDto(
    val id: Long,
    val status: Int = 0,
    val type: String? = null,
    val is4k: Boolean = false,
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val seasons: List<SeerrRequestSeasonDto> = emptyList(),
    val media: SeerrRequestMediaDto? = null,
    val requestedBy: SeerrRequestUserDto? = null,
)

@Serializable
internal data class SeerrRequestMediaDto(
    val id: Long? = null,
    val mediaType: String? = null,
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val status: Int = 1,
    val status4k: Int = 1,
    val ratingKey: String? = null,
    val ratingKey4k: String? = null,
    val jellyfinMediaId: String? = null,
    val jellyfinMediaId4k: String? = null,
    val mediaAddedAt: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

@Serializable
internal data class SeerrRequestUserDto(
    val id: Long? = null,
    val email: String? = null,
    val username: String? = null,
    val plexUsername: String? = null,
    val jellyfinUsername: String? = null,
    val displayName: String? = null,
    val plexId: JsonPrimitive? = null,
    val jellyfinUserId: String? = null,
)

private const val SEERR_REQ_PENDING = 1
private const val SEERR_REQ_APPROVED = 2
private const val SEERR_REQ_DECLINED = 3
private const val SEERR_REQ_FAILED = 4
private const val SEERR_REQ_COMPLETED = 5

private const val SEERR_MEDIA_UNKNOWN = 1
private const val SEERR_MEDIA_PENDING = 2
private const val SEERR_MEDIA_PROCESSING = 3
private const val SEERR_MEDIA_PARTIALLY_AVAILABLE = 4
private const val SEERR_MEDIA_AVAILABLE = 5
private const val SEERR_MEDIA_DELETED = 6

internal fun mapSeerrRequestStatus(code: Int): ExternalRequestStatus =
    when (code) {
        SEERR_REQ_PENDING -> ExternalRequestStatus.PENDING
        SEERR_REQ_APPROVED -> ExternalRequestStatus.APPROVED
        SEERR_REQ_DECLINED -> ExternalRequestStatus.DECLINED
        SEERR_REQ_FAILED -> ExternalRequestStatus.FAILED
        SEERR_REQ_COMPLETED -> ExternalRequestStatus.COMPLETED
        else -> ExternalRequestStatus.UNKNOWN
    }

internal fun mapSeerrMediaStatus(code: Int): ExternalMediaAvailabilityStatus =
    when (code) {
        SEERR_MEDIA_UNKNOWN -> ExternalMediaAvailabilityStatus.UNKNOWN
        SEERR_MEDIA_PENDING -> ExternalMediaAvailabilityStatus.PENDING
        SEERR_MEDIA_PROCESSING -> ExternalMediaAvailabilityStatus.PROCESSING
        SEERR_MEDIA_PARTIALLY_AVAILABLE -> ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
        SEERR_MEDIA_AVAILABLE -> ExternalMediaAvailabilityStatus.AVAILABLE
        SEERR_MEDIA_DELETED -> ExternalMediaAvailabilityStatus.DELETED
        else -> ExternalMediaAvailabilityStatus.UNKNOWN
    }

internal fun SeerrRequestsPageDto.toExternalMediaRequestPage(): ExternalMediaRequestPage =
    ExternalMediaRequestPage(
        page = pageInfo?.page ?: 1,
        totalPages = pageInfo?.pages ?: 0,
        totalResults = pageInfo?.results ?: results.size,
        results = results.mapNotNull { it.toExternalMediaRequest() },
    )

internal fun SeerrRequestDto.toExternalMediaRequest(): ExternalMediaRequest? {
    val resolvedType =
        ExternalMediaType.parse(type)
            ?: ExternalMediaType.parse(media?.mediaType)
            ?: return null

    val effectiveMediaStatus =
        if (is4k) {
            mapSeerrMediaStatus(media?.status4k ?: SEERR_MEDIA_UNKNOWN)
        } else {
            mapSeerrMediaStatus(media?.status ?: SEERR_MEDIA_UNKNOWN)
        }
    val requestedAtMs =
        parseSeerrTimestampMs(createdAt)
            ?: parseSeerrTimestampMs(updatedAt)
            ?: 0L
    val updatedAtMs = parseSeerrTimestampMs(updatedAt)
    val availableAtMs =
        when (effectiveMediaStatus) {
            ExternalMediaAvailabilityStatus.AVAILABLE,
            ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE,
            -> parseSeerrTimestampMs(media?.mediaAddedAt) ?: parseSeerrTimestampMs(media?.updatedAt)
            else -> null
        }

    return ExternalMediaRequest(
        requestId = id,
        status = mapSeerrRequestStatus(status),
        mediaStatus = effectiveMediaStatus,
        is4k = is4k,
        mediaType = resolvedType,
        tmdbId = media?.tmdbId?.takeIf { it > 0L },
        tvdbId = media?.tvdbId?.takeIf { it > 0L },
        ratingKey = media?.ratingKey.trimmedOrNull(),
        ratingKey4k = media?.ratingKey4k.trimmedOrNull(),
        jellyfinMediaId = media?.jellyfinMediaId.trimmedOrNull(),
        jellyfinMediaId4k = media?.jellyfinMediaId4k.trimmedOrNull(),
        requester = requestedBy.toExternalRequester(),
        requestedAtMs = requestedAtMs,
        availableAtMs = availableAtMs,
        updatedAtMs = updatedAtMs,
    )
}

internal fun parseSeerrTimestampMs(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return Either
        .catch { Instant.parse(trimmed).toEpochMilli() }
        .getOrNull()
        ?: Either
            .catch { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }
            .getOrNull()
}

private fun SeerrRequestUserDto?.toExternalRequester(): ExternalMediaRequester {
    if (this == null) return ExternalMediaRequester()
    val resolvedDisplayName =
        displayName.trimmedOrNull()
            ?: username.trimmedOrNull()
            ?: plexUsername.trimmedOrNull()
            ?: jellyfinUsername.trimmedOrNull()
            ?: email.trimmedOrNull()
    return ExternalMediaRequester(
        externalUserId = id,
        plexId = plexId.toNormalizedString(),
        jellyfinUserId = jellyfinUserId.trimmedOrNull(),
        email = email.trimmedOrNull(),
        displayName = resolvedDisplayName,
    )
}

private fun JsonPrimitive?.toNormalizedString(): String? =
    if (this == null || this is JsonNull) {
        null
    } else {
        content.trimmedOrNull()
    }

private fun String?.trimmedOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)
