package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.formatBinarySize
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.isHandled
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey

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
 * overriding the default JSON body limit without hardcoding URL paths.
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
 * Installs [RequestBodyLimit] on [Routing] so limits resolve directly from the matched Ktor
 * [RoutingPipelineCall.route] lineage instead of running before routing with a duplicate matcher.
 */
fun Application.installRequestBodyLimit(jsonMaxBodyBytes: Long) {
    routing {
        installRequestBodyLimitPlugin(jsonMaxBodyBytes = jsonMaxBodyBytes)
    }
}

/**
 * Installs [RequestBodyLimit] on this [Routing] root: [jsonMaxBodyBytes] by default, honoring the
 * innermost [routeBodyLimit] override declared on the matched route's lineage.
 */
fun Routing.installRequestBodyLimit(jsonMaxBodyBytes: Long) {
    installRequestBodyLimitPlugin(jsonMaxBodyBytes = jsonMaxBodyBytes)
}

private fun Routing.installRequestBodyLimitPlugin(jsonMaxBodyBytes: Long) {
    install(RequestBodyLimit) {
        bodyLimit { call ->
            if (call.isHandled) {
                Long.MAX_VALUE
            } else {
                resolveRequestBodyLimitBytes(
                    call = call,
                    jsonMaxBodyBytes = jsonMaxBodyBytes,
                )
            }
        }
    }
}

/** Resolves the effective `RequestBodyLimit` byte cap for [call] from its matched route lineage. */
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
    call.attributes.getOrNull(ResolvedRouteBodyLimitKey)?.let { return it }
    val route = (call as? RoutingPipelineCall)?.route ?: return null
    val matched =
        route.lineage().firstNotNullOfOrNull { node ->
            ((node as? RoutingNode)?.selector as? RouteBodyLimitSelector)?.policy
                ?: node.attributes.getOrNull(RouteBodyLimitPolicyKey)
        }
    if (matched != null) {
        call.attributes.put(ResolvedRouteBodyLimitKey, matched)
    }
    return matched
}
