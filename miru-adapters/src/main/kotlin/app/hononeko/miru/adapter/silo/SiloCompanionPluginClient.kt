package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.RemoteCompanionCheckResult
import app.hononeko.miru.adapter.RemoteCompanionEventPushConfig
import app.hononeko.miru.adapter.RemoteCompanionEventPushWriteRequest
import app.hononeko.miru.adapter.RemoteCompanionPluginInstallation
import app.hononeko.miru.adapter.RemoteCompanionPluginSnapshot
import app.hononeko.miru.adapter.RemoteIssueTrackerConnectionSummary
import app.hononeko.miru.adapter.RemoteIssueTrackerSettingsSummary
import app.hononeko.miru.adapter.RemoteIssueTrackerUpsertRequest
import app.hononeko.miru.adapter.ServerCompanionPluginCapability
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.time.Instant

private const val PLUGIN_INSTALLATIONS_PATH = "/api/v2/admin/plugins/installations"
private const val ISSUE_TRACKERS_PATH = "/api/v2/admin/issue-trackers"
private const val ISSUE_TRACKERS_AVAILABLE_PATH = "/api/v2/admin/issue-trackers/available"
private const val ISSUE_SETTINGS_PATH = "/api/v2/admin/issue-settings"
private const val INSTALLATIONS_PAGE_LIMIT = 200
private const val MAX_INSTALLATIONS_PAGES = 10
private const val MAX_PROBLEM_DETAIL_LENGTH = 280
private val POSITIVE_INT_ID_REGEX = Regex("^[1-9][0-9]*$")

private const val SILO_COMPANION_SCOPE_DETAIL =
    "Silo API key lacks permission to manage plugins and issue trackers; switch to an unscoped " +
        "admin API key in Admin -> Servers, or configure the Miru Companion plugin manually inside Silo."
private const val SILO_COMPANION_UNSUPPORTED_DETAIL =
    "This Silo server does not expose the v2 plugin or issue-tracker admin APIs yet."

@Serializable
private data class SiloPluginInstallationsCollectionDto(
    val items: List<SiloPluginInstallationDto>? = null,
    val page: SiloPageInfoDto? = null,
)

@Serializable
private data class SiloPluginProvisionOwnershipDto(
    @SerialName("version_pin") val versionPin: String? = null,
    @SerialName("config_fields") val configFields: Map<String, List<String>>? = null,
)

@Serializable
private data class SiloPluginConfigValueDto(
    val key: String? = null,
    val value: JsonObject? = null,
    @SerialName("configured_secrets") val configuredSecrets: List<String>? = null,
)

@Serializable
private data class SiloPluginInstallationDto(
    val id: String? = null,
    @SerialName("plugin_id") val pluginId: String? = null,
    val version: String? = null,
    val enabled: Boolean = false,
    @SerialName("env_managed") val envManaged: SiloPluginProvisionOwnershipDto? = null,
    @SerialName("global_configs") val globalConfigs: List<SiloPluginConfigValueDto>? = null,
    @SerialName("connection_check_supported") val connectionCheckSupported: Boolean = false,
)

@Serializable
private data class SiloIssueTrackerKindDto(
    @SerialName("plugin_id") val pluginId: String? = null,
    @SerialName("capability_id") val capabilityId: String? = null,
)

@Serializable
private data class SiloIssueTrackerKindCollectionDto(
    val items: List<SiloIssueTrackerKindDto>? = null,
)

@Serializable
private data class SiloIssueTrackerConnectionDto(
    val etag: String? = null,
    val id: String? = null,
    val name: String? = null,
    @SerialName("plugin_id") val pluginId: String? = null,
    @SerialName("capability_id") val capabilityId: String? = null,
    val enabled: Boolean = false,
    @SerialName("base_url") val baseUrl: String? = null,
    @SerialName("api_key_set") val apiKeySet: Boolean = false,
    val config: JsonObject? = null,
    @SerialName("match_by_email") val matchByEmail: Boolean = false,
    @SerialName("relay_comments") val relayComments: Boolean = false,
    @SerialName("show_tracker_messages") val showTrackerMessages: Boolean = false,
    @SerialName("last_check_at") val lastCheckAt: String? = null,
    @SerialName("last_check_ok") val lastCheckOk: Boolean? = null,
    @SerialName("last_check_message") val lastCheckMessage: String? = null,
)

