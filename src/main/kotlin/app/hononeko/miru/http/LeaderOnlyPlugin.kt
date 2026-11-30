package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext

private class LeaderOnlyPluginConfig {
    var leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER
    var detail: String = MiruError.ServiceUnavailable().message
    var retryAfterSeconds: Long = 2L
}

private val LeaderOnlyPlugin =
    createRouteScopedPlugin(
        name = "MiruLeaderOnlyPlugin",
        createConfiguration = ::LeaderOnlyPluginConfig,
    ) {
        val leadershipState = pluginConfig.leadershipState
        val detail = pluginConfig.detail
        val retryAfterSeconds = pluginConfig.retryAfterSeconds

        onCall { call ->
            if (call.isHandled) {
                return@onCall
            }
            if (!leadershipState.isLeader) {
                call.respondError(
                    MiruError.ServiceUnavailable(
                        message = detail,
                        retryAfterSeconds = retryAfterSeconds,
                    ),
                )
                return@onCall
            }
        }
    }

private class TransparentLeaderOnlyRouteSelector : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent
}

/**
 * Rejects requests with RFC 7807 `503 Service Unavailable` + `Retry-After` while this instance is a standby follower.
 */
fun Route.leaderOnly(
    leadershipState: LeadershipState,
    detail: String,
    retryAfterSeconds: Long = 2L,
    build: Route.() -> Unit,
): Route {
    val guardedRoute = createChild(TransparentLeaderOnlyRouteSelector())
    guardedRoute.install(LeaderOnlyPlugin) {
        this.leadershipState = leadershipState
        this.detail = detail
        this.retryAfterSeconds = retryAfterSeconds
    }
    guardedRoute.build()
    return guardedRoute
}
