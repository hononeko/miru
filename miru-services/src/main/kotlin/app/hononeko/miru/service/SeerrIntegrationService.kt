package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalIntegrationUpsertInput
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrConfigSettings
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

/**
 * Non-secret status view of the persisted or env-managed Seerr integration configuration for admin read paths.
 */
data class SeerrConfigStatus(
    val configured: Boolean,
    val baseUrl: String?,
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
    val requestsEnabled: Boolean = true,
    val issuesEnabled: Boolean = true,
    val allowTriage: Boolean = true,
    val enabled: Boolean,
    val hasApiKey: Boolean,
    val encryptionKeyConfigured: Boolean,
    val envManaged: Boolean = false,
    val createdAtMs: Long?,
    val updatedAtMs: Long?,
    val cachedRequestCount: Long,
    val cachedIssueCount: Long = 0L,
)

/**
 * Outcome of removing the Seerr integration configuration.
 */
data class SeerrConfigDeleteResult(
    val deletedConfig: Boolean,
    val clearedCachedRequests: Int,
)

/**
 * Core orchestration service managing Seerr integration configuration CRUD and connection probes
 * over [ExternalIntegrationService] and [MediaRequestClientPort] (ADR-003 / MRU-263 / MRU-369).
 */
class SeerrIntegrationService(
    private val externalIntegrationService: ExternalIntegrationService,
    private val mediaRequestRepository: MediaRequestRepository,
    private val mediaRequestClient: MediaRequestClientPort,
    private val encryptionKey: String?,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val onConfigChanged: () -> Unit = {},
    private val onConfigEnabled: () -> Unit = {},
    private val onIssuesEnabled: () -> Unit = {},
    private val reportedIssueRepository: ReportedIssueRepository? = null,
    private val inboundWebhookRepository: InboundWebhookRepository? = null,
    private val allowTriageByConfig: Boolean = true,
    private val onBeforeDelete: suspend () -> Unit = {},
    private val withDeleteLock: suspend (
        suspend () -> Either<MiruError, SeerrConfigDeleteResult>,
    ) -> Either<MiruError, SeerrConfigDeleteResult> = { block -> block() },
    private val onAfterFirstSave: suspend (String) -> Unit = {},
) {
    suspend fun getConfig(): Either<MiruError, SeerrConfigStatus> =
        either {
            val summary = externalIntegrationService.get(IntegrationType.SEERR).bind()
            val settings =
                if (summary != null) {
                    SeerrConfigJson.parse(summary.configJson, recordEnabled = summary.enabled)
                } else {
                    SeerrConfigSettings()
                }
            val cachedCount = countSeerrRequests(summary?.id).bind()
            val cachedIssueCount = countSeerrIssues(summary?.id).bind()
            val requestsEnabled = if (summary != null) settings.requestsEnabled else false
            val issuesEnabled = if (summary != null) settings.issuesEnabled else false
            SeerrConfigStatus(
                configured = summary != null,
                baseUrl = summary?.baseUrl,
                externalUrl = settings.externalUrl,
                showExternalUrlToViewers = settings.showExternalUrlToViewers,
                requestsEnabled = requestsEnabled,
                issuesEnabled = issuesEnabled,
                allowTriage = allowTriageByConfig,
                enabled = summary != null && (requestsEnabled || issuesEnabled),
                hasApiKey = summary?.hasSecret ?: false,
                encryptionKeyConfigured = CredentialCrypto.validateKey(encryptionKey).isRight(),
                envManaged = summary?.envManaged == true,
                createdAtMs = summary?.createdAtMs,
                updatedAtMs = summary?.updatedAtMs,
                cachedRequestCount = cachedCount,
                cachedIssueCount = cachedIssueCount,
            )
        }

    @Suppress("LongParameterList", "LongMethod")
    suspend fun saveConfig(
        baseUrl: String,
        apiKey: String? = null,
        enabled: Boolean = true,
        externalUrl: String? = null,
        showExternalUrlToViewers: Boolean = false,
        requestsEnabled: Boolean? = null,
        issuesEnabled: Boolean? = null,
        @Suppress("UNUSED_PARAMETER")
        allowTriage: Boolean? = null,
    ): Either<MiruError, SeerrConfigStatus> =
        either {
            ensure(!externalIntegrationService.isEnvManaged(IntegrationType.SEERR)) {
                MiruError.Conflict(
                    "Seerr integration is managed by environment variables and cannot be modified in the Admin UI",
                )
            }
            val validatedExternalUrl = MediaServerExternalUrl.validate(externalUrl).bind()
            val effectiveRequestsEnabled = requestsEnabled ?: enabled
            val effectiveIssuesEnabled = issuesEnabled ?: enabled
            val effectiveEnabled = effectiveRequestsEnabled || effectiveIssuesEnabled
            val effectiveShowToViewers = validatedExternalUrl != null && showExternalUrlToViewers
            val serializedConfigJson =
                SeerrConfigJson.serialize(
                    SeerrConfigSettings(
                        externalUrl = validatedExternalUrl,
                        showExternalUrlToViewers = effectiveShowToViewers,
                        requestsEnabled = effectiveRequestsEnabled,
                        issuesEnabled = effectiveIssuesEnabled,
                    ),
                )
            val normalizedApiKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
            val previousSummary = externalIntegrationService.get(IntegrationType.SEERR).bind()
            val previousSettings =
                previousSummary?.let { SeerrConfigJson.parse(it.configJson, recordEnabled = it.enabled) }
            val requestsReEnabled = previousSettings != null && !previousSettings.requestsEnabled && effectiveRequestsEnabled
            val issuesReEnabled = previousSettings != null && !previousSettings.issuesEnabled && effectiveIssuesEnabled

            val (saved, savedSettings) =
                transactionRunner
                    .withTransaction("seerr_save_config") {
                        val upserted =
                            externalIntegrationService
                                .upsert(
                                    type = IntegrationType.SEERR,
                                    input =
                                        ExternalIntegrationUpsertInput(
                                            baseUrl = baseUrl,
                                            secret = normalizedApiKey,
                                            enabled = effectiveEnabled,
                                            configJson = serializedConfigJson,
                                        ),
                                    requireSecret = true,
                                ).bind()
                        val parsedSettings = SeerrConfigJson.parse(upserted.configJson, recordEnabled = upserted.enabled)
                        val updatedAtMs = upserted.updatedAtMs ?: System.currentTimeMillis()
                        val existingReqSettings =
                            mediaRequestRepository
                                .findSourceSettings(IntegrationType.SEERR.wireValue, upserted.id)
                                .bind()
                        val nextReqBaseline =
                            when {
                                !parsedSettings.requestsEnabled -> true
                                requestsReEnabled -> true
                                else -> existingReqSettings?.baselineRequired == true
                            }
                        mediaRequestRepository
                            .upsertSourceSettings(
                                MediaRequestSourceSettingsRecord(
                                    sourceType = IntegrationType.SEERR.wireValue,
                                    sourceInstanceId = upserted.id,
                                    serverId = null,
                                    syncEnabled = parsedSettings.requestsEnabled,
                                    allowTriage = true,
                                    showExternalUrlToViewers = parsedSettings.showExternalUrlToViewers,
                                    baselineRequired = nextReqBaseline,
                                    updatedAtMs = updatedAtMs,
                                ),
                            ).map {}
                            .bind()
                        if (parsedSettings.requestsEnabled) {
                            val existingStatus =
                                mediaRequestRepository
                                    .findSourceStatus(IntegrationType.SEERR.wireValue, upserted.id)
                                    .bind()
                            if (existingStatus != null && !existingStatus.requestsEnabled) {
                                mediaRequestRepository
                                    .deleteSourceStatus(IntegrationType.SEERR.wireValue, upserted.id)
                                    .map {}
                                    .bind()
                            }
                        }
                        if (reportedIssueRepository != null) {
                            val existingIssueSettings =
                                reportedIssueRepository
                                    .findSourceSettings(IntegrationType.SEERR.wireValue, upserted.id)
                                    .bind()
                            val nextIssueBaseline =
                                when {
                                    !parsedSettings.issuesEnabled -> true
                                    issuesReEnabled -> true
                                    else -> existingIssueSettings?.baselineRequired == true
                                }
                            reportedIssueRepository
                                .upsertSourceSettings(
                                    ReportedIssueSourceSettingsRecord(
                                        sourceType = IntegrationType.SEERR.wireValue,
                                        sourceInstanceId = upserted.id,
                                        serverId = null,
                                        enabled = parsedSettings.issuesEnabled,
                                        baselineRequired = nextIssueBaseline,
                                        updatedAtMs = updatedAtMs,
                                    ),
                                ).map {}
                                .bind()
                            if (parsedSettings.issuesEnabled) {
                                val existingIssueStatus =
                                    reportedIssueRepository
                                        .findSourceStatus(IntegrationType.SEERR.wireValue, upserted.id)
                                        .bind()
                                if (existingIssueStatus != null && !existingIssueStatus.reportingEnabled) {
                                    reportedIssueRepository
                                        .deleteSourceStatus(IntegrationType.SEERR.wireValue, upserted.id)
                                        .map {}
                                        .bind()
                                }
                            }
                        }
                        upserted to parsedSettings
                    }.bind()
            val cachedCount = countSeerrRequests(saved.id).bind()
            val cachedIssueCount = countSeerrIssues(saved.id).bind()
            if (previousSummary == null) {
                onAfterFirstSave(saved.id)
            }
            onConfigChanged()
            if (savedSettings.requestsEnabled) {
                onConfigEnabled()
            }
            if (savedSettings.issuesEnabled) {
                onIssuesEnabled()
            }
            SeerrConfigStatus(
                configured = true,
                baseUrl = saved.baseUrl,
                externalUrl = savedSettings.externalUrl,
                showExternalUrlToViewers = savedSettings.showExternalUrlToViewers,
                requestsEnabled = savedSettings.requestsEnabled,
                issuesEnabled = savedSettings.issuesEnabled,
                allowTriage = allowTriageByConfig,
                enabled = savedSettings.anyFeatureEnabled,
                hasApiKey = saved.hasSecret,
                encryptionKeyConfigured = CredentialCrypto.validateKey(encryptionKey).isRight(),
                envManaged = saved.envManaged,
                createdAtMs = saved.createdAtMs,
                updatedAtMs = saved.updatedAtMs,
                cachedRequestCount = cachedCount,
                cachedIssueCount = cachedIssueCount,
            )
        }

    suspend fun deleteConfig(clearCache: Boolean = true): Either<MiruError, SeerrConfigDeleteResult> =
        withDeleteLock {
            either {
                ensure(!externalIntegrationService.isEnvManaged(IntegrationType.SEERR)) {
                    MiruError.Conflict(
                        "Seerr integration is managed by environment variables and cannot be removed in the Admin UI",
                    )
                }
                onBeforeDelete()
                val (result, clearedIssues) =
                    transactionRunner
                        .withTransaction("seerr_delete_config") {
                            val existingId = externalIntegrationService.get(IntegrationType.SEERR).bind()?.id
                            val deleted = externalIntegrationService.delete(IntegrationType.SEERR).bind()
                            if (existingId != null) {
                                inboundWebhookRepository
                                    ?.deleteBySource(IntegrationType.SEERR.wireValue, existingId)
                                    ?.map {}
                                    ?.bind()
                                mediaRequestRepository.deleteSourceSettings(IntegrationType.SEERR.wireValue, existingId).map {}.bind()
                                reportedIssueRepository
                                    ?.deleteSourceSettings(IntegrationType.SEERR.wireValue, existingId)
                                    ?.map {}
                                    ?.bind()
                            }
                            val cleared =
                                if (clearCache) {
                                    val unifiedCleared =
                                        mediaRequestRepository.deleteBySourceType(IntegrationType.SEERR.wireValue).bind()
                                    mediaRequestRepository.deleteSourceStatusesByType(IntegrationType.SEERR.wireValue).map {}.bind()
                                    val issuesCleared =
                                        reportedIssueRepository?.deleteBySourceType(IntegrationType.SEERR.wireValue)?.bind() ?: 0
                                    reportedIssueRepository?.deleteSourceStatusesByType(IntegrationType.SEERR.wireValue)?.map {}?.bind()
                                    unifiedCleared to issuesCleared
                                } else {
                                    0 to 0
                                }
                            SeerrConfigDeleteResult(deletedConfig = deleted, clearedCachedRequests = cleared.first) to cleared.second
                        }.bind()
                if (result.deletedConfig || result.clearedCachedRequests > 0 || clearedIssues > 0) {
                    onConfigChanged()
                }
                result
            }
        }

    suspend fun testConnection(
        baseUrlOverride: String? = null,
        apiKeyOverride: String? = null,
    ): Either<MiruError, ExternalIntegrationTestResult> =
        either {
            val envManaged = externalIntegrationService.isEnvManaged(IntegrationType.SEERR)
            val trimmedUrlOverride = baseUrlOverride?.trim()?.takeIf { it.isNotEmpty() }
            val trimmedKeyOverride = apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() }
            if (envManaged) {
                ensure(trimmedUrlOverride == null && trimmedKeyOverride == null) {
                    MiruError.Conflict(
                        "Seerr integration is managed by environment variables; connection tests cannot override baseUrl or apiKey",
                    )
                }
            }
            val stored = externalIntegrationService.resolve(IntegrationType.SEERR).bind()
            val effectiveBaseUrl =
                trimmedUrlOverride
                    ?: stored?.baseUrl
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Seerr base URL is required",
                            fieldErrors = mapOf("baseUrl" to "is required"),
                        ),
                    )
            val effectiveApiKey =
                trimmedKeyOverride
                    ?: stored?.secret
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Seerr API key is required",
                            fieldErrors = mapOf("apiKey" to "is required"),
                        ),
                    )
            mediaRequestClient.testConnection(baseUrl = effectiveBaseUrl, apiKey = effectiveApiKey).bind()
        }

    private suspend fun countSeerrRequests(sourceInstanceId: String?): Either<MiruError.PersistenceError, Long> =
        if (sourceInstanceId == null) {
            mediaRequestRepository.countBySourceType(IntegrationType.SEERR.wireValue)
        } else {
            mediaRequestRepository.countBySource().map { counts ->
                counts[IntegrationType.SEERR.wireValue to sourceInstanceId] ?: 0L
            }
        }

    private suspend fun countSeerrIssues(sourceInstanceId: String?): Either<MiruError.PersistenceError, Long> =
        when {
            reportedIssueRepository == null -> Either.Right(0L)
            sourceInstanceId == null -> reportedIssueRepository.countBySourceType(IntegrationType.SEERR.wireValue)
            else ->
                reportedIssueRepository.countBySource().map { counts ->
                    counts[IntegrationType.SEERR.wireValue to sourceInstanceId] ?: 0L
                }
        }
}
