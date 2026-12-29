package app.hononeko.miru.http

import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.persistence.model.ScheduledJobRunCursor
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunStatus
import app.hononeko.miru.persistence.repository.ScheduledJobRepository
import app.hononeko.miru.scheduler.engine.ScheduledJobService
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val SCHEDULED_JOBS_LEADER_ONLY_DETAIL =
    "Scheduled job updates and manual triggers are only accepted by the active leader instance."

fun Route.scheduledJobRoutes(
    scheduledJobService: ScheduledJobService,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
) {
    requireAdmin {
        route("/api/v1/admin/jobs") {
            get {
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        val jobs = scheduledJobService.listJobs().bind()
                        ScheduledJobsResponse(jobs = jobs.map { it.toDto() })
                    }
                call.respondEither(result)
            }

            get("/{id}/runs") {
                val jobId = call.parameters["id"].orEmpty()
                val limit =
                    parseRunsLimit(call.request.queryParameters["limit"]).fold(
                        ifLeft = { error ->
                            call.respondError(error)
                            return@get
                        },
                        ifRight = { it },
                    )
                val cursor =
                    parseRunsCursor(call.request.queryParameters["cursor"]).fold(
                        ifLeft = { error ->
                            call.respondError(error)
                            return@get
                        },
                        ifRight = { it },
                    )
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        val page = scheduledJobService.listRunsPage(jobId = jobId, limit = limit, cursor = cursor).bind()
                        ScheduledJobRunsResponse(
                            runs = page.runs.map { it.toDto() },
                            nextCursor = page.nextCursor?.encode(),
                            hasMore = page.hasMore,
                        )
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = SCHEDULED_JOBS_LEADER_ONLY_DETAIL,
            ) {
                patch("/{id}") {
                    val jobId = call.parameters["id"].orEmpty()
                    val request = call.receive<UpdateScheduledJobRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            scheduledJobService
                                .updateJob(
                                    jobId = jobId,
                                    enabled = request.enabled,
                                    cronExpression = request.cronExpression,
                                    runOnStartup = request.runOnStartup,
                                    actor = principal.username,
                                ).bind()
                                .toDto()
                        }
                    call.respondEither(result)
                }

                post("/{id}/run") {
                    val jobId = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            val run = scheduledJobService.triggerManualRun(jobId = jobId, actor = principal.username).bind()
                            emitManualJobNotification(
                                emitter = userNotificationEmitter,
                                accountId = principal.interactiveAccountIdOrNull(),
                                jobName = scheduledJobService.jobDisplayName(jobId),
                                run = run,
                            )
                            run.toDto()
                        }
                    call.respondEither(result)
                }
            }
        }
    }
}

private fun emitManualJobNotification(
    emitter: UserNotificationEmitter,
    accountId: String?,
    jobName: String,
    run: ScheduledJobRunRecord,
) {
    if (accountId == null) return
    val createdAtMs = run.finishedAtMs ?: System.currentTimeMillis()
    val dedupeKey = "admin:job:${run.jobId}:${run.id}"
    when (run.status) {
        ScheduledJobRunStatus.SUCCEEDED ->
            emitter.emit(
                UserNotification(
                    targetAccountId = accountId,
                    kind = UserNotificationKind.SCHEDULED_JOB_COMPLETED,
                    severity = UserNotificationSeverity.SUCCESS,
                    title = "$jobName completed",
                    detail = run.summary,
                    dedupeKey = dedupeKey,
                    inlineScope = "admin:tasks",
                    actionHref = "/admin#tasks",
                    actionLabel = "View tasks",
                    createdAtMs = createdAtMs,
                ),
            )

        ScheduledJobRunStatus.FAILED ->
            emitter.emit(
                UserNotification(
                    targetAccountId = accountId,
                    kind = UserNotificationKind.SCHEDULED_JOB_FAILED,
                    severity = UserNotificationSeverity.ERROR,
                    title = "$jobName failed",
                    detail = run.errorDetail ?: "Task failed",
                    dedupeKey = dedupeKey,
                    inlineScope = "admin:tasks",
                    actionHref = "/admin#tasks",
                    actionLabel = "View tasks",
                    createdAtMs = createdAtMs,
                ),
            )

        ScheduledJobRunStatus.RUNNING, ScheduledJobRunStatus.CANCELLED -> Unit
    }
}

private fun parseRunsLimit(raw: String?): Either<MiruError.ValidationError, Int> =
    either {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either ScheduledJobRepository.DEFAULT_RUNS_LIMIT
        val parsed =
            trimmed.toIntOrNull()
                ?: raise(
                    MiruError.ValidationError(
                        message = "Invalid limit query parameter",
                        fieldErrors = mapOf("limit" to "must be an integer between 1 and ${ScheduledJobRepository.MAX_RUNS_LIMIT}"),
                    ),
                )
        ensure(parsed in 1..ScheduledJobRepository.MAX_RUNS_LIMIT) {
            MiruError.ValidationError(
                message = "Invalid limit query parameter",
                fieldErrors = mapOf("limit" to "must be between 1 and ${ScheduledJobRepository.MAX_RUNS_LIMIT}"),
            )
        }
        parsed
    }

private fun parseRunsCursor(raw: String?): Either<MiruError.ValidationError, ScheduledJobRunCursor?> =
    either {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
        ScheduledJobRunCursor.decode(trimmed)
            ?: raise(
                MiruError.ValidationError(
                    message = "Invalid cursor query parameter",
                    fieldErrors = mapOf("cursor" to "must be a valid pagination cursor returned by a previous response"),
                ),
            )
    }
