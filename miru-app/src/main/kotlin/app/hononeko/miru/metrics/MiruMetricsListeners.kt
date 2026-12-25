package app.hononeko.miru.metrics

import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.backup.BackupMetricsListener
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.persistence.port.CoreWriteOperation
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.WritePriority

internal class MiruDatabaseTelemetryListener(
    private val binder: DatabaseAndJobMetricsBinder,
) : DatabaseTelemetryListener {
    override fun onCoreWrite(
        operation: CoreWriteOperation,
        durationNanos: Long,
    ) = binder.recordCoreWriteDuration(operation.label, durationNanos)

    override fun onWriteWait(
        priority: WritePriority,
        durationNanos: Long,
    ) = binder.recordDbWriteWaitDuration(priority.name.lowercase(), durationNanos)

    override fun onBusyRetry() = binder.recordDbBusyRetry()

    override fun onRollupMaintenance(
        durationNanos: Long,
        rebuilt: Boolean,
    ) = binder.recordRollupMaintenanceDuration(durationNanos, rebuilt)

    override fun onRollupDriftState(pending: Boolean) = binder.setRollupDriftPending(pending)

    override fun onSessionReconcile(
        trigger: String,
        durationNanos: Long,
    ) = binder.recordSessionReconcileDuration(trigger, durationNanos)
}

internal class MiruStatsCacheListener(
    private val binder: CacheAndAnalyticsMetricsBinder,
) : StatsCacheListener {
    override fun onLookup(
        endpoint: StatsCacheEndpoint<*>,
        hit: Boolean,
    ) = binder.recordStatsCacheLookup(endpoint.label, hit)

    override fun onStaleHit(endpoint: StatsCacheEndpoint<*>) = binder.recordStatsCacheStaleHit(endpoint.label)

    override fun onEviction(reason: StatsCacheEvictionReason) = binder.recordStatsCacheEviction(reason)

    override fun onInvalidation(scope: StatsCacheInvalidationScope) = binder.recordStatsCacheInvalidation(scope)
}

internal class MiruBackupMetricsListener(
    private val binder: SystemAndBackupMetricsBinder,
) : BackupMetricsListener {
    override fun onBackupCompleted(
        trigger: BackupTrigger,
        durationNanos: Long,
        compressedSizeBytes: Long,
        completedAtEpochSeconds: Long,
    ) = binder.recordBackupRun(
        trigger = trigger.wireValue,
        success = true,
        durationNanos = durationNanos,
        compressedSizeBytes = compressedSizeBytes,
        completedAtEpochSeconds = completedAtEpochSeconds,
    )

    override fun onBackupFailed(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = binder.recordBackupRun(trigger = trigger.wireValue, success = false, durationNanos = durationNanos)

    override fun onStoredInventoryUpdated(
        storedCount: Int,
        storedBytes: Long,
    ) = binder.updateBackupStoredInventory(storedCount = storedCount, storedBytes = storedBytes)

    override fun onBackupsPruned(count: Int) = binder.recordBackupsPruned(count)

    override fun onS3UploadCompleted(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = binder.recordBackupS3Upload(trigger = trigger.wireValue, success = true, durationNanos = durationNanos)

    override fun onS3UploadFailed(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = binder.recordBackupS3Upload(trigger = trigger.wireValue, success = false, durationNanos = durationNanos)

    override fun onS3BackupsPruned(count: Int) = binder.recordBackupS3Pruned(count)
}
