@file:Suppress("MatchingDeclarationName")

package app.hononeko.miru.persistence.model

data class BackupSettingsRecord(
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
    val updatedAtMs: Long,
)
