package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.DeclaredExternalIntegration
import app.hononeko.miru.integration.ExternalIntegrationConfigSpec
import app.hononeko.miru.integration.ExternalIntegrationSpecs
import app.hononeko.miru.integration.ExternalIntegrationSummary
import app.hononeko.miru.integration.ExternalIntegrationUpsertInput
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.ResolvedExternalIntegration
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import app.hononeko.miru.persistence.repository.ExternalIntegrationRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.serialization.json.JsonObject
import java.util.UUID

private const val MAX_SECRET_LENGTH = 1_024
private const val MAX_CONFIG_JSON_BYTES = 16 * 1024

/**
 * Core orchestration service managing persisted external API integration connections with SSRF
 * base-URL validation, record-bound AES-256-GCM credential encryption, per-integration allowlist
 * config validation ([ExternalIntegrationConfigSpec]), and strict secret redaction.
 */
class ExternalIntegrationService(
    private val repository: ExternalIntegrationRepository,
    private val encryptionKey: String?,
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val validateSsrfDns: Boolean = true,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Long = System::currentTimeMillis,
    private val configSpecs: Map<IntegrationType, ExternalIntegrationConfigSpec> = ExternalIntegrationSpecs.defaultSpecs(),
    private val declaredIntegrations: Map<IntegrationType, DeclaredExternalIntegration> = emptyMap(),
) {
    fun isEnvManaged(type: IntegrationType): Boolean = type in declaredIntegrations

    suspend fun list(): Either<MiruError, List<ExternalIntegrationSummary>> =
        either {
            val persisted = repository.findAll().bind()
            val persistedByType = persisted.associateBy { it.integrationType }
            val result = ArrayList<ExternalIntegrationSummary>(persisted.size + declaredIntegrations.size)
            for (record in persisted) {
                val declared = declaredIntegrations[record.integrationType]
                result +=
                    if (declared != null) {
                        declared.toSummary(instanceId = record.id)
                    } else {
                        record.toSummary()
                    }
            }
            for ((type, declared) in declaredIntegrations) {
                if (type !in persistedByType) {
                    result += declared.toSummary(instanceId = declared.defaultInstanceId)
                }
            }
            result
        }

    suspend fun get(type: IntegrationType): Either<MiruError, ExternalIntegrationSummary?> =
        either {
            val declared = declaredIntegrations[type]
            val existing = repository.findByType(type).bind()
            if (declared != null) {
                declared.toSummary(instanceId = existing?.id ?: declared.defaultInstanceId)
            } else {
                existing?.toSummary()
            }
        }

    suspend fun resolve(
        type: IntegrationType,
        requireEnabled: Boolean = false,
    ): Either<MiruError, ResolvedExternalIntegration?> =
        either {
            val declared = declaredIntegrations[type]
            val record = repository.findByType(type).bind()
            if (declared != null) {
                ensure(!requireEnabled || declared.enabled) {
                    MiruError.Conflict("${type.displayName} integration is disabled")
                }
                return@either declared.toResolved(instanceId = record?.id ?: declared.defaultInstanceId)
            }
            if (record == null) return@either null
            ensure(!requireEnabled || record.enabled) {
                MiruError.Conflict("${type.displayName} integration is disabled")
            }
            val decryptedSecret =
                record.encryptedSecret?.let { ciphertext ->
                    CredentialCrypto
                        .decrypt(
                            encrypted = ciphertext,
                            encryptionKey = encryptionKey,
                            purpose = CredentialPurpose.EXTERNAL_INTEGRATION_SECRET,
                            recordId = record.id,
                        ).bind()
                }
            ResolvedExternalIntegration(
                id = record.id,
                type = record.integrationType,
                baseUrl = record.baseUrl,
                secret = decryptedSecret,
                enabled = record.enabled,
                configJson = record.configJson,
                createdAtMs = record.createdAtMs,
                updatedAtMs = record.updatedAtMs,
                envManaged = false,
            )
        }

    suspend fun upsert(
        type: IntegrationType,
        input: ExternalIntegrationUpsertInput,
        requireSecret: Boolean = false,
    ): Either<MiruError, ExternalIntegrationSummary> =
        either {
            ensure(type !in declaredIntegrations) {
                MiruError.Conflict(
                    "${type.displayName} integration is managed by environment variables and cannot be modified in the Admin UI",
                )
            }
            val spec = resolveSpec(type).bind()
            val normalizedBaseUrl = validateBaseUrl(type = type, rawUrl = input.baseUrl).bind()
            val normalizedConfigJson = validateAndNormalizeConfigJson(spec = spec, rawConfigJson = input.configJson).bind()
            val existing = repository.findByType(type).bind()
            val nowMs = clock()
            val recordId = existing?.id ?: idGenerator()
            val createdAtMs = existing?.createdAtMs ?: nowMs

            val nextEncryptedSecret =
                resolveNextEncryptedSecret(
                    spec = spec,
                    recordId = recordId,
                    existingEncryptedSecret = existing?.encryptedSecret,
                    input = input,
                    requireSecret = requireSecret,
                ).bind()

            val record =
                ExternalIntegrationRecord(
                    id = recordId,
                    integrationType = type,
                    baseUrl = normalizedBaseUrl,
                    encryptedSecret = nextEncryptedSecret,
                    configJson = normalizedConfigJson,
                    enabled = input.enabled,
                    createdAtMs = createdAtMs,
                    updatedAtMs = nowMs,
                )
            repository.upsert(record).bind().toSummary()
        }

    suspend fun delete(type: IntegrationType): Either<MiruError, Boolean> =
        either {
            ensure(type !in declaredIntegrations) {
                MiruError.Conflict(
                    "${type.displayName} integration is managed by environment variables and cannot be removed in the Admin UI",
                )
            }
            repository.deleteByType(type).bind()
        }

    private fun resolveSpec(type: IntegrationType): Either<MiruError.ValidationError, ExternalIntegrationConfigSpec> =
        either {
            configSpecs[type]
                ?: raise(
                    MiruError.ValidationError(
                        message = "Unsupported external integration type '${type.wireValue}'",
                        fieldErrors = mapOf("type" to "no config specification registered for '${type.wireValue}'"),
                    ),
                )
        }

    private fun validateBaseUrl(
        type: IntegrationType,
        rawUrl: String,
    ): Either<MiruError, String> =
        if (validateSsrfDns) {
            MediaServerUrlSafety.validateAndResolveBaseUrl(
                rawUrl = rawUrl,
                fieldName = "baseUrl",
                provider = type.wireValue,
                dnsResolver = dnsResolver,
            )
        } else {
            MediaServerUrlSafety.validateBaseUrlSyntax(
                rawUrl = rawUrl,
                fieldName = "baseUrl",
            )
        }

    private fun resolveNextEncryptedSecret(
        spec: ExternalIntegrationConfigSpec,
        recordId: String,
        existingEncryptedSecret: String?,
        input: ExternalIntegrationUpsertInput,
        requireSecret: Boolean,
    ): Either<MiruError, String?> =
        either {
            val fieldName = spec.secretFieldName
            val label = spec.secretDisplayName

            ensure(!(input.clearSecret && input.secret != null)) {
                MiruError.ValidationError(
                    message = "Cannot both set and clear $label",
                    fieldErrors = mapOf(fieldName to "cannot be provided when clearSecret is true"),
                )
            }

            val rawSecret = input.secret
            val nextEncrypted: String? =
                when {
                    input.clearSecret -> null

                    rawSecret != null -> {
                        val trimmed = rawSecret.trim()
                        ensure(
                            trimmed.isNotEmpty() &&
                                trimmed.length <= MAX_SECRET_LENGTH &&
                                trimmed.none { it.isISOControl() },
                        ) {
                            MiruError.ValidationError(
                                message = "$label must be a non-blank single-line value",
                                fieldErrors = mapOf(fieldName to "must be between 1 and $MAX_SECRET_LENGTH printable characters"),
                            )
                        }
                        CredentialCrypto.validateKey(encryptionKey).map {}.bind()
                        CredentialCrypto
                            .encrypt(
                                plaintext = trimmed,
                                encryptionKey = encryptionKey,
                                purpose = CredentialPurpose.EXTERNAL_INTEGRATION_SECRET,
                                recordId = recordId,
                            ).bind()
                    }

                    else -> existingEncryptedSecret
                }

            ensure(!requireSecret || nextEncrypted != null) {
                MiruError.ValidationError(
                    message = "$label is required",
                    fieldErrors = mapOf(fieldName to "is required"),
                )
            }

            nextEncrypted
        }

    private fun validateAndNormalizeConfigJson(
        spec: ExternalIntegrationConfigSpec,
        rawConfigJson: String,
    ): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = rawConfigJson.trim().ifEmpty { "{}" }
            ensure(trimmed.toByteArray(Charsets.UTF_8).size <= MAX_CONFIG_JSON_BYTES) {
                MiruError.ValidationError(
                    message = "Integration config exceeds maximum size ($MAX_CONFIG_JSON_BYTES bytes)",
                    fieldErrors = mapOf("configJson" to "must be at most $MAX_CONFIG_JSON_BYTES bytes"),
                )
            }
            val parsed =
                Either
                    .catch { MiruJson.parseToJsonElement(trimmed) }
                    .mapLeft {
                        MiruError.ValidationError(
                            message = "Integration config must be valid JSON",
                            fieldErrors = mapOf("configJson" to "must be a valid JSON object"),
                        )
                    }.bind()
            val obj =
                parsed as? JsonObject
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Integration config must be a JSON object",
                            fieldErrors = mapOf("configJson" to "must be a JSON object"),
                        ),
                    )
            val unknownKeys = obj.keys.filterNot { it in spec.allowedConfigKeys }.sorted()
            ensure(unknownKeys.isEmpty()) {
                val allowedSummary =
                    if (spec.allowedConfigKeys.isEmpty()) {
                        "none"
                    } else {
                        spec.allowedConfigKeys.sorted().joinToString(", ")
                    }
                MiruError.ValidationError(
                    message = "Unsupported ${spec.type.displayName} config key(s): ${unknownKeys.joinToString(", ")}",
                    fieldErrors =
                        mapOf(
                            "configJson" to
                                "unsupported key(s): ${unknownKeys.joinToString(", ")} " +
                                "(allowed non-secret keys for ${spec.type.displayName}: $allowedSummary)",
                        ),
                )
            }
            val normalizedObj = spec.validateConfigObject(obj).bind()
            normalizedObj.toString()
        }
}

private fun ExternalIntegrationRecord.toSummary(): ExternalIntegrationSummary =
    ExternalIntegrationSummary(
        id = id,
        type = integrationType,
        baseUrl = baseUrl,
        enabled = enabled,
        hasSecret = !encryptedSecret.isNullOrBlank(),
        configJson = configJson,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        envManaged = false,
    )

private fun DeclaredExternalIntegration.toSummary(instanceId: String): ExternalIntegrationSummary =
    ExternalIntegrationSummary(
        id = instanceId,
        type = type,
        baseUrl = baseUrl,
        enabled = enabled,
        hasSecret = !secret.isNullOrBlank(),
        configJson = configJson,
        createdAtMs = null,
        updatedAtMs = null,
        envManaged = true,
    )

private fun DeclaredExternalIntegration.toResolved(instanceId: String): ResolvedExternalIntegration =
    ResolvedExternalIntegration(
        id = instanceId,
        type = type,
        baseUrl = baseUrl,
        secret = secret,
        enabled = enabled,
        configJson = configJson,
        createdAtMs = null,
        updatedAtMs = null,
        envManaged = true,
    )
