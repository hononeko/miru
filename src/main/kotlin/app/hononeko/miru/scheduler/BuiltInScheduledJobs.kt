package app.hononeko.miru.scheduler

import app.hononeko.miru.adapter.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.auth.SessionCleanupService
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.LibraryStatsCollector
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.service.PlexUserSyncService
import app.hononeko.miru.service.ReleaseCheckService
import arrow.core.Either

object BuiltInScheduledJobs {
    const val SESSION_CLEANUP = "session_cleanup"
    const val LIBRARY_DEEP_SCAN = "library_deep_scan"
    const val LIBRARY_METADATA_ENRICH = "library_metadata_enrich"
    const val LIBRARY_ACCESS_SYNC = "library_access_sync"
    const val USER_SYNC = "user_sync"
    const val WRAPPED_PATTERNS_REFRESH = "wrapped_patterns_refresh"
    const val PERSONAL_HIGHLIGHTS_REFRESH = "personal_highlights_refresh"
    const val RELEASE_UPDATE_CHECK = "release_update_check"
}

internal fun createBuiltInScheduledJobDefinitions(
    sessionCleanupService: SessionCleanupService?,
    mediaServerRegistry: MediaServerRegistry?,
    refreshWrappedPatterns: (suspend () -> Either<MiruError, String>)? = null,
    refreshPersonalHighlights: (suspend () -> Either<MiruError, String>)? = null,
    releaseCheckService: ReleaseCheckService? = null,
): List<ScheduledJobDefinition> =
    buildList {
        if (sessionCleanupService != null) {
            add(
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.SESSION_CLEANUP,
                    name = "Auth Session Cleanup",
                    description = "Removes expired authentication sessions from the database and evicts stale cached principals.",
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
                        "Backfills genres, directors, top cast, and studios for cached media items " +
                            "missing enriched metadata across configured media servers.",
                    category = "library",
                    defaultCron = "30 4 * * *",
                    supportsManualRun = true,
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
                        "Pre-warms current-year Personal Wrapped pattern snapshots for active accounts " +
                            "ahead of Year in Review season using their configured time zones.",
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
                        "Refreshes calendar-gated Timely Personal Highlights snapshots for active accounts " +
                            "using their configured time zones.",
                    category = "analytics",
                    defaultCron = "15 3 * * *",
                    supportsManualRun = true,
                    action = refreshPersonalHighlights,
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
    }

internal suspend fun runDeepLibraryScanAcrossServers(
    collectors: List<Pair<ManagedMediaServerRuntime, LibraryStatsCollector>>,
): Either<MiruError, String> {
    val active = collectors.filter { (runtime, _) -> runtime.isConfigured() }
    if (active.isEmpty()) return Either.Right("No configured media servers")

    var succeededServers = 0
    var failedServers = 0
    var totalLibraries = 0
    var totalItems = 0
    var firstError: MiruError? = null

    for ((_, collector) in active) {
        collector.syncDeep(sectionKeyFilter = null).fold(
            ifLeft = { error ->
                failedServers++
                if (firstError == null) firstError = error
            },
            ifRight = { summary ->
                succeededServers++
                totalLibraries += summary.syncedSections
                totalItems += summary.totalItemsSynced
            },
        )
    }

    if (succeededServers == 0 && firstError != null) {
        return Either.Left(firstError)
    }
    val base =
        "Scanned $succeededServers ${plural(succeededServers, "server", "servers")} " +
            "($totalLibraries ${plural(totalLibraries, "library", "libraries")}, " +
            "$totalItems ${plural(totalItems, "item", "items")})"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

internal suspend fun runLibraryMetadataEnrichAcrossServers(
    collectors: List<Pair<ManagedMediaServerRuntime, LibraryStatsCollector>>,
): Either<MiruError, String> {
    val active = collectors.filter { (runtime, _) -> runtime.isConfigured() }
    if (active.isEmpty()) return Either.Right("No configured media servers")

    var enrichedServers = 0
    var alreadyEnrichedServers = 0
    var failedServers = 0
    var totalItems = 0
    var firstError: MiruError? = null

    for ((_, collector) in active) {
        collector.enrichMetadataIfNeeded().fold(
            ifLeft = { error ->
                failedServers++
                if (firstError == null) firstError = error
            },
            ifRight = { summary ->
                if (summary != null) {
                    enrichedServers++
                    totalItems += summary.totalItemsSynced
                } else {
                    alreadyEnrichedServers++
                }
            },
        )
    }

    if (enrichedServers == 0 && alreadyEnrichedServers == 0 && firstError != null) {
        return Either.Left(firstError)
    }
    if (enrichedServers == 0) {
        val base = "Metadata already enriched"
        return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
    }
    val base =
        "Enriched metadata across $enrichedServers ${plural(enrichedServers, "server", "servers")} " +
            "($totalItems ${plural(totalItems, "item", "items")})"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

internal suspend fun runLibraryAccessSyncAcrossServers(
    collectors: List<Pair<ManagedMediaServerRuntime, LibraryStatsCollector>>,
): Either<MiruError, String> {
    val active = collectors.filter { (runtime, _) -> runtime.isConfigured() }
    if (active.isEmpty()) return Either.Right("No configured media servers")

    var succeededServers = 0
    var failedServers = 0
    var totalUsers = 0
    var firstError: MiruError? = null

    for ((_, collector) in active) {
        collector.syncLibraryAccess().fold(
            ifLeft = { error ->
                failedServers++
                if (firstError == null) firstError = error
            },
            ifRight = { count ->
                succeededServers++
                totalUsers += count
            },
        )
    }

    if (succeededServers == 0 && firstError != null) {
        return Either.Left(firstError)
    }
    val base =
        "Synced library access for $totalUsers ${plural(totalUsers, "user", "users")} " +
            "across $succeededServers ${plural(succeededServers, "server", "servers")}"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

internal suspend fun runUserSyncAcrossServers(
    userSyncs: List<Pair<ManagedMediaServerRuntime, PlexUserSyncService>>,
): Either<MiruError, String> {
    val active = userSyncs.filter { (runtime, _) -> runtime.isConfigured() }
    if (active.isEmpty()) return Either.Right("No configured media servers")

    var succeededServers = 0
    var failedServers = 0
    var totalUsers = 0
    var firstError: MiruError? = null

    for ((_, userSync) in active) {
        userSync.syncOnce().fold(
            ifLeft = { error ->
                failedServers++
                if (firstError == null) firstError = error
            },
            ifRight = { count ->
                succeededServers++
                totalUsers += count
            },
        )
    }

    if (succeededServers == 0 && firstError != null) {
        return Either.Left(firstError)
    }
    val base =
        "Synced $totalUsers ${plural(totalUsers, "user", "users")} " +
            "across $succeededServers ${plural(succeededServers, "server", "servers")}"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

private fun plural(
    count: Int,
    singular: String,
    plural: String,
): String = if (count == 1) singular else plural
