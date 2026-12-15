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
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.SeerrRequestRepository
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
    private val seerrRequestRepository: SeerrRequestRepository,
    private val mediaRequestClient: MediaRequestClientPort,
    private val encryptionKey: String?,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val onConfigChanged: () -> Unit = {},
) {
    suspend fun getConfig(): Either<MiruError, SeerrConfigStatus> =
        either {
            val summary = externalIntegrationService.get(IntegrationType.SEERR).bind()
            val settings = SeerrConfigJson.parse(summary?.configJson)
            val cachedCount = seerrRequestRepository.count().bind()
            SeerrConfigStatus(
                configured = summary != null,
                baseUrl = summary?.baseUrl,
                externalUrl = settings.externalUrl,
                showExternalUrlToViewers = settings.showExternalUrlToViewers,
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
    ): Either<MiruError, SeerrConfigStatus> =
        either {
            val validatedExternalUrl = MediaServerExternalUrl.validate(externalUrl).bind()
            val effectiveShowToViewers = validatedExternalUrl != null && showExternalUrlToViewers
            val existingSummary = externalIntegrationService.get(IntegrationType.SEERR).bind()
            val mergedConfigJson =
                SeerrConfigJson.mergeInto(
                    existingConfigJson = existingSummary?.configJson,
                    settings =
                        SeerrConfigSettings(
                            externalUrl = validatedExternalUrl,
                            showExternalUrlToViewers = effectiveShowToViewers,
                        ),
                )
            val normalizedApiKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
            val saved =
                externalIntegrationService
                    .upsert(
                        type = IntegrationType.SEERR,
                        input =
                            ExternalIntegrationUpsertInput(
                                baseUrl = baseUrl,
                                secret = normalizedApiKey,
                                enabled = enabled,
                                configJson = mergedConfigJson,
                            ),
                        requireSecret = true,
                    ).mapLeft(::remapSecretFieldError)
                    .bind()
            val savedSettings = SeerrConfigJson.parse(saved.configJson)
            val cachedCount = seerrRequestRepository.count().bind()
            onConfigChanged()
            SeerrConfigStatus(
                configured = true,
                baseUrl = saved.baseUrl,
                externalUrl = savedSettings.externalUrl,
                showExternalUrlToViewers = savedSettings.showExternalUrlToViewers,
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
            val result =
                transactionRunner
                    .withTransaction("seerr_delete_config") {
                        val deleted = externalIntegrationService.delete(IntegrationType.SEERR).bind()
                        val cleared = if (clearCache) seerrRequestRepository.deleteAll().bind() else 0
                        SeerrConfigDeleteResult(deletedConfig = deleted, clearedCachedRequests = cleared)
                    }.bind()
            if (result.deletedConfig || result.clearedCachedRequests > 0) {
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

    private fun remapSecretFieldError(error: MiruError): MiruError {
        val secretError = (error as? MiruError.ValidationError)?.fieldErrors?.get("secret")
        return if (error !is MiruError.ValidationError || secretError == null) {
            error
        } else {
            val updatedFields = LinkedHashMap<String, String>(error.fieldErrors.size)
            for ((key, value) in error.fieldErrors) {
                updatedFields[if (key == "secret") "apiKey" else key] = value
            }
            val message =
                if (error.message == "Integration secret is required") {
                    "Seerr API key is required"
                } else {
                    error.message.replace("Integration secret", "Seerr API key")
                }
            error.copy(
                message = message,
                fieldErrors = updatedFields + ("apiKey" to secretError),
            )
        }
    }
}
