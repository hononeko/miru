package app.hononeko.miru

import app.hononeko.miru.adapter.plex.RealtimeLifecycle
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ApplicationStopping
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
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

private val SseShutdownJobKey = AttributeKey<CompletableJob>("MiruSseShutdownJob")
private val LifecycleShutdownStateKey = AttributeKey<LifecycleShutdownState>("MiruLifecycleShutdownState")

internal data class NamedShutdownTask(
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
 * shutdown begins (`ApplicationStopPreparing` on Netty, `ApplicationStopping` in Ktor/test hosts).
 */
internal fun Application.ensureSseShutdownJob(): CompletableJob =
    attributes.computeIfAbsent(SseShutdownJobKey) {
        val job = Job()
        monitor.subscribe(ApplicationStopPreparing) {
            job.cancel()
        }
        monitor.subscribe(ApplicationStopping) {
            job.cancel()
        }
        job
    }

internal fun Application.cancelSseStreams() {
    attributes.getOrNull(SseShutdownJobKey)?.cancel()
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

internal fun buildBackgroundShutdownTasks(
    syncServices: SyncServices,
    realtimes: List<RealtimeLifecycle>,
    metricsRuntime: MetricsRuntime?,
): List<NamedShutdownTask> {
    val tasks = mutableListOf<NamedShutdownTask>()
    realtimes.forEachIndexed { index, realtime ->
        val name = if (realtimes.size == 1) "realtime-pipeline" else "realtime-pipeline-${index + 1}"
        tasks += NamedShutdownTask(name) { realtime.stop() }
    }
    val allCollectors = listOf(syncServices.libraryStatsCollector) + syncServices.additionalLibraryCollectors
    allCollectors.forEachIndexed { index, collector ->
        val name = if (allCollectors.size == 1) "library-stats-collector" else "library-stats-collector-${index + 1}"
        tasks += NamedShutdownTask(name) { collector.stop() }
    }
    val allUserSyncs = listOf(syncServices.plexUserSyncService) + syncServices.additionalUserSyncServices
    allUserSyncs.forEachIndexed { index, userSync ->
        val name = if (allUserSyncs.size == 1) "media-user-sync" else "media-user-sync-${index + 1}"
        tasks += NamedShutdownTask(name) { userSync.stop() }
    }
    syncServices.streamGuardrailRunner?.let { runner ->
        tasks += NamedShutdownTask("stream-guardrail-runner") { runner.stop() }
    }
    syncServices.webhookRunner?.let { runner ->
        tasks += NamedShutdownTask("webhook-runner") { runner.stop() }
    }
    syncServices.webhookDispatcher?.let { dispatcher ->
        tasks += NamedShutdownTask("webhook-dispatcher") { dispatcher.stop() }
    }
    syncServices.sessionCleanupService?.let { cleanup ->
        tasks += NamedShutdownTask("auth-session-cleanup") { cleanup.stop() }
    }
    metricsRuntime?.service?.let { service ->
        tasks += NamedShutdownTask("metrics-service") { service.stop() }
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
