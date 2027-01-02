package app.hononeko.miru.runtime

import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.ReportedIssueSyncService

internal fun createMediaRequestsSyncJobDefinition(syncService: MediaRequestSyncService): ScheduledJobDefinition =
    ScheduledJobDefinition(
        id = BuiltInScheduledJobs.MEDIA_REQUESTS_SYNC,
        name = "Media Requests Sync",
        description =
            "Synchronizes media requests from configured request sources (such as Silo and Seerr), " +
                "resolves titles against the Canonical Media Graph and Miru users, and refreshes the local cache.",
        category = "sync",
        defaultCron = "*/10 * * * *",
        defaultEnabled = true,
        defaultRunOnStartup = false,
        supportsManualRun = true,
        action = { syncService.runScheduledSync() },
    )

internal fun createReportedIssuesSyncJobDefinition(syncService: ReportedIssueSyncService): ScheduledJobDefinition =
    ScheduledJobDefinition(
        id = BuiltInScheduledJobs.REPORTED_ISSUES_SYNC,
        name = "Reported Issues Sync",
        description =
            "Synchronizes reported media issues from configured sources (such as Silo and Seerr), " +
                "resolves titles against the Canonical Media Graph and Miru users, and refreshes the local cache.",
        category = "sync",
        defaultCron = "*/15 * * * *",
        defaultEnabled = true,
        defaultRunOnStartup = false,
        supportsManualRun = true,
        action = { syncService.runScheduledSync() },
    )
