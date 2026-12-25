package app.hononeko.miru.metrics

import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheEvictionReason
import app.hononeko.miru.analytics.cache.StatsCacheInvalidationScope
import app.hononeko.miru.artwork.ArtworkCacheLookupResult
import app.hononeko.miru.artwork.ArtworkCacheTier
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.persistence.port.CoreWriteOperation
import app.hononeko.miru.persistence.port.WritePriority
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain

class MiruMetricsTelemetryTest :
    FunSpec({
        test("telemetry listener adapters record database, cache, analytics, artwork, and backup metrics into shared registry") {
            val telemetry = MiruMetricsTelemetry()
            val service = MiruMetricsService(registry = telemetry.registry, telemetry = telemetry)
            try {
                val dbListener = telemetry.databaseTelemetryListener()
                dbListener.onCoreWrite(CoreWriteOperation.SESSION_FINALIZE, 2_500_000L)
                dbListener.onWriteWait(WritePriority.HIGH, 500_000L)
                dbListener.onBusyRetry()
                dbListener.onRollupMaintenance(10_000_000L, rebuilt = true)
                dbListener.onRollupDriftState(pending = true)
                dbListener.onSessionReconcile("ws", 1_000_000L)

                val statsListener = telemetry.statsCacheListener()
                statsListener.onLookup(StatsCacheEndpoint.Overview, hit = true)
                statsListener.onLookup(StatsCacheEndpoint.Overview, hit = false)
                statsListener.onStaleHit(StatsCacheEndpoint.Overview)
                statsListener.onEviction(StatsCacheEvictionReason.CAPACITY)
                statsListener.onInvalidation(StatsCacheInvalidationScope.PLAYBACK)

                val analyticsListener = telemetry.analyticsQueryTelemetryListener()
                analyticsListener.onAnalyticsQuery("overview", "30d", 5_000_000L)

                val artworkListener = telemetry.artworkCacheMetricsListener()
                artworkListener.onLookup(ArtworkCacheTier.L1, ArtworkCacheLookupResult.HIT)
                artworkListener.onLookup(ArtworkCacheTier.L2, ArtworkCacheLookupResult.MISS)

                val backupListener = telemetry.backupMetricsListener()
                backupListener.onBackupCompleted(
                    trigger = BackupTrigger.MANUAL,
                    durationNanos = 15_000_000L,
                    compressedSizeBytes = 4_096L,
                    completedAtEpochSeconds = 1_760_000_000L,
                )
                backupListener.onBackupFailed(BackupTrigger.SCHEDULED, 3_000_000L)
                backupListener.onStoredInventoryUpdated(storedCount = 2, storedBytes = 8_192L)
                backupListener.onBackupsPruned(count = 1)
                backupListener.onS3UploadCompleted(BackupTrigger.SCHEDULED, 8_000_000L)
                backupListener.onS3UploadFailed(BackupTrigger.MANUAL, 2_000_000L)
                backupListener.onS3BackupsPruned(count = 3)

                val scraped = service.scrape()
                scraped shouldContain MiruMetricsService.METRIC_CORE_WRITE_DURATION_SECONDS
                scraped shouldContain MiruMetricsService.METRIC_DB_WRITE_WAIT_DURATION_SECONDS
                scraped shouldContain "${MiruMetricsService.METRIC_DB_BUSY_RETRIES_TOTAL} 1.0"
                scraped shouldContain MiruMetricsService.METRIC_ROLLUP_MAINTENANCE_DURATION_SECONDS
                scraped shouldContain "${MiruMetricsService.METRIC_ROLLUP_DRIFT_PENDING} 1.0"
                scraped shouldContain MiruMetricsService.METRIC_SESSION_RECONCILE_DURATION_SECONDS
                scraped shouldContain MiruMetricsService.METRIC_STATS_CACHE_HITS_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_STATS_CACHE_MISSES_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_STATS_CACHE_STALE_HITS_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_STATS_CACHE_EVICTIONS_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_STATS_CACHE_INVALIDATIONS_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_ANALYTICS_QUERY_DURATION_SECONDS
                scraped shouldContain MiruMetricsService.METRIC_ARTWORK_CACHE_REQUESTS_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_BACKUPS_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_BACKUP_DURATION_SECONDS
                scraped shouldContain "${MiruMetricsService.METRIC_BACKUP_LAST_SIZE_BYTES} 4096.0"
                scraped shouldContain "${MiruMetricsService.METRIC_BACKUP_STORED_COUNT} 2.0"
                scraped shouldContain "${MiruMetricsService.METRIC_BACKUP_STORED_BYTES} 8192.0"
                scraped shouldContain "${MiruMetricsService.METRIC_BACKUP_PRUNED_TOTAL} 1.0"
                scraped shouldContain MiruMetricsService.METRIC_BACKUP_S3_UPLOADS_TOTAL
                scraped shouldContain MiruMetricsService.METRIC_BACKUP_S3_UPLOAD_DURATION_SECONDS
                scraped shouldContain "${MiruMetricsService.METRIC_BACKUP_S3_PRUNED_TOTAL} 3.0"
            } finally {
                service.close()
            }
        }
    })
