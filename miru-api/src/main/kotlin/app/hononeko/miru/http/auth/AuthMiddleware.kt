package app.hononeko.miru.http.auth

import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.respondError
import arrow.core.Either
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.application
import io.ktor.util.AttributeKey
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.CachedCredentialKind
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TokenCrypto

const val SESSION_COOKIE_NAME = "miru_session"

val MiruPrincipalKey = AttributeKey<MiruPrincipal>("MiruPrincipal")
val MiruAuthContextKey = AttributeKey<MiruAuthContext>("MiruAuthContext")
val RouteAuthPolicyKey = AttributeKey<RouteAuthPolicy>("MiruRouteAuthPolicy")
val RouteFeatureFlagsKey = AttributeKey<Set<MiruFeature>>("MiruRouteFeatureFlags")

/**
 * Explicit route access tier enforced at the Ktor routing boundary.
 */
enum class AuthAccess {
    PUBLIC,
    AUTHENTICATED,
    ADMIN,
    API_KEY_ADMIN,
    INBOUND_WEBHOOK,
}

/**
 * Auth-mode capabilities checked centrally before route handlers execute.
 */
enum class AuthCapability {
    AUTH_ENABLED,
    LOCAL_LOGIN,
    OIDC,
}

/**
 * Inspectable authentication, auth-mode capability, and optional feature policy attached to every
 * guarded API route subtree.
 */
data class RouteAuthPolicy(
    val access: AuthAccess,
    val capabilities: Set<AuthCapability> = emptySet(),
    val features: Set<MiruFeature> = emptySet(),
) {
    fun describe(): String {
        val qualifiers =
            buildList {
                capabilities.forEach { add(it.name) }
                features.forEach { add("feature:${it.name}") }
            }
        return if (qualifiers.isEmpty()) {
            access.name
        } else {
            "${access.name}[${qualifiers.joinToString(",")}]"
        }
    }
}

/**
 * Application-scoped authentication and feature-gate context registered once via [installMiruAuth].
 */
data class MiruAuthContext(
    val authService: AuthService,
    val authConfig: AuthConfig,
    val enabledFeatures: Set<MiruFeature> = emptySet(),
) {
    val authMode: AuthMode
        get() = authConfig.mode

    fun isEnabled(capability: AuthCapability): Boolean =
        when (capability) {
            AuthCapability.AUTH_ENABLED -> authConfig.mode != AuthMode.NONE
            AuthCapability.LOCAL_LOGIN -> authConfig.localLoginEnabled
            AuthCapability.OIDC -> authConfig.oidcEnabled
        }

    fun isFeatureEnabled(feature: MiruFeature): Boolean = feature in enabledFeatures
}

fun Application.installMiruAuth(
    authService: AuthService,
    authConfig: AuthConfig,
    enabledFeatures: Set<MiruFeature> = emptySet(),
) {
    attributes.put(
        MiruAuthContextKey,
        MiruAuthContext(
            authService = authService,
            authConfig = authConfig,
            enabledFeatures = enabledFeatures,
        ),
    )
}

/**
 * Lightweight test helper for isolated route tests that mount individual route modules without booting [miruModule].
 */
fun Application.installMiruAuthForTests(
    authService: AuthService,
    authMode: AuthMode = AuthMode.LOCAL,
    allowLocalLogin: Boolean = authMode == AuthMode.LOCAL,
    oidcEnabled: Boolean = authMode == AuthMode.OIDC,
    authConfig: AuthConfig =
        AuthConfig(
            mode = authMode,
            allowLocalLogin = allowLocalLogin,
            oidc = OidcConfig(enabled = oidcEnabled),
        ),
    enabledFeatures: Set<MiruFeature> = emptySet(),
) {
    installMiruAuth(
        authService = authService,
        authConfig = authConfig,
        enabledFeatures = enabledFeatures,
    )
}

fun Application.miruAuthContextOrNull(): MiruAuthContext? =
    attributes.getOrNull(MiruAuthContextKey)

fun Application.requireMiruAuthContext(): MiruAuthContext =
    checkNotNull(miruAuthContextOrNull()) {
        "Miru auth context is not installed on Application; call installMiruAuth(authService, authConfig) before registering routes"
    }

fun ApplicationCall.miruPrincipalOrNull(): MiruPrincipal? =
    attributes.getOrNull(MiruPrincipalKey)

fun ApplicationCall.requireMiruPrincipal(): Either<MiruError.Unauthorized, MiruPrincipal> =
    miruPrincipalOrNull()?.let { Either.Right(it) }
        ?: Either.Left(MiruError.Unauthorized("Authentication required"))

