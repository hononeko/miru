package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.CreatedRemoteWebhookChannel
import app.hononeko.miru.adapter.RemoteWebhookChannelCreateRequest
import app.hononeko.miru.adapter.RemoteWebhookChannelSummary
import app.hononeko.miru.adapter.RemoteWebhookTestResult
import app.hononeko.miru.adapter.ServerWebhookAutoConfigCapability
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.Instant

private const val SERVER_CHANNELS_PATH = "/api/v2/admin/notifications/server-channels"
private const val SERVER_CHANNELS_PAGE_LIMIT = 200
private const val MAX_SERVER_CHANNELS_PAGES = 5
private const val MAX_PROBLEM_DETAIL_LENGTH = 280
private const val SILO_SERVER_CHANNELS_SCOPE_DETAIL =
    "Silo API key lacks permission to manage server notification channels; switch to an unscoped " +
        "admin API key in Admin -> Servers, or configure the inbound webhook manually."
private const val SILO_PRIVATE_NETWORK_ACTIONABLE_DETAIL =
    "Silo rejected this webhook URL because it resolves to a private network. Use a public https:// URL, " +
        "or enable 'Allow webhooks to private addresses' under Settings -> Notifications " +
        "(/admin/settings/notifications) -> Personal webhooks -> Advanced in Silo."
private const val SILO_GENERIC_INVALID_CHANNEL_ACTIONABLE_DETAIL =
    "Silo rejected this webhook URL. Make sure the URL uses https:// and, if Miru is on a private network, " +
        "enable 'Allow webhooks to private addresses' under Settings -> Notifications " +
        "(/admin/settings/notifications) -> Personal webhooks -> Advanced in Silo."

@Serializable
internal data class SiloServerChannelCreateRequestDto(
    val name: String,
    val url: String,
    val type: String = "generic",
    val enabled: Boolean = true,
    @SerialName("notify_new_movies") val notifyNewMovies: Boolean = false,
    @SerialName("notify_new_episodes") val notifyNewEpisodes: Boolean = false,
    @SerialName("notify_new_audiobooks") val notifyNewAudiobooks: Boolean = false,
    @SerialName("notify_new_ebooks") val notifyNewEbooks: Boolean = false,
    @SerialName("notify_request_submitted") val notifyRequestSubmitted: Boolean = true,
    @SerialName("notify_request_approved") val notifyRequestApproved: Boolean = true,
    @SerialName("notify_request_declined") val notifyRequestDeclined: Boolean = true,
    @SerialName("notify_request_fulfilled") val notifyRequestFulfilled: Boolean = true,
)

@Serializable
internal data class SiloServerChannelCreatedDto(
    val id: String? = null,
    val name: String? = null,
    val type: String? = null,
    @SerialName("url_host") val urlHost: String? = null,
    @SerialName("signing_secret") val signingSecret: String? = null,
) {
    override fun toString(): String =
        "SiloServerChannelCreatedDto(id=$id, name=$name, type=$type, urlHost=$urlHost, signingSecret=***)"
}

@Serializable
internal data class SiloServerChannelDto(
    val id: String? = null,
    val name: String? = null,
    val type: String? = null,
    @SerialName("url_host") val urlHost: String? = null,
    val enabled: Boolean = false,
    @SerialName("consecutive_failures") val consecutiveFailures: Int = 0,
    @SerialName("disabled_reason") val disabledReason: String? = null,
    @SerialName("last_success_at") val lastSuccessAt: String? = null,
    @SerialName("last_failure_at") val lastFailureAt: String? = null,
    @SerialName("last_failure_status") val lastFailureStatus: Int? = null,
    @SerialName("last_failure_message") val lastFailureMessage: String? = null,
)

@Serializable
internal data class SiloServerChannelCollectionDto(
    val items: List<SiloServerChannelDto>? = null,
    val page: SiloPageInfoDto? = null,
)

@Serializable
internal data class SiloServerChannelSecretDto(
    @SerialName("signing_secret") val signingSecret: String? = null,
) {
    override fun toString(): String = "SiloServerChannelSecretDto(signingSecret=***)"
}

@Serializable
internal data class SiloServerChannelTestResultDto(
    val ok: Boolean = false,
    @SerialName("http_status") val httpStatus: Int? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    val message: String? = null,
)

@Serializable
private data class SiloProblemDto(
    val title: String? = null,
    val detail: String? = null,
    val errors: List<SiloProblemErrorDto>? = null,
)

@Serializable
private data class SiloProblemErrorDto(
    val location: String? = null,
    val code: String? = null,
    val detail: String? = null,
)

/**
 * [ServerWebhookAutoConfigCapability] targeting Silo's `ClassActingAdmin` server notification
 * channel API (`/api/v2/admin/notifications/server-channels`).
 *
 * Requires an unscoped Silo administrator API key; scoped `admin:monitor:read` keys receive `403`
 * and are surfaced cleanly as [UpstreamAuthReason.INSUFFICIENT_SCOPE].
 */
