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
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import arrow.core.Either
import arrow.core.raise.either

/**
 * Non-secret status view of the persisted Seerr integration configuration for admin read paths.
 */
data class SeerrConfigStatus(
    val configured: Boolean,
    val baseUrl: String?,
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
    val allowTriage: Boolean = true,
    val enabled: Boolean,
    val hasApiKey: Boolean,
    val encryptionKeyConfigured: Boolean,
    val createdAtMs: Long?,
    val updatedAtMs: Long?,
    val cachedRequestCount: Long,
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
 * over [ExternalIntegrationService] and [MediaRequestClientPort] (ADR-003 / MRU-263).
 */
class SeerrIntegrationService(
    private val externalIntegrationService: ExternalIntegrationService,
    private val mediaRequestRepository: MediaRequestRepository,
    private val mediaRequestClient: MediaRequestClientPort,
    private val encryptionKey: String?,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val onConfigChanged: () -> Unit = {},
    private val onConfigEnabled: () -> Unit = {},
    private val reportedIssueRepository: ReportedIssueRepository? = null,
) {
    suspend fun getConfig(): Either<MiruError, SeerrConfigStatus> =
        either {
            val summary = externalIntegrationService.get(IntegrationType.SEERR).bind()
            val settings = SeerrConfigJson.parse(summary?.configJson)
            val cachedCount = countSeerrRequests().bind()
            SeerrConfigStatus(
                configured = summary != null,
                baseUrl = summary?.baseUrl,
                externalUrl = settings.externalUrl,
                showExternalUrlToViewers = settings.showExternalUrlToViewers,
                allowTriage = settings.allowTriage,
                enabled = summary?.enabled ?: false,
                hasApiKey = summary?.hasSecret ?: false,
                encryptionKeyConfigured = CredentialCrypto.validateKey(encryptionKey).isRight(),
                createdAtMs = summary?.createdAtMs,
                updatedAtMs = summary?.updatedAtMs,
                cachedRequestCount = cachedCount,
            )
        }

    suspend fun saveConfig(
        baseUrl: String,
        apiKey: String? = null,
        enabled: Boolean = true,
        externalUrl: String? = null,
        showExternalUrlToViewers: Boolean = false,
        allowTriage: Boolean = true,
    ): Either<MiruError, SeerrConfigStatus> =
        either {
            val validatedExternalUrl = MediaServerExternalUrl.validate(externalUrl).bind()
            val effectiveShowToViewers = validatedExternalUrl != null && showExternalUrlToViewers
            val serializedConfigJson =
                SeerrConfigJson.serialize(
                    SeerrConfigSettings(
                        externalUrl = validatedExternalUrl,
                        showExternalUrlToViewers = effectiveShowToViewers,
                        allowTriage = allowTriage,
                    ),
                )
            val normalizedApiKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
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
                                            enabled = enabled,
                                            configJson = serializedConfigJson,
                                        ),
                                    requireSecret = true,
                                ).bind()
                        val parsedSettings = SeerrConfigJson.parse(upserted.configJson)
                        mediaRequestRepository
                            .upsertSourceSettings(
                                MediaRequestSourceSettingsRecord(
                                    sourceType = IntegrationType.SEERR.wireValue,
                                    sourceInstanceId = upserted.id,
                                    serverId = null,
                                    syncEnabled = upserted.enabled,
                                    allowTriage = parsedSettings.allowTriage,
                                    showExternalUrlToViewers = parsedSettings.showExternalUrlToViewers,
                                    updatedAtMs = upserted.updatedAtMs,
                                ),
                            ).map {}
                            .bind()
                        if (upserted.enabled) {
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
                        upserted to parsedSettings
                    }.bind()
            val cachedCount = countSeerrRequests().bind()
            onConfigChanged()
            if (saved.enabled) {
                onConfigEnabled()
            }
            SeerrConfigStatus(
                configured = true,
                baseUrl = saved.baseUrl,
                externalUrl = savedSettings.externalUrl,
                showExternalUrlToViewers = savedSettings.showExternalUrlToViewers,
                allowTriage = savedSettings.allowTriage,
                enabled = saved.enabled,
                hasApiKey = saved.hasSecret,
                encryptionKeyConfigured = CredentialCrypto.validateKey(encryptionKey).isRight(),
                createdAtMs = saved.createdAtMs,
                updatedAtMs = saved.updatedAtMs,
                cachedRequestCount = cachedCount,
            )
        }

    suspend fun deleteConfig(clearCache: Boolean = true): Either<MiruError, SeerrConfigDeleteResult> =
        either {
            val (result, clearedIssues) =
                transactionRunner
                    .withTransaction("seerr_delete_config") {
                        val existingId = externalIntegrationService.get(IntegrationType.SEERR).bind()?.id
                        val deleted = externalIntegrationService.delete(IntegrationType.SEERR).bind()
                        if (existingId != null) {
                            mediaRequestRepository.deleteSourceSettings(IntegrationType.SEERR.wireValue, existingId).map {}.bind()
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

    suspend fun testConnection(
        baseUrlOverride: String? = null,
        apiKeyOverride: String? = null,
    ): Either<MiruError, ExternalIntegrationTestResult> =
        either {
            val stored = externalIntegrationService.resolve(IntegrationType.SEERR).bind()
            val effectiveBaseUrl =
                baseUrlOverride?.trim()?.takeIf { it.isNotEmpty() }
                    ?: stored?.baseUrl
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Seerr base URL is required",
                            fieldErrors = mapOf("baseUrl" to "is required"),
                        ),
                    )
            val effectiveApiKey =
                apiKeyOverride?.trim()?.takeIf { it.isNotEmpty() }
                    ?: stored?.secret
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Seerr API key is required",
                            fieldErrors = mapOf("apiKey" to "is required"),
                        ),
                    )
            mediaRequestClient.testConnection(baseUrl = effectiveBaseUrl, apiKey = effectiveApiKey).bind()
        }

    private suspend fun countSeerrRequests(): Either<MiruError.PersistenceError, Long> =
        mediaRequestRepository.countBySourceType(IntegrationType.SEERR.wireValue)
}
