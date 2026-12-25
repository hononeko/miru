package app.hononeko.miru.http

import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.pluginOrNull
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.RootRouteSelector
import io.ktor.server.routing.RoutePathComponent
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingRoot

/**
 * Shared Ktor [RoutingRoot] tree traversal helpers used by route auth/leadership audits and
 * route-scoped request body limit compilation.
 */
internal object RoutingTreeTraversal {
    /**
     * Leaf handler discovered by walking Ktor's [RoutingRoot] tree together with the accumulated
     * route-scoped [state] gathered along the path from root to leaf.
     */
    data class Leaf<out S>(
        val method: HttpMethod?,
        val segments: List<RoutePathComponent>,
        val state: S,
    ) {
        val methodName: String
            get() = method?.value?.uppercase() ?: "ANY"

        fun formatPath(): String = "/" + segments.joinToString("/") { it.toString() }

        fun hasFirstConstantSegmentIn(prefixes: Set<String>): Boolean {
            val first = segments.firstOrNull() as? PathSegmentConstantRouteSelector ?: return false
            return prefixes.any { prefix -> first.value.equals(prefix, ignoreCase = true) }
        }
    }
}

/**
 * Walks every leaf handler in Ktor's [RoutingRoot] tree for this [Application] without threading
 * extra traversal state.
 */
internal fun Application.walkLeafRoutes(onLeaf: (RoutingTreeTraversal.Leaf<Unit>) -> Unit) {
    walkLeafRoutes(
        initialState = Unit,
        advanceState = { _, _ -> },
        onLeaf = onLeaf,
    )
}

/**
 * Walks every leaf handler in Ktor's [RoutingRoot] tree for this [Application], threading an
 * immutable [initialState] through [advanceState] at each [RoutingNode] and invoking [onLeaf]
 * for every node that registers a handler.
 */
internal fun <S> Application.walkLeafRoutes(
    initialState: S,
    advanceState: (state: S, node: RoutingNode) -> S,
    onLeaf: (RoutingTreeTraversal.Leaf<S>) -> Unit,
) {
    val routingRoot = pluginOrNull(RoutingRoot) ?: return
    routingRoot.walkLeafRoutes(initialState, advanceState, onLeaf)
}

/** Walks every leaf handler beneath this [RoutingRoot] node. */
internal fun <S> RoutingRoot.walkLeafRoutes(
    initialState: S,
    advanceState: (state: S, node: RoutingNode) -> S,
    onLeaf: (RoutingTreeTraversal.Leaf<S>) -> Unit,
) {
    fun walk(
        node: RoutingNode,
        pathSegments: List<RoutePathComponent>,
        method: HttpMethod?,
        state: S,
    ) {
        val selector = node.selector
        val nextSegments =
            if (selector is RoutePathComponent && selector !is RootRouteSelector) {
                pathSegments + selector
            } else {
                pathSegments
            }
        val nextMethod = (selector as? HttpMethodRouteSelector)?.method ?: method
        val nextState = advanceState(state, node)

        if (node.hasHandler()) {
            onLeaf(RoutingTreeTraversal.Leaf(method = nextMethod, segments = nextSegments, state = nextState))
        }

        for (child in node.children) {
            walk(child, nextSegments, nextMethod, nextState)
        }
    }

    walk(
        node = this,
        pathSegments = emptyList(),
        method = null,
        state = initialState,
    )
}