@Serializable
private data class SiloIssueTrackerConnectionCollectionDto(
    val items: List<SiloIssueTrackerConnectionDto>? = null,
)

@Serializable
private data class SiloIssueSettingsDto(
    val etag: String? = null,
    val enabled: Boolean = true,
    @SerialName("active_tracker_connection_id") val activeTrackerConnectionId: String? = null,
)

@Serializable
private data class SiloIssueTrackerCreateBodyDto(
    @SerialName("plugin_id") val pluginId: String,
    @SerialName("capability_id") val capabilityId: String,
    val name: String,
    val enabled: Boolean = true,
    @SerialName("base_url") val baseUrl: String,
    @SerialName("api_key") val apiKey: String,
    val config: JsonObject,
    @SerialName("match_by_email") val matchByEmail: Boolean,
    @SerialName("relay_comments") val relayComments: Boolean,
    @SerialName("show_tracker_messages") val showTrackerMessages: Boolean,
) {
    override fun toString(): String =
        "SiloIssueTrackerCreateBodyDto(pluginId=$pluginId, capabilityId=$capabilityId, name=$name, " +
            "enabled=$enabled, baseUrl=$baseUrl, apiKey=***)"
}

@Serializable
private data class SiloIssueTrackerUpdateBodyDto(
    val name: String,
    val enabled: Boolean = true,
    @SerialName("base_url") val baseUrl: String,
    @SerialName("api_key") val apiKey: String,
    val config: JsonObject,
    @SerialName("match_by_email") val matchByEmail: Boolean,
    @SerialName("relay_comments") val relayComments: Boolean,
    @SerialName("show_tracker_messages") val showTrackerMessages: Boolean,
) {
    override fun toString(): String =
        "SiloIssueTrackerUpdateBodyDto(name=$name, enabled=$enabled, baseUrl=$baseUrl, apiKey=***)"
}

@Serializable
private data class SiloIssueSettingsPatchDto(
    @SerialName("active_tracker_connection_id") val activeTrackerConnectionId: String,
)

@Serializable
private data class SiloIssueTrackerTestResultDto(
    val ok: Boolean = false,
    val message: String? = null,
)

@Serializable
private data class SiloPluginConfigWriteDto(
    val key: String,
    val value: JsonObject,
    @SerialName("clear_secrets") val clearSecrets: List<String>? = null,
) {
    override fun toString(): String = "SiloPluginConfigWriteDto(key=$key, value=***, clearSecrets=$clearSecrets)"
}

@Serializable
private data class SiloPluginConnectionCheckDto(
    val success: Boolean = false,
    val message: String? = null,
)

@Serializable
private data class SiloCompanionProblemDto(
    val title: String? = null,
    val detail: String? = null,
    val errors: List<SiloCompanionProblemErrorDto>? = null,
)

@Serializable
private data class SiloCompanionProblemErrorDto(
    val location: String? = null,
    val code: String? = null,
    val detail: String? = null,
)

/**
 * [ServerCompanionPluginCapability] targeting Silo's `ClassActingAdmin` plugin installation,
 * issue-tracker connection, and issue-settings v2 APIs for the `hononeko.miru` companion plugin.
 */