private class MiruAuthPluginConfig {
    var policy: RouteAuthPolicy = RouteAuthPolicy(AuthAccess.AUTHENTICATED)
    var authContext: MiruAuthContext? = null
    var apiKeyOnly: Boolean = false
    var apiKeyQueryParam: String? = null
    var missingApiKeyMessage: String = "X-Api-Key header is required"
    var invalidApiKeyMessage: String? = null
    var requireAdminRole: Boolean = false
    var forbiddenMessage: String = "Administrator role is required"
    var onError: suspend (ApplicationCall, MiruError) -> Unit = { call, error -> call.respondError(error) }
}

private val MiruAuthPlugin =
    createRouteScopedPlugin(
        name = "MiruAuthPlugin",
        createConfiguration = ::MiruAuthPluginConfig,
    ) {
        val policy = pluginConfig.policy
        val authContext = requireNotNull(pluginConfig.authContext) { "authContext must be configured" }
        val apiKeyOnly = pluginConfig.apiKeyOnly
        val apiKeyQueryParam = pluginConfig.apiKeyQueryParam
        val missingApiKeyMessage = pluginConfig.missingApiKeyMessage
        val invalidApiKeyMessage = pluginConfig.invalidApiKeyMessage
        val requireAdminRole = pluginConfig.requireAdminRole
        val forbiddenMessage = pluginConfig.forbiddenMessage
        val onError = pluginConfig.onError

        onCall { call ->
            if (call.isHandled) {
                return@onCall
            }

            if (policy.access != AuthAccess.PUBLIC && policy.access != AuthAccess.INBOUND_WEBHOOK) {
                val resolved =
                    if (authContext.authMode == AuthMode.NONE) {
                        authContext.authService.resolveNoAuthAdmin()
                    } else if (apiKeyOnly) {
                        resolveApiKeyPrincipal(
                            call = call,
                            authService = authContext.authService,
                            queryParam = apiKeyQueryParam,
                            missingKeyMessage = missingApiKeyMessage,
                            invalidKeyMessage = invalidApiKeyMessage,
                        )
                    } else {
                        resolvePrincipal(call, authContext.authService)
                    }
                val principal =
                    resolved.fold(
                        ifLeft = { error ->
                            onError(call, error)
                            return@onCall
                        },
                        ifRight = { it },
                    )

                if (requireAdminRole && !principal.isAdmin()) {
                    onError(call, MiruError.Forbidden(forbiddenMessage))
                    return@onCall
                }

                call.attributes.put(MiruPrincipalKey, principal)
            }

            for (capability in policy.capabilities) {
                if (!authContext.isEnabled(capability)) {
                    onError(call, capabilityDisabledError(capability))
                    return@onCall
                }
            }

            for (feature in policy.features) {
                if (!authContext.isFeatureEnabled(feature)) {
                    onError(call, featureDisabledError(feature))
                    return@onCall
                }
            }
        }
    }

internal class AuthPolicyRouteSelector(
    val policy: RouteAuthPolicy,
) : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String = "authPolicy(${policy.describe()})"
}

private class MiruFeatureFlagPluginConfig {
    var features: Set<MiruFeature> = emptySet()
    var authContext: MiruAuthContext? = null
}

private val MiruFeatureFlagPlugin =
    createRouteScopedPlugin(
        name = "MiruFeatureFlagPlugin",
        createConfiguration = ::MiruFeatureFlagPluginConfig,
    ) {
        val features = pluginConfig.features
        val authContext = requireNotNull(pluginConfig.authContext) { "authContext must be configured" }

        onCall { call ->
            if (call.isHandled) {
                return@onCall
            }
            for (feature in features) {
                if (!authContext.isFeatureEnabled(feature)) {
                    call.respondError(featureDisabledError(feature))
                    return@onCall
                }
            }
        }
    }

internal class FeatureFlagRouteSelector(
    val features: Set<MiruFeature>,
) : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String = "featureFlags(${features.joinToString(",") { it.name }})"
}

/**
 * Gates a route subtree on one or more [MiruFeature] flags, consistently responding with RFC 7807
 * `409 Conflict` Problem Details when any required feature is disabled.
 *
 * Must be nested inside [publicApi], [requireAuth], [requireAdmin], or [requireApiKey] so
 * authentication and RBAC checks always execute before feature-flag checks (enforced at startup
 * by [verifyApiRouteAuthPolicies]).
 */
fun Route.requireFeatureFlag(
    vararg features: MiruFeature,
    build: Route.() -> Unit,
): Route {
    require(features.isNotEmpty()) { "requireFeatureFlag requires at least one MiruFeature" }
    val featureSet = features.toCollection(LinkedHashSet())
    val guardedRoute = createChild(FeatureFlagRouteSelector(featureSet))
    guardedRoute.attributes.put(RouteFeatureFlagsKey, featureSet)
    val authContext = application.requireMiruAuthContext()
    guardedRoute.install(MiruFeatureFlagPlugin) {
        this.features = featureSet
        this.authContext = authContext
    }
    guardedRoute.build()
    return guardedRoute
}

