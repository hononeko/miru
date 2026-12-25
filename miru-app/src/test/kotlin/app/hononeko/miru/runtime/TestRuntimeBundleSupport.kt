package app.hononeko.miru.runtime

import app.hononeko.miru.MetricsRuntime
import app.hononeko.miru.NamedShutdownTask
import app.hononeko.miru.SyncServices
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.persistence.DatabaseHandle
import kotlinx.coroutines.cancel

/**
 * Lightweight [RuntimeBundle] adapter for focused lifecycle tests that construct standalone
 * [SyncServices], [RealtimeLifecycle], [MetricsRuntime], and [DatabaseHandle] fixtures without
 * booting the full 6-bundle production stack.
 */
internal fun testLifecycleBundle(
    name: String = "test-lifecycle",
    syncServices: SyncServices? = null,
    realtime: RealtimeLifecycle? = null,
    metricsRuntime: MetricsRuntime? = null,
    databaseHandle: DatabaseHandle? = null,
    extraCloseables: List<AutoCloseable> = emptyList(),
): RuntimeBundle =
    object : RuntimeBundle {
        override val name: String = name

        override val leaderLifecycles: List<LeaderManagedLifecycle> =
            buildList {
                realtime?.let { rt ->
                    add(leaderManagedLifecycle("realtime-pipeline", realtime = rt, start = rt::start, stop = rt::stop))
                }
                syncServices?.streamGuardrailRunner?.let { runner ->
                    add(leaderManagedLifecycle("stream-guardrail-runner", start = runner::start, stop = runner::stop))
                }
                syncServices?.webhookDispatcher?.let { dispatcher ->
                    add(leaderManagedLifecycle("webhook-dispatcher", start = dispatcher::start, stop = dispatcher::stop))
                }
                syncServices?.webhookRail?.let { rail ->
                    add(leaderManagedLifecycle("webhook-rail", start = rail::start, stop = rail::stop))
                }
                syncServices?.webhookSourceRunner?.let { sources ->
                    add(leaderManagedLifecycle("webhook-sources", start = sources::start, stop = sources::stop))
                }
                syncServices?.sessionCleanupService?.let { cleanup ->
                    add(leaderManagedLifecycle("auth-session-cleanup", start = cleanup::start, stop = cleanup::stop))
                }
                syncServices?.scheduledJobService?.let { scheduler ->
                    add(leaderManagedLifecycle("scheduled-jobs", start = scheduler::start, stop = scheduler::stop))
                }
            }

        override val alwaysOnStartHooks: List<() -> Unit> =
            listOfNotNull(metricsRuntime?.service?.let { service -> { service.start() } })

        override val alwaysOnShutdownTasks: List<NamedShutdownTask> =
            listOfNotNull(
                metricsRuntime?.service?.let { service ->
                    NamedShutdownTask("metrics-service") { service.stop() }
                },
            )

        override val scopeShutdownHooks: List<() -> Unit> =
            buildList {
                syncServices?.let { sync ->
                    add { sync.libraryCollectorScope.cancel() }
                    add { sync.userSyncScope.cancel() }
                    sync.guardrailScope?.let { scope -> add { scope.cancel() } }
                    sync.webhookScope?.let { scope -> add { scope.cancel() } }
                    sync.sessionCleanupScope?.let { scope -> add { scope.cancel() } }
                    sync.scheduledJobScope?.let { scope -> add { scope.cancel() } }
                }
                metricsRuntime?.scope?.let { scope -> add { scope.cancel() } }
                metricsRuntime?.dedicatedServer?.let { server ->
                    add { server.stop(500L, 2_000L) }
                }
            }

        override val closeables: List<AutoCloseable> =
            buildList {
                addAll(extraCloseables)
                metricsRuntime?.service?.let { service -> add(AutoCloseable { service.close() }) }
                databaseHandle?.let { add(it) }
            }
    }
