package app.hononeko.miru.runtime

import app.hononeko.miru.NamedShutdownTask
import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration

private val runtimeLifecycleLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.RuntimeLifecycle")

/**
 * Uniform cache-invalidation contract exposed by runtime bundles so leadership transitions and
 * cluster-wide invalidation never drift as new caches are introduced.
 */
fun interface CacheInvalidatable {
    fun invalidateCache()
}

/**
 * Uniform leader-gated background worker lifecycle managed either directly on startup
 * (single-node mode) or via [app.hononeko.miru.leadership.LeaderElectionCoordinator] (HA mode).
 */
interface LeaderManagedLifecycle {
    val name: String

    fun start()

    suspend fun stop()
}

internal fun leaderManagedLifecycle(
    name: String,
    start: () -> Unit,
    stop: suspend () -> Unit,
): LeaderManagedLifecycle =
    object : LeaderManagedLifecycle {
        override val name: String = name

        override fun start() {
            start()
        }

        override suspend fun stop() {
            stop()
        }
    }

internal fun LeaderManagedLifecycle.toShutdownTask(): NamedShutdownTask = NamedShutdownTask(name) { stop() }

/**
 * Cohesive per-domain runtime bundle registering its caches, leader-gated lifecycles, always-on
 * workers, coroutine scope cleanup hooks, and closeable resources in one place.
 */
interface RuntimeBundle {
    val name: String

    /** Caches invalidated on leadership handoff or explicit cluster-wide cache clear. */
    val cacheInvalidatables: List<CacheInvalidatable>
        get() = emptyList()

    /** Leader-gated workers started when this node leads (or on startup when HA is disabled). */
    val leaderLifecycles: List<LeaderManagedLifecycle>
        get() = emptyList()

    /** Always-on start hooks invoked on `ApplicationStarted` regardless of leadership state. */
    val alwaysOnStartHooks: List<() -> Unit>
        get() = emptyList()

    /**
     * Shutdown tasks executed on process termination even when leader election is enabled
     * (e.g., metrics service).
     */
    val alwaysOnShutdownTasks: List<NamedShutdownTask>
        get() = emptyList()

    /** Coroutine scope cancellations and bounded drain hooks executed after workers stop. */
    val scopeShutdownHooks: List<() -> Unit>
        get() = emptyList()

    /** Closeable resources (HTTP clients, caches, registries, database handles) closed last. */
    val closeables: List<AutoCloseable>
        get() = emptyList()
}

internal fun invalidateRuntimeCaches(bundles: List<RuntimeBundle>) {
    bundles.forEach { bundle ->
        bundle.cacheInvalidatables.forEach { invalidatable ->
            invalidatable.invalidateCache()
        }
    }
}

/**
 * Starts leader-gated lifecycles in dependency (FIFO) order. Because [bundles] is ordered in
 * LIFO teardown order (`import` -> ... -> `persistence`), this iterates `bundles.asReversed()`
 * while preserving intra-bundle declaration order.
 */
internal fun startLeaderManagedLifecycles(bundles: List<RuntimeBundle>) {
    bundles.asReversed().forEach { bundle ->
        bundle.leaderLifecycles.forEach { lifecycle ->
            lifecycle.start()
        }
    }
}

/**
 * Starts always-on hooks in dependency (FIFO) order (`bundles.asReversed()`), matching
 * [startLeaderManagedLifecycles] while preserving intra-bundle declaration order.
 */
internal fun startAlwaysOnRuntimeHooks(bundles: List<RuntimeBundle>) {
    bundles.asReversed().forEach { bundle ->
        bundle.alwaysOnStartHooks.forEach { hook ->
            hook()
        }
    }
}

internal fun buildLeaderManagedShutdownTasks(bundles: List<RuntimeBundle>): List<NamedShutdownTask> =
    bundles.flatMap { bundle -> bundle.leaderLifecycles.map { it.toShutdownTask() } }

internal fun buildAlwaysOnShutdownTasks(bundles: List<RuntimeBundle>): List<NamedShutdownTask> =
    bundles.flatMap { it.alwaysOnShutdownTasks }

internal fun buildAllShutdownTasks(bundles: List<RuntimeBundle>): List<NamedShutdownTask> {
    val seen = LinkedHashSet<String>()
    val result = mutableListOf<NamedShutdownTask>()
    for (task in buildLeaderManagedShutdownTasks(bundles) + buildAlwaysOnShutdownTasks(bundles)) {
        if (seen.add(task.name)) {
            result += task
        }
    }
    return result
}

internal fun runRuntimeScopeShutdownHooks(bundles: List<RuntimeBundle>) {
    bundles.forEach { bundle ->
        bundle.scopeShutdownHooks.forEach { hook ->
            Either.catch { hook() }.fold(
                ifLeft = { err ->
                    runtimeLifecycleLogger.warn(
                        "Failed running scope shutdown hook for bundle '{}': {}",
                        bundle.name,
                        err.message,
                    )
                },
                ifRight = {},
            )
        }
    }
}

internal fun closeRuntimeResources(
    bundles: List<RuntimeBundle>,
    phase: String = "shutdown",
) {
    bundles.forEach { bundle ->
        bundle.closeables.forEach { resource ->
            Either.catch { resource.close() }.fold(
                ifLeft = { err ->
                    runtimeLifecycleLogger.warn(
                        "Failed to close resource in bundle '{}' during {}: {}",
                        bundle.name,
                        phase,
                        err.message,
                    )
                },
                ifRight = {},
            )
        }
    }
}

internal fun drainCoroutineScope(
    scope: CoroutineScope?,
    budget: Duration,
    label: String,
) {
    val job = scope?.coroutineContext?.get(Job) ?: return
    Either.catch {
        runBlocking {
            withTimeoutOrNull(budget) {
                job.cancelAndJoin()
            }
        }
    }.fold(
        ifLeft = { err ->
            runtimeLifecycleLogger.warn("Failed to drain {} scope on shutdown: {}", label, err.message)
        },
        ifRight = {},
    )
}
