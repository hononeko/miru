package app.hononeko.miru

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.http.cancelSseStreams as httpCancelSseStreams
import app.hononeko.miru.http.ensureSseShutdownJob as httpEnsureSseShutdownJob
import app.hononeko.miru.http.resetSseStreamsIfNotStopping as httpResetSseStreamsIfNotStopping
import app.hononeko.miru.leadership.LeaderElectionCoordinator
import app.hononeko.miru.runtime.RuntimeBundle
import app.hononeko.miru.runtime.buildAllShutdownTasks
import app.hononeko.miru.runtime.buildAlwaysOnShutdownTasks
import app.hononeko.miru.runtime.closeRuntimeResources
import app.hononeko.miru.runtime.runRuntimeScopeShutdownHooks
import app.hononeko.miru.runtime.startAlwaysOnRuntimeHooks
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
internal val LEADER_STOP_BUDGET = OVERALL_SHUTDOWN_BUDGET + 2.seconds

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
internal fun Application.ensureSseShutdownJob(): CompletableJob = httpEnsureSseShutdownJob()

internal fun Application.cancelSseStreams() {
    httpCancelSseStreams()
}

internal fun Application.resetSseStreamsIfNotStopping() {
    httpResetSseStreamsIfNotStopping()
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

internal suspend fun stopLeaderCoordinatorWithBudget(
    coordinator: LeaderElectionCoordinator,
    budget: Duration = LEADER_STOP_BUDGET,
    phase: String = "shutdown",
): Boolean {
    val completed =
        withTimeoutOrNull(budget) {
            coordinator.stop()
            true
        } ?: false
    if (!completed) {
        logger.warn(
            "Timed out after {} waiting for leader election coordinator to stop during {}",
            budget,
            phase,
        )
    }
    return completed
}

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
            runBlocking { stopLeaderCoordinatorWithBudget(leaderElectionCoordinator, phase = "shutdown") }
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
        runBlocking { stopLeaderCoordinatorWithBudget(leaderElectionCoordinator, phase = "startup failure cleanup") }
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
