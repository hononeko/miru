package app.hononeko.miru.persistence

import app.hononeko.miru.persistence.model.ScheduledJobRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunStatus
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.persistence.repository.ExposedScheduledJobRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

internal fun FunSpecRootScope.scheduledJobRepositoryTests(handleProvider: () -> DatabaseHandle) {
    context("ScheduledJobRepository") {
        test("upserts jobs, records and updates runs, orders newest first, and prunes old runs") {
            val repo = ExposedScheduledJobRepository(handleProvider())

            repo.findAllJobs().shouldBeRight().shouldBeEmpty()
            repo.findJobById("session_cleanup").shouldBeRight().shouldBeNull()

            val initial =
                ScheduledJobRecord(
                    jobId = "session_cleanup",
                    enabled = true,
                    cronExpression = null,
                    nextRunAtMs = 10_000L,
                    updatedAtMs = 1_000L,
                )
            repo.upsertJob(initial).shouldBeRight() shouldBe initial
            repo.findJobById("session_cleanup").shouldBeRight() shouldBe initial

            val updated =
                initial.copy(
                    enabled = false,
                    cronExpression = "*/15 * * * *",
                    lastRunAtMs = 5_000L,
                    lastStatus = ScheduledJobRunStatus.SUCCEEDED,
                    lastDurationMs = 120L,
                    lastSummary = "Removed 3 expired sessions",
                    lastError = null,
                    nextRunAtMs = null,
                    updatedAtMs = 5_120L,
                )
            repo.upsertJob(updated).shouldBeRight() shouldBe updated
            repo.findJobById("session_cleanup").shouldBeRight() shouldBe updated

            val secondJob =
                ScheduledJobRecord(
                    jobId = "library_deep_scan",
                    enabled = true,
                    cronExpression = "0 4 * * *",
                    nextRunAtMs = 20_000L,
                    updatedAtMs = 2_000L,
                )
            repo.upsertJob(secondJob).shouldBeRight()
            repo.findAllJobs().shouldBeRight().map { it.jobId } shouldContainExactly
                listOf("library_deep_scan", "session_cleanup")

            val run1 =
                ScheduledJobRunRecord(
                    id = "run-1",
                    jobId = "session_cleanup",
                    triggerType = ScheduledJobTriggerType.CRON,
                    startedAtMs = 1_000L,
                    status = ScheduledJobRunStatus.RUNNING,
                )
            repo.insertRun(run1).shouldBeRight() shouldBe run1

            val finishedRun1 =
                run1.copy(
                    finishedAtMs = 1_150L,
                    durationMs = 150L,
                    status = ScheduledJobRunStatus.SUCCEEDED,
                    summary = "Removed 2 sessions",
                )
            repo.updateRun(finishedRun1).shouldBeRight() shouldBe true
            repo.updateRun(finishedRun1.copy(id = "missing-run")).shouldBeRight() shouldBe false

            for (i in 2..6) {
                repo
                    .insertRun(
                        ScheduledJobRunRecord(
                            id = "run-$i",
                            jobId = "session_cleanup",
                            triggerType = if (i % 2 == 0) ScheduledJobTriggerType.MANUAL else ScheduledJobTriggerType.CRON,
                            startedAtMs = i * 1_000L,
                            finishedAtMs = i * 1_000L + 50L,
                            durationMs = 50L,
                            status = if (i == 4) ScheduledJobRunStatus.FAILED else ScheduledJobRunStatus.SUCCEEDED,
                            summary = if (i == 4) null else "ok $i",
                            errorDetail = if (i == 4) "boom" else null,
                        ),
                    ).shouldBeRight()
            }

            val top3 = repo.listRunsForJob("session_cleanup", limit = 3).shouldBeRight()
            top3.map { it.id } shouldContainExactly listOf("run-6", "run-5", "run-4")
            top3[2].status shouldBe ScheduledJobRunStatus.FAILED
            top3[2].errorDetail shouldBe "boom"

            repo.pruneRunsForJob("session_cleanup", keepLatest = 2).shouldBeRight() shouldBe 4
            val remaining = repo.listRunsForJob("session_cleanup", limit = 20).shouldBeRight()
            remaining.map { it.id } shouldContainExactly listOf("run-6", "run-5")

            repo.pruneRunsForJob("session_cleanup", keepLatest = 2).shouldBeRight() shouldBe 0
        }

        test("cascades run deletion when parent scheduled_job row is deleted") {
            val handle = handleProvider()
            val repo = ExposedScheduledJobRepository(handle)
            repo
                .upsertJob(
                    ScheduledJobRecord(
                        jobId = "user_sync",
                        enabled = true,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            repo
                .insertRun(
                    ScheduledJobRunRecord(
                        id = "run-cascade-1",
                        jobId = "user_sync",
                        triggerType = ScheduledJobTriggerType.STARTUP,
                        startedAtMs = 1_000L,
                        finishedAtMs = 1_050L,
                        durationMs = 50L,
                        status = ScheduledJobRunStatus.SUCCEEDED,
                        summary = "Synced 5 users",
                    ),
                ).shouldBeRight()

            repo.listRunsForJob("user_sync").shouldBeRight() shouldHaveSize 1

            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DELETE FROM scheduled_jobs WHERE job_id = 'user_sync'")
                }
            }

            repo.listRunsForJob("user_sync").shouldBeRight().shouldBeEmpty()
        }
    }
}
