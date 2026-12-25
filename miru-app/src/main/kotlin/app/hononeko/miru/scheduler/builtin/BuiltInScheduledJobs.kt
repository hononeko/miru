package app.hononeko.miru.scheduler.builtin

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.service.SessionCleanupService
import app.hononeko.miru.config.BackupConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.persistence.model.StaleMediaItemRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.WebhookTargetRepository
import app.hononeko.miru.service.DatabaseBackupService
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.SeerrRequestSyncService
import app.hononeko.miru.service.VersionTelemetryService
import app.hononeko.miru.webhook.StaleMediaWebhookItem
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import app.hononeko.miru.scheduler.ScheduledJobDefinition

private const val MILLIS_PER_DAY = 86_400_000L
private const val BACKGROUND_ROLLUP_INTER_CHUNK_DELAY_MS = 10L
internal const val STALE_MEDIA_WEBHOOK_MAX_ITEMS = 50

object BuiltInScheduledJobs {
    const val SESSION_CLEANUP = "session_cleanup"
    const val LIBRARY_DEEP_SCAN = "library_deep_scan"
    const val LIBRARY_METADATA_ENRICH = "library_metadata_enrich"
    const val LIBRARY_ACCESS_SYNC = "library_access_sync"
    const val LIBRARY_HYGIENE_ALERTS = "library_hygiene_alerts"
    const val USER_SYNC = "user_sync"
    const val WRAPPED_PATTERNS_REFRESH = "wrapped_patterns_refresh"
    const val PERSONAL_HIGHLIGHTS_REFRESH = "personal_highlights_refresh"
    const val STATS_ROLLUP_MAINTENANCE = "stats_rollup_maintenance"
    const val RELEASE_UPDATE_CHECK = "release_update_check"
    const val VERSION_TELEMETRY = "version_telemetry"
    const val DATABASE_BACKUP = DatabaseBackupService.DATABASE_BACKUP_JOB_ID
    const val SEERR_REQUESTS_SYNC = "seerr_requests_sync"
}

