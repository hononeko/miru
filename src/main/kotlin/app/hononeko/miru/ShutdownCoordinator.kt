package app.hononeko.miru

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.importer.TautulliImportJobManager
import app.hononeko.miru.importer.core.ImportJobLifecycle
import app.hononeko.miru.leadership.LeaderElectionCoordinator
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.runtime.RuntimeBundle
import app.hononeko.miru.runtime.buildAllShutdownTasks
import app.hononeko.miru.runtime.buildAlwaysOnShutdownTasks
import app.hononeko.miru.runtime.closeRuntimeResources
import app.hononeko.miru.runtime.runRuntimeScopeShutdownHooks
import app.hononeko.miru.runtime.startAlwaysOnRuntimeHooks
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("app.hononeko.miru.ShutdownCoordinator")

internal val OVERALL_SHUTDOWN_BUDGET = 8.seconds

private class SseShutdownController {
    private val lock = Any()
    private val appStopping = AtomicBoolean(false)

    @Volatile
    private var currentJob: CompletableJob = Job()

    fun current(): CompletableJob = currentJob

    fun cancelCurrent(markAppStopping: Boolean) {
        if (markAppStopping) {
            appStopping.set(true)
        }
        synchronized(lock) {
            currentJob.cancel()
        }
    }

    fun resetIfNotStopping() {
        if (appStopping.get()) return
        synchronized(lock) {
            if (!appStopping.get() && currentJob.isCancelled) {
                currentJob = Job()
            }
        }
    }
}

private val SseShutdownControllerKey = AttributeKey<SseShutdownController>("MiruSseShutdownJob")
private val LifecycleShutdownStateKey = AttributeKey<LifecycleShutdownState>("MiruLifecycleShutdownState")

data class NamedShutdownTask(
    val name: String,
    val stop: suspend () -> Unit,
)

internal data class ShutdownSummary(
    val completed: List<String>,
    val failed: List<String>,
    val timedOut: List<String>,
    val errors: Map<String, Throwable> = emptyMap(),
)

private sealed interface TaskOutcome {
    data object Completed : TaskOutcome

    data class Failed(
        val cause: Throwable,
    ) : TaskOutcome
}

internal class LifecycleShutdownState {
    val hasUnifiedHandler = AtomicBoolean(false)
    val deferRealtimeStartToLeader = AtomicBoolean(false)
    private val lock = Any()
    private val realtimeList = CopyOnWriteArrayList<RealtimeLifecycle>()
    private val startedSet = Collections.newSetFromMap(IdentityHashMap<RealtimeLifecycle, Boolean>())

    fun registerRealtime(realtime: RealtimeLifecycle) {
        synchronized(lock) {
            if (realtimeList.none { it === realtime }) {
                realtimeList.add(realtime)
            }
        }
    }

    fun markStartedIfNew(realtime: RealtimeLifecycle): Boolean =
        synchronized(lock) {
            startedSet.add(realtime)
        }

    fun registeredRealtimes(): List<RealtimeLifecycle> = realtimeList.toList()
}

internal fun Application.lifecycleShutdownState(): LifecycleShutdownState =
    attributes.computeIfAbsent(LifecycleShutdownStateKey) { LifecycleShutdownState() }

/**
 * Returns the shared [CompletableJob] that terminates active `/api/v1/streams/events` SSE connections as soon as
 * shutdown begins (`ApplicationStopPreparing` on Netty, `ApplicationStopping` in Ktor/test hosts) or on leadership loss.
 */
internal fun Application.ensureSseShutdownJob(): CompletableJob =
    attributes.computeIfAbsent(SseShutdownControllerKey) {
        val controller = SseShutdownController()
        monitor.subscribe(ApplicationStopPreparing) {
            controller.cancelCurrent(markAppStopping = true)
        }
        monitor.subscribe(ApplicationStopping) {
            controller.cancelCurrent(markAppStopping = true)
        }
        controller
    }.current()

internal fun Application.cancelSseStreams() {
    attributes.getOrNull(SseShutdownControllerKey)?.cancelCurrent(markAppStopping = false)
}

