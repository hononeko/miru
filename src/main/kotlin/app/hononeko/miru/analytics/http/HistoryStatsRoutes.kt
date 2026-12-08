package app.hononeko.miru.analytics.http

import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.HistoryQueryParams
import app.hononeko.miru.analytics.service.HistoryQueryService
import app.hononeko.miru.analytics.service.PersonalHighlightsService
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.auth.requireAuth
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.http.respondCachedStats
import app.hononeko.miru.http.respondEither
import arrow.core.raise.either
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

fun Route.historyStatsRoutes(analyticsServices: AnalyticsServices) {
    requireAuth {
        route("/api/v1") {
            registerHistoryRoutes(analyticsServices.history)
            registerStatsRoutes(
                analyticsServices.statsOverview,
                analyticsServices.wrapped,
                analyticsServices.personalHighlights,
            )
        }
    }
}

private fun Route.registerHistoryRoutes(historyQueryService: HistoryQueryService) {
    get("/history") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val qp = call.request.queryParameters
                historyQueryService
                    .queryHistory(
                        principal = principal,
                        params =
                            HistoryQueryParams(
                                serverId = qp["serverId"],
                                userIds = qp.getAll("userId").orEmpty(),
                                mediaTypes = qp.getAll("mediaType").orEmpty(),
                                libraryId = qp["libraryId"],
                                decisions = qp.getAll("decision").orEmpty(),
                                from = qp["from"],
                                to = qp["to"],
                                q = qp["q"],
                                transcodeCauses = qp.getAll("transcodeCause").orEmpty(),
                                players = qp.getAll("player").orEmpty(),
                                platforms = qp.getAll("platform").orEmpty(),
                                sortBy = qp["sortBy"],
                                sortDir = qp["sortDir"],
                                pageRaw = qp["page"],
                                pageSizeRaw = qp["pageSize"],
                                cursor = qp["cursor"],
                                includeTotalRaw = qp["includeTotal"],
                            ),
                    ).bind()
                    .toResponse()
            }
        call.respondEither(result)
    }

    get("/history/filter-options") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val serverId = call.request.queryParameters["serverId"]
                historyQueryService.getFilterOptions(principal = principal, serverId = serverId).bind().toResponse()
            }
        call.respondEither(result)
    }

    get("/history/{id}") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val id = call.parameters["id"].orEmpty()
                historyQueryService.getHistoryDetail(principal = principal, id = id).bind().toResponse()
            }
        call.respondEither(result)
    }
}

private fun Route.registerStatsRoutes(
    statsOverviewService: StatsOverviewService,
    wrappedStatsService: WrappedStatsService,
    personalHighlightsService: PersonalHighlightsService,
) {
    get("/stats/overview") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val qp = call.request.queryParameters
                statsOverviewService
                    .getOverviewStatsEncoded(
                        principal = principal,
                        rangeRaw = qp["range"],
                        metricRaw = qp["metric"],
                        serverId = qp["serverId"],
                        tzRaw = qp["tz"],
                        granularityRaw = qp["granularity"],
                    ).bind()
            }
        call.respondCachedStats(result) { it.toResponse() }
    }

    get("/stats/heatmap") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val qp = call.request.queryParameters
                statsOverviewService
                    .getHeatmapStatsEncoded(
                        principal = principal,
                        rangeRaw = qp["range"],
                        userId = qp["userId"],
                        metricRaw = qp["metric"],
                        serverId = qp["serverId"],
                        tzRaw = qp["tz"],
                    ).bind()
            }
        call.respondCachedStats(result) { it.toResponse() }
    }

    get("/stats/clients") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val qp = call.request.queryParameters
                statsOverviewService
                    .getClientStatsEncoded(
                        principal = principal,
                        rangeRaw = qp["range"],
                        userId = qp["userId"],
                        metricRaw = qp["metric"],
                        serverId = qp["serverId"],
                    ).bind()
            }
        call.respondCachedStats(result) { it.toResponse() }
    }

    get("/stats/transcode-causes") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val qp = call.request.queryParameters
                statsOverviewService
                    .getTranscodeCausesStatsEncoded(
                        principal = principal,
                        rangeRaw = qp["range"],
                        userId = qp["userId"],
                        metricRaw = qp["metric"],
                        scopeRaw = qp["scope"],
                        serverId = qp["serverId"],
                    ).bind()
            }
        call.respondCachedStats(result) { it.toResponse() }
    }

    get("/stats/highlights/current") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                personalHighlightsService
                    .getCurrentHighlights(
                        principal = principal,
                        tzRaw = call.request.queryParameters["tz"],
                    ).bind()
                    .toResponse()
            }
        call.respondEither(result)
    }

    get("/stats/wrapped/{year}") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val year = call.parameters["year"]
                val qp = call.request.queryParameters
                wrappedStatsService
                    .getWrappedStatsEncoded(
                        principal = principal,
                        yearRaw = year,
                        userId = qp["userId"],
                        metricRaw = qp["metric"],
                        serverId = qp["serverId"],
                        tzRaw = qp["tz"],
                    ).bind()
            }
        call.respondCachedStats(result) { it.toResponse() }
    }

    get("/users/{id}/stats") {
        val result =
            either {
                val principal = call.requireMiruPrincipal().bind()
                val userId = call.parameters["id"].orEmpty()
                val qp = call.request.queryParameters
                statsOverviewService
                    .getUserStatsEncoded(
                        principal = principal,
                        userId = userId,
                        rangeRaw = qp["range"],
                        metricRaw = qp["metric"],
                        serverId = qp["serverId"],
                        tzRaw = qp["tz"],
                        granularityRaw = qp["granularity"],
                    ).bind()
            }
        call.respondCachedStats(result) { it.toResponse() }
    }
}
