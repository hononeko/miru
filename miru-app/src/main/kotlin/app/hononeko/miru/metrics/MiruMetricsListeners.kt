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
    private val telemetry: MiruMetricsTelemetry,
) : DatabaseTelemetryListener {
    override fun onCoreWrite(
        operation: CoreWriteOperation,
        durationNanos: Long,
    ) = telemetry.recordCoreWriteDuration(operation.label, durationNanos)

    override fun onWriteWait(
        priority: WritePriority,
        durationNanos: Long,
    ) = telemetry.recordDbWriteWaitDuration(priority.name.lowercase(), durationNanos)

    override fun onBusyRetry() = telemetry.recordDbBusyRetry()

    override fun onRollupMaintenance(
        durationNanos: Long,
        rebuilt: Boolean,
    ) = telemetry.recordRollupMaintenanceDuration(durationNanos, rebuilt)

    override fun onRollupDriftState(pending: Boolean) = telemetry.setRollupDriftPending(pending)

    override fun onSessionReconcile(
        trigger: String,
        durationNanos: Long,
    ) = telemetry.recordSessionReconcileDuration(trigger, durationNanos)
}

internal class MiruStatsCacheListener(
    private val telemetry: MiruMetricsTelemetry,
) : StatsCacheListener {
    override fun onLookup(
        endpoint: StatsCacheEndpoint<*>,
        hit: Boolean,
    ) = telemetry.recordStatsCacheLookup(endpoint.label, hit)

    override fun onStaleHit(endpoint: StatsCacheEndpoint<*>) = telemetry.recordStatsCacheStaleHit(endpoint.label)

    override fun onEviction(reason: StatsCacheEvictionReason) = telemetry.recordStatsCacheEviction(reason)

    override fun onInvalidation(scope: StatsCacheInvalidationScope) = telemetry.recordStatsCacheInvalidation(scope)
}

internal class MiruBackupMetricsListener(
    private val telemetry: MiruMetricsTelemetry,
) : BackupMetricsListener {
    override fun onBackupCompleted(
        trigger: BackupTrigger,
        durationNanos: Long,
        compressedSizeBytes: Long,
        completedAtEpochSeconds: Long,
    ) = telemetry.recordBackupRun(
        trigger = trigger.wireValue,
        success = true,
        durationNanos = durationNanos,
        compressedSizeBytes = compressedSizeBytes,
        completedAtEpochSeconds = completedAtEpochSeconds,
    )

    override fun onBackupFailed(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = telemetry.recordBackupRun(trigger = trigger.wireValue, success = false, durationNanos = durationNanos)

    override fun onStoredInventoryUpdated(
        storedCount: Int,
        storedBytes: Long,
    ) = telemetry.updateBackupStoredInventory(storedCount = storedCount, storedBytes = storedBytes)

    override fun onBackupsPruned(count: Int) = telemetry.recordBackupsPruned(count)

    override fun onS3UploadCompleted(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = telemetry.recordBackupS3Upload(trigger = trigger.wireValue, success = true, durationNanos = durationNanos)

    override fun onS3UploadFailed(
        trigger: BackupTrigger,
        durationNanos: Long,
    ) = telemetry.recordBackupS3Upload(trigger = trigger.wireValue, success = false, durationNanos = durationNanos)

    override fun onS3BackupsPruned(count: Int) = telemetry.recordBackupS3Pruned(count)
}