internal fun Application.resetSseStreamsIfNotStopping() {
    attributes.getOrNull(SseShutdownControllerKey)?.resetIfNotStopping()
}

/**
 * Stops all [tasks] concurrently under a single [budget]. One failing task is isolated so sibling tasks still finish,
 * and any task still running when [budget] expires is cancelled and reported in [ShutdownSummary.timedOut].
 */
internal suspend fun stopAllWithBudget(
    budget: Duration,
    tasks: List<NamedShutdownTask>,
): ShutdownSummary {
    if (tasks.isEmpty()) {
        return ShutdownSummary(completed = emptyList(), failed = emptyList(), timedOut = emptyList())
    }
    val outcomes = ConcurrentHashMap<Int, TaskOutcome>()
    withTimeoutOrNull(budget) {
        coroutineScope {
            tasks.mapIndexed { index, task ->
                async {
                    try {
                        task.stop()
                        outcomes[index] = TaskOutcome.Completed
                    } catch (e: CancellationException) {
                        if (!currentCoroutineContext().isActive) throw e
                        outcomes[index] = TaskOutcome.Failed(e)
                    } catch (t: Throwable) {
                        outcomes[index] = TaskOutcome.Failed(t)
                    }
                }
            }.awaitAll()
        }
    }

    val completed = mutableListOf<String>()
    val failed = mutableListOf<String>()
    val timedOut = mutableListOf<String>()
    val errors = LinkedHashMap<String, Throwable>()
    tasks.forEachIndexed { index, task ->
        when (val outcome = outcomes[index]) {
            TaskOutcome.Completed -> completed += task.name
            is TaskOutcome.Failed -> {
                failed += task.name
                errors[task.name] = outcome.cause
            }
            null -> timedOut += task.name
        }
    }
    return ShutdownSummary(
        completed = completed,
        failed = failed,
        timedOut = timedOut,
        errors = errors,
    )
}

private fun buildSyncShutdownTasks(
    syncServices: SyncServices,
    realtimes: List<RealtimeLifecycle>,
): List<NamedShutdownTask> {
    val tasks = mutableListOf<NamedShutdownTask>()
    realtimes.forEachIndexed { index, realtime ->
        val name = if (realtimes.size == 1) "realtime-pipeline" else "realtime-pipeline-${index + 1}"
        tasks += NamedShutdownTask(name) { realtime.stop() }
    }
    syncServices.streamGuardrailRunner?.let { runner ->
        tasks += NamedShutdownTask("stream-guardrail-runner") { runner.stop() }
    }
    syncServices.webhookSourceRunner?.let { sources ->
        tasks += NamedShutdownTask("webhook-sources") { sources.stop() }
    }
    syncServices.webhookRail?.let { rail ->
        tasks += NamedShutdownTask("webhook-rail") { rail.stop() }
    }
    syncServices.webhookDispatcher?.let { dispatcher ->
        tasks += NamedShutdownTask("webhook-dispatcher") { dispatcher.stop() }
    }
    syncServices.sessionCleanupService?.let { cleanup ->
        tasks += NamedShutdownTask("auth-session-cleanup") { cleanup.stop() }
    }
    syncServices.scheduledJobService?.let { scheduler ->
        tasks += NamedShutdownTask("scheduled-jobs") { scheduler.stop() }
    }
    return tasks
}

internal fun buildLeaderShutdownTasks(
    syncServices: SyncServices,
    realtimes: List<RealtimeLifecycle>,
    importJobManagers: List<ImportJobLifecycle> = emptyList(),
): List<NamedShutdownTask> {
    val tasks = buildSyncShutdownTasks(syncServices = syncServices, realtimes = realtimes).toMutableList()
    importJobManagers.forEach { manager ->
        tasks += NamedShutdownTask(manager.shutdownTaskName) { manager.stop() }
    }
    return tasks
}

internal fun startLeaderBackgroundWorkers(
    syncServices: SyncServices,
    realtimes: List<RealtimeLifecycle>,
    importJobManagers: List<ImportJobLifecycle> = emptyList(),
) {
    realtimes.forEach { realtime -> realtime.start() }
    syncServices.streamGuardrailRunner?.start()
    syncServices.webhookDispatcher?.start()
    syncServices.webhookRail?.start()
    syncServices.webhookSourceRunner?.start()
    syncServices.sessionCleanupService?.start()
    syncServices.scheduledJobService?.start()
    importJobManagers.forEach { manager -> manager.start() }
}

