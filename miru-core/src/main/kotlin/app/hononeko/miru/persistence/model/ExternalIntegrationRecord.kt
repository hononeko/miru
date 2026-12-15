package app.hononeko.miru.persistence.model

import app.hononeko.miru.integration.IntegrationType

data class ExternalIntegrationRecord(
    val id: String,
    val integrationType: IntegrationType,
    val baseUrl: String,
    val encryptedSecret: String? = null,
    val configJson: String = "{}",
    val enabled: Boolean = true,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    override fun toString(): String =
        "ExternalIntegrationRecord(id=$id, integrationType=$integrationType, baseUrl=$baseUrl, " +
            "encryptedSecret=${if (encryptedSecret != null) "***" else "null"}, " +
            "enabled=$enabled, createdAtMs=$createdAtMs, updatedAtMs=$updatedAtMs)"
}
