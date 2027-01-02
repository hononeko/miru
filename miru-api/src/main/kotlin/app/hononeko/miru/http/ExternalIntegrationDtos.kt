package app.hononeko.miru.http

import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.SeerrWebhookTestResult
import app.hononeko.miru.service.AutoConfiguredSeerrWebhookResult
import app.hononeko.miru.service.RemoveSeerrInboundWebhookResult
import app.hononeko.miru.service.SeerrConfigStatus
import app.hononeko.miru.service.SeerrInboundWebhookStatus
import app.hononeko.miru.service.SeerrInboundWebhookTestOutcome
import kotlinx.serialization.Serializable

@Serializable
data class SeerrConfigResponse(
    val configured: Boolean,
    val baseUrl: String? = null,
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
    val requestsEnabled: Boolean = true,
    val issuesEnabled: Boolean = true,
    val allowTriage: Boolean = true,
    val enabled: Boolean,
    val hasApiKey: Boolean,
    val encryptionKeyConfigured: Boolean,
    val envManaged: Boolean = false,
    val createdAtMs: Long? = null,
    val updatedAtMs: Long? = null,
    val cachedRequestCount: Long,
    val cachedIssueCount: Long = 0L,
)

@Serializable
data class UpsertSeerrConfigRequest(
    val baseUrl: String,
    val apiKey: String? = null,
    val enabled: Boolean = true,
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
    val requestsEnabled: Boolean? = null,
    val issuesEnabled: Boolean? = null,
    val allowTriage: Boolean = true,
) {
    override fun toString(): String =
        "UpsertSeerrConfigRequest(baseUrl=$baseUrl, externalUrl=$externalUrl, " +
            "showExternalUrlToViewers=$showExternalUrlToViewers, requestsEnabled=$requestsEnabled, " +
            "issuesEnabled=$issuesEnabled, allowTriage=$allowTriage, " +
            "apiKey=${if (apiKey != null) "***" else "null"}, enabled=$enabled)"
}

@Serializable
data class TestSeerrConnectionRequest(
    val baseUrl: String? = null,
    val apiKey: String? = null,
) {
    override fun toString(): String =
        "TestSeerrConnectionRequest(baseUrl=$baseUrl, apiKey=${if (apiKey != null) "***" else "null"})"
}

@Serializable
data class ExternalIntegrationTestResponse(
    val ok: Boolean,
    val version: String? = null,
    val message: String? = null,
)

fun SeerrConfigStatus.toDto(): SeerrConfigResponse =
    SeerrConfigResponse(
        configured = configured,
        baseUrl = baseUrl,
        externalUrl = externalUrl,
        showExternalUrlToViewers = showExternalUrlToViewers,
        requestsEnabled = requestsEnabled,
        issuesEnabled = issuesEnabled,
        allowTriage = allowTriage,
        enabled = enabled,
        hasApiKey = hasApiKey,
        encryptionKeyConfigured = encryptionKeyConfigured,
        envManaged = envManaged,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        cachedRequestCount = cachedRequestCount,
        cachedIssueCount = cachedIssueCount,
    )

fun ExternalIntegrationTestResult.toDto(): ExternalIntegrationTestResponse =
    ExternalIntegrationTestResponse(
        ok = ok,
        version = version,
        message = message,
    )

@Serializable
data class SeerrWebhookTestResultDto(
    val ok: Boolean,
    val message: String? = null,
)

@Serializable
data class SeerrInboundWebhookStatusResponse(
    val configured: Boolean,
    val seerrInstanceId: String? = null,
    val requestsEnabled: Boolean = false,
    val issuesEnabled: Boolean = false,
    val endpoint: InboundWebhookEndpointDto? = null,
    val managedRemotely: Boolean = false,
    val remoteEnabled: Boolean? = null,
    val remoteConfigured: Boolean? = null,
    val remoteMatchesMiru: Boolean? = null,
    val remoteUrlHost: String? = null,
    val remoteProbeError: String? = null,
    val topicsOutOfSync: Boolean = false,
)

@Serializable
data class AutoConfigureSeerrInboundWebhookRequest(
    val miruBaseUrl: String,
    val overwriteExisting: Boolean = false,
    val sendTest: Boolean = true,
)

@Serializable
data class AutoConfigureSeerrInboundWebhookResponse(
    val endpoint: InboundWebhookEndpointDto,
    val testResult: SeerrWebhookTestResultDto? = null,
    val testError: String? = null,
)

@Serializable
data class TestSeerrInboundWebhookResponse(
    val endpoint: InboundWebhookEndpointDto,
    val testResult: SeerrWebhookTestResultDto,
)

@Serializable
data class RemoveSeerrInboundWebhookResponse(
    val removed: Boolean,
    val remoteCleanupWarning: String? = null,
)

fun SeerrWebhookTestResult.toDto(): SeerrWebhookTestResultDto =
    SeerrWebhookTestResultDto(
        ok = ok,
        message = message,
    )

fun SeerrInboundWebhookStatus.toResponse(): SeerrInboundWebhookStatusResponse =
    SeerrInboundWebhookStatusResponse(
        configured = configured,
        seerrInstanceId = seerrInstanceId,
        requestsEnabled = requestsEnabled,
        issuesEnabled = issuesEnabled,
        endpoint = endpoint?.toDto(),
        managedRemotely = managedRemotely,
        remoteEnabled = remoteEnabled,
        remoteConfigured = remoteConfigured,
        remoteMatchesMiru = remoteMatchesMiru,
        remoteUrlHost = remoteUrlHost,
        remoteProbeError = remoteProbeError,
        topicsOutOfSync = topicsOutOfSync,
    )

fun AutoConfiguredSeerrWebhookResult.toResponse(): AutoConfigureSeerrInboundWebhookResponse =
    AutoConfigureSeerrInboundWebhookResponse(
        endpoint = endpoint.toDto(),
        testResult = testResult?.toDto(),
        testError = testError,
    )

fun SeerrInboundWebhookTestOutcome.toResponse(): TestSeerrInboundWebhookResponse =
    TestSeerrInboundWebhookResponse(
        endpoint = endpoint.toDto(),
        testResult = testResult.toDto(),
    )

fun RemoveSeerrInboundWebhookResult.toResponse(): RemoveSeerrInboundWebhookResponse =
    RemoveSeerrInboundWebhookResponse(
        removed = removed,
        remoteCleanupWarning = remoteCleanupWarning,
    )