internal fun buildBackgroundShutdownTasks(
    syncServices: SyncServices,
    realtimes: List<RealtimeLifecycle>,
    metricsRuntime: MetricsRuntime?,
    tautulliImportJobManager: TautulliImportJobManager? = null,
    importJobManagers: List<ImportJobLifecycle> = emptyList(),
): List<NamedShutdownTask> {
    val tasks = buildSyncShutdownTasks(syncServices = syncServices, realtimes = realtimes).toMutableList()
    metricsRuntime?.service?.let { service ->
        tasks += NamedShutdownTask("metrics-service") { service.stop() }
    }
    (importJobManagers + listOfNotNull(tautulliImportJobManager)).distinct().forEach { manager ->
        tasks += NamedShutdownTask(manager.shutdownTaskName) { manager.stop() }
    }
    return tasks
}

internal fun logShutdownSummary(
    summary: ShutdownSummary,
    budget: Duration,
    phase: String = "shutdown",
) {
    summary.failed.forEach { taskName ->
        val message = summary.errors[taskName]?.message ?: "unknown error"
        logger.warn("Service '{}' failed during {}: {}", taskName, phase, message)
    }
    if (summary.timedOut.isNotEmpty()) {
        logger.warn(
            "Timed out after {} waiting for {} service(s) to stop during {}: {}",
            budget,
            summary.timedOut.size,
            phase,
            summary.timedOut.joinToString(", "),
        )
    }
}

private const val METRICS_SERVER_STOP_GRACE_MS = 500L
private const val METRICS_SERVER_STOP_TIMEOUT_MS = 2_000L

/**
 * Registers Ktor lifecycle handlers iterating uniformly over [bundles] so startup, graceful
 * shutdown, and resource teardown cannot drift as runtime bundles evolve.
 */
internal fun Application.registerLifecycleHandlers(
    bundles: List<RuntimeBundle>,
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
) {
    ensureSseShutdownJob()
    val shutdownState = lifecycleShutdownState()
    shutdownState.hasUnifiedHandler.set(true)
    if (leaderElectionCoordinator != null) {
        shutdownState.deferRealtimeStartToLeader.set(true)
    }
    val bundleRealtimes = bundles.flatMap { it.leaderLifecycles }.mapNotNull { it.realtime }
    bundleRealtimes.forEach(shutdownState::registerRealtime)

    monitor.subscribe(ApplicationStarted) {
        if (leaderElectionCoordinator != null) {
            logger.info("Leader election enabled; starting always-on runtime hooks and leader election coordinator")
            startAlwaysOnRuntimeHooks(bundles)
            leaderElectionCoordinator.start()
        } else {
            logger.info("Starting runtime bundle lifecycles ({})", bundles.joinToString(", ") { bundle -> bundle.name })
            bundles.forEach { bundle ->
                bundle.leaderLifecycles.forEach { lifecycle ->
                    val realtime = lifecycle.realtime
                    if (realtime == null || shutdownState.markStartedIfNew(realtime)) {
                        lifecycle.start()
                    }
                }
            }
            shutdownState.registeredRealtimes().forEach { extraRealtime ->
                if (shutdownState.markStartedIfNew(extraRealtime)) {
                    extraRealtime.start()
                }
            }
            startAlwaysOnRuntimeHooks(bundles)
        }
    }
    monitor.subscribe(ApplicationStopping) {
        cancelSseStreams()
        if (leaderElectionCoordinator != null) {
            logger.info("Stopping leader election coordinator and remaining always-on runtime services")
            runBlocking { leaderElectionCoordinator.stop() }
            val alwaysOnTasks = buildAlwaysOnShutdownTasks(bundles)
            val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, alwaysOnTasks) }
            logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "shutdown")
        } else {
            logger.info("Stopping runtime bundle lifecycles ({})", bundles.joinToString(", ") { bundle -> bundle.name })
            val tasks = buildBundleShutdownTasksWithExtraRealtimes(bundles, shutdownState)
            val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, tasks) }
            logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "shutdown")
        }
        runRuntimeScopeShutdownHooks(bundles)
    }
    monitor.subscribe(ApplicationStopped) {
        logger.info("Closing runtime bundle resources ({})", bundles.joinToString(", ") { bundle -> bundle.name })
        closeRuntimeResources(bundles, phase = "shutdown")
    }
}