@Suppress("LongParameterList", "LongMethod")
internal fun createBuiltInScheduledJobDefinitions(
    sessionCleanupService: SessionCleanupService?,
    mediaServerRegistry: MediaServerRegistry?,
    refreshWrappedPatterns: (suspend () -> Either<MiruError, String>)? = null,
    refreshPersonalHighlights: (suspend () -> Either<MiruError, String>)? = null,
    runRollupMaintenance: (suspend () -> Either<MiruError, String>)? = null,
    releaseCheckService: ReleaseCheckService? = null,
    versionTelemetryService: VersionTelemetryService? = null,
    databaseBackupService: DatabaseBackupService? = null,
    backupConfig: BackupConfig = BackupConfig(),
    libraryRepository: LibraryRepository? = null,
    webhookTargetRepository: WebhookTargetRepository? = null,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    seerrRequestSyncService: SeerrRequestSyncService? = null,
    extraJobDefinitions: List<ScheduledJobDefinition> = emptyList(),
): List<ScheduledJobDefinition> =
    buildList {
        if (sessionCleanupService != null) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.SESSION_CLEANUP,
                    name = "Auth Session Cleanup",
                    description = "Removes expired sign-in sessions and clears stale session cache entries.",
                    category = "maintenance",
                    defaultCron = "0 * * * *",
                    supportsManualRun = true,
                    action = {
                        sessionCleanupService.cleanupOnce().map { removed ->
                            if (removed == 0) {
                                "No expired sessions to remove"
                            } else {
                                "Removed $removed expired ${plural(removed, "session", "sessions")}"
                            }
                        }
                    },
                ),
            )
        }
        if (mediaServerRegistry != null) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.LIBRARY_DEEP_SCAN,
                    name = "Library Deep Scan",
                    description =
                        "Scans all configured media server libraries, updates media item metadata, " +
                            "compacts snapshots, and prunes removed items.",
                    category = "library",
                    defaultCron = "0 4 * * *",
                    supportsManualRun = true,
                    action = { mediaServerRegistry.runDeepLibraryScanAll() },
                ),
            )
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.LIBRARY_METADATA_ENRICH,
                    name = "Library Metadata Enrichment",
                    description =
                        "Fills in missing genres, directors, top cast, and studios for cached media items " +
                            "across configured servers.",
                    category = "library",
                    defaultCron = "30 4 * * *",
                    supportsManualRun = true,
                    defaultRunOnStartup = true,
                    action = { mediaServerRegistry.runLibraryMetadataEnrichAll() },
                ),
            )
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.LIBRARY_ACCESS_SYNC,
                    name = "Library Access Sync",
                    description = "Refreshes per-user shared library permissions from all configured media servers.",
                    category = "library",
                    defaultCron = "0 */6 * * *",
                    supportsManualRun = true,
                    action = { mediaServerRegistry.runLibraryAccessSyncAll() },
                ),
            )
            if (libraryRepository != null && webhookTargetRepository != null) {
                add(
                    createLibraryHygieneAlertsJobDefinition(
                        libraryRepository = libraryRepository,
                        webhookTargetRepository = webhookTargetRepository,
                        webhookEmitter = webhookEmitter,
                        featurePolicy = mediaServerRegistry.featurePolicy,
                    ),
                )
            }
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.USER_SYNC,
                    name = "Media Server User Sync",
                    description = "Synchronizes user rosters, profile avatars, and email links across all configured media servers.",
                    category = "sync",
                    defaultCron = "15 * * * *",
                    supportsManualRun = true,
                    action = { mediaServerRegistry.runUserSyncAll() },
                ),
            )
        }
        if (refreshWrappedPatterns != null) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.WRAPPED_PATTERNS_REFRESH,
                    name = "Wrapped Patterns Refresh",
                    description =
                        "Pre-computes Year in Review insights for active accounts ahead of December " +
                            "using each account's time zone.",
                    category = "analytics",
                    defaultCron = "0 12 30 11 *",
                    supportsManualRun = true,
                    action = refreshWrappedPatterns,
                ),
            )
        }
        if (refreshPersonalHighlights != null) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.PERSONAL_HIGHLIGHTS_REFRESH,
                    name = "Personal Highlights Refresh",
                    description =
                        "Updates seasonal and periodic Personal Highlights for active accounts " +
                            "using each account's time zone.",
                    category = "analytics",
                    defaultCron = "15 5 * * *",
                    supportsManualRun = true,
                    action = refreshPersonalHighlights,
                ),
            )
        }
        if (runRollupMaintenance != null) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.STATS_ROLLUP_MAINTENANCE,
                    name = "Stats Rollup Maintenance",
                    description =
                        "Verifies daily stats rollups, repairs any drift, " +
                            "and refreshes database query statistics.",
                    category = "maintenance",
                    defaultCron = "30 3 * * *",
                    supportsManualRun = true,
                    action = runRollupMaintenance,
                ),
            )
        }
        if (releaseCheckService != null && releaseCheckService.isEnabled) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.RELEASE_UPDATE_CHECK,
                    name = "Release Update Check",
                    description =
                        "Checks GitHub Releases for newer stable Miru versions and refreshes cached update status.",
                    category = "maintenance",
                    defaultCron = "23 */6 * * *",
                    supportsManualRun = true,
                    defaultRunOnStartup = true,
                    triggeredAction = { triggerType ->
                        releaseCheckService.refreshUpdateStatus(force = triggerType == ScheduledJobTriggerType.MANUAL)
                    },
                ),
            )
        }
        if (versionTelemetryService != null && versionTelemetryService.isEnabled) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.VERSION_TELEMETRY,
                    name = "Anonymous Version Telemetry",
                    description =
                        "Sends a daily anonymous heartbeat with only a random installation ID and Miru version " +
                            "(no server URLs, usernames, media metadata, or IP addresses stored).",
                    category = "maintenance",
                    defaultCron = versionTelemetryService.defaultCronExpression(),
                    supportsManualRun = true,
                    defaultRunOnStartup = false,
                    triggeredAction = { triggerType ->
                        versionTelemetryService.reportVersion(force = triggerType == ScheduledJobTriggerType.MANUAL)
                    },
                ),
            )
        }
        if (databaseBackupService != null && databaseBackupService.isSupported) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.DATABASE_BACKUP,
                    name = "Automatic Database Backup",
                    description =
                        "Creates a verified, compressed SQLite backup (.db.gz) and prunes older scheduled " +
                            "backups according to your retention policy.",
                    category = "maintenance",
                    defaultCron = backupConfig.scheduleCron,
                    defaultEnabled = backupConfig.autoEnabled,
                    defaultRunOnStartup = false,
                    supportsManualRun = true,
                    action = { databaseBackupService.runScheduledBackup() },
                ),
            )
        }
        val registeredExtraIds = extraJobDefinitions.mapTo(linkedSetOf()) { it.id }
        addAll(extraJobDefinitions)
        if (seerrRequestSyncService != null && BuiltInScheduledJobs.SEERR_REQUESTS_SYNC !in registeredExtraIds) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.SEERR_REQUESTS_SYNC,
                    name = "Seerr Request Sync",
                    description =
                        "Synchronizes media requests from Seerr, resolves titles against the Canonical Media Graph " +
                            "and Miru users, and refreshes the local request cache.",
                    category = "sync",
                    defaultCron = "30 * * * *",
                    defaultEnabled = true,
                    defaultRunOnStartup = false,
                    supportsManualRun = true,
                    action = { seerrRequestSyncService.runScheduledSync() },
                ),
            )
        }
    }

