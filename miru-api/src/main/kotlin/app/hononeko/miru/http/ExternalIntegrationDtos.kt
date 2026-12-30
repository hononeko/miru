package app.hononeko.miru.http

import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.service.SeerrConfigStatus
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
