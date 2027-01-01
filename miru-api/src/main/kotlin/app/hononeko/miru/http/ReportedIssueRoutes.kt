package app.hononeko.miru.http

import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.ReportedIssueQueryService
import app.hononeko.miru.service.ReportedIssueSyncService
import app.hononeko.miru.service.ReportedIssueTriageService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val ISSUES_LEADER_ONLY_DETAIL =
    "Reported issue sync and triage actions are only accepted by the active leader instance."
private const val ISSUES_SYNC_RATE_LIMIT_SCOPE = "reported_issues_sync"

fun Route.reportedIssueRoutes(
    queryService: ReportedIssueQueryService,
    syncService: ReportedIssueSyncService,
    triageService: ReportedIssueTriageService? = null,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        requireFeatureFlag(MiruFeature.REPORTED_ISSUES) {
            route("/api/v1/admin/issues") {
            get {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val query = call.request.queryParameters
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        val page = parseIntQueryParam(query, "page", 1).bind()
                        val pageSize =
                            parseIntQueryParam(
                                query,
                                "pageSize",
                                ReportedIssueQueryService.DEFAULT_PAGE_SIZE,
                            ).bind()
                        queryService
                            .listIssues(
                                principal = principal,
                                statusRaw = query["status"],
                                sourceRaw = query["source"],
                                serverId = query["serverId"],
                                categoryRaw = query["category"],
                                q = query["q"],
                                sortRaw = query["sort"],
                                page = page,
                                pageSize = pageSize,
                            ).bind()
                            .toResponse()
                    }
                call.respondEither(result)
            }

            get("/summary") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        queryService.getSummary(principal).bind().toResponse()
                    }
                call.respondEither(result)
            }

            get("/{id}") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        val id = call.parameters["id"].orEmpty()
                        queryService.getIssueDetail(principal, id).bind().toResponse()
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = ISSUES_LEADER_ONLY_DETAIL,
            ) {
                post("/sync") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            probeRateLimiter.checkAndRecord(ISSUES_SYNC_RATE_LIMIT_SCOPE, principal.accountId).bind()
                            syncService.syncAll().bind().toResponse()
                        }
                    call.respondEither(result)
                }

                if (triageService != null) {
                    post("/{id}/resolve") {
                        call.handleIssueStatusDecision(triageService, CanonicalIssueDecisionKind.RESOLVE)
                    }

                    post("/{id}/dismiss") {
                        call.handleIssueStatusDecision(triageService, CanonicalIssueDecisionKind.DISMISS)
                    }

                    post("/{id}/reopen") {
                        call.handleIssueReopenDecision(triageService)
                    }

                    post("/{id}/replies") {
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                principal.requireAdmin().bind()
                                val id = call.parameters["id"].orEmpty()
                                val body = call.receive<ReportedIssueReplyRequest>()
                                triageService
                                    .applyDecision(
                                        principal = principal,
                                        issueId = id,
                                        kind = CanonicalIssueDecisionKind.REPLY,
                                        message = body.message,
                                        targetReportId = body.targetReportId,
                                        reporterVisible = body.reporterVisible,
                                    ).bind()
                                    .toResponse()
                            }
                        call.respondEither(result, successStatus = HttpStatusCode.Created)
                    }
                }
            }
        }
        }
    }
}

private suspend fun ApplicationCall.handleIssueStatusDecision(
    triageService: ReportedIssueTriageService,
    kind: CanonicalIssueDecisionKind,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    val result =
        either {
            val principal = requireMiruPrincipal().bind()
            principal.requireAdmin().bind()
            val id = parameters["id"].orEmpty()
            val rawText = receiveText().trim()
            val body =
                if (rawText.isEmpty()) {
                    ReportedIssueActionRequest()
                } else {
                    if (!request.contentType().match(ContentType.Application.Json)) {
                        raise(MiruError.UnsupportedMediaType("Content-Type must be application/json"))
                    }
                    Either
                        .catch { MiruJson.decodeFromString<ReportedIssueActionRequest>(rawText) }
                        .mapLeft { MiruError.ValidationError("Invalid request body") }
                        .bind()
                }
            triageService
                .applyDecision(
                    principal = principal,
                    issueId = id,
                    kind = kind,
                    note = body.note,
                    expectedRevision = body.expectedRevision,
                ).bind()
                .toResponse()
        }
    respondEither(result)
}

private suspend fun ApplicationCall.handleIssueReopenDecision(
    triageService: ReportedIssueTriageService,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    val result =
        either {
            val principal = requireMiruPrincipal().bind()
            principal.requireAdmin().bind()
            val id = parameters["id"].orEmpty()
            val rawText = receiveText().trim()
            val body =
                if (rawText.isEmpty()) {
                    ReportedIssueReopenRequest()
                } else {
                    if (!request.contentType().match(ContentType.Application.Json)) {
                        raise(MiruError.UnsupportedMediaType("Content-Type must be application/json"))
                    }
                    Either
                        .catch { MiruJson.decodeFromString<ReportedIssueReopenRequest>(rawText) }
                        .mapLeft { MiruError.ValidationError("Invalid request body") }
                        .bind()
                }
            triageService
                .applyDecision(
                    principal = principal,
                    issueId = id,
                    kind = CanonicalIssueDecisionKind.REOPEN,
                    expectedRevision = body.expectedRevision,
                ).bind()
                .toResponse()
        }
    respondEither(result)
}
