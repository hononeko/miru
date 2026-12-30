package app.hononeko.miru.http.auth

import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.http.LeadershipPolicyRouteSelector
import app.hononeko.miru.http.RouteLeadershipPolicy
import app.hononeko.miru.http.RouteLeadershipPolicyKey
import app.hononeko.miru.http.walkLeafRoutes
import io.ktor.server.application.Application

private val READ_ONLY_HTTP_METHODS = setOf("GET", "HEAD")
private val AUDITED_ROOT_SEGMENTS = setOf("api", "tautulli")

/**
 * A leaf HTTP or SSE handler mounted under `/api` or `/tautulli` discovered by walking Ktor's `RoutingRoot` tree.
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
 * A structural policy violation detected while walking Ktor's `RoutingRoot` tree.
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
 * A structural HA leadership policy violation detected while walking Ktor's `RoutingRoot` tree.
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

private data class AuthWalkState(
    val policies: List<RouteAuthPolicy> = emptyList(),
    val featureFlags: Set<MiruFeature> = emptySet(),
    val featureBeforeAuth: Boolean = false,
)

/**
 * Walks Ktor's routing tree and returns every leaf HTTP and SSE handler mounted under `/api` or `/tautulli`.
 */
fun inspectMountedApiRoutes(application: Application): List<MountedApiRoute> {
    val routes = mutableListOf<MountedApiRoute>()
    application.walkLeafRoutes { leaf ->
        if (leaf.hasFirstConstantSegmentIn(AUDITED_ROOT_SEGMENTS)) {
            routes += MountedApiRoute(method = leaf.methodName, path = leaf.formatPath())
        }
    }
    return routes
}

/**
 * Walks Ktor's routing tree and collects every leaf HTTP and SSE handler under `/api`,
 * reporting any handler missing an explicit [RouteAuthPolicy], carrying nested/conflicting policies,
 * or placing [requireFeatureFlag] outside an auth policy.
 */
fun inspectApiRouteAuthPolicies(application: Application): RouteAuthAuditReport {
    val audited = mutableListOf<AuditedApiRoute>()
    val violations = mutableListOf<RouteAuthPolicyViolation>()

    application.walkLeafRoutes(
        initialState = AuthWalkState(),
        advanceState = { state, node ->
            val selector = node.selector
            val nodePolicy =
                (selector as? AuthPolicyRouteSelector)?.policy ?: node.attributes.getOrNull(RouteAuthPolicyKey)
            val nodeFeatures =
                (selector as? FeatureFlagRouteSelector)?.features
                    ?: node.attributes.getOrNull(RouteFeatureFlagsKey).orEmpty()
            val nextPolicies = if (nodePolicy != null) state.policies + nodePolicy else state.policies
            val nextFeatures = if (nodeFeatures.isNotEmpty()) state.featureFlags + nodeFeatures else state.featureFlags
            val nextFeatureBeforeAuth = state.featureBeforeAuth || (nodeFeatures.isNotEmpty() && nextPolicies.isEmpty())
            AuthWalkState(
                policies = nextPolicies,
                featureFlags = nextFeatures,
                featureBeforeAuth = nextFeatureBeforeAuth,
            )
        },
    ) { leaf ->
        if (!leaf.hasFirstConstantSegmentIn(AUDITED_ROOT_SEGMENTS)) return@walkLeafRoutes
        val formattedMethod = leaf.methodName
        val formattedPath = leaf.formatPath()
        val state = leaf.state
        when {
            state.policies.isEmpty() ->
                violations +=
                    RouteAuthPolicyViolation(
                        method = formattedMethod,
                        path = formattedPath,
                        reason =
                            "missing explicit RouteAuthPolicy (wrap in publicApi, requireAuth, requireAdmin, " +
                                "requireApiKey, or inboundWebhookApi)",
                    )

            state.policies.size > 1 -> {
                val chain = state.policies.joinToString(" -> ") { it.describe() }
                violations +=
                    RouteAuthPolicyViolation(
                        method = formattedMethod,
                        path = formattedPath,
                        reason = "conflicting/nested RouteAuthPolicy declarations ($chain)",
                    )
            }

            state.featureBeforeAuth ->
                violations +=
                    RouteAuthPolicyViolation(
                        method = formattedMethod,
                        path = formattedPath,
                        reason =
                            "requireFeatureFlag must be nested inside publicApi, requireAuth, requireAdmin, " +
                                "or requireApiKey so auth/RBAC runs before feature-flag checks",
                    )

            else -> {
                val basePolicy = state.policies.single()
                val mergedPolicy =
                    if (state.featureFlags.isEmpty()) {
                        basePolicy
                    } else {
                        basePolicy.copy(features = basePolicy.features + state.featureFlags)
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
 * Walks Ktor's routing tree and verifies every non-`GET`/`HEAD` leaf handler under `/api`
 * carries an explicit [RouteLeadershipPolicy] (`leaderOnly` or `followerSafe`), and rejects
 * conflicting nested leadership policies on any `/api` handler.
 */
fun inspectApiRouteLeadershipPolicies(application: Application): RouteLeadershipAuditReport {
    val audited = mutableListOf<AuditedMutatingApiRoute>()
    val violations = mutableListOf<RouteLeadershipPolicyViolation>()

    application.walkLeafRoutes(
        initialState = emptyList<RouteLeadershipPolicy>(),
        advanceState = { policies, node ->
            val nodePolicy =
                (node.selector as? LeadershipPolicyRouteSelector)?.policy
                    ?: node.attributes.getOrNull(RouteLeadershipPolicyKey)
            if (nodePolicy != null) policies + nodePolicy else policies
        },
    ) { leaf ->
        if (!leaf.hasFirstConstantSegmentIn(AUDITED_ROOT_SEGMENTS)) return@walkLeafRoutes
        val formattedMethod = leaf.methodName
        val formattedPath = leaf.formatPath()
        val policies = leaf.state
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
