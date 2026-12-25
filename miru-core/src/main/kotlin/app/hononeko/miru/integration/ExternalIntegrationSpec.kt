package app.hononeko.miru.integration

import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.right
import kotlinx.serialization.json.JsonObject

/**
 * Pure per-integration metadata and config-schema specification (ADR-003).
 *
 * Enforces an explicit per-integration allowlist of permitted non-secret `config_json` keys
 * (eliminating brittle secret-key denylists) and defines the integration's credential field name
 * and display label so validation errors require no post-hoc string rewriting.
 */
interface ExternalIntegrationConfigSpec {
    val type: IntegrationType
    val requiredFeature: MiruFeature

    /** Field key used in `MiruError.ValidationError.fieldErrors` for this integration's encrypted secret. */
    val secretFieldName: String
        get() = "secret"

    /** Human-readable label used in validation messages for this integration's encrypted secret. */
    val secretDisplayName: String
        get() = "${type.displayName} secret"

    /** Explicit allowlist of permitted top-level non-secret keys in `external_integrations.config_json`. */
    val allowedConfigKeys: Set<String>

    /**
     * Validates and normalizes a top-level `config_json` object whose keys have already been
     * verified against [allowedConfigKeys].
     */
    fun validateConfigObject(obj: JsonObject): Either<MiruError.ValidationError, JsonObject> = obj.right()
}

/**
 * Default built-in [ExternalIntegrationConfigSpec] registry for `:miru-core` services.
 */
object ExternalIntegrationSpecs {
    fun defaultSpecs(): Map<IntegrationType, ExternalIntegrationConfigSpec> =
        mapOf(
            IntegrationType.SEERR to SeerrConfigSpec,
        )
}