private fun buildBundleShutdownTasksWithExtraRealtimes(
    bundles: List<RuntimeBundle>,
    shutdownState: LifecycleShutdownState,
): List<NamedShutdownTask> {
    val coveredRealtimes =
        Collections.newSetFromMap(IdentityHashMap<RealtimeLifecycle, Boolean>()).apply {
            bundles.flatMap { it.leaderLifecycles }.mapNotNullTo(this) { it.realtime }
        }
    val extraRealtimes = shutdownState.registeredRealtimes().filterNot { it in coveredRealtimes }
    val baseTasks = buildAllShutdownTasks(bundles)
    if (extraRealtimes.isEmpty()) return baseTasks
    return baseTasks +
        extraRealtimes.mapIndexed { idx, rt ->
            val name = if (extraRealtimes.size == 1) "extra-realtime-pipeline" else "extra-realtime-pipeline-${idx + 1}"
            NamedShutdownTask(name) { rt.stop() }
        }
}

internal fun cleanupOnStartupFailure(
    bundles: List<RuntimeBundle>,
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
) {
    if (leaderElectionCoordinator != null) {
        runBlocking { leaderElectionCoordinator.stop() }
        val alwaysOnTasks = buildAlwaysOnShutdownTasks(bundles)
        val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, alwaysOnTasks) }
        logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "startup failure cleanup")
    } else {
        val tasks = buildAllShutdownTasks(bundles)
        val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, tasks) }
        logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "startup failure cleanup")
    }
    runRuntimeScopeShutdownHooks(bundles)
    closeRuntimeResources(bundles, phase = "startup failure cleanup")
}

internal fun Application.registerLifecycleHandlers(
    syncServices: SyncServices,
    databaseHandle: DatabaseHandle,
    vararg clients: AutoCloseable?,
) {
    registerLifecycleHandlers(
        syncServices = syncServices,
        databaseHandle = databaseHandle,
        metricsRuntime = null,
        realtime = null,
        clients = clients,
    )
}

internal fun Application.registerLifecycleHandlers(
    syncServices: SyncServices,
    databaseHandle: DatabaseHandle,
    metricsRuntime: MetricsRuntime?,
    vararg clients: AutoCloseable?,
) {
    registerLifecycleHandlers(
        syncServices = syncServices,
        databaseHandle = databaseHandle,
        metricsRuntime = metricsRuntime,
        realtime = null,
        clients = clients,
    )
}

internal fun Application.registerLifecycleHandlers(
    syncServices: SyncServices,
    databaseHandle: DatabaseHandle,
    metricsRuntime: MetricsRuntime?,
    realtime: RealtimeLifecycle?,
    vararg clients: AutoCloseable?,
) {
    registerLifecycleHandlers(
        syncServices = syncServices,
        databaseHandle = databaseHandle,
        metricsRuntime = metricsRuntime,
        realtime = realtime,
        tautulliImportJobManager = null,
        clients = clients,
    )
}

