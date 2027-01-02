package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.scheduler.engine.runDeepLibraryScanAcrossServers
import app.hononeko.miru.scheduler.engine.runLibraryAccessSyncAcrossServers
import app.hononeko.miru.scheduler.engine.runLibraryMetadataEnrichAcrossServers
import app.hononeko.miru.scheduler.engine.runUserSyncAcrossServers
import app.hononeko.miru.persistence.repository.resolveOptionalServerId
import arrow.core.Either
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

private val syncCoordLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.runtime.CrossServerSyncCoordinator")

/**
 * Coordinates cross-server library scans, metadata enrichment, library-access syncs, user roster
 * syncs, excluded-section session discards, and re-enabled section catch-up syncs across active
 * runtimes.
 */
internal class CrossServerSyncCoordinator(
    private val mediaServerRepository: MediaServerRepository,
    private val topology: ServerTopologyResolver,
    private val scopeProvider: () -> CoroutineScope,
) {
    suspend fun runDeepLibraryScanAll(): Either<MiruError, String> {
        val runtimes = topology.runtimes()
        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_LIBRARY_CAPABLE_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runDeepLibraryScanAcrossServers(collectors)
        }
    }

    suspend fun runLibraryAccessSyncAll(): Either<MiruError, String> {
        val runtimes = topology.runtimes()
        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries && it.capabilities.supportsLibraryAccess }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_LIBRARY_ACCESS_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runLibraryAccessSyncAcrossServers(collectors)
        }
    }

    suspend fun runUserSyncAll(): Either<MiruError, String> {
        val runtimes = topology.runtimes()
        val userSyncs =
            runtimes
                .filter { it.capabilities.supportsUserRoster }
                .mapNotNull { runtime -> runtime.userSyncService?.let { runtime to it } }
        return if (userSyncs.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_USER_ROSTER_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runUserSyncAcrossServers(userSyncs)
        }
    }

    suspend fun runLibraryMetadataEnrichAll(): Either<MiruError, String> {
        val runtimes = topology.runtimes()
        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        return if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            Either.Right(if (hasConfigured) NO_LIBRARY_CAPABLE_SERVERS_MESSAGE else NO_CONFIGURED_SERVERS_MESSAGE)
        } else {
            runLibraryMetadataEnrichAcrossServers(collectors)
        }
    }

    suspend fun syncUsersOf(serverId: String) {
        val candidates = topology.runtimeForServerId(serverId)?.let { listOf(it) } ?: topology.runtimes()
        for (runtime in candidates) {
            if (!runtime.capabilities.supportsUserRoster) continue
            val userSync = runtime.userSyncService ?: continue
            val served =
                userSync.syncIfServes(serverId).fold(
                    ifLeft = { error ->
                        syncCoordLogger.warn("On-demand user sync failed: {}", error.message)
                        false
                    },
                    ifRight = { it },
                )
            if (served) return
        }
    }

    suspend fun triggerSync(
        deep: Boolean,
        sectionKey: String?,
        serverId: String?,
    ): Either<MiruError, LibrarySyncSummary> {
        val normalizedServerId =
            mediaServerRepository
                .resolveOptionalServerId(serverId)
                .fold(ifLeft = { return Either.Left(it) }, ifRight = { it })
        if (normalizedServerId != null) {
            val matchedRuntime = resolveConfiguredRuntimeForSync(normalizedServerId)
                ?: return Either.Left(MiruError.NotFound(resource = "Media server", id = normalizedServerId))
            if (!matchedRuntime.capabilities.supportsLibraries) {
                return Either.Left(
                    MiruError.Conflict(
                        "Media server '${matchedRuntime.displayName}' does not support library syncing",
                    ),
                )
            }
            val collector =
                matchedRuntime.libraryStatsCollector
                    ?: return Either.Left(MiruError.UpstreamUnavailable("media_server", NO_CONFIGURED_SERVERS_MESSAGE))
            return collector.triggerSync(deep = deep, sectionKey = sectionKey)
        }

        val runtimes = topology.runtimes()
        val collectors =
            runtimes
                .filter { it.capabilities.supportsLibraries }
                .mapNotNull { runtime -> runtime.libraryStatsCollector?.let { runtime to it } }
        if (collectors.isEmpty()) {
            val hasConfigured = runtimes.any { it.isConfigured() }
            return if (hasConfigured) {
                Either.Left(MiruError.Conflict(NO_LIBRARY_CAPABLE_SERVERS_MESSAGE))
            } else {
                Either.Left(MiruError.UpstreamUnavailable("media_server", NO_CONFIGURED_SERVERS_MESSAGE))
            }
        }

        val active = collectors.filter { (runtime, _) -> runtime.isConfigured() }
        if (active.isEmpty()) {
            return collectors.first().second.triggerSync(deep = deep, sectionKey = sectionKey)
        }
        val normalizedSectionKey = sectionKey?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedSectionKey != null && active.size > 1) {
            return Either.Left(
                MiruError.Conflict(
                    message =
                        "Multiple media servers are configured; specify serverId when syncing section '$normalizedSectionKey'",
                ),
            )
        }
        val results = active.map { (runtime, collector) -> runtime to collector.triggerSync(deep = deep, sectionKey = sectionKey) }
        if (results.size == 1) return results.first().second

        val successes = mutableListOf<LibrarySyncSummary>()
        var failedServers = 0
        var firstFailure: Either<MiruError, LibrarySyncSummary>? = null
        for ((runtime, outcome) in results) {
            outcome.fold(
                ifLeft = { err ->
                    failedServers++
                    if (firstFailure == null) firstFailure = outcome
                    syncCoordLogger.warn(
                        "Library sync failed for server runtime '{}': {}",
                        runtime.runtimeKey,
                        err.message,
                    )
                },
                ifRight = { summary -> successes += summary },
            )
        }
        if (successes.isEmpty()) return firstFailure ?: results.first().second
        return Either.Right(
            LibrarySyncSummary(
                mode = if (deep) LibrarySyncMode.DEEP else LibrarySyncMode.FAST,
                syncedSections = successes.sumOf { it.syncedSections },
                failedSections = successes.sumOf { it.failedSections } + failedServers,
                totalItemsSynced = successes.sumOf { it.totalItemsSynced },
                snapshotsCreated = successes.sumOf { it.snapshotsCreated },
                prunedItems = successes.sumOf { it.prunedItems },
                syncedAtMs = successes.maxOf { it.syncedAtMs },
            ),
        )
    }

    suspend fun discardExcludedSessions(
        serverId: String,
        excludedSectionKeys: Set<String>,
    ): Either<MiruError, Int> {
        if (excludedSectionKeys.isEmpty()) return Either.Right(0)
        val runtime = topology.runtimeForServerId(serverId) ?: return Either.Right(0)
        return runtime.discardExcludedSessions(serverId, excludedSectionKeys)
    }

    suspend fun discardIgnoredUserSessions(
        serverId: String,
        userIds: Set<String>,
    ): Either<MiruError, Int> {
        if (userIds.isEmpty()) return Either.Right(0)
        val runtime = topology.runtimeForServerId(serverId) ?: return Either.Right(0)
        return runtime.discardIgnoredUserSessions(serverId, userIds)
    }

    fun clearSuppressedIgnoredSessions(serverId: String) {
        topology.runtimeForServerId(serverId)?.clearSuppressedIgnoredSessions()
    }

    suspend fun triggerSessionReconcile(serverId: String?): Either<MiruError, Unit> {
        val normalizedServerId =
            mediaServerRepository
                .resolveOptionalServerId(serverId)
                .fold(ifLeft = { return Either.Left(it) }, ifRight = { it })
        if (normalizedServerId != null) {
            val matchedRuntime =
                resolveConfiguredRuntimeForSync(normalizedServerId)
                    ?: return Either.Left(MiruError.NotFound(resource = "Media server", id = normalizedServerId))
            matchedRuntime.requestSessionReconcile()
            return Either.Right(Unit)
        }
        for (runtime in topology.runtimes()) {
            if (runtime.isConfigured()) {
                runtime.requestSessionReconcile()
            }
        }
        return Either.Right(Unit)
    }

    fun triggerSectionsCatchUpSyncAsync(
        serverId: String,
        sectionKeys: Set<String>,
    ) {
        if (sectionKeys.isEmpty()) return
        val runtime = topology.runtimeForServerId(serverId) ?: return
        val collector = runtime.libraryStatsCollector ?: return
        if (!runtime.isConfigured() || !runtime.capabilities.supportsLibraries) return
        val targetScope = scopeProvider()
        targetScope.launch(CoroutineName("reenable-library-sync-$serverId")) {
            for (sectionKey in sectionKeys) {
                val fastSummary =
                    collector.triggerSync(deep = false, sectionKey = sectionKey, allowSkipDisabled = true).fold(
                        ifLeft = { err ->
                            syncCoordLogger.warn(
                                "Fast catch-up sync after re-enabling section '{}' on server '{}' failed: {}",
                                sectionKey,
                                serverId,
                                err.message,
                            )
                            null
                        },
                        ifRight = { it },
                    )
                if (fastSummary != null && fastSummary.syncedSections == 0) {
                    continue
                }
                collector.triggerSync(deep = true, sectionKey = sectionKey, allowSkipDisabled = true).onLeft { err ->
                    syncCoordLogger.warn(
                        "Deep catch-up sync after re-enabling section '{}' on server '{}' failed: {}",
                        sectionKey,
                        serverId,
                        err.message,
                    )
                }
            }
        }
    }

    private suspend fun resolveConfiguredRuntimeForSync(serverId: String): ManagedMediaServerRuntime? {
        topology.runtimeForServerId(serverId)?.takeIf { it.isConfigured() }?.let { return it }
        val record = mediaServerRepository.findById(serverId).getOrNull()
        if (record != null) {
            topology.runtimeForRecord(record)?.takeIf { it.isConfigured() }?.let { return it }
        }
        return topology.runtimes().firstOrNull { runtime ->
            runtime.isConfigured() && runtime.serverIdProvider().getOrNull() == serverId
        }
    }

    private companion object {
        const val NO_CONFIGURED_SERVERS_MESSAGE = "No configured media servers"
        const val NO_LIBRARY_CAPABLE_SERVERS_MESSAGE = "No configured media servers support library syncing"
        const val NO_LIBRARY_ACCESS_SERVERS_MESSAGE = "No configured media servers support library access syncing"
        const val NO_USER_ROSTER_SERVERS_MESSAGE = "No configured media servers support user roster syncing"
    }
}
