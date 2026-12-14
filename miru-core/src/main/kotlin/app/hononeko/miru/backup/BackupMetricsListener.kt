package app.hononeko.miru.backup

/**
 * Callback seam bridging [app.hononeko.miru.service.DatabaseBackupService] lifecycle events to
 * Prometheus metrics without coupling `:miru-core` to Micrometer.
 */
interface BackupMetricsListener {
    fun onBackupCompleted(
        trigger: BackupTrigger,
        durationNanos: Long,
        compressedSizeBytes: Long,
        completedAtEpochSeconds: Long,
    )

    fun onBackupFailed(
        trigger: BackupTrigger,
        durationNanos: Long,
    )

    fun onStoredInventoryUpdated(
        storedCount: Int,
        storedBytes: Long,
    )

    fun onBackupsPruned(count: Int) = Unit

    fun onS3UploadCompleted(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = Unit

    fun onS3UploadFailed(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = Unit

    fun onS3BackupsPruned(count: Int) = Unit

    companion object {
        val Noop: BackupMetricsListener =
            object : BackupMetricsListener {
                override fun onBackupCompleted(
                    trigger: BackupTrigger,
                    durationNanos: Long,
                    compressedSizeBytes: Long,
                    completedAtEpochSeconds: Long,
                ) = Unit

                override fun onBackupFailed(
                    trigger: BackupTrigger,
                    durationNanos: Long,
                ) = Unit

                override fun onStoredInventoryUpdated(
                    storedCount: Int,
                    storedBytes: Long,
                ) = Unit
            }
    }
}
