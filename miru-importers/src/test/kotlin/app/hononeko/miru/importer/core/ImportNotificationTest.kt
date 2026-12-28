package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.toProblemDetails
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList

class ImportNotificationTest :
    FunSpec({
        test("formats singular, plural, dry-run, and upgraded play counts") {
            formatNotificationCount(1, "play") shouldBe "1 play"
            formatNotificationCount(1_250, "play") shouldBe "1,250 plays"
            buildPlayImportDetail(imported = 1, upgraded = 0, dryRun = false) shouldBe "1 play imported"
            buildPlayImportDetail(imported = 42, upgraded = 3, dryRun = false) shouldBe "42 plays imported, 3 plays upgraded"
            buildPlayImportDetail(imported = 12, upgraded = 0, dryRun = true) shouldBe "12 plays would import"
        }

        test("buildImportFailureNotification omits cancelled runs and blank actors") {
            val failure =
                BackgroundJobFailure(
                    jobId = "job-1",
                    problem = MiruError.UpstreamUnavailable("upstream", "Remote API timed out").toProblemDetails(),
                    startedAtMs = 1_000L,
                    finishedAtMs = 2_500L,
                )

            buildImportFailureNotification(
                actorAccountId = "acc-1",
                sourceLabel = "Tautulli import",
                sourceParam = "tautulli",
                jobId = "job-1",
                failure = failure,
                cancelled = true,
            ).shouldBeNull()

            buildImportFailureNotification(
                actorAccountId = "   ",
                sourceLabel = "Tautulli import",
                sourceParam = "tautulli",
                jobId = "job-1",
                failure = failure,
                cancelled = false,
            ).shouldBeNull()

            val notification =
                buildImportFailureNotification(
                    actorAccountId = "acc-1",
                    sourceLabel = "Tautulli import",
                    sourceParam = "tautulli",
                    jobId = "job-1",
                    failure = failure,
                    cancelled = false,
                ).shouldNotBeNull()

            notification.targetAccountId shouldBe "acc-1"
            notification.kind shouldBe UserNotificationKind.IMPORT_FAILED
            notification.severity shouldBe UserNotificationSeverity.ERROR
            notification.title shouldBe "Tautulli import failed"
            notification.inlineScope shouldBe "import:tautulli"
            notification.actionHref shouldBe "/admin?section=import&source=tautulli"
            notification.dedupeKey shouldBe "import:tautulli:job-1"
        }

        test("BackgroundJobRegistry emits completion and failure notifications after terminal status is recorded") {
            val emitted = CopyOnWriteArrayList<UserNotification>()
            val emitter = UserNotificationEmitter { emitted.add(it) }
            val registry =
                BackgroundJobRegistry<Int, String>(
                    scopeName = "test-notify-jobs",
                    resourceName = "TestJob",
                    shuttingDownMessage = "shutting down",
                    userNotificationEmitter = emitter,
                )

            try {
                val okJob =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "ok-1",
                                initialProgress = 0,
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "boom",
                                logLabel = "test",
                                onCompletedNotification = { completion ->
                                    UserNotification(
                                        targetAccountId = "acc-1",
                                        kind = UserNotificationKind.IMPORT_COMPLETED,
                                        severity = UserNotificationSeverity.SUCCESS,
                                        title = "Done ${completion.report}",
                                        createdAtMs = completion.finishedAtMs,
                                    )
                                },
                                execute = { Either.Right("42") },
                            ),
                        ).shouldBeRight()

                while (registry.get(okJob.jobId).shouldBeRight().status.isActive) {
                    delay(10)
                }
                withTimeout(2_000) {
                    while (emitted.size < 1) delay(10)
                }
                emitted shouldHaveSize 1
                emitted[0].title shouldBe "Done 42"

                val failedJob =
                    registry
                        .submit(
                            BackgroundJobSpec(
                                jobId = "fail-1",
                                initialProgress = 0,
                                cancelledMessage = "cancelled",
                                unexpectedErrorMessage = "boom",
                                logLabel = "test",
                                onFailedNotification = { failure, cancelled ->
                                    if (cancelled) {
                                        null
                                    } else {
                                        UserNotification(
                                            targetAccountId = "acc-1",
                                            kind = UserNotificationKind.IMPORT_FAILED,
                                            severity = UserNotificationSeverity.ERROR,
                                            title = "Failed",
                                            detail = failure.problem.detail,
                                            createdAtMs = failure.finishedAtMs,
                                        )
                                    }
                                },
                                execute = { Either.Left(MiruError.UpstreamUnavailable("src", "bad gateway")) },
                            ),
                        ).shouldBeRight()

                while (registry.get(failedJob.jobId).shouldBeRight().status.isActive) {
                    delay(10)
                }
                withTimeout(2_000) {
                    while (emitted.size < 2) delay(10)
                }
                emitted shouldHaveSize 2
                emitted[1].kind shouldBe UserNotificationKind.IMPORT_FAILED

                val startedGate = CompletableDeferred<Unit>()
                val cancelledList = CopyOnWriteArrayList<UserNotification>()
                val cancelRegistry =
                    BackgroundJobRegistry<Int, String>(
                        scopeName = "test-cancel-jobs",
                        resourceName = "TestJob",
                        shuttingDownMessage = "shutting down",
                        userNotificationEmitter = UserNotificationEmitter { cancelledList.add(it) },
                    )
                try {
                    val cancelJob =
                        cancelRegistry
                            .submit(
                                BackgroundJobSpec(
                                    jobId = "cancel-1",
                                    initialProgress = 0,
                                    cancelledMessage = "cancelled",
                                    unexpectedErrorMessage = "boom",
                                    logLabel = "test",
                                    onFailedNotification = { failure, cancelled ->
                                        buildImportFailureNotification(
                                            actorAccountId = "acc-1",
                                            sourceLabel = "Test",
                                            sourceParam = "tautulli",
                                            jobId = failure.jobId,
                                            failure = failure,
                                            cancelled = cancelled,
                                        )
                                    },
                                    execute = {
                                        startedGate.complete(Unit)
                                        delay(30_000)
                                        Either.Right("never")
                                    },
                                ),
                            ).shouldBeRight()
                    startedGate.await()
                    cancelRegistry.cancel(cancelJob.jobId).shouldBeRight()
                    cancelledList.shouldBeEmpty()
                } finally {
                    cancelRegistry.stop()
                }
            } finally {
                registry.stop()
            }
        }
    })
