package app.hononeko.miru.scheduler

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.port.DbWritePriorityContext
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.persistence.model.ScheduledJobRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunStatus
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import kotlin.time.Duration.Companion.seconds
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import app.hononeko.miru.scheduler.engine.ScheduledJobService

class ScheduledJobServiceTest :
    FunSpec({
        fun createTempRepo(): Pair<ExposedScheduledJobRepository, () -> Unit> {
            val dir = Files.createTempDirectory("miru-scheduler-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            return ExposedScheduledJobRepository(handle) to {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("executes manual runs, records success/failure, prevents overlap with Conflict, and prunes history") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val nowMs = AtomicLong(Instant.parse("2026-04-15T10:00:00Z").toEpochMilli())
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var failNext = false

            try {
                val service =
                    ScheduledJobService(
                        repository = repo,
                        definitions =
                            listOf(
                                ScheduledJobDefinition(
                                    id = "job_a",
                                    name = "Job A",
                                    description = "Test job A",
                                    category = "maintenance",
                                    defaultCron = "0 * * * *",
                                    action = {
                                        if (!started.isCompleted) {
                                            started.complete(Unit)
                                            release.await()
                                        }
                                        nowMs.addAndGet(250L)
                                        if (failNext) {
                                            MiruError.UpstreamUnavailable(provider = "plex", message = "Server offline").left()
                                        } else {
                                            "Cleaned 4 items".right()
                                        }
                                    },
                                ),
                                ScheduledJobDefinition(
                                    id = "job_no_manual",
                                    name = "Cron Only",
                                    description = "Cannot run manually",
                                    category = "sync",
                                    defaultCron = "0 4 * * *",
                                    supportsManualRun = false,
                                    action = { "ok".right() },
                                ),
                            ),
                        scope = scope,
                        clock = { nowMs.get() },
                        runRetentionCount = 3,
                    )

                // Unknown job returns NotFound
                service.triggerManualRun("unknown").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                service.listRuns("unknown").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                service.updateJob("unknown", enabled = false).shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

                // Manual run rejected when unsupported
                service.triggerManualRun("job_no_manual").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                // Overlap prevention: start run 1, verify isRunning and 409 Conflict for concurrent run
                val firstRunDeferred = async { service.triggerManualRun("job_a") }
                withTimeout(5_000L) { started.await() }

                val runningView = service.listJobs().shouldBeRight().first { it.id == "job_a" }
                runningView.isRunning shouldBe true

                service.triggerManualRun("job_a").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                release.complete(Unit)
                val firstRun = firstRunDeferred.await().shouldBeRight()
                firstRun.triggerType shouldBe ScheduledJobTriggerType.MANUAL
                firstRun.status shouldBe ScheduledJobRunStatus.SUCCEEDED
                firstRun.durationMs shouldBe 250L
                firstRun.summary shouldBe "Cleaned 4 items"
                firstRun.errorDetail.shouldBeNull()

                // Failure recording
                failNext = true
                nowMs.addAndGet(1_000L)
                val failedRun = service.triggerManualRun("job_a").shouldBeRight()
                failedRun.status shouldBe ScheduledJobRunStatus.FAILED
                failedRun.errorDetail shouldBe "Server offline"
                failedRun.summary.shouldBeNull()

                // Trigger 3 more runs to exercise pruning (keepLatest = 3)
                failNext = false
                repeat(3) {
                    nowMs.addAndGet(1_000L)
                    service.triggerManualRun("job_a").shouldBeRight()
                }
                val runs = service.listRuns("job_a", limit = 20).shouldBeRight()
                runs shouldHaveSize 3

                val finalView = service.listJobs().shouldBeRight().first { it.id == "job_a" }
                finalView.isRunning shouldBe false
                finalView.lastStatus shouldBe ScheduledJobRunStatus.SUCCEEDED
                finalView.lastSummary shouldBe "Cleaned 4 items"
                finalView.lastError.shouldBeNull()
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test("updates enabled state, cron override, resets to default, and rejects invalid cron") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val nowMs = Instant.parse("2026-04-15T10:00:00Z").toEpochMilli()

            try {
                val service =
                    ScheduledJobService(
                        repository = repo,
                        definitions =
                            listOf(
                                ScheduledJobDefinition(
                                    id = "user_sync",
                                    name = "User Sync",
                                    description = "Sync users",
                                    category = "sync",
                                    defaultCron = "15 * * * *",
                                    action = { "Synced 2 users".right() },
                                ),
                            ),
                        scope = scope,
                        clock = { nowMs },
                    )

                // Invalid cron rejected
                service.updateJob("user_sync", cronExpression = "invalid").shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                // Disable clears nextRunAtMs
                val disabled = service.updateJob("user_sync", enabled = false).shouldBeRight()
                disabled.enabled shouldBe false
                disabled.nextRunAtMs.shouldBeNull()

                // Re-enable + custom cron
                val custom = service.updateJob("user_sync", enabled = true, cronExpression = "*/10 * * * *").shouldBeRight()
                custom.enabled shouldBe true
                custom.cronExpression shouldBe "*/10 * * * *"
                custom.defaultCronExpression shouldBe "15 * * * *"
                custom.nextRunAtMs shouldBe Instant.parse("2026-04-15T10:10:00Z").toEpochMilli()

                // Empty cron resets to default
                val reset = service.updateJob("user_sync", cronExpression = "").shouldBeRight()
                reset.cronExpression shouldBe "15 * * * *"
                reset.nextRunAtMs shouldBe Instant.parse("2026-04-15T10:15:00Z").toEpochMilli()
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test("scheduler loop executes due cron jobs and cancels cleanly on stop (leader step-down)") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val nowMs = AtomicLong(Instant.parse("2026-04-15T10:00:59.950Z").toEpochMilli())
            val cronFired = CompletableDeferred<Unit>()
            val runCount = AtomicInteger(0)

            try {
                val service =
                    ScheduledJobService(
                        repository = repo,
                        definitions =
                            listOf(
                                ScheduledJobDefinition(
                                    id = "fast_cron",
                                    name = "Fast Cron",
                                    description = "Every minute",
                                    category = "maintenance",
                                    defaultCron = "* * * * *",
                                    action = {
                                        runCount.incrementAndGet()
                                        cronFired.complete(Unit)
                                        "Ran cron".right()
                                    },
                                ),
                            ),
                        scope = scope,
                        clock = { nowMs.get() },
                    )

                service.start()
                // Advance clock past 10:01:00Z so the scheduler loop fires
                delay(80L)
                nowMs.set(Instant.parse("2026-04-15T10:01:01Z").toEpochMilli())
                withTimeout(5_000L) { cronFired.await() }

                // Give persistCompletion a moment
                delay(100L)
                runCount.get() shouldBe 1
                val runs = service.listRuns("fast_cron").shouldBeRight()
                runs.firstOrNull().shouldNotBeNull().triggerType shouldBe ScheduledJobTriggerType.CRON
                runs.first().status shouldBe ScheduledJobRunStatus.SUCCEEDED

                // Stop cancels cleanly (leader step-down)
                service.stop()
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test("marks in-flight cron run as CANCELLED when stopped mid-execution") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val nowMs = AtomicLong(Instant.parse("2026-04-15T10:00:59.950Z").toEpochMilli())
            val jobEntered = CompletableDeferred<Unit>()

            try {
                val service =
                    ScheduledJobService(
                        repository = repo,
                        definitions =
                            listOf(
                                ScheduledJobDefinition(
                                    id = "slow_cron",
                                    name = "Slow Cron",
                                    description = "Blocks until cancelled",
                                    category = "maintenance",
                                    defaultCron = "* * * * *",
                                    action = {
                                        jobEntered.complete(Unit)
                                        delay(30_000L)
                                        Either.Right("Should not finish")
                                    },
                                ),
                            ),
                        scope = scope,
                        clock = { nowMs.get() },
                    )

                service.start()
                delay(80L)
                nowMs.set(Instant.parse("2026-04-15T10:01:01Z").toEpochMilli())
                withTimeout(5_000L) { jobEntered.await() }

                service.stop()

                val runs = service.listRuns("slow_cron").shouldBeRight()
                runs shouldHaveSize 1
                runs.single().status shouldBe ScheduledJobRunStatus.CANCELLED
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test("runs jobs with runOnStartup enabled on startup and honors runtime toggle overrides") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val nowMs = AtomicLong(Instant.parse("2026-04-15T10:00:00Z").toEpochMilli())
            val defaultOnRan = CompletableDeferred<ScheduledJobTriggerType>()
            val defaultOnCount = AtomicInteger(0)
            val defaultOffRan = CompletableDeferred<ScheduledJobTriggerType>()
            val defaultOffCount = AtomicInteger(0)

            try {
                val definitions =
                    listOf(
                        ScheduledJobDefinition(
                            id = "startup_default_on",
                            name = "Startup Default On",
                            description = "Runs at startup by default",
                            category = "maintenance",
                            defaultCron = "23 */6 * * *",
                            defaultRunOnStartup = true,
                            triggeredAction = { trigger ->
                                defaultOnCount.incrementAndGet()
                                if (!defaultOnRan.isCompleted) defaultOnRan.complete(trigger)
                                "Ran via $trigger".right()
                            },
                        ),
                        ScheduledJobDefinition(
                            id = "startup_default_off",
                            name = "Startup Default Off",
                            description = "Does not run at startup by default",
                            category = "maintenance",
                            defaultCron = "23 */6 * * *",
                            defaultRunOnStartup = false,
                            triggeredAction = { trigger ->
                                defaultOffCount.incrementAndGet()
                                if (!defaultOffRan.isCompleted) defaultOffRan.complete(trigger)
                                "Ran via $trigger".right()
                            },
                        ),
                    )
                val firstInstance =
                    ScheduledJobService(
                        repository = repo,
                        definitions = definitions,
                        scope = scope,
                        clock = { nowMs.get() },
                    )
                firstInstance.start()
                withTimeout(5_000L) { defaultOnRan.await() } shouldBe ScheduledJobTriggerType.STARTUP
                delay(100L)
                firstInstance.stop()

                defaultOnCount.get() shouldBe 1
                defaultOffCount.get() shouldBe 0
                val runsAfterStartup = firstInstance.listRuns("startup_default_on").shouldBeRight()
                runsAfterStartup shouldHaveSize 1
                runsAfterStartup.single().triggerType shouldBe ScheduledJobTriggerType.STARTUP
                runsAfterStartup.single().status shouldBe ScheduledJobRunStatus.SUCCEEDED
                runsAfterStartup.single().summary shouldBe "Ran via STARTUP"

                // Flip both toggles: disable default-on job and enable default-off job
                val updatedOff = firstInstance.updateJob("startup_default_on", runOnStartup = false).shouldBeRight()
                updatedOff.runOnStartup shouldBe false
                updatedOff.defaultRunOnStartup shouldBe true
                val updatedOn = firstInstance.updateJob("startup_default_off", runOnStartup = true).shouldBeRight()
                updatedOn.runOnStartup shouldBe true
                updatedOn.defaultRunOnStartup shouldBe false

                // Restart: now only startup_default_off runs at startup
                nowMs.addAndGet(60_000L)
                val secondInstance =
                    ScheduledJobService(
                        repository = repo,
                        definitions = definitions,
                        scope = scope,
                        clock = { nowMs.get() },
                    )
                secondInstance.start()
                withTimeout(5_000L) { defaultOffRan.await() } shouldBe ScheduledJobTriggerType.STARTUP
                delay(100L)
                secondInstance.stop()

                defaultOnCount.get() shouldBe 1
                defaultOffCount.get() shouldBe 1
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test("seeds defaultEnabled = false jobs disabled with null nextRunAtMs and preserves state across manual runs") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val nowMs = AtomicLong(Instant.parse("2026-04-06T04:00:00Z").toEpochMilli())
            val runs = AtomicInteger(0)
            try {
                val service =
                    ScheduledJobService(
                        repository = repo,
                        definitions =
                            listOf(
                                ScheduledJobDefinition(
                                    id = "opt_in_job",
                                    name = "Opt-In Job",
                                    description = "Disabled until explicitly enabled by an admin",
                                    category = "library",
                                    defaultCron = "0 5 * * 1",
                                    defaultEnabled = false,
                                    action = {
                                        runs.incrementAndGet()
                                        "Ran opt-in".right()
                                    },
                                ),
                            ),
                        scope = scope,
                        clock = { nowMs.get() },
                    )

                // Before seeding: view reflects defaultEnabled = false and nextRunAtMs = null
                val initial = service.listJobs().shouldBeRight().single()
                initial.enabled shouldBe false
                initial.nextRunAtMs shouldBe null

                // Starting scheduler seeds the row disabled and does NOT execute it when cron time passes
                service.start()
                delay(100L)
                val seeded = repo.findJobById("opt_in_job").shouldBeRight().shouldNotBeNull()
                seeded.enabled shouldBe false
                seeded.nextRunAtMs shouldBe null

                // Updating cron without specifying enabled keeps it disabled
                val cronUpdated = service.updateJob("opt_in_job", cronExpression = "0 6 * * 1").shouldBeRight()
                cronUpdated.enabled shouldBe false
                cronUpdated.nextRunAtMs shouldBe null

                // Manual run executes once and preserves enabled = false afterwards
                val manual = service.triggerManualRun("opt_in_job").shouldBeRight()
                manual.status shouldBe ScheduledJobRunStatus.SUCCEEDED
                runs.get() shouldBe 1
                val afterManual = service.listJobs().shouldBeRight().single()
                afterManual.enabled shouldBe false
                afterManual.nextRunAtMs shouldBe null

                // Admin explicitly enables it -> nextRunAtMs is scheduled
                val enabledView = service.updateJob("opt_in_job", enabled = true).shouldBeRight()
                enabledView.enabled shouldBe true
                enabledView.nextRunAtMs.shouldNotBeNull()

                service.stop()
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test("reconciles stale persisted nextRunAtMs when a built-in job defaultCron changes") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val nowMs = Instant.parse("2026-12-03T21:30:00Z").toEpochMilli()
                val oldNextMs = Instant.parse("2026-12-04T03:00:00Z").toEpochMilli()
                val expectedNewNextMs = Instant.parse("2027-11-30T12:00:00Z").toEpochMilli()

                // Simulate persisted row from previous release whose defaultCron was "0 3 * * *" (no user override)
                repo
                    .upsertJob(
                        app.hononeko.miru.persistence.model.ScheduledJobRecord(
                            jobId = "wrapped-patterns-refresh",
                            enabled = true,
                            cronExpression = null,
                            nextRunAtMs = oldNextMs,
                            updatedAtMs = nowMs - 1_000L,
                        ),
                    ).shouldBeRight()

                val service =
                    ScheduledJobService(
                        repository = repo,
                        definitions =
                            listOf(
                                ScheduledJobDefinition(
                                    id = "wrapped-patterns-refresh",
                                    name = "Wrapped Patterns Refresh",
                                    description = "Pre-warms Wrapped pattern snapshots.",
                                    category = "analytics",
                                    defaultCron = "0 12 30 11 *",
                                    action = { Either.Right("ok") },
                                ),
                            ),
                        scope = scope,
                        clock = { nowMs },
                    )

                // Even before scheduler startup, listJobs recomputes mismatched nextRunAtMs
                service.listJobs().shouldBeRight().single().nextRunAtMs shouldBe expectedNewNextMs

                // Startup reconciliation persists the corrected nextRunAtMs
                service.start()
                delay(150L)
                service.stop()

                repo.findJobById("wrapped-patterns-refresh").shouldBeRight()?.nextRunAtMs shouldBe expectedNewNextMs
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test("triggerManualRun executes job action under BACKGROUND write priority matching scheduled cron runs") {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                var observedPriority: WritePriority? = null
                val service =
                    ScheduledJobService(
                        repository = repo,
                        definitions =
                            listOf(
                                ScheduledJobDefinition(
                                    id = "bg_manual_job",
                                    name = "Background Manual Job",
                                    description = "Verifies background write priority",
                                    category = "maintenance",
                                    defaultCron = "0 4 * * *",
                                    action = {
                                        observedPriority = currentCoroutineContext()[DbWritePriorityContext]?.priority
                                        "done".right()
                                    },
                                ),
                            ),
                        scope = scope,
                    )
                val run = service.triggerManualRun("bg_manual_job").shouldBeRight()
                run.status shouldBe ScheduledJobRunStatus.SUCCEEDED
                observedPriority shouldBe WritePriority.BACKGROUND
            } finally {
                scope.cancel()
                cleanup()
            }
        }

        test(
            "automated failure guard alerts once on healthy-to-failed transition, unlocks first, " +
                "ignores manual/opted-out, and resets on recovery",
        ) {
            val (repo, cleanup) = createTempRepo()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                var shouldFail = true
                var optOutShouldFail = true
                val alerts = mutableListOf<String>()
                var isRunningDuringCallback: Boolean? = null
                lateinit var service: ScheduledJobService
                val failingDef =
                    ScheduledJobDefinition(
                        id = "flaky_sync",
                        name = "Flaky Sync",
                        description = "Fails intermittently",
                        category = "sync",
                        defaultCron = "* * * * *",
                        defaultRunOnStartup = true,
                        action = {
                            if (shouldFail) MiruError.InternalError("upstream 500").left() else "recovered".right()
                        },
                    )
                val optedOutDef =
                    ScheduledJobDefinition(
                        id = "best_effort_check",
                        name = "Best Effort Check",
                        description = "Should never alert",
                        category = "maintenance",
                        defaultCron = "* * * * *",
                        defaultRunOnStartup = true,
                        notifyAdminsOnAutomatedFailure = false,
                        action = {
                            if (optOutShouldFail) MiruError.InternalError("github timeout").left() else "ok".right()
                        },
                    )
                val currentTime = Instant.parse("2026-06-01T10:00:00Z").toEpochMilli()
                service =
                    ScheduledJobService(
                        repository = repo,
                        definitions = listOf(failingDef, optedOutDef),
                        scope = scope,
                        clock = { currentTime },
                        onAutomatedJobFailed = { def, run ->
                            isRunningDuringCallback = service.listJobs().shouldBeRight().single { it.id == def.id }.isRunning
                            alerts += "${def.id}:${run.id}"
                            if (alerts.size == 1) {
                                error("emitter hiccup must not break scheduler")
                            }
                        },
                    )

                // Manual failure never fires onAutomatedJobFailed
                service.triggerManualRun("flaky_sync").shouldBeRight().status shouldBe ScheduledJobRunStatus.FAILED
                alerts shouldBe emptyList()

                // Reset lastStatus to SUCCEEDED so next automated (STARTUP) run is a healthy -> failed transition
                repo.upsertJob(
                    ScheduledJobRecord(
                        jobId = "flaky_sync",
                        enabled = true,
                        lastStatus = ScheduledJobRunStatus.SUCCEEDED,
                        nextRunAtMs = currentTime + 60_000L,
                        updatedAtMs = currentTime,
                    ),
                ).shouldBeRight()
                service.start()
                eventually(5.seconds) {
                    alerts shouldHaveSize 1
                    isRunningDuringCallback shouldBe false
                    val optedOutRuns = service.listRuns("best_effort_check", limit = 10).shouldBeRight()
                    optedOutRuns.count { it.status == ScheduledJobRunStatus.FAILED } shouldBe 1
                }
                service.stop()

                // Simulated restart with lastStatus == FAILED stays quiet on another automated failure
                val restarted =
                    ScheduledJobService(
                        repository = repo,
                        definitions = listOf(failingDef),
                        scope = scope,
                        clock = { currentTime },
                        onAutomatedJobFailed = { def, run -> alerts += "${def.id}:${run.id}" },
                    )
                restarted.start()
                eventually(5.seconds) {
                    val failedCount =
                        restarted
                            .listRuns("flaky_sync", limit = 10)
                            .shouldBeRight()
                            .count { it.status == ScheduledJobRunStatus.FAILED }
                    failedCount shouldBe 3
                }
                restarted.stop()
                alerts shouldHaveSize 1

                // Recovery clears transition guard; subsequent automated failure alerts again
                shouldFail = false
                restarted.triggerManualRun("flaky_sync").shouldBeRight().status shouldBe ScheduledJobRunStatus.SUCCEEDED
                shouldFail = true
                restarted.start()
                eventually(5.seconds) {
                    alerts shouldHaveSize 2
                }
                restarted.stop()
                optOutShouldFail = false
            } finally {
                scope.cancel()
                cleanup()
            }
        }
    })
