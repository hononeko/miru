package app.hononeko.miru.http

import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.ReportedIssueQueryService
import app.hononeko.miru.service.ReportedIssueSyncService
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val ISSUES_LEADER_ONLY_DETAIL =
    "Reported issue sync is only accepted by the active leader instance."
private const val ISSUES_SYNC_RATE_LIMIT_SCOPE = "reported_issues_sync"

fun Route.reportedIssueRoutes(
    queryService: ReportedIssueQueryService,
    syncService: ReportedIssueSyncService,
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
            }
        }
        }
    }
}