@Suppress("LongParameterList", "LongMethod")
internal fun Application.registerLifecycleHandlers(
    syncServices: SyncServices,
    databaseHandle: DatabaseHandle,
    metricsRuntime: MetricsRuntime?,
    realtime: RealtimeLifecycle?,
    tautulliImportJobManager: TautulliImportJobManager?,
    vararg clients: AutoCloseable?,
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
    authActivityScope: CoroutineScope? = null,
    importJobManagers: List<ImportJobLifecycle> = emptyList(),
) {
    ensureSseShutdownJob()
    val shutdownState = lifecycleShutdownState()
    shutdownState.hasUnifiedHandler.set(true)
    if (leaderElectionCoordinator != null) {
        shutdownState.deferRealtimeStartToLeader.set(true)
    }
    if (realtime != null) {
        shutdownState.registerRealtime(realtime)
    }

    monitor.subscribe(ApplicationStarted) {
        if (leaderElectionCoordinator != null) {
            logger.info("Leader election enabled; starting metrics service and leader election coordinator")
            metricsRuntime?.service?.start()
            leaderElectionCoordinator.start()
        } else {
            logger.info("Starting real-time pipeline, library stats collectors, media user sync, webhooks, and session cleanup")
            shutdownState.registeredRealtimes().forEach { activeRealtime ->
                if (shutdownState.markStartedIfNew(activeRealtime)) {
                    activeRealtime.start()
                }
            }
            syncServices.streamGuardrailRunner?.start()
            syncServices.webhookDispatcher?.start()
            syncServices.webhookRail?.start()
            syncServices.webhookSourceRunner?.start()
            syncServices.sessionCleanupService?.start()
            syncServices.scheduledJobService?.start()
            metricsRuntime?.service?.start()
        }
    }
    monitor.subscribe(ApplicationStopping) {
        cancelSseStreams()
        if (leaderElectionCoordinator != null) {
            logger.info("Stopping leader election coordinator and remaining process background services")
            runBlocking { leaderElectionCoordinator.stop() }
            val nonLeaderTasks =
                buildList {
                    metricsRuntime?.service?.let { service ->
                        add(NamedShutdownTask("metrics-service") { service.stop() })
                    }
                    (importJobManagers + listOfNotNull(tautulliImportJobManager)).distinct().forEach { manager ->
                        add(NamedShutdownTask(manager.shutdownTaskName) { manager.stop() })
                    }
                }
            val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, nonLeaderTasks) }
            logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "shutdown")
        } else {
            logger.info("Stopping real-time pipeline, library stats collectors, media user sync, webhooks, and session cleanup")
            val tasks =
                buildBackgroundShutdownTasks(
                    syncServices = syncServices,
                    realtimes = shutdownState.registeredRealtimes(),
                    metricsRuntime = metricsRuntime,
                    tautulliImportJobManager = tautulliImportJobManager,
                    importJobManagers = importJobManagers,
                )
            val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, tasks) }
            logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "shutdown")
        }
        syncServices.libraryCollectorScope.cancel()
        syncServices.userSyncScope.cancel()
        syncServices.guardrailScope?.cancel()
        syncServices.webhookScope?.cancel()
        syncServices.sessionCleanupScope?.cancel()
        syncServices.scheduledJobScope?.cancel()
        metricsRuntime?.scope?.cancel()
        drainAuthActivityScope(authActivityScope)
        metricsRuntime?.dedicatedServer?.let { metricsServer ->
            runCatching { metricsServer.stop(METRICS_SERVER_STOP_GRACE_MS, METRICS_SERVER_STOP_TIMEOUT_MS) }
                .onFailure { err -> logger.warn("Failed to stop Prometheus metrics listener on shutdown: {}", err.message) }
        }
    }
    monitor.subscribe(ApplicationStopped) {
        logger.info("Closing external HTTP clients and database handle")
        clients.forEach { client ->
            if (client != null) {
                runCatching { client.close() }
                    .onFailure { err -> logger.warn("Failed to close HTTP client on shutdown: {}", err.message) }
            }
        }
        metricsRuntime?.service?.let { service ->
            runCatching { service.close() }
                .onFailure { err -> logger.warn("Failed to close metrics registry on shutdown: {}", err.message) }
        }
        runCatching { databaseHandle.close() }
            .onFailure { err -> logger.warn("Failed to close database handle on shutdown: {}", err.message) }
    }
}

internal fun cleanupOnStartupFailure(
    syncServices: SyncServices,
    plexRuntimeManager: RealtimeLifecycle,
    databaseHandle: DatabaseHandle,
    vararg clients: AutoCloseable?,
) {
    cleanupOnStartupFailure(
        syncServices = syncServices,
        plexRuntimeManager = plexRuntimeManager,
        databaseHandle = databaseHandle,
        metricsRuntime = null,
        clients = clients,
    )
}

