package app.hononeko.miru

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
import app.hononeko.miru.runtime.startLeaderManagedLifecycles
import arrow.core.Either
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = LoggerFactory.getLogger("app.hononeko.miru.ShutdownCoordinator")

internal val OVERALL_SHUTDOWN_BUDGET = 8.seconds
internal val LEADER_STOP_BUDGET = OVERALL_SHUTDOWN_BUDGET + 2.seconds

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

internal fun interface CleanupHandle {
    fun disarm()
}

/**
 * Tracks partially constructed resources and [RuntimeBundle] instances during startup so any
 * failure (`Either.Left` or thrown [Throwable]) tears down every active resource in reverse (LIFO)
 * registration order while isolating individual cleanup failures.
 */
internal class StartupCleanupStack {
    private class Entry(
        val name: String,
        val cleanup: () -> Unit,
    ) {
        var active: Boolean = true
    }

    private val entries = ArrayDeque<Entry>()

    fun register(
        name: String,
        cleanup: () -> Unit,
    ): CleanupHandle {
        val entry = Entry(name, cleanup)
        entries.addLast(entry)
        return CleanupHandle { entry.active = false }
    }

    fun registerCloseable(
        name: String,
        closeable: AutoCloseable,
    ): CleanupHandle = register(name) { closeable.close() }

    fun registerScope(
        name: String,
        scope: CoroutineScope,
    ): CleanupHandle = register(name) { scope.cancel() }

    fun registerBundle(bundle: RuntimeBundle): CleanupHandle =
        register("bundle:${bundle.name}") {
            cleanupOnStartupFailure(bundles = listOf(bundle))
        }

    fun cleanupAll(phase: String = "startup failure cleanup") {
        while (entries.isNotEmpty()) {
            val entry = entries.removeLast()
            if (!entry.active) continue
            Either.catch { entry.cleanup() }.fold(
                ifLeft = { err ->
                    logger.warn("Failed cleaning up '{}' during {}: {}", entry.name, phase, err.message)
                },
                ifRight = {},
            )
        }
    }
}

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
 *
 * Hosts that call [registerLifecycleHandlers] own realtime and background worker lifecycles
 * exclusively and should pass `HttpServerOptions(manageRealtimeLifecycle = false)` to `miruModule`.
 */
internal fun Application.registerLifecycleHandlers(
    bundles: List<RuntimeBundle>,
    leaderElectionCoordinator: LeaderElectionCoordinator? = null,
) {
    ensureSseShutdownJob()

    monitor.subscribe(ApplicationStarted) {
        if (leaderElectionCoordinator != null) {
            logger.info("Leader election enabled; starting always-on runtime hooks and leader election coordinator")
            startAlwaysOnRuntimeHooks(bundles)
            leaderElectionCoordinator.start()
        } else {
            logger.info("Starting runtime bundle lifecycles ({})", bundles.joinToString(", ") { bundle -> bundle.name })
            startLeaderManagedLifecycles(bundles)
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
            val tasks = buildAllShutdownTasks(bundles)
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
