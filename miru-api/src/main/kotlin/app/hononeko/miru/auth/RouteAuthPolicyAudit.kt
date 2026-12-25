package app.hononeko.miru.auth

import app.hononeko.miru.http.LeadershipPolicyRouteSelector
import app.hononeko.miru.http.RouteLeadershipPolicy
import app.hononeko.miru.http.RouteLeadershipPolicyKey
import io.ktor.server.application.Application
import io.ktor.server.application.pluginOrNull
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.RootRouteSelector
import io.ktor.server.routing.RoutePathComponent
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot

private val READ_ONLY_HTTP_METHODS = setOf("GET", "HEAD")

/**
 * An audited leaf HTTP or SSE handler mounted under `/api` together with its resolved [RouteAuthPolicy].
 */
data class AuditedApiRoute(
    val method: String,
    val path: String,
    val policy: RouteAuthPolicy,
)

/**
 * A structural policy violation detected while walking Ktor's [RoutingRoot] tree.
 */
data class RouteAuthPolicyViolation(
    val method: String,
    val path: String,
    val reason: String,
)

/**
 * Result of inspecting every `/api` leaf handler in an [Application]'s routing tree.
 */
data class RouteAuthAuditReport(
    val auditedRoutes: List<AuditedApiRoute>,
    val violations: List<RouteAuthPolicyViolation>,
)

/**
 * An audited non-`GET`/`HEAD` leaf HTTP handler under `/api` together with its resolved [RouteLeadershipPolicy].
 */
data class AuditedMutatingApiRoute(
    val method: String,
    val path: String,
    val policy: RouteLeadershipPolicy,
)

/**
 * A structural HA leadership policy violation detected while walking Ktor's [RoutingRoot] tree.
 */
data class RouteLeadershipPolicyViolation(
    val method: String,
    val path: String,
    val reason: String,
)

/**
 * Result of inspecting every mutating/non-`GET`/`HEAD` `/api` leaf handler in an [Application]'s routing tree.
 */
data class RouteLeadershipAuditReport(
    val auditedRoutes: List<AuditedMutatingApiRoute>,
    val violations: List<RouteLeadershipPolicyViolation>,
)

/**
 * Walks Ktor's [RoutingRoot] tree and collects every leaf HTTP and SSE handler under `/api`,
 * reporting any handler missing an explicit [RouteAuthPolicy] or carrying nested/conflicting policies.
 */
fun inspectApiRouteAuthPolicies(application: Application): RouteAuthAuditReport {
    val routingRoot = application.pluginOrNull(RoutingRoot) ?: return RouteAuthAuditReport(emptyList(), emptyList())
    val audited = mutableListOf<AuditedApiRoute>()
    val violations = mutableListOf<RouteAuthPolicyViolation>()

    fun walk(
        node: RoutingNode,
        pathSegments: List<RoutePathComponent>,
        method: String?,
        policies: List<RouteAuthPolicy>,
    ) {
        val selector = node.selector
        val nextSegments =
            if (selector is RoutePathComponent && selector !is RootRouteSelector) {
                pathSegments + selector
            } else {
                pathSegments
            }
        val nextMethod = (selector as? HttpMethodRouteSelector)?.method?.value ?: method
        val nodePolicy = (selector as? AuthPolicyRouteSelector)?.policy ?: node.attributes.getOrNull(RouteAuthPolicyKey)
        val nextPolicies = if (nodePolicy != null) policies + nodePolicy else policies

        if (node.hasHandler() && isAuditedPath(nextSegments)) {
            val formattedPath = formatPath(nextSegments)
            val formattedMethod = nextMethod ?: "ANY"
            when (nextPolicies.size) {
                0 -> {
                    violations +=
                        RouteAuthPolicyViolation(
                            method = formattedMethod,
                            path = formattedPath,
                            reason = "missing explicit RouteAuthPolicy (wrap in publicApi, requireAuth, requireAdmin, or requireApiKey)",
                        )
                }

                1 -> {
                    audited +=
                        AuditedApiRoute(
                            method = formattedMethod,
                            path = formattedPath,
                            policy = nextPolicies.single(),
                        )
                }

                else -> {
                    val chain = nextPolicies.joinToString(" -> ") { it.describe() }
                    violations +=
                        RouteAuthPolicyViolation(
                            method = formattedMethod,
                            path = formattedPath,
                            reason = "conflicting/nested RouteAuthPolicy declarations ($chain)",
                        )
                }
            }
        }

        for (child in node.children) {
            walk(child, nextSegments, nextMethod, nextPolicies)
        }
    }

    walk(
        node = routingRoot,
        pathSegments = emptyList(),
        method = null,
        policies = emptyList(),
    )

    return RouteAuthAuditReport(auditedRoutes = audited, violations = violations)
}