internal class SiloServerWebhookClient(
    private val baseUrl: String,
    private val sharedHttp: MediaServerHttpClient,
) : ServerWebhookAutoConfigCapability {
    override val classifierKey: String = SILO_CLASSIFIER_KEY
    override val authMode: InboundWebhookAuthMode = InboundWebhookAuthMode.HMAC_SHA256
    override val hmacScheme: InboundWebhookHmacScheme = InboundWebhookHmacScheme.SILO_V1
    override val requiresHttpsUrl: Boolean = true

    override suspend fun listRemoteWebhookChannels(): Either<MiruError, List<RemoteWebhookChannelSummary>> =
        either {
            val collected = mutableListOf<RemoteWebhookChannelSummary>()
            var cursor: String? = null
            var pages = 0
            while (pages < MAX_SERVER_CHANNELS_PAGES) {
                pages++
                val response =
                    sharedHttp
                        .executeRaw(
                            url = "$baseUrl$SERVER_CHANNELS_PATH",
                            method = HttpMethod.Get,
                            operation = "list Silo server notification channels",
                            notFoundResource = "Silo server notification channels",
                        ) {
                            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                            parameter("limit", SERVER_CHANNELS_PAGE_LIMIT)
                            if (cursor != null) {
                                parameter("cursor", cursor)
                            }
                        }.bind()
                val bodyText = sharedHttp.readBodyText(response, "list Silo server notification channels").bind()
                if (!response.status.isSuccess()) {
                    raise(mapSiloWebhookError(response.status, bodyText, "list Silo server notification channels"))
                }
                val page = decodeJson<SiloServerChannelCollectionDto>(bodyText, "list Silo server notification channels").bind()
                for (item in page.items.orEmpty()) {
                    val id = item.id?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    val name = item.name?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    val urlHost = item.urlHost?.trim().orEmpty()
                    collected +=
                        RemoteWebhookChannelSummary(
                            id = id,
                            name = name,
                            urlHost = urlHost,
                            enabled = item.enabled,
                            consecutiveFailures = item.consecutiveFailures,
                            disabledReason = item.disabledReason?.trim()?.takeIf(String::isNotEmpty),
                            lastSuccessAtMs = parseIsoInstantMs(item.lastSuccessAt),
                            lastFailureAtMs = parseIsoInstantMs(item.lastFailureAt),
                            lastFailureStatus = item.lastFailureStatus,
                            lastFailureMessage = item.lastFailureMessage?.trim()?.takeIf(String::isNotEmpty),
                        )
                }
                val next =
                    if (page.page?.hasMore == true) {
                        page.page.nextCursor?.trim()?.takeIf(String::isNotEmpty)
                    } else {
                        null
                    }
                if (next == null || next == cursor) break
                cursor = next
            }
            collected
        }

    override suspend fun createRemoteWebhookChannel(
        request: RemoteWebhookChannelCreateRequest,
    ): Either<MiruError, CreatedRemoteWebhookChannel> =
        either {
            val payload =
                SiloServerChannelCreateRequestDto(
                    name = request.name,
                    url = request.url,
                    type = "generic",
                    enabled = true,
                    notifyNewMovies = request.notifyCatalog,
                    notifyNewEpisodes = request.notifyCatalog,
                    notifyNewAudiobooks = request.notifyCatalog,
                    notifyNewEbooks = request.notifyCatalog,
                    notifyRequestSubmitted = request.notifyRequests,
                    notifyRequestApproved = request.notifyRequests,
                    notifyRequestDeclined = request.notifyRequests,
                    notifyRequestFulfilled = request.notifyRequests,
                )
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$SERVER_CHANNELS_PATH",
                        method = HttpMethod.Post,
                        operation = "create Silo server notification channel",
                        notFoundResource = "Silo server notification channels",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(payload))
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "create Silo server notification channel").bind()
            if (!response.status.isSuccess()) {
                raise(mapSiloWebhookError(response.status, bodyText, "create Silo server notification channel"))
            }
            val created = decodeJson<SiloServerChannelCreatedDto>(bodyText, "create Silo server notification channel").bind()
            val channelId = created.id?.trim()?.takeIf(String::isNotEmpty)
            val signingSecret = created.signingSecret?.trim()?.takeIf(String::isNotEmpty)
            ensure(channelId != null && signingSecret != null) {
                MiruError.UpstreamUnavailable(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo created a server notification channel without returning an id or signing secret",
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }
            CreatedRemoteWebhookChannel(
                id = channelId,
                name = created.name?.trim()?.takeIf(String::isNotEmpty) ?: request.name,
                urlHost = created.urlHost?.trim().orEmpty(),
                signingSecret = signingSecret,
            )
        }

    override suspend fun rotateRemoteWebhookSecret(channelId: String): Either<MiruError, String> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(channelId, "channelId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$SERVER_CHANNELS_PATH/$encodedId/rotate-secret",
                        method = HttpMethod.Post,
                        operation = "rotate Silo server notification channel secret",
                        notFoundResource = "Silo server notification channel",
                        notFoundId = validId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "rotate Silo server notification channel secret").bind()
            if (!response.status.isSuccess()) {
                raise(mapSiloWebhookError(response.status, bodyText, "rotate Silo server notification channel secret", validId))
            }
            val rotated = decodeJson<SiloServerChannelSecretDto>(bodyText, "rotate Silo server notification channel secret").bind()
            rotated.signingSecret?.trim()?.takeIf(String::isNotEmpty)
                ?: raise(
                    MiruError.UpstreamUnavailable(
                        provider = SiloMediaServerAdapter.PROVIDER_NAME,
                        message = "Silo rotated the server notification channel secret without returning a new signing secret",
                        reason = UpstreamFailureReason.INVALID_RESPONSE,
                    ),
                )
        }

    override suspend fun testRemoteWebhookChannel(channelId: String): Either<MiruError, RemoteWebhookTestResult> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(channelId, "channelId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$SERVER_CHANNELS_PATH/$encodedId/test",
                        method = HttpMethod.Post,
                        operation = "test Silo server notification channel",
                        notFoundResource = "Silo server notification channel",
                        notFoundId = validId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "test Silo server notification channel").bind()
            if (!response.status.isSuccess()) {
                raise(mapSiloWebhookError(response.status, bodyText, "test Silo server notification channel", validId))
            }
            val result = decodeJson<SiloServerChannelTestResultDto>(bodyText, "test Silo server notification channel").bind()
            RemoteWebhookTestResult(
                ok = result.ok,
                httpStatus = result.httpStatus?.takeIf { it > 0 },
                durationMs = result.durationMs,
                message = result.message?.trim()?.takeIf(String::isNotEmpty),
            )
        }

    override suspend fun deleteRemoteWebhookChannel(channelId: String): Either<MiruError, Unit> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(channelId, "channelId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$SERVER_CHANNELS_PATH/$encodedId",
                        method = HttpMethod.Delete,
                        operation = "delete Silo server notification channel",
                        notFoundResource = "Silo server notification channel",
                        notFoundId = validId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "delete Silo server notification channel").bind()
            if (response.status.isSuccess() || response.status == HttpStatusCode.NotFound) {
                return@either Unit
            }
            raise(mapSiloWebhookError(response.status, bodyText, "delete Silo server notification channel", validId))
        }

    private fun mapSiloWebhookError(
        status: HttpStatusCode,
        bodyText: String,
        operation: String,
        channelId: String? = null,
    ): MiruError {
        val problemDetail = extractProblemDetail(bodyText)
        return when (status) {
            HttpStatusCode.Forbidden ->
                MiruError.UpstreamAuthError(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo denied $operation (HTTP 403)",
                    detail = SILO_SERVER_CHANNELS_SCOPE_DETAIL,
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                    httpStatusCode = status.value,
                )

            HttpStatusCode.BadRequest,
            HttpStatusCode.UnprocessableEntity,
            -> {
                val lower = problemDetail.orEmpty().lowercase()
                val message =
                    when {
                        "private" in lower || "special-use" in lower -> SILO_PRIVATE_NETWORK_ACTIONABLE_DETAIL
                        "https" in lower -> "Silo requires an https:// webhook URL for server notification channels."
                        "invalid notification destination" in lower ||
                            "invalid server channel" in lower -> SILO_GENERIC_INVALID_CHANNEL_ACTIONABLE_DETAIL
                        problemDetail != null -> "Silo rejected webhook configuration: $problemDetail"
                        else -> "Silo rejected webhook configuration (HTTP ${status.value})"
                    }
                MiruError.ValidationError(message = message)
            }

            HttpStatusCode.NotFound ->
                MiruError.NotFound(
                    resource = "Silo server notification channel",
                    id = channelId ?: "unknown",
                )

            else ->
                sharedHttp.mapStatusError(
                    status = status,
                    operation = operation,
                    notFoundResource = "Silo server notification channel",
                    notFoundId = channelId,
                )
        }
    }

    private fun extractProblemDetail(bodyText: String): String? {
        if (bodyText.isBlank()) return null
        val dto = Either.catch { MiruJson.decodeFromString<SiloProblemDto>(bodyText) }.getOrNull() ?: return null
        val fieldDetails =
            dto.errors
                .orEmpty()
                .mapNotNull { it.detail?.trim()?.takeIf(String::isNotEmpty) }
                .joinToString("; ")
                .takeIf(String::isNotEmpty)
        val raw = fieldDetails ?: dto.detail?.trim()?.takeIf(String::isNotEmpty) ?: dto.title?.trim()?.takeIf(String::isNotEmpty)
        return raw
            ?.let { sharedHttp.sanitizeMessage(it) }
            ?.take(MAX_PROBLEM_DETAIL_LENGTH)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
    }

    private inline fun <reified T> decodeJson(
        bodyText: String,
        operation: String,
    ): Either<MiruError, T> =
        Either
            .catch { MiruJson.decodeFromString<T>(bodyText) }
            .mapLeft {
                MiruError.UpstreamUnavailable(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo returned an invalid JSON payload during $operation",
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }

    private fun parseIsoInstantMs(raw: String?): Long? {
        val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return Either.catch { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
    }

    companion object {
        const val SILO_CLASSIFIER_KEY: String = "silo"
    }
}
