package app.hononeko.miru.integration

/**
 * Supported non-media-server external API integrations managed through Miru's outbound
 * integrations edge (ADR-003).
 */
enum class IntegrationType(
    val wireValue: String,
    val displayName: String,
) {
    SEERR(wireValue = "seerr", displayName = "Seerr"),
    ;

    companion object {
        fun parse(raw: String?): IntegrationType? =
            when (raw?.trim()?.lowercase()) {
                "seerr" -> SEERR
                else -> null
            }
    }
}

/**
 * Safe, non-secret summary of a persisted external integration connection suitable for admin
 * read paths and API responses. Never carries plaintext or encrypted credentials.
 */
data class ExternalIntegrationSummary(
    val id: String,
    val type: IntegrationType,
    val baseUrl: String,
    val enabled: Boolean,
    val hasSecret: Boolean,
    val configJson: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

/**
 * Decrypted runtime connection passed from core services to outbound integration clients.
 * Always redacts [secret] in [toString].
 */
data class ResolvedExternalIntegration(
    val id: String,
    val type: IntegrationType,
    val baseUrl: String,
    val secret: String?,
    val enabled: Boolean,
    val configJson: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    override fun toString(): String =
        "ResolvedExternalIntegration(id=$id, type=$type, baseUrl=$baseUrl, " +
            "secret=${if (secret != null) "***" else "null"}, enabled=$enabled, " +
            "createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs)"
}

/**
 * Command model for creating or updating an external integration connection.
 *
 * When updating an existing record:
 * - [secret] non-null replaces the encrypted secret.
 * - [clearSecret] = true removes any stored secret.
 * - [secret] == null and [clearSecret] == false retains the previously stored encrypted secret.
 */
data class ExternalIntegrationUpsertInput(
    val baseUrl: String,
    val secret: String? = null,
    val clearSecret: Boolean = false,
    val enabled: Boolean = true,
    val configJson: String = "{}",
) {
    override fun toString(): String =
        "ExternalIntegrationUpsertInput(baseUrl=$baseUrl, " +
            "secret=${if (secret != null) "***" else "null"}, clearSecret=$clearSecret, " +
            "enabled=$enabled)"
}

/**
 * Outcome of testing connectivity and credentials against an external integration endpoint.
 */
data class ExternalIntegrationTestResult(
    val ok: Boolean,
    val version: String? = null,
    val message: String? = null,
)
