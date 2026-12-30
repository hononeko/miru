package app.hononeko.miru.http

import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.AccountNotificationPreferencesService
import app.hononeko.miru.service.NotificationPolicyService
import arrow.core.raise.either
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

private const val NOTIFICATION_POLICY_LEADER_ONLY_DETAIL =
    "Notification policy updates are only accepted by the active leader instance."

fun Route.notificationRoutes(
    notificationPolicyService: NotificationPolicyService? = null,
    accountNotificationPreferencesService: AccountNotificationPreferencesService? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        requireFeatureFlag(MiruFeature.NOTIFICATIONS) {
            route("/api/v1/admin/notifications/policy") {
                get {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val service =
                                notificationPolicyService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                            service.getPolicy(principal).bind().toDto()
                        }
                    call.respondEither(result)
                }

                leaderOnly(
                    leadershipState = leadershipState,
                    detail = NOTIFICATION_POLICY_LEADER_ONLY_DETAIL,
                ) {
                    put {
                        val request = call.receive<UpdateAdminNotificationPolicyRequest>()
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service =
                                    notificationPolicyService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                service
                                    .updatePolicy(
                                        principal = principal,
                                        webPushEnabled = request.webPushEnabled,
                                        rawTopics = request.topics,
                                    ).bind()
                                    .toDto()
                            }
                        call.respondEither(result)
                    }

                    post("/reset") {
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service =
                                    notificationPolicyService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                service.resetPolicy(principal).bind().toDto()
                            }
                        call.respondEither(result)
                    }
                }
            }
        }
    }

    requireAuth {
        requireFeatureFlag(MiruFeature.NOTIFICATIONS) {
            route("/api/v1/auth/me/notifications/preferences") {
                get {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            val service =
                                accountNotificationPreferencesService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                            service.getMyPreferences(principal).bind().toDto()
                        }
                    call.respondEither(result)
                }

                followerSafe {
                    put {
                        val request = call.receive<UpdateAccountNotificationPreferencesRequest>()
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service =
                                    accountNotificationPreferencesService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                service
                                    .updateMyPreferences(
                                        principal = principal,
                                        rawTopics = request.topics,
                                    ).bind()
                                    .toDto()
                            }
                        call.respondEither(result)
                    }

                    post("/reset") {
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val service =
                                    accountNotificationPreferencesService ?: raise(MiruFeature.NOTIFICATIONS.disabledError())
                                service.resetMyPreferences(principal).bind().toDto()
                            }
                        call.respondEither(result)
                    }
                }
            }
        }
    }
}
