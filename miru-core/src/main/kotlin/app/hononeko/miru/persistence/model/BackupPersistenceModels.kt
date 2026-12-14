package app.hononeko.miru.persistence.model

data class BackupSettingsRecord(
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
    val updatedAtMs: Long,
)

enum class BackupS3StorageMode(
    val wireValue: String,
) {
    MIRROR("mirror"),
    UPLOAD_ONLY("upload_only"),
    ;

    companion object {
        fun parse(raw: String?): BackupS3StorageMode? =
            when (raw?.trim()?.uppercase()) {
                "MIRROR" -> MIRROR
                "UPLOAD_ONLY" -> UPLOAD_ONLY
                else -> null
            }

        fun fromWireOrNull(raw: String?): BackupS3StorageMode? = parse(raw)
    }
}

@Suppress("LongParameterList")
data class BackupS3ConfigRecord(
    val enabled: Boolean,
    val endpoint: String,
    val region: String,
    val bucket: String,
    val prefix: String,
    val forcePathStyle: Boolean,
    val storageMode: BackupS3StorageMode,
    val clientEncryption: Boolean,
    val encryptedAccessKeyId: String,
    val encryptedSecretAccessKey: String,
    val retentionCount: Int? = null,
    val retentionDays: Int? = null,
    val updatedAtMs: Long,
) {
    override fun toString(): String =
        "BackupS3ConfigRecord(enabled=$enabled, endpoint=$endpoint, region=$region, bucket=$bucket, " +
            "prefix=$prefix, forcePathStyle=$forcePathStyle, storageMode=$storageMode, " +
            "clientEncryption=$clientEncryption, encryptedAccessKeyId=***, encryptedSecretAccessKey=***, " +
            "retentionCount=$retentionCount, retentionDays=$retentionDays, updatedAtMs=$updatedAtMs)"
}
