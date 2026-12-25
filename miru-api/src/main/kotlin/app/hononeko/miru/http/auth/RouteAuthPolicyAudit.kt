package app.hononeko.miru.http.auth

import app.hononeko.miru.config.MiruFeature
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
 * A leaf HTTP or SSE handler mounted under `/api` or `/tautulli` discovered by walking Ktor's [RoutingRoot] tree.
 */
data class MountedApiRoute(
    val method: String,
    val path: String,
)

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
 * Walks Ktor's [RoutingRoot] tree and returns every leaf HTTP and SSE handler mounted under `/api` or `/tautulli`.
 */
fun inspectMountedApiRoutes(application: Application): List<MountedApiRoute> {
    val routes = mutableListOf<MountedApiRoute>()
    walkAuditedApiRoutes(
        application = application,
        extractPolicy = { null as Unit? },
    ) { method, path, _ ->
        routes += MountedApiRoute(method = method, path = path)
    }
    return routes
}

/**
 * Walks Ktor's [RoutingRoot] tree and collects every leaf HTTP and SSE handler under `/api`,
 * reporting any handler missing an explicit [RouteAuthPolicy], carrying nested/conflicting policies,
 * or placing [requireFeatureFlag] outside an auth policy.
 */
fun inspectApiRouteAuthPolicies(application: Application): RouteAuthAuditReport {
    val audited = mutableListOf<AuditedApiRoute>()
    val violations = mutableListOf<RouteAuthPolicyViolation>()

    val routingRoot = application.pluginOrNull(RoutingRoot) ?: return RouteAuthAuditReport(audited, violations)

    fun walk(
        node: RoutingNode,
        pathSegments: List<RoutePathComponent>,
        method: String?,
        policies: List<RouteAuthPolicy>,
        featureFlags: Set<MiruFeature>,
        featureBeforeAuth: Boolean,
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
            (selector as? AuthPolicyRouteSelector)?.policy ?: node.attributes.getOrNull(RouteAuthPolicyKey)
        val nodeFeatures =
            (selector as? FeatureFlagRouteSelector)?.features ?: node.attributes.getOrNull(RouteFeatureFlagsKey).orEmpty()
        val nextPolicies = if (nodePolicy != null) policies + nodePolicy else policies
        val nextFeatures = if (nodeFeatures.isNotEmpty()) featureFlags + nodeFeatures else featureFlags
        val nextFeatureBeforeAuth = featureBeforeAuth || (nodeFeatures.isNotEmpty() && nextPolicies.isEmpty())

        if (node.hasHandler() && isAuditedPath(nextSegments)) {
            val formattedMethod = nextMethod?.uppercase() ?: "ANY"
            val formattedPath = formatPath(nextSegments)
            when {
                nextPolicies.isEmpty() ->
                    violations +=
                        RouteAuthPolicyViolation(
                            method = formattedMethod,
                            path = formattedPath,
                            reason = "missing explicit RouteAuthPolicy (wrap in publicApi, requireAuth, requireAdmin, or requireApiKey)",
                        )

                nextPolicies.size > 1 -> {
                    val chain = nextPolicies.joinToString(" -> ") { it.describe() }
                    violations +=
                        RouteAuthPolicyViolation(
                            method = formattedMethod,
                            path = formattedPath,
                            reason = "conflicting/nested RouteAuthPolicy declarations ($chain)",
                        )
                }

                nextFeatureBeforeAuth ->
                    violations +=
                        RouteAuthPolicyViolation(
                            method = formattedMethod,
                            path = formattedPath,
                            reason =
                                "requireFeatureFlag must be nested inside publicApi, requireAuth, requireAdmin, " +
                                    "or requireApiKey so auth/RBAC runs before feature-flag checks",
                        )

                else -> {
                    val basePolicy = nextPolicies.single()
                    val mergedPolicy =
                        if (nextFeatures.isEmpty()) {
                            basePolicy
                        } else {
                            basePolicy.copy(features = basePolicy.features + nextFeatures)
                        }
                    audited +=
                        AuditedApiRoute(
                            method = formattedMethod,
                            path = formattedPath,
                            policy = mergedPolicy,
                        )
                }
            }
        }

        for (child in node.children) {
            walk(child, nextSegments, nextMethod, nextPolicies, nextFeatures, nextFeatureBeforeAuth)
        }
    }

    walk(
        node = routingRoot,
        pathSegments = emptyList(),
        method = null,
        policies = emptyList(),
        featureFlags = emptySet(),
        featureBeforeAuth = false,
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
    val audited = mutableListOf<AuditedMutatingApiRoute>()
    val violations = mutableListOf<RouteLeadershipPolicyViolation>()

    walkAuditedApiRoutes(
        application = application,
        extractPolicy = { node ->
            (node.selector as? LeadershipPolicyRouteSelector)?.policy
                ?: node.attributes.getOrNull(RouteLeadershipPolicyKey)
        },
    ) { formattedMethod, formattedPath, policies ->
        val requiresLeadershipPolicy = formattedMethod !in READ_ONLY_HTTP_METHODS
        if (policies.size > 1) {
            val chain = policies.joinToString(" -> ") { it.name }
            violations +=
                RouteLeadershipPolicyViolation(
                    method = formattedMethod,
                    path = formattedPath,
                    reason = "conflicting/nested RouteLeadershipPolicy declarations ($chain)",
                )
        } else if (requiresLeadershipPolicy) {
            if (policies.isEmpty()) {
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
                        policy = policies.single(),
                    )
            }
        }
    }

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

private fun <P : Any> walkAuditedApiRoutes(
    application: Application,
    extractPolicy: (RoutingNode) -> P?,
    onLeafHandler: (method: String, path: String, policies: List<P>) -> Unit,
) {
    val routingRoot = application.pluginOrNull(RoutingRoot) ?: return

    fun walk(
        node: RoutingNode,
        pathSegments: List<RoutePathComponent>,
        method: String?,
        policies: List<P>,
    ) {
        val selector = node.selector
        val nextSegments =
            if (selector is RoutePathComponent && selector !is RootRouteSelector) {
                pathSegments + selector
            } else {
                pathSegments
            }
        val nextMethod = (selector as? HttpMethodRouteSelector)?.method?.value ?: method
        val nodePolicy = extractPolicy(node)
        val nextPolicies = if (nodePolicy != null) policies + nodePolicy else policies

        if (node.hasHandler() && isAuditedPath(nextSegments)) {
            onLeafHandler(
                nextMethod?.uppercase() ?: "ANY",
                formatPath(nextSegments),
                nextPolicies,
            )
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
}

private fun isAuditedPath(segments: List<RoutePathComponent>): Boolean {
    val first = segments.firstOrNull() ?: return false
    return first is PathSegmentConstantRouteSelector &&
        (first.value.equals("api", ignoreCase = true) || first.value.equals("tautulli", ignoreCase = true))
}

private fun formatPath(segments: List<RoutePathComponent>): String =
    "/" + segments.joinToString("/") { it.toString() }
