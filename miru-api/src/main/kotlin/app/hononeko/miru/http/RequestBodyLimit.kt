package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.PathSegmentParameterRouteSelector
import io.ktor.server.routing.PathSegmentWildcardRouteSelector
import io.ktor.server.routing.RootRouteSelector
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutePathComponent
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.RoutingRoot
import io.ktor.util.AttributeKey
import app.hononeko.miru.domain.error.formatBinarySize

/**
 * Route-scoped request body size policy attached via [routeBodyLimit].
 *
 * Setting [maxBytes] to [Long.MAX_VALUE] delegates size enforcement to the route handler itself
 * (e.g. avatar uploads enforcing a dedicated 512 KiB `413` with `errors.avatar`).
 */
data class RouteBodyLimitPolicy(
    val maxBytes: Long,
    val onPayloadTooLarge: ((ApplicationCall) -> MiruError.PayloadTooLarge)? = null,
) {
    init {
        require(maxBytes > 0L) { "maxBytes must be > 0" }
    }
}

val RouteBodyLimitPolicyKey = AttributeKey<RouteBodyLimitPolicy>("MiruRouteBodyLimitPolicy")
private val ResolvedRouteBodyLimitKey = AttributeKey<RouteBodyLimitPolicy>("MiruResolvedRouteBodyLimitPolicy")
private val CompiledBodyLimitRoutesKey = AttributeKey<List<CompiledBodyLimitRoute>>("MiruCompiledBodyLimitRoutes")

private data class CompiledBodyLimitRoute(
    val method: HttpMethod?,
    val segments: List<RoutePathComponent>,
    val policy: RouteBodyLimitPolicy,
) {
    fun matches(
        requestMethod: HttpMethod,
        pathSegments: List<String>,
    ): Boolean {
        if (method != null && method != requestMethod) return false
        if (segments.size != pathSegments.size) return false
        for (i in segments.indices) {
            if (!matchesSegment(segments[i], pathSegments[i])) {
                return false
            }
        }
        return true
    }

    private fun matchesSegment(
        selector: RoutePathComponent,
        segment: String,
    ): Boolean =
        when (selector) {
            is PathSegmentConstantRouteSelector -> selector.value == segment
            is PathSegmentParameterRouteSelector -> {
                val prefix = selector.prefix.orEmpty()
                val suffix = selector.suffix.orEmpty()
                segment.length > prefix.length + suffix.length &&
                    segment.startsWith(prefix) &&
                    segment.endsWith(suffix)
            }
            is PathSegmentWildcardRouteSelector -> segment.isNotEmpty()
            else -> false
        }
}

internal class RouteBodyLimitSelector(
    val policy: RouteBodyLimitPolicy,
) : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String = "bodyLimit(${policy.maxBytes})"
}

/**
 * Attaches an explicit [RouteBodyLimitPolicy] override to all leaf routes declared inside [build],
 * overriding the application's default JSON body limit without hardcoding URL paths.
 */
fun Route.routeBodyLimit(
    maxBytes: Long,
    onPayloadTooLarge: ((ApplicationCall) -> MiruError.PayloadTooLarge)? = null,
    build: Route.() -> Unit,
): Route {
    val policy = RouteBodyLimitPolicy(maxBytes = maxBytes, onPayloadTooLarge = onPayloadTooLarge)
    val child = createChild(RouteBodyLimitSelector(policy))
    child.attributes.put(RouteBodyLimitPolicyKey, policy)
    child.build()
    return child
}

/**
 * Enforces bounded request bodies across all routes: [jsonMaxBodyBytes] by default, honoring any
 * route-scoped [routeBodyLimit] override declared on the matched Ktor route subtree.
 */
fun Application.installRequestBodyLimit(jsonMaxBodyBytes: Long) {
    install(RequestBodyLimit) {
        bodyLimit { call ->
            resolveRequestBodyLimitBytes(
                call = call,
                jsonMaxBodyBytes = jsonMaxBodyBytes,
            )
        }
    }
}