@Suppress("TooManyFunctions")
internal class SiloCompanionPluginClient(
    private val baseUrl: String,
    private val sharedHttp: MediaServerHttpClient,
) : ServerCompanionPluginCapability {
    override val pluginId: String = MIRU_PLUGIN_ID
    override val capabilityId: String = MIRU_TRACKER_CAPABILITY_ID
    override val classifierKey: String = SiloServerWebhookClient.SILO_CLASSIFIER_KEY

    override suspend fun inspectCompanionPlugin(): Either<MiruError, RemoteCompanionPluginSnapshot> =
        either {
            val installation = findCompanionInstallation().bind()
            val availableTrackers = listAvailableIssueTrackers().bind()
            val trackerConnections = listIssueTrackerConnections().bind()
            val issueSettings = fetchIssueSettings().bind()
            val trackerAvailable =
                availableTrackers.any {
                    it.pluginId?.trim() == pluginId && it.capabilityId?.trim() == capabilityId
                }
            RemoteCompanionPluginSnapshot(
                pluginId = pluginId,
                capabilityId = capabilityId,
                installation = installation,
                trackerCapabilityAvailable = trackerAvailable,
                trackerConnections = trackerConnections,
                issueSettings = issueSettings,
            )
        }

    override suspend fun createIssueTrackerConnection(
        request: RemoteIssueTrackerUpsertRequest,
    ): Either<MiruError, RemoteIssueTrackerConnectionSummary> =
        either {
            val body =
                SiloIssueTrackerCreateBodyDto(
                    pluginId = pluginId,
                    capabilityId = capabilityId,
                    name = request.name,
                    enabled = true,
                    baseUrl = request.baseUrl,
                    apiKey = request.apiKey,
                    config = buildTrackerConfigJson(request),
                    matchByEmail = request.matchByEmail,
                    relayComments = request.relayComments,
                    showTrackerMessages = request.showTrackerMessages,
                )
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_TRACKERS_PATH",
                        method = HttpMethod.Post,
                        operation = "create Silo issue tracker connection",
                        notFoundResource = "Silo issue trackers",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(body))
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "create Silo issue tracker connection").bind()
            if (!response.status.isSuccess()) {
                raise(mapSiloCompanionError(response.status, bodyText, "create Silo issue tracker connection"))
            }
            val dto = decodeJson<SiloIssueTrackerConnectionDto>(bodyText, "create Silo issue tracker connection").bind()
            mapTrackerConnection(dto)
                ?: raise(
                    MiruError.UpstreamUnavailable(
                        provider = SiloMediaServerAdapter.PROVIDER_NAME,
                        message = "Silo created an issue tracker connection without returning an id",
                        reason = UpstreamFailureReason.INVALID_RESPONSE,
                    ),
                )
        }

    override suspend fun updateIssueTrackerConnection(
        connectionId: String,
        etag: String,
        request: RemoteIssueTrackerUpsertRequest,
    ): Either<MiruError, RemoteIssueTrackerConnectionSummary> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(connectionId, "connectionId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val body =
                SiloIssueTrackerUpdateBodyDto(
                    name = request.name,
                    enabled = true,
                    baseUrl = request.baseUrl,
                    apiKey = request.apiKey,
                    config = buildTrackerConfigJson(request),
                    matchByEmail = request.matchByEmail,
                    relayComments = request.relayComments,
                    showTrackerMessages = request.showTrackerMessages,
                )
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_TRACKERS_PATH/$encodedId",
                        method = HttpMethod.Patch,
                        operation = "update Silo issue tracker connection",
                        notFoundResource = "Silo issue tracker connection",
                        notFoundId = validId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        header(HttpHeaders.IfMatch, etag)
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(body))
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "update Silo issue tracker connection").bind()
            if (!response.status.isSuccess()) {
                raise(mapSiloCompanionError(response.status, bodyText, "update Silo issue tracker connection", validId))
            }
            val dto = decodeJson<SiloIssueTrackerConnectionDto>(bodyText, "update Silo issue tracker connection").bind()
            mapTrackerConnection(dto)
                ?: raise(
                    MiruError.UpstreamUnavailable(
                        provider = SiloMediaServerAdapter.PROVIDER_NAME,
                        message = "Silo updated an issue tracker connection without returning an id",
                        reason = UpstreamFailureReason.INVALID_RESPONSE,
                    ),
                )
        }

    override suspend fun setActiveIssueTracker(
        settingsEtag: String,
        connectionId: String?,
    ): Either<MiruError, RemoteIssueTrackerSettingsSummary> =
        either {
            val normalizedId =
                connectionId?.trim()?.takeIf(String::isNotEmpty)?.let {
                    CanonicalInputValidation.validateExternalId(it, "connectionId").bind()
                }
            val body = SiloIssueSettingsPatchDto(activeTrackerConnectionId = normalizedId.orEmpty())
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_SETTINGS_PATH",
                        method = HttpMethod.Patch,
                        operation = "update Silo issue tracker settings",
                        notFoundResource = "Silo issue settings",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        header(HttpHeaders.IfMatch, settingsEtag)
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(body))
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "update Silo issue tracker settings").bind()
            if (!response.status.isSuccess()) {
                raise(mapSiloCompanionError(response.status, bodyText, "update Silo issue tracker settings"))
            }
            val dto = decodeJson<SiloIssueSettingsDto>(bodyText, "update Silo issue tracker settings").bind()
            mapIssueSettings(dto)
        }

    override suspend fun testIssueTrackerConnection(
        connectionId: String,
    ): Either<MiruError, RemoteCompanionCheckResult> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(connectionId, "connectionId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_TRACKERS_PATH/$encodedId/test",
                        method = HttpMethod.Post,
                        operation = "test Silo issue tracker connection",
                        notFoundResource = "Silo issue tracker connection",
                        notFoundId = validId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "test Silo issue tracker connection").bind()
            if (!response.status.isSuccess()) {
                raise(mapSiloCompanionError(response.status, bodyText, "test Silo issue tracker connection", validId))
            }
            val dto = decodeJson<SiloIssueTrackerTestResultDto>(bodyText, "test Silo issue tracker connection").bind()
            RemoteCompanionCheckResult(
                ok = dto.ok,
                message = dto.message?.trim()?.takeIf(String::isNotEmpty),
            )
        }

    override suspend fun deleteIssueTrackerConnection(
        connectionId: String,
        etag: String,
    ): Either<MiruError, Unit> =
        either {
            val validId = CanonicalInputValidation.validateExternalId(connectionId, "connectionId").bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(validId)
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_TRACKERS_PATH/$encodedId",
                        method = HttpMethod.Delete,
                        operation = "delete Silo issue tracker connection",
                        notFoundResource = "Silo issue tracker connection",
                        notFoundId = validId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        header(HttpHeaders.IfMatch, etag)
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "delete Silo issue tracker connection").bind()
            if (response.status.isSuccess() || response.status == HttpStatusCode.NotFound) {
                return@either Unit
            }
            raise(mapSiloCompanionError(response.status, bodyText, "delete Silo issue tracker connection", validId))
        }

    override suspend fun updateEventPushConfig(
        installationId: String,
        request: RemoteCompanionEventPushWriteRequest,
    ): Either<MiruError, Unit> =
        either {
            val validInstallId = validateInstallationId(installationId).bind()
            val payload = buildEventPushWriteDto(request)
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$PLUGIN_INSTALLATIONS_PATH/$validInstallId/config",
                        method = HttpMethod.Put,
                        operation = "update Silo companion plugin event push config",
                        notFoundResource = "Silo plugin installation",
                        notFoundId = validInstallId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(payload))
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "update Silo companion plugin event push config").bind()
            if (!response.status.isSuccess()) {
                raise(
                    mapSiloCompanionError(
                        response.status,
                        bodyText,
                        "update Silo companion plugin event push config",
                        validInstallId,
                    ),
                )
            }
        }

    override suspend fun testEventPushConfig(
        installationId: String,
        request: RemoteCompanionEventPushWriteRequest,
    ): Either<MiruError, RemoteCompanionCheckResult> =
        either {
            val validInstallId = validateInstallationId(installationId).bind()
            val payload = buildEventPushWriteDto(request)
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$PLUGIN_INSTALLATIONS_PATH/$validInstallId/config/test",
                        method = HttpMethod.Post,
                        operation = "test Silo companion plugin event push config",
                        notFoundResource = "Silo plugin installation",
                        notFoundId = validInstallId,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(payload))
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "test Silo companion plugin event push config").bind()
            if (!response.status.isSuccess()) {
                raise(
                    mapSiloCompanionError(
                        response.status,
                        bodyText,
                        "test Silo companion plugin event push config",
                        validInstallId,
                    ),
                )
            }
            val dto = decodeJson<SiloPluginConnectionCheckDto>(bodyText, "test Silo companion plugin event push config").bind()
            RemoteCompanionCheckResult(
                ok = dto.success,
                message = dto.message?.trim()?.takeIf(String::isNotEmpty),
            )
        }

    private suspend fun findCompanionInstallation(): Either<MiruError, RemoteCompanionPluginInstallation?> =
        either {
            var cursor: String? = null
            var pages = 0
            while (pages < MAX_INSTALLATIONS_PAGES) {
                pages++
                val response =
                    sharedHttp
                        .executeRaw(
                            url = "$baseUrl$PLUGIN_INSTALLATIONS_PATH",
                            method = HttpMethod.Get,
                            operation = "list Silo plugin installations",
                            notFoundResource = "Silo plugin installations",
                        ) {
                            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                            parameter("limit", INSTALLATIONS_PAGE_LIMIT)
                            if (cursor != null) {
                                parameter("cursor", cursor)
                            }
                        }.bind()
                val bodyText = sharedHttp.readBodyText(response, "list Silo plugin installations").bind()
                if (response.status == HttpStatusCode.NotFound) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message = SILO_COMPANION_UNSUPPORTED_DETAIL,
                            reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
                        ),
                    )
                }
                if (!response.status.isSuccess()) {
                    raise(mapSiloCompanionError(response.status, bodyText, "list Silo plugin installations"))
                }
                val page = decodeJson<SiloPluginInstallationsCollectionDto>(bodyText, "list Silo plugin installations").bind()
                val matched = page.items.orEmpty().firstOrNull { it.pluginId?.trim() == pluginId }
                if (matched != null) {
                    return@either mapInstallation(matched)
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
            null
        }

    private suspend fun listAvailableIssueTrackers(): Either<MiruError, List<SiloIssueTrackerKindDto>> =
        either {
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_TRACKERS_AVAILABLE_PATH",
                        method = HttpMethod.Get,
                        operation = "list Silo available issue trackers",
                        notFoundResource = "Silo available issue trackers",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "list Silo available issue trackers").bind()
            if (response.status == HttpStatusCode.NotFound) {
                return@either emptyList()
            }
            if (!response.status.isSuccess()) {
                raise(mapSiloCompanionError(response.status, bodyText, "list Silo available issue trackers"))
            }
            decodeJson<SiloIssueTrackerKindCollectionDto>(bodyText, "list Silo available issue trackers")
                .bind()
                .items
                .orEmpty()
        }

    private suspend fun listIssueTrackerConnections(): Either<MiruError, List<RemoteIssueTrackerConnectionSummary>> =
        either {
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_TRACKERS_PATH",
                        method = HttpMethod.Get,
                        operation = "list Silo issue tracker connections",
                        notFoundResource = "Silo issue tracker connections",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "list Silo issue tracker connections").bind()
            if (response.status == HttpStatusCode.NotFound) {
                return@either emptyList()
            }
            if (!response.status.isSuccess()) {
                raise(mapSiloCompanionError(response.status, bodyText, "list Silo issue tracker connections"))
            }
            decodeJson<SiloIssueTrackerConnectionCollectionDto>(bodyText, "list Silo issue tracker connections")
                .bind()
                .items
                .orEmpty()
                .mapNotNull(::mapTrackerConnection)
        }

    private suspend fun fetchIssueSettings(): Either<MiruError, RemoteIssueTrackerSettingsSummary?> =
        either {
            val response =
                sharedHttp
                    .executeRaw(
                        url = "$baseUrl$ISSUE_SETTINGS_PATH",
                        method = HttpMethod.Get,
                        operation = "fetch Silo issue settings",
                        notFoundResource = "Silo issue settings",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()
            val bodyText = sharedHttp.readBodyText(response, "fetch Silo issue settings").bind()
            if (response.status == HttpStatusCode.NotFound) {
                return@either null
            }
            if (!response.status.isSuccess()) {
                raise(mapSiloCompanionError(response.status, bodyText, "fetch Silo issue settings"))
            }
            val dto = decodeJson<SiloIssueSettingsDto>(bodyText, "fetch Silo issue settings").bind()
            mapIssueSettings(dto)
        }

    private fun mapInstallation(dto: SiloPluginInstallationDto): RemoteCompanionPluginInstallation? {
        val id = dto.id?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val pid = dto.pluginId?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val version = dto.version?.trim().orEmpty()
        val envFields =
            dto.envManaged
                ?.configFields
                ?.get(EVENT_PUSH_CONFIG_KEY)
                .orEmpty()
                .mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                .distinct()
        val eventPushEntry = dto.globalConfigs.orEmpty().firstOrNull { it.key == EVENT_PUSH_CONFIG_KEY }
        val eventPushConfig = eventPushEntry?.let(::mapEventPushConfig)
        return RemoteCompanionPluginInstallation(
            installationId = id,
            pluginId = pid,
            version = version,
            enabled = dto.enabled,
            connectionCheckSupported = dto.connectionCheckSupported,
            envManagedEventPushFields = envFields,
            eventPushConfig = eventPushConfig,
        )
    }

    private fun mapEventPushConfig(entry: SiloPluginConfigValueDto): RemoteCompanionEventPushConfig {
        val obj = entry.value
        val enabled = obj.boolOrNull("enabled") == true
        val miruBaseUrl = obj.stringOrNull("miru_base_url")
        val endpointId = obj.stringOrNull("endpoint_id")
        val authMode = obj.stringOrNull("auth_mode")?.let(InboundWebhookAuthMode::fromWireValue)
        val pushCatalog = obj.boolOrNull("push_catalog_events") ?: true
        val pushSessions = obj.boolOrNull("push_session_events") ?: true
        val allowPrivate = obj.boolOrNull("allow_private_urls") ?: true
        val secretConfigured =
            entry.configuredSecrets.orEmpty().any { it.trim() == EVENT_PUSH_SECRET_FIELD }
        return RemoteCompanionEventPushConfig(
            enabled = enabled,
            miruBaseUrl = miruBaseUrl,
            endpointId = endpointId,
            authMode = authMode,
            pushCatalogEvents = pushCatalog,
            pushSessionEvents = pushSessions,
            allowPrivateUrls = allowPrivate,
            secretConfigured = secretConfigured,
        )
    }

    private fun mapTrackerConnection(dto: SiloIssueTrackerConnectionDto): RemoteIssueTrackerConnectionSummary? {
        val id = dto.id?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val etag = dto.etag?.trim().orEmpty()
        val name = dto.name?.trim()?.takeIf(String::isNotEmpty) ?: id
        val pid = dto.pluginId?.trim().orEmpty()
        val capId = dto.capabilityId?.trim().orEmpty()
        return RemoteIssueTrackerConnectionSummary(
            id = id,
            etag = etag,
            name = name,
            pluginId = pid,
            capabilityId = capId,
            enabled = dto.enabled,
            baseUrl = dto.baseUrl?.trim().orEmpty(),
            apiKeySet = dto.apiKeySet,
            endpointId = dto.config.stringOrNull("endpoint_id"),
            authMode = dto.config.stringOrNull("auth_mode")?.let(InboundWebhookAuthMode::fromWireValue),
            allowPrivateUrls = dto.config.boolOrNull("allow_private_urls"),
            matchByEmail = dto.matchByEmail,
            relayComments = dto.relayComments,
            showTrackerMessages = dto.showTrackerMessages,
            lastCheckOk = dto.lastCheckOk,
            lastCheckMessage = dto.lastCheckMessage?.trim()?.takeIf(String::isNotEmpty),
            lastCheckAtMs = parseIsoInstantMs(dto.lastCheckAt),
        )
    }

    private fun mapIssueSettings(dto: SiloIssueSettingsDto): RemoteIssueTrackerSettingsSummary =
        RemoteIssueTrackerSettingsSummary(
            etag = dto.etag?.trim().orEmpty(),
            reportingEnabled = dto.enabled,
            activeTrackerConnectionId = dto.activeTrackerConnectionId?.trim()?.takeIf(String::isNotEmpty),
        )

    private fun buildTrackerConfigJson(request: RemoteIssueTrackerUpsertRequest): JsonObject =
        buildJsonObject {
            put("endpoint_id", request.endpointId)
            put("auth_mode", request.authMode.wireValue)
            put("allow_private_urls", request.allowPrivateUrls)
        }

    private fun buildEventPushWriteDto(request: RemoteCompanionEventPushWriteRequest): SiloPluginConfigWriteDto =
        SiloPluginConfigWriteDto(
            key = EVENT_PUSH_CONFIG_KEY,
            value =
                buildJsonObject {
                    put("enabled", request.enabled)
                    request.miruBaseUrl?.let { put("miru_base_url", it) }
                    request.endpointId?.let { put("endpoint_id", it) }
                    request.webhookSecret?.let { put(EVENT_PUSH_SECRET_FIELD, it) }
                    request.authMode?.let { put("auth_mode", it.wireValue) }
                    put("push_catalog_events", request.pushCatalogEvents)
                    put("push_session_events", request.pushSessionEvents)
                    put("allow_private_urls", request.allowPrivateUrls)
                },
            clearSecrets = if (request.clearSecret) listOf(EVENT_PUSH_SECRET_FIELD) else null,
        )

    private fun validateInstallationId(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(POSITIVE_INT_ID_REGEX.matches(trimmed)) {
                MiruError.ValidationError(
                    message = "Invalid Silo plugin installation identifier",
                    fieldErrors = mapOf("installationId" to "must be a positive integer"),
                )
            }
            trimmed
        }

    private fun mapSiloCompanionError(
        status: HttpStatusCode,
        bodyText: String,
        operation: String,
        resourceId: String? = null,
    ): MiruError {
        val problem = parseProblem(bodyText)
        val detail = formatProblemDetail(problem)
        val hasEnvManaged =
            problem?.errors.orEmpty().any { it.code.equals("managed_by_environment", ignoreCase = true) }
        return when (status) {
            HttpStatusCode.Forbidden ->
                MiruError.UpstreamAuthError(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo denied $operation (HTTP 403)",
                    detail = SILO_COMPANION_SCOPE_DETAIL,
                    reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                    httpStatusCode = status.value,
                )

            HttpStatusCode.PreconditionFailed,
            HttpStatusCode.Conflict,
            ->
                MiruError.Conflict(
                    detail ?: "Silo rejected $operation because the upstream configuration changed; refresh and try again.",
                )

            HttpStatusCode.BadRequest,
            HttpStatusCode.UnprocessableEntity,
            ->
                if (hasEnvManaged) {
                    MiruError.Conflict(
                        detail ?: "Silo plugin settings are managed by environment variables and cannot be updated via API.",
                    )
                } else {
                    MiruError.ValidationError(
                        message = detail ?: "Silo rejected companion plugin configuration (HTTP ${status.value})",
                    )
                }

            HttpStatusCode.NotFound ->
                MiruError.NotFound(
                    resource = "Silo companion plugin resource",
                    id = resourceId ?: "unknown",
                )

            else ->
                sharedHttp.mapStatusError(
                    status = status,
                    operation = operation,
                    notFoundResource = "Silo companion plugin resource",
                    notFoundId = resourceId,
                )
        }
    }

    private fun parseProblem(bodyText: String): SiloCompanionProblemDto? {
        if (bodyText.isBlank()) return null
        return Either.catch { MiruJson.decodeFromString<SiloCompanionProblemDto>(bodyText) }.getOrNull()
    }

    private fun formatProblemDetail(problem: SiloCompanionProblemDto?): String? {
        if (problem == null) return null
        val fieldDetails =
            problem.errors
                .orEmpty()
                .mapNotNull { it.detail?.trim()?.takeIf(String::isNotEmpty) }
                .joinToString("; ")
                .takeIf(String::isNotEmpty)
        val raw =
            fieldDetails
                ?: problem.detail?.trim()?.takeIf(String::isNotEmpty)
                ?: problem.title?.trim()?.takeIf(String::isNotEmpty)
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

    private fun JsonObject?.stringOrNull(key: String): String? =
        (this?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)

    private fun JsonObject?.boolOrNull(key: String): Boolean? =
        (this?.get(key) as? JsonPrimitive)?.booleanOrNull

    companion object {
        const val MIRU_PLUGIN_ID: String = "hononeko.miru"
        const val MIRU_TRACKER_CAPABILITY_ID: String = "miru"
        const val EVENT_PUSH_CONFIG_KEY: String = "event_push"
        private const val EVENT_PUSH_SECRET_FIELD: String = "webhook_secret"
    }
}