/**
 * Marks a route subtree as explicitly public (no authentication required), optionally enforcing
 * auth-mode [capabilities] (such as [AuthCapability.LOCAL_LOGIN] or [AuthCapability.OIDC]) and
 * optional [features].
 */
fun Route.publicApi(
    vararg capabilities: AuthCapability,
    features: Set<MiruFeature> = emptySet(),
    onError: (suspend (ApplicationCall, MiruError) -> Unit)? = null,
    build: Route.() -> Unit,
): Route =
    applyAuthPolicy(
        policy = RouteAuthPolicy(access = AuthAccess.PUBLIC, capabilities = capabilities.toSet(), features = features),
        onError = onError,
        build = build,
    )

/**
 * Requires an authenticated Miru principal (`USER` or `ADMIN`) via API key, Bearer token, or session cookie
 * (or the synthetic admin principal when `AUTH_MODE=none`), optionally enforcing auth-mode [capabilities]
 * and optional [features].
 */
fun Route.requireAuth(
    vararg capabilities: AuthCapability,
    features: Set<MiruFeature> = emptySet(),
    onError: (suspend (ApplicationCall, MiruError) -> Unit)? = null,
    build: Route.() -> Unit,
): Route =
    applyAuthPolicy(
        policy = RouteAuthPolicy(access = AuthAccess.AUTHENTICATED, capabilities = capabilities.toSet(), features = features),
        onError = onError,
        build = build,
    )

/**
 * Requires an authenticated `ADMIN` principal (or the synthetic admin principal when `AUTH_MODE=none`),
 * optionally enforcing auth-mode [capabilities] and optional [features].
 */
fun Route.requireAdmin(
    vararg capabilities: AuthCapability,
    features: Set<MiruFeature> = emptySet(),
    onError: (suspend (ApplicationCall, MiruError) -> Unit)? = null,
    build: Route.() -> Unit,
): Route =
    applyAuthPolicy(
        policy = RouteAuthPolicy(access = AuthAccess.ADMIN, capabilities = capabilities.toSet(), features = features),
        requireAdminRole = true,
        onError = onError,
        build = build,
    )

/**
 * Requires an API key (never session cookies or Bearer tokens) extracted from optional [queryParam] or the
 * `X-Api-Key` header, enforcing [role] (defaults to [MiruRole.ADMIN]), optional auth-mode [capabilities],
 * and optional [features].
 */
fun Route.requireApiKey(
    role: MiruRole = MiruRole.ADMIN,
    vararg capabilities: AuthCapability,
    features: Set<MiruFeature> = emptySet(),
    queryParam: String? = null,
    missingKeyMessage: String =
        if (queryParam != null) {
            "Parameter $queryParam is required or X-Api-Key header is required"
        } else {
            "X-Api-Key header is required"
        },
    invalidKeyMessage: String? = null,
    forbiddenMessage: String = "Administrator role is required",
    onError: (suspend (ApplicationCall, MiruError) -> Unit)? = null,
    build: Route.() -> Unit,
): Route {
    val access = if (role == MiruRole.ADMIN) AuthAccess.API_KEY_ADMIN else AuthAccess.AUTHENTICATED
    return applyAuthPolicy(
        policy = RouteAuthPolicy(access = access, capabilities = capabilities.toSet(), features = features),
        apiKeyOnly = true,
        apiKeyQueryParam = queryParam,
        missingApiKeyMessage = missingKeyMessage,
        invalidApiKeyMessage = invalidKeyMessage,
        requireAdminRole = role == MiruRole.ADMIN,
        forbiddenMessage = forbiddenMessage,
        onError = onError,
        build = build,
    )
}

private fun Route.applyAuthPolicy(
    policy: RouteAuthPolicy,
    apiKeyOnly: Boolean = false,
    apiKeyQueryParam: String? = null,
    missingApiKeyMessage: String = "X-Api-Key header is required",
    invalidApiKeyMessage: String? = null,
    requireAdminRole: Boolean = false,
    forbiddenMessage: String = "Administrator role is required",
    onError: (suspend (ApplicationCall, MiruError) -> Unit)? = null,
    build: Route.() -> Unit,
): Route {
    val policyRoute = createChild(AuthPolicyRouteSelector(policy))
    policyRoute.attributes.put(RouteAuthPolicyKey, policy)

    if (policy.access != AuthAccess.PUBLIC || policy.capabilities.isNotEmpty() || policy.features.isNotEmpty()) {
        val authContext = application.requireMiruAuthContext()
        policyRoute.install(MiruAuthPlugin) {
            this.policy = policy
            this.authContext = authContext
            this.apiKeyOnly = apiKeyOnly
            this.apiKeyQueryParam = apiKeyQueryParam
            this.missingApiKeyMessage = missingApiKeyMessage
            this.invalidApiKeyMessage = invalidApiKeyMessage
            this.requireAdminRole = requireAdminRole
            this.forbiddenMessage = forbiddenMessage
            if (onError != null) {
                this.onError = onError
            }
        }
    }

    policyRoute.build()
    return policyRoute
}