/**
 * Fail-closed structural audit asserting that every leaf HTTP and SSE handler under `/api`
 * declares exactly one explicit [RouteAuthPolicy]. Throws [IllegalStateException] on any violation.
 */
fun verifyApiRouteAuthPolicies(application: Application): List<AuditedApiRoute> {
    val report = inspectApiRouteAuthPolicies(application)
    if (report.violations.isNotEmpty()) {
        val details =
            report.violations.joinToString(separator = "\n") { violation ->
                "  - ${violation.method} ${violation.path}: ${violation.reason}"
            }
        throw IllegalStateException("API route auth policy audit failed:\n$details")
    }
    return report.auditedRoutes
}

/**
 * Walks Ktor's [RoutingRoot] tree and verifies every non-`GET`/`HEAD` leaf handler under `/api`
 * carries an explicit [RouteLeadershipPolicy] (`leaderOnly` or `followerSafe`), and rejects
 * conflicting nested leadership policies on any `/api` handler.
 */
fun inspectApiRouteLeadershipPolicies(application: Application): RouteLeadershipAuditReport {
    val routingRoot = application.pluginOrNull(RoutingRoot) ?: return RouteLeadershipAuditReport(emptyList(), emptyList())
    val audited = mutableListOf<AuditedMutatingApiRoute>()
    val violations = mutableListOf<RouteLeadershipPolicyViolation>()

    fun walk(
        node: RoutingNode,
        pathSegments: List<RoutePathComponent>,
        method: String?,
        policies: List<RouteLeadershipPolicy>,
    ) {
        val selector = node.selector
        val nextSegments =
            if (selector is RoutePathComponent && selector !is RootRouteSelector) {
                pathSegments + selector
            } else {
                pathSegments
            }
        val nextMethod = (selector as? HttpMethodRouteSelector)?.method?.value ?: method
        val nodePolicy =
            (selector as? LeadershipPolicyRouteSelector)?.policy
                ?: node.attributes.getOrNull(RouteLeadershipPolicyKey)
        val nextPolicies = if (nodePolicy != null) policies + nodePolicy else policies

        if (node.hasHandler() && isAuditedPath(nextSegments)) {
            val formattedPath = formatPath(nextSegments)
            val formattedMethod = nextMethod?.uppercase() ?: "ANY"
            val requiresLeadershipPolicy = formattedMethod !in READ_ONLY_HTTP_METHODS
            if (nextPolicies.size > 1) {
                val chain = nextPolicies.joinToString(" -> ") { it.name }
                violations +=
                    RouteLeadershipPolicyViolation(
                        method = formattedMethod,
                        path = formattedPath,
                        reason = "conflicting/nested RouteLeadershipPolicy declarations ($chain)",
                    )
            } else if (requiresLeadershipPolicy) {
                if (nextPolicies.isEmpty()) {
                    violations +=
                        RouteLeadershipPolicyViolation(
                            method = formattedMethod,
                            path = formattedPath,
                            reason = "missing explicit RouteLeadershipPolicy on mutating/probe route (wrap in leaderOnly or followerSafe)",
                        )
                } else {
                    audited +=
                        AuditedMutatingApiRoute(
                            method = formattedMethod,
                            path = formattedPath,
                            policy = nextPolicies.single(),
                        )
                }
            }
        }

        for (child in node.children) {
            walk(child, nextSegments, nextMethod, nextPolicies)
        }
    }

    walk(
        node = routingRoot,
        pathSegments = emptyList(),
        method = null,
        policies = emptyList(),
    )

    return RouteLeadershipAuditReport(auditedRoutes = audited, violations = violations)
}

/**
 * Fail-closed structural audit asserting that every non-`GET`/`HEAD` leaf handler under `/api`
 * declares exactly one explicit [RouteLeadershipPolicy] (`leaderOnly` or `followerSafe`).
 * Throws [IllegalStateException] on any violation.
 */
fun verifyApiRouteLeadershipPolicies(application: Application): List<AuditedMutatingApiRoute> {
    val report = inspectApiRouteLeadershipPolicies(application)
    if (report.violations.isNotEmpty()) {
        val details =
            report.violations.joinToString(separator = "\n") { violation ->
                "  - ${violation.method} ${violation.path}: ${violation.reason}"
            }
        throw IllegalStateException("API route leadership policy audit failed:\n$details")
    }
    return report.auditedRoutes
}

private fun isAuditedPath(segments: List<RoutePathComponent>): Boolean {
    val first = segments.firstOrNull() ?: return false
    return first is PathSegmentConstantRouteSelector &&
        (first.value.equals("api", ignoreCase = true) || first.value.equals("tautulli", ignoreCase = true))
}

private fun formatPath(segments: List<RoutePathComponent>): String =
    "/" + segments.joinToString("/") { it.toString() }