private fun createLibraryHygieneAlertsJobDefinition(
    libraryRepository: LibraryRepository,
    webhookTargetRepository: WebhookTargetRepository,
    webhookEmitter: WebhookEmitter,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): ScheduledJobDefinition =
    ScheduledJobDefinition(
        id = BuiltInScheduledJobs.LIBRARY_HYGIENE_ALERTS,
        name = "Library Hygiene Alerts",
        description =
            "Scans libraries for stale or unwatched media and sends digest notifications " +
                "to webhooks subscribed to stale-media alerts.",
        category = "library",
        defaultCron = "0 5 * * 1",
        defaultEnabled = false,
        supportsManualRun = true,
        action = {
            runLibraryHygieneAlerts(
                libraryRepository = libraryRepository,
                webhookTargetRepository = webhookTargetRepository,
                webhookEmitter = webhookEmitter,
                featurePolicy = featurePolicy,
            )
        },
    )

internal suspend fun runLibraryHygieneAlerts(
    libraryRepository: LibraryRepository,
    webhookTargetRepository: WebhookTargetRepository,
    webhookEmitter: WebhookEmitter,
    clock: () -> Long = System::currentTimeMillis,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): Either<MiruError, String> =
    either {
        val subscribedTargets =
            webhookTargetRepository
                .findEnabled()
                .bind()
                .filter { WebhookEventType.LIBRARY_STALE_MEDIA_DETECTED in it.subscribedEvents }
        if (subscribedTargets.isEmpty()) {
            return@either "No enabled webhook targets subscribed to library.stale_media_detected"
        }

        val sections =
            libraryRepository
                .findAllSections()
                .bind()
                .filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
        if (sections.isEmpty()) {
            return@either "No library sections available to scan"
        }

        val nowMs = clock()
        val targetsByThreshold = subscribedTargets.groupBy { it.staleMediaUnwatchedDays }
        var emittedDigests = 0
        val affectedSections = linkedSetOf<Pair<String, String>>()

        for ((unwatchedDays, targets) in targetsByThreshold) {
            val cutoffMs = nowMs - unwatchedDays.toLong() * MILLIS_PER_DAY
            val matchingSections =
                sections.filter { section -> targets.any { it.matchesServer(section.serverId) } }
            for (section in matchingSections) {
                val report =
                    libraryRepository
                        .findStaleMedia(
                            serverId = section.serverId,
                            sectionKey = section.sectionKey,
                            unwatchedCutoffMs = cutoffMs,
                            neverPlayedOnly = false,
                            sort = StaleMediaSort.SIZE_DESC,
                            limit = STALE_MEDIA_WEBHOOK_MAX_ITEMS,
                            offset = 0,
                        ).bind()
                if (report.totalStaleCount <= 0) continue

                val payloadItems = report.items.map { it.toStaleMediaWebhookItem(nowMs) }
                val emitted =
                    webhookEmitter.emit(
                        WebhookEvent.LibraryStaleMediaDetected(
                            serverId = section.serverId,
                            sectionKey = section.sectionKey,
                            sectionTitle = section.title,
                            sectionType = section.sectionType,
                            unwatchedDays = unwatchedDays,
                            totalStaleCount = report.totalStaleCount.toLong(),
                            totalReclaimableBytes = report.totalReclaimableBytes,
                            neverPlayedCount = report.neverPlayedCount.toLong(),
                            truncated = report.totalStaleCount > payloadItems.size,
                            items = payloadItems,
                            timestampMs = nowMs,
                        ),
                    )
                if (emitted) {
                    emittedDigests++
                    affectedSections += section.serverId to section.sectionKey
                }
            }
        }

        if (emittedDigests == 0) {
            "No stale media detected across checked sections"
        } else {
            "Emitted $emittedDigests stale media ${plural(emittedDigests, "digest", "digests")} " +
                "across ${affectedSections.size} ${plural(affectedSections.size, "section", "sections")}"
        }
    }