internal fun cleanupOnStartupFailure(
    syncServices: SyncServices,
    plexRuntimeManager: RealtimeLifecycle,
    databaseHandle: DatabaseHandle,
    metricsRuntime: MetricsRuntime?,
    vararg clients: AutoCloseable?,
) {
    cleanupOnStartupFailure(
        syncServices = syncServices,
        plexRuntimeManager = plexRuntimeManager,
        databaseHandle = databaseHandle,
        metricsRuntime = metricsRuntime,
        tautulliImportJobManager = null,
        clients = clients,
    )
}

@Suppress("LongParameterList")
internal fun cleanupOnStartupFailure(
    syncServices: SyncServices,
    plexRuntimeManager: RealtimeLifecycle,
    databaseHandle: DatabaseHandle,
    metricsRuntime: MetricsRuntime?,
    tautulliImportJobManager: TautulliImportJobManager?,
    vararg clients: AutoCloseable?,
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
    authActivityScope: CoroutineScope? = null,
    importJobManagers: List<ImportJobLifecycle> = emptyList(),
) {
    if (leaderElectionCoordinator != null) {
        runBlocking { leaderElectionCoordinator.stop() }
        val nonLeaderTasks =
            buildList {
                metricsRuntime?.service?.let { service ->
                    add(NamedShutdownTask("metrics-service") { service.stop() })
                }
                (importJobManagers + listOfNotNull(tautulliImportJobManager)).distinct().forEach { manager ->
                    add(NamedShutdownTask(manager.shutdownTaskName) { manager.stop() })
                }
            }
        val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, nonLeaderTasks) }
        logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "startup failure cleanup")
    } else {
        val tasks =
            buildBackgroundShutdownTasks(
                syncServices = syncServices,
                realtimes = listOf(plexRuntimeManager),
                metricsRuntime = metricsRuntime,
                tautulliImportJobManager = tautulliImportJobManager,
                importJobManagers = importJobManagers,
            )
        val summary = runBlocking { stopAllWithBudget(OVERALL_SHUTDOWN_BUDGET, tasks) }
        logShutdownSummary(summary, OVERALL_SHUTDOWN_BUDGET, phase = "startup failure cleanup")
    }
    syncServices.libraryCollectorScope.cancel()
    syncServices.userSyncScope.cancel()
    syncServices.guardrailScope?.cancel()
    syncServices.webhookScope?.cancel()
    syncServices.sessionCleanupScope?.cancel()
    syncServices.scheduledJobScope?.cancel()
    metricsRuntime?.scope?.cancel()
    drainAuthActivityScope(authActivityScope)
    metricsRuntime?.dedicatedServer?.let { metricsServer ->
        runCatching { metricsServer.stop(METRICS_SERVER_STOP_GRACE_MS, METRICS_SERVER_STOP_TIMEOUT_MS) }
            .onFailure { err -> logger.warn("Failed to stop Prometheus metrics listener after failure: {}", err.message) }
    }
    metricsRuntime?.service?.let { service ->
        runCatching { service.close() }
            .onFailure { err -> logger.warn("Failed to close metrics registry after failure: {}", err.message) }
    }
    clients.forEach { client ->
        if (client != null) {
            runCatching { client.close() }
                .onFailure { err -> logger.warn("Failed to close HTTP client after server failure: {}", err.message) }
        }
    }
    runCatching { databaseHandle.close() }
        .onFailure { err -> logger.warn("Failed to close database handle after server failure: {}", err.message) }
}

private val AUTH_ACTIVITY_DRAIN_BUDGET = 2.seconds

private fun drainAuthActivityScope(authActivityScope: CoroutineScope?) {
    val job = authActivityScope?.coroutineContext?.get(Job) ?: return
    runCatching {
        runBlocking {
            withTimeoutOrNull(AUTH_ACTIVITY_DRAIN_BUDGET) {
                job.cancelAndJoin()
            }
        }
    }.onFailure { err ->
        logger.warn("Failed to drain auth activity touch scope on shutdown: {}", err.message)
    }
}
