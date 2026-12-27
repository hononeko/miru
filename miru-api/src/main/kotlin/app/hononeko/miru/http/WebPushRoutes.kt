package app.hononeko.miru.http

import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.WebPushAccountConfig
import app.hononeko.miru.service.WebPushService
import app.hononeko.miru.service.WebPushSubscriptionSummary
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
)

fun Route.webPushRoutes(
    webPushService: WebPushService,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAuth {
        route("/api/v1/auth/me/push-subscriptions") {
            get {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        webPushService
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
                            webPushService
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
                            webPushService.unsubscribeByEndpoint(principal, request.endpoint).bind()
                        }
                    result.fold(
                        ifLeft = { call.respondError(it) },
                        ifRight = { call.respond(HttpStatusCode.NoContent) },
                    )
                }

                delete("/{id}") {
                    val subscriptionId = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            webPushService.deleteSubscription(principal, subscriptionId).bind()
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

private fun WebPushAccountConfig.toDto(): WebPushConfigResponse =
    WebPushConfigResponse(
        enabled = enabled,
        vapidPublicKey = vapidPublicKey,
        subscriptions = subscriptions.map { it.toDto() },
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
