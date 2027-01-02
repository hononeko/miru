package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import arrow.core.Either

/** Redacted view of the companion plugin's optional real-time event push configuration. */
data class RemoteCompanionEventPushConfig(
    val enabled: Boolean,
    val miruBaseUrl: String? = null,
    val endpointId: String? = null,
    val authMode: InboundWebhookAuthMode? = null,
    val pushCatalogEvents: Boolean = true,
    val pushSessionEvents: Boolean = true,
    val allowPrivateUrls: Boolean = true,
    val secretConfigured: Boolean = false,
)

/** Snapshot of an installed companion plugin on an upstream media server (e.g. `hononeko.miru`). */
data class RemoteCompanionPluginInstallation(
    val installationId: String,
    val pluginId: String,
    val version: String,
    val enabled: Boolean,
    val connectionCheckSupported: Boolean = false,
    val envManagedEventPushFields: List<String> = emptyList(),
    val eventPushConfig: RemoteCompanionEventPushConfig? = null,
)

/** Summary of a configured upstream issue tracker connection. */
data class RemoteIssueTrackerConnectionSummary(
    val id: String,
    val etag: String,
    val name: String,
    val pluginId: String,
    val capabilityId: String,
    val enabled: Boolean,
    val baseUrl: String,
    val apiKeySet: Boolean,
    val endpointId: String? = null,
    val authMode: InboundWebhookAuthMode? = null,
    val allowPrivateUrls: Boolean? = null,
    val matchByEmail: Boolean = false,
    val relayComments: Boolean = false,
    val showTrackerMessages: Boolean = false,
    val lastCheckOk: Boolean? = null,
    val lastCheckMessage: String? = null,
    val lastCheckAtMs: Long? = null,
)

/** Server-wide upstream issue tracker routing settings (e.g. Silo's `active_tracker_connection_id`). */
data class RemoteIssueTrackerSettingsSummary(
    val etag: String,
    val reportingEnabled: Boolean,
    val activeTrackerConnectionId: String? = null,
)

/** Combined inspection result for companion plugin detection and current upstream wiring. */
data class RemoteCompanionPluginSnapshot(
    val pluginId: String,
    val capabilityId: String,
    val installation: RemoteCompanionPluginInstallation?,
    val trackerCapabilityAvailable: Boolean,
    val trackerConnections: List<RemoteIssueTrackerConnectionSummary>,
    val issueSettings: RemoteIssueTrackerSettingsSummary?,
)

/** Payload for creating or updating an upstream companion issue tracker connection. */
data class RemoteIssueTrackerUpsertRequest(
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val endpointId: String,
    val authMode: InboundWebhookAuthMode,
    val allowPrivateUrls: Boolean = true,
    val matchByEmail: Boolean = true,
    val relayComments: Boolean = true,
    val showTrackerMessages: Boolean = true,
) {
    override fun toString(): String =
        "RemoteIssueTrackerUpsertRequest(name=$name, baseUrl=$baseUrl, apiKey=***, endpointId=$endpointId, " +
            "authMode=$authMode, allowPrivateUrls=$allowPrivateUrls, matchByEmail=$matchByEmail, " +
            "relayComments=$relayComments, showTrackerMessages=$showTrackerMessages)"
}

/** Payload for writing or testing the companion plugin's global `event_push` configuration. */
data class RemoteCompanionEventPushWriteRequest(
    val enabled: Boolean,
    val miruBaseUrl: String? = null,
    val endpointId: String? = null,
    val webhookSecret: String? = null,
    val authMode: InboundWebhookAuthMode? = null,
    val pushCatalogEvents: Boolean = true,
    val pushSessionEvents: Boolean = true,
    val allowPrivateUrls: Boolean = true,
    val clearSecret: Boolean = false,
) {
    override fun toString(): String =
        "RemoteCompanionEventPushWriteRequest(enabled=$enabled, miruBaseUrl=$miruBaseUrl, " +
            "endpointId=$endpointId, webhookSecret=${if (webhookSecret != null) "***" else "null"}, " +
            "authMode=$authMode, pushCatalogEvents=$pushCatalogEvents, pushSessionEvents=$pushSessionEvents, " +
            "allowPrivateUrls=$allowPrivateUrls, clearSecret=$clearSecret)"
}

/** Result of an upstream connection test for either the issue tracker or event push bridge. */
data class RemoteCompanionCheckResult(
    val ok: Boolean,
    val message: String? = null,
)

/**
 * Optional [MediaServerAdapter] capability for media servers that host an installable Miru
 * companion plugin (starting with Silo's `hononeko.miru`), enabling one-click detection,
 * issue-tracker pairing, event-push pairing, testing, and unpairing.
 */
interface ServerCompanionPluginCapability {
    val pluginId: String
    val capabilityId: String
    val classifierKey: String

    suspend fun inspectCompanionPlugin(): Either<MiruError, RemoteCompanionPluginSnapshot>

    suspend fun createIssueTrackerConnection(
        request: RemoteIssueTrackerUpsertRequest,
    ): Either<MiruError, RemoteIssueTrackerConnectionSummary>

    suspend fun updateIssueTrackerConnection(
        connectionId: String,
        etag: String,
        request: RemoteIssueTrackerUpsertRequest,
    ): Either<MiruError, RemoteIssueTrackerConnectionSummary>

    suspend fun setActiveIssueTracker(
        settingsEtag: String,
        connectionId: String?,
    ): Either<MiruError, RemoteIssueTrackerSettingsSummary>

    suspend fun testIssueTrackerConnection(
        connectionId: String,
    ): Either<MiruError, RemoteCompanionCheckResult>

    suspend fun deleteIssueTrackerConnection(
        connectionId: String,
        etag: String,
    ): Either<MiruError, Unit>

    suspend fun updateEventPushConfig(
        installationId: String,
        request: RemoteCompanionEventPushWriteRequest,
    ): Either<MiruError, Unit>

    suspend fun testEventPushConfig(
        installationId: String,
        request: RemoteCompanionEventPushWriteRequest,
    ): Either<MiruError, RemoteCompanionCheckResult>
}
