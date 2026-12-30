package app.hononeko.miru.http

import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.notification.engine.WebPushDispatcher
import app.hononeko.miru.notification.engine.WebPushTestDeliveryResult
import app.hononeko.miru.notification.interactiveAccountIdOrNull
import app.hononeko.miru.service.WebPushAccountConfig
import app.hononeko.miru.service.WebPushService
import app.hononeko.miru.service.WebPushSubscriptionSummary
import app.hononeko.miru.service.toConflictMessage
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

private const val WEB_PUSH_LEADER_ONLY_DETAIL =
    "Web Push subscription updates are only accepted by the active leader instance."
private const val WEB_PUSH_TEST_RATE_LIMIT_SCOPE = "web_push_test"
private const val WEB_PUSH_TEST_MAX_PER_WINDOW = 6

@Serializable
data class WebPushSubscriptionKeysDto(
    val p256dh: String,
    val auth: String,
)

@Serializable
data class SubscribeWebPushRequest(
    val endpoint: String,
    val keys: WebPushSubscriptionKeysDto,
    val userAgent: String? = null,
)

@Serializable
data class UnsubscribeWebPushRequest(
    val endpoint: String,
)

@Serializable
data class TestWebPushRequest(
    val endpoint: String? = null,
)

@Serializable
data class TestWebPushResponse(
    val attempted: Int,
    val delivered: Int,
    val failed: Int,
    val pruned: Int,
    val lastError: String? = null,
)

@Serializable
data class WebPushSubscriptionDto(
    val id: String,
    val endpointHash: String,
    val userAgent: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastSuccessAtMs: Long? = null,
)

@Serializable
data class WebPushConfigResponse(
    val enabled: Boolean,
    val vapidPublicKey: String? = null,
    val subscriptions: List<WebPushSubscriptionDto> = emptyList(),
    val disabledReason: String? = null,
)

fun Route.webPushRoutes(
    webPushService: WebPushService? = null,
    webPushDispatcher: WebPushDispatcher? = null,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAuth {
        requireFeatureFlag(MiruFeature.NOTIFICATIONS) {
            route("/api/v1/auth/me/push-subscriptions") {
                get {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val service = webPushService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                            service
                                .getAccountConfig(principal, allowProvision = leadershipState.isLeader)
                                .bind()
                                .toDto()
                        }
                    call.respondEither(result)
                }

                leaderOnly(
                    leadershipState = leadershipState,
                    detail = WEB_PUSH_LEADER_ONLY_DETAIL,
                ) {
                    post {
                        val request = call.receive<SubscribeWebPushRequest>()
                        val headerUserAgent = call.request.headers[HttpHeaders.UserAgent]
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service = webPushService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                service
                                    .subscribe(
                                        principal = principal,
                                        endpoint = request.endpoint,
                                        p256dh = request.keys.p256dh,
                                        auth = request.keys.auth,
                                        userAgent = request.userAgent ?: headerUserAgent,
                                    ).bind()
                                    .toDto()
                            }
                        call.respondEither(result)
                    }

                    post("/unsubscribe") {
                        val request = call.receive<UnsubscribeWebPushRequest>()
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service = webPushService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                service.unsubscribeByEndpoint(principal, request.endpoint).bind()
                            }
                        result.fold(
                            ifLeft = { call.respondError(it) },
                            ifRight = { call.respond(HttpStatusCode.NoContent) },
                        )
                    }

                    post("/test") {
                        val request = call.receive<TestWebPushRequest>()
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service = webPushService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                val accountId =
                                    principal.interactiveAccountIdOrNull()
                                        ?: raise(
                                            MiruError.Forbidden(
                                                "Web Push test notifications are only available to interactive user sessions",
                                            ),
                                        )
                                probeRateLimiter
                                    .checkAndRecord(
                                        scope = WEB_PUSH_TEST_RATE_LIMIT_SCOPE,
                                        accountId = accountId,
                                        maxRequestsOverride = WEB_PUSH_TEST_MAX_PER_WINDOW,
                                    ).bind()
                                val dispatcher =
                                    webPushDispatcher
                                        ?: raise(MiruError.Conflict(service.disabledReason().toConflictMessage()))
                                dispatcher.sendTestPush(principal, request.endpoint).bind().toDto()
                            }
                        call.respondEither(result)
                    }

                    delete("/{id}") {
                        val subscriptionId = call.parameters["id"].orEmpty()
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service = webPushService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                service.deleteSubscription(principal, subscriptionId).bind()
                            }
                        result.fold(
                            ifLeft = { call.respondError(it) },
                            ifRight = { call.respond(HttpStatusCode.NoContent) },
                        )
                    }
                }
            }
        }
    }
}

private fun WebPushAccountConfig.toDto(): WebPushConfigResponse =
    WebPushConfigResponse(
        enabled = enabled,
        vapidPublicKey = vapidPublicKey,
        subscriptions = subscriptions.map { it.toDto() },
        disabledReason = disabledReason?.wireValue,
    )

private fun WebPushSubscriptionSummary.toDto(): WebPushSubscriptionDto =
    WebPushSubscriptionDto(
        id = id,
        endpointHash = endpointHash,
        userAgent = userAgent,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
        lastSuccessAtMs = lastSuccessAtMs,
    )

private fun WebPushTestDeliveryResult.toDto(): TestWebPushResponse =
    TestWebPushResponse(
        attempted = attempted,
        delivered = delivered,
        failed = failed,
        pruned = pruned,
        lastError = lastError,
    )