private suspend fun resolveApiKeyPrincipal(
    call: ApplicationCall,
    authService: AuthService,
    queryParam: String?,
    missingKeyMessage: String,
    invalidKeyMessage: String?,
): Either<MiruError, MiruPrincipal> {
    val fromQuery = queryParam?.let { name -> call.request.queryParameters[name]?.trim()?.takeIf { it.isNotEmpty() } }
    val fromHeader = call.request.headers["X-Api-Key"]?.trim()?.takeIf { it.isNotEmpty() }
    val rawKey = fromQuery ?: fromHeader ?: return Either.Left(MiruError.Unauthorized(missingKeyMessage))
    return authService.authenticateApiKey(rawKey).mapLeft { error ->
        if (invalidKeyMessage != null && error is MiruError.Unauthorized) {
            MiruError.Unauthorized(invalidKeyMessage)
        } else {
            error
        }
    }
}

internal data class RequestCredentialIdentity(
    val kind: CachedCredentialKind,
    val credentialHash: String,
)

internal fun extractRequestCredentialIdentity(
    call: ApplicationCall,
    authContext: MiruAuthContext,
): RequestCredentialIdentity? {
    if (authContext.authMode == AuthMode.NONE) {
        return null
    }
    val apiKeyHeader = call.request.headers["X-Api-Key"]?.trim()?.takeIf { it.isNotEmpty() }
    if (apiKeyHeader != null) {
        return RequestCredentialIdentity(CachedCredentialKind.API_KEY, TokenCrypto.sha256Hex(apiKeyHeader))
    }
    val authHeader = call.request.headers[HttpHeaders.Authorization]?.trim()?.takeIf { it.isNotEmpty() }
    if (authHeader != null) {
        val bearerToken = extractBearerToken(authHeader) ?: return null
        return RequestCredentialIdentity(CachedCredentialKind.API_KEY, TokenCrypto.sha256Hex(bearerToken))
    }
    val sessionCookie = call.request.cookies[SESSION_COOKIE_NAME]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val rawToken = TokenCrypto.verifySignedSessionToken(sessionCookie, authContext.authConfig.sessionSecret) ?: return null
    return RequestCredentialIdentity(CachedCredentialKind.SESSION, TokenCrypto.sha256Hex(rawToken))
}

internal suspend fun revalidateCallPrincipal(
    call: ApplicationCall,
    authContext: MiruAuthContext,
): Either<MiruError, MiruPrincipal> =
    if (authContext.authMode == AuthMode.NONE) {
        authContext.authService.resolveNoAuthAdmin()
    } else {
        resolvePrincipal(call, authContext.authService)
    }

private suspend fun resolvePrincipal(
    call: ApplicationCall,
    authService: AuthService,
): Either<MiruError, MiruPrincipal> {
    val apiKeyHeader = call.request.headers["X-Api-Key"]?.trim()?.takeIf { it.isNotEmpty() }
    if (apiKeyHeader != null) {
        return authService.authenticateApiKey(apiKeyHeader)
    }

    val authHeader = call.request.headers[HttpHeaders.Authorization]?.trim()?.takeIf { it.isNotEmpty() }
    if (authHeader != null) {
        val bearerToken = extractBearerToken(authHeader)
            ?: return Either.Left(MiruError.Unauthorized("Invalid Authorization header"))
        return authService.authenticateApiKey(bearerToken)
    }

    val sessionCookie = call.request.cookies[SESSION_COOKIE_NAME]?.trim()?.takeIf { it.isNotEmpty() }
    if (sessionCookie != null) {
        return authService.authenticateCookie(sessionCookie)
    }

    return Either.Left(MiruError.Unauthorized("Authentication required"))
}

private fun extractBearerToken(headerValue: String): String? {
    val prefix = "Bearer "
    if (!headerValue.startsWith(prefix, ignoreCase = true)) {
        return null
    }
    return headerValue.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
}

private fun capabilityDisabledError(capability: AuthCapability): MiruError.Conflict =
    when (capability) {
        AuthCapability.AUTH_ENABLED -> MiruError.Conflict("Authentication is disabled")
        AuthCapability.LOCAL_LOGIN -> MiruError.Conflict("Local authentication is disabled")
        AuthCapability.OIDC -> MiruError.Conflict("OIDC authentication is disabled")
    }

private fun featureDisabledError(feature: MiruFeature): MiruError.Conflict = feature.disabledError()