/** Resolves the effective `RequestBodyLimit` byte cap for [call] from mounted [routeBodyLimit] declarations. */
fun resolveRequestBodyLimitBytes(
    call: ApplicationCall,
    jsonMaxBodyBytes: Long,
): Long {
    val policy = resolveRouteBodyLimitPolicy(call)
    return policy?.maxBytes ?: jsonMaxBodyBytes
}

/** Builds the RFC 7807 `413 Payload Too Large` domain error for [call] when [RequestBodyLimit] trips. */
fun payloadTooLargeErrorForCall(
    call: ApplicationCall,
    jsonMaxBodyBytes: Long,
): MiruError.PayloadTooLarge {
    val policy = call.attributes.getOrNull(ResolvedRouteBodyLimitKey) ?: resolveRouteBodyLimitPolicy(call)
    policy?.onPayloadTooLarge?.invoke(call)?.let { return it }
    val effectiveLimit = policy?.maxBytes ?: jsonMaxBodyBytes
    return MiruError.PayloadTooLarge(
        maxBytes = effectiveLimit,
        message = "Request body exceeds maximum allowed size of ${formatBinarySize(effectiveLimit)}",
    )
}

/**
 * Walks [cause] because Ktor's `ContentNegotiation` wraps streaming `PayloadTooLargeException`s
 * inside `BadRequestException` when reading chunked JSON bodies without `Content-Length`.
 */
fun findPayloadTooLargeCause(cause: Throwable): PayloadTooLargeException? =
    generateSequence(cause) { it.cause }
        .filterIsInstance<PayloadTooLargeException>()
        .firstOrNull()

private fun resolveRouteBodyLimitPolicy(call: ApplicationCall): RouteBodyLimitPolicy? {
    val routes = call.application.compiledBodyLimitRoutes()
    if (routes.isEmpty()) return null
    val method = call.request.httpMethod
    val pathSegments = splitPathSegments(call.request.path())
    val matched = routes.firstOrNull { it.matches(method, pathSegments) }?.policy
    if (matched != null) {
        call.attributes.put(ResolvedRouteBodyLimitKey, matched)
    }
    return matched
}

private fun Application.compiledBodyLimitRoutes(): List<CompiledBodyLimitRoute> =
    attributes.computeIfAbsent(CompiledBodyLimitRoutesKey) {
        val routingRoot = pluginOrNull(RoutingRoot) ?: return@computeIfAbsent emptyList()
        collectBodyLimitRoutes(routingRoot)
    }

private fun collectBodyLimitRoutes(routingRoot: RoutingRoot): List<CompiledBodyLimitRoute> {
    val collected = mutableListOf<CompiledBodyLimitRoute>()

    fun walk(
        node: RoutingNode,
        pathSegments: List<RoutePathComponent>,
        method: HttpMethod?,
        activePolicy: RouteBodyLimitPolicy?,
    ) {
        val selector = node.selector
        val nextSegments =
            if (selector is RoutePathComponent && selector !is RootRouteSelector) {
                pathSegments + selector
            } else {
                pathSegments
            }
        val nextMethod = (selector as? HttpMethodRouteSelector)?.method ?: method
        val nodePolicy =
            (selector as? RouteBodyLimitSelector)?.policy ?: node.attributes.getOrNull(RouteBodyLimitPolicyKey)
        val nextPolicy = nodePolicy ?: activePolicy

        if (node.hasHandler() && nextPolicy != null) {
            collected +=
                CompiledBodyLimitRoute(
                    method = nextMethod,
                    segments = nextSegments,
                    policy = nextPolicy,
                )
        }

        for (child in node.children) {
            walk(child, nextSegments, nextMethod, nextPolicy)
        }
    }

    walk(
        node = routingRoot,
        pathSegments = emptyList(),
        method = null,
        activePolicy = null,
    )
    return collected.toList()
}

private fun splitPathSegments(path: String): List<String> {
    if (path.isEmpty() || path == "/") return emptyList()
    val withoutLeading = if (path.startsWith('/')) path.substring(1) else path
    val normalized =
        if (withoutLeading.endsWith('/') && withoutLeading.length > 1 && !withoutLeading.endsWith("//")) {
            withoutLeading.dropLast(1)
        } else {
            withoutLeading
        }
    return normalized.split('/')
}
