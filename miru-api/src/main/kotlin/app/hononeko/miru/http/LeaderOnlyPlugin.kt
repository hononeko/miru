package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.util.AttributeKey

/**
 * Explicit high-availability leadership policy attached to every non-`GET`/`HEAD` API route subtree
 * and verified fail-closed at startup by [app.hononeko.miru.http.auth.verifyApiRouteLeadershipPolicies].
 */
enum class RouteLeadershipPolicy {
    LEADER_ONLY,
    FOLLOWER_SAFE,
}

val RouteLeadershipPolicyKey = AttributeKey<RouteLeadershipPolicy>("MiruRouteLeadershipPolicy")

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

internal class LeadershipPolicyRouteSelector(
    val policy: RouteLeadershipPolicy,
) : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String = "leadershipPolicy(${policy.name})"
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
    val guardedRoute = createChild(LeadershipPolicyRouteSelector(RouteLeadershipPolicy.LEADER_ONLY))
    guardedRoute.attributes.put(RouteLeadershipPolicyKey, RouteLeadershipPolicy.LEADER_ONLY)
    guardedRoute.install(LeaderOnlyPlugin) {
        this.leadershipState = leadershipState
        this.detail = detail
        this.retryAfterSeconds = retryAfterSeconds
    }
    guardedRoute.build()
    return guardedRoute
}

/**
 * Declaratively marks a non-`GET`/`HEAD` route subtree as safe to serve on standby HA followers
 * (for example session login/logout endpoints) so the fail-closed leadership policy audit accepts it.
 */
fun Route.followerSafe(build: Route.() -> Unit): Route {
    val markedRoute = createChild(LeadershipPolicyRouteSelector(RouteLeadershipPolicy.FOLLOWER_SAFE))
    markedRoute.attributes.put(RouteLeadershipPolicyKey, RouteLeadershipPolicy.FOLLOWER_SAFE)
    markedRoute.build()
    return markedRoute
}
