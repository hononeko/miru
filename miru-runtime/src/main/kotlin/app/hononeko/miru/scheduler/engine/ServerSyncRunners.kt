package app.hononeko.miru.scheduler.engine

import app.hononeko.miru.adapter.runtime.ManagedMediaServerRuntime
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.collector.LibraryStatsCollector
import app.hononeko.miru.adapter.runtime.MediaUserSyncService
import arrow.core.Either

suspend fun runDeepLibraryScanAcrossServers(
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
        "Scanned $succeededServers ${pluralize(succeededServers, "server", "servers")} " +
            "($totalLibraries ${pluralize(totalLibraries, "library", "libraries")}, " +
            "$totalItems ${pluralize(totalItems, "item", "items")})"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

suspend fun runLibraryMetadataEnrichAcrossServers(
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
                    enrichedServers += 1
                    totalItems += summary.totalItemsSynced
                } else {
                    alreadyEnrichedServers += 1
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
        "Enriched metadata across $enrichedServers ${pluralize(enrichedServers, "server", "servers")} " +
            "($totalItems ${pluralize(totalItems, "item", "items")})"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

suspend fun runLibraryAccessSyncAcrossServers(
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
        "Synced library access for $totalUsers ${pluralize(totalUsers, "user", "users")} " +
            "across $succeededServers ${pluralize(succeededServers, "server", "servers")}"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

suspend fun runUserSyncAcrossServers(
    userSyncs: List<Pair<ManagedMediaServerRuntime, MediaUserSyncService>>,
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
        "Synced $totalUsers ${pluralize(totalUsers, "user", "users")} " +
            "across $succeededServers ${pluralize(succeededServers, "server", "servers")}"
    return Either.Right(if (failedServers > 0) "$base; $failedServers failed" else base)
}

private fun pluralize(
    count: Int,
    singular: String,
    plural: String,
): String = if (count == 1) singular else plural