private fun StaleMediaItemRecord.toStaleMediaWebhookItem(nowMs: Long): StaleMediaWebhookItem =
    StaleMediaWebhookItem(
        ratingKey = item.ratingKey,
        mediaType = item.mediaType,
        title = item.title,
        grandparentTitle = item.grandparentTitle,
        year = item.year,
        fileSizeBytes = item.tech.fileSizeBytes,
        videoResolution = item.tech.videoResolution,
        addedAtMs = item.addedAtMs,
        lastPlayedAtMs = lastPlayedAtMs,
        daysSinceAdded = ((nowMs - item.addedAtMs).coerceAtLeast(0L)) / MILLIS_PER_DAY,
        daysSinceLastPlayed = lastPlayedAtMs?.let { ((nowMs - it).coerceAtLeast(0L)) / MILLIS_PER_DAY },
        playCount = playCount,
    )

internal suspend fun runStatsRollupMaintenance(
    playbackHistoryRepository: PlaybackWriteRepository,
    optimizeQueryPlanner: suspend () -> Either<MiruError, Unit>,
    interChunkDelayMs: Long = BACKGROUND_ROLLUP_INTER_CHUNK_DELAY_MS,
): Either<MiruError, String> =
    either {
        val summary =
            playbackHistoryRepository
                .reconcileStatsRollupsChunked(interChunkDelayMs = interChunkDelayMs)
                .bind()
        optimizeQueryPlanner().bind()
        when {
            summary.rebuilt -> {
                val verb = if (summary.resumed) "Resumed and rebuilt" else "Rebuilt"
                val playsLabel = if (summary.rowsProcessed == 1L) "play" else "plays"
                val chunksLabel = plural(summary.chunksProcessed, "chunk", "chunks")
                "$verb stats rollups (${summary.rowsProcessed} $playsLabel in ${summary.chunksProcessed} $chunksLabel)"
            }
            summary.enrichmentUpdated -> "Updated rollup enrichment watermark; stats rollups in sync"
            else -> "Stats rollups in sync"
        }
    }

private fun plural(
    count: Int,
    singular: String,
    plural: String,
): String = if (count == 1) singular else plural
