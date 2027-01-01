package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

private const val MAX_ENDPOINT_NAME_LENGTH = 120
private const val MAX_SOURCE_INSTANCE_ID_LENGTH = 128
private const val MAX_EVENT_LABEL_LENGTH = 64
private const val MIN_CUSTOM_SECRET_LENGTH = 16
private const val MAX_CUSTOM_SECRET_LENGTH = 512
private const val ASCII_SPACE = 0x20
private const val ASCII_PRINTABLE_MIN = 0x21
private const val ASCII_PRINTABLE_MAX = 0x7E
private const val ASCII_DEL = 0x7F

private val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
private val SOURCE_TYPE_REGEX = Regex("^[a-z0-9_-]{1,32}$")
private val HEADER_TOKEN_NAME_REGEX = Regex("^[a-z0-9-]{3,64}$")

private val RESERVED_HEADER_TOKEN_NAMES: Set<String> =
    setOf(
        "authorization",
        "cookie",
        "host",
        "content-type",
        "content-length",
        "content-encoding",
        "transfer-encoding",
        "origin",
        "referer",
        "forwarded",
        "proxy-authorization",
        "x-real-ip",
        "x-api-key",
        "x-silo-signature",
    )

internal fun isValidInboundEndpointId(raw: String): Boolean = UUID_REGEX.matches(raw)

internal fun validateInboundEndpointName(raw: String): Either<MiruError.ValidationError, String> =
    either {
        val trimmed = raw.trim()
        ensure(
            trimmed.isNotEmpty() &&
                trimmed.length <= MAX_ENDPOINT_NAME_LENGTH &&
                raw.none(::isControlChar),
        ) {
            MiruError.ValidationError(
                message = "Invalid inbound webhook endpoint name",
                fieldErrors = mapOf("name" to "must be 1..$MAX_ENDPOINT_NAME_LENGTH characters without control characters"),
            )
        }
        trimmed
    }

internal fun validateInboundClassifierKey(
    raw: String,
    knownClassifierKeys: Set<String>,
): Either<MiruError.ValidationError, String> =
    either {
        val normalized = raw.trim().lowercase(Locale.ROOT)
        ensure(normalized in knownClassifierKeys) {
            MiruError.ValidationError(
                message = "Unknown inbound webhook classifier '$raw'",
                fieldErrors = mapOf("classifierKey" to "must be one of: ${knownClassifierKeys.sorted().joinToString()}"),
            )
        }
        normalized
    }

internal fun validateInboundSourceBinding(
    rawSourceType: String?,
    rawSourceInstanceId: String?,
): Either<MiruError.ValidationError, Pair<String?, String?>> =
    either {
        val sourceType = rawSourceType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val sourceInstanceId = rawSourceInstanceId?.trim()?.takeIf { it.isNotEmpty() }
        if (sourceType == null && sourceInstanceId == null) {
            return@either null to null
        }
        ensure(sourceType != null && sourceInstanceId != null) {
            val missingField = if (sourceType == null) "sourceType" else "sourceInstanceId"
            MiruError.ValidationError(
                message = "sourceType and sourceInstanceId must either both be set or both be omitted",
                fieldErrors = mapOf(missingField to "must be provided together with its paired source field"),
            )
        }
        ensure(SOURCE_TYPE_REGEX.matches(sourceType)) {
            MiruError.ValidationError(
                message = "Invalid sourceType '$sourceType'",
                fieldErrors = mapOf("sourceType" to "must match ^[a-z0-9_-]{1,32}$"),
            )
        }
        ensure(sourceInstanceId.length <= MAX_SOURCE_INSTANCE_ID_LENGTH && sourceInstanceId.none(::isControlChar)) {
            MiruError.ValidationError(
                message = "Invalid sourceInstanceId",
                fieldErrors =
                    mapOf(
                        "sourceInstanceId" to
                            "must be 1..$MAX_SOURCE_INSTANCE_ID_LENGTH characters without control characters",
                    ),
            )
        }
        sourceType to sourceInstanceId
    }

internal fun validateInboundAllowedTopics(
    rawTopics: List<InboundWebhookTopic>,
): Either<MiruError.ValidationError, Set<InboundWebhookTopic>> =
    either {
        ensure(rawTopics.isNotEmpty()) {
            MiruError.ValidationError(
                message = "At least one allowed topic is required",
                fieldErrors = mapOf("allowedTopics" to "must contain at least one topic"),
            )
        }
        rawTopics.toCollection(LinkedHashSet())
    }

internal fun validateInboundAuthHeaderForMode(
    authMode: InboundWebhookAuthMode,
    rawHeaderName: String?,
): Either<MiruError.ValidationError, String?> =
    either {
        val cleaned = rawHeaderName?.trim()?.takeIf { it.isNotEmpty() }
        when (authMode) {
            InboundWebhookAuthMode.HEADER_TOKEN -> {
                ensure(cleaned != null) {
                    MiruError.ValidationError(
                        message = "authHeaderName is required for header_token auth mode",
                        fieldErrors = mapOf("authHeaderName" to "is required when authMode is header_token"),
                    )
                }
                validateInboundHeaderTokenName(cleaned).bind()
            }

            InboundWebhookAuthMode.BEARER_TOKEN,
            InboundWebhookAuthMode.HMAC_SHA256,
            -> {
                ensure(cleaned == null) {
                    MiruError.ValidationError(
                        message = "authHeaderName must not be set for ${authMode.wireValue} auth mode",
                        fieldErrors = mapOf("authHeaderName" to "only allowed when authMode is header_token"),
                    )
                }
                null
            }
        }
    }

internal fun validateInboundHeaderTokenName(raw: String): Either<MiruError.ValidationError, String> =
    either {
        val normalized = raw.trim().lowercase(Locale.ROOT)
        ensure(HEADER_TOKEN_NAME_REGEX.matches(normalized)) {
            MiruError.ValidationError(
                message = "Invalid authHeaderName '$raw'",
                fieldErrors = mapOf("authHeaderName" to "must match ^[a-z0-9-]{3,64}$ (ASCII letters, digits, hyphens)"),
            )
        }
        ensure(!isReservedInboundHeaderName(normalized)) {
            MiruError.ValidationError(
                message = "Header name '$normalized' is reserved and cannot be used for header_token auth",
                fieldErrors = mapOf("authHeaderName" to "header '$normalized' is reserved"),
            )
        }
        normalized
    }

internal fun isReservedInboundHeaderName(normalizedLower: String): Boolean =
    normalizedLower in RESERVED_HEADER_TOKEN_NAMES ||
        normalizedLower.startsWith("x-forwarded-") ||
        normalizedLower.startsWith("x-miru-")

internal fun validateInboundHmacSchemeForMode(
    authMode: InboundWebhookAuthMode,
    hmacScheme: InboundWebhookHmacScheme?,
): Either<MiruError.ValidationError, InboundWebhookHmacScheme> =
    either {
        val resolved = hmacScheme ?: InboundWebhookHmacScheme.MIRU_V1
        if (authMode != InboundWebhookAuthMode.HMAC_SHA256) {
            ensure(resolved == InboundWebhookHmacScheme.MIRU_V1) {
                MiruError.ValidationError(
                    message = "hmacScheme is only supported for hmac_sha256 auth mode",
                    fieldErrors = mapOf("hmacScheme" to "cannot be set to ${resolved.wireValue} for ${authMode.wireValue} endpoints"),
                )
            }
        }
        resolved
    }

internal fun validateInboundCustomSecret(
    authMode: InboundWebhookAuthMode,
    rawSecret: String?,
): Either<MiruError.ValidationError, String?> =
    either {
        val trimmed = rawSecret?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
        ensure(authMode == InboundWebhookAuthMode.HMAC_SHA256) {
            MiruError.ValidationError(
                message = "Custom signingSecret is only supported for hmac_sha256 auth mode",
                fieldErrors = mapOf("signingSecret" to "only supported when authMode is hmac_sha256"),
            )
        }
        ensure(
            trimmed.length in MIN_CUSTOM_SECRET_LENGTH..MAX_CUSTOM_SECRET_LENGTH &&
                trimmed.all { it.code in ASCII_PRINTABLE_MIN..ASCII_PRINTABLE_MAX },
        ) {
            MiruError.ValidationError(
                message = "Invalid signingSecret",
                fieldErrors =
                    mapOf(
                        "signingSecret" to
                            "must be $MIN_CUSTOM_SECRET_LENGTH..$MAX_CUSTOM_SECRET_LENGTH printable ASCII characters without spaces",
                    ),
            )
        }
        trimmed
    }

internal fun sanitizeInboundEventLabel(raw: String?): String? {
    if (raw == null) return null
    val cleaned =
        raw
            .trim()
            .filterNot(::isControlChar)
            .take(MAX_EVENT_LABEL_LENGTH)
            .trim()
    return cleaned.takeIf { it.isNotEmpty() }
}

private fun isControlChar(ch: Char): Boolean = ch.code < ASCII_SPACE || ch.code == ASCII_DEL
