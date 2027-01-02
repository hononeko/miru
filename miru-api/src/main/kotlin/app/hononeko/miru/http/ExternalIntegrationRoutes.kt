package app.hononeko.miru.http

import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.AutoConfigureSeerrWebhookCommand
import app.hononeko.miru.service.SeerrInboundWebhookService
import app.hononeko.miru.service.SeerrIntegrationService
import app.hononeko.miru.service.ZombieRequestService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

private const val SEERR_LEADER_ONLY_DETAIL =
    "Seerr integration configuration changes and connection tests are only accepted by the active leader instance."
private const val SEERR_TEST_PROBE_SCOPE = "seerr-test"
private const val SEERR_WEBHOOK_STATUS_PROBE_SCOPE = "seerr-webhook-status"
private const val SEERR_WEBHOOK_AUTOCONFIG_PROBE_SCOPE = "seerr-webhook-autoconfig"
private const val SEERR_WEBHOOK_TEST_PROBE_SCOPE = "seerr-webhook-test"
private const val SEERR_WEBHOOK_ROTATE_PROBE_SCOPE = "seerr-webhook-rotate"
private const val SEERR_WEBHOOK_DELETE_PROBE_SCOPE = "seerr-webhook-delete"

fun Route.seerrAdminIntegrationRoutes(
    seerrIntegrationService: SeerrIntegrationService? = null,
    seerrInboundWebhookService: SeerrInboundWebhookService? = null,
    seerrInboundWebhookServiceProvider: () -> SeerrInboundWebhookService? = { seerrInboundWebhookService },
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        requireFeatureFlag(MiruFeature.SEERR_INTEGRATION) {
            registerSeerrAdminRoutes(
                seerrIntegrationService = seerrIntegrationService,
                seerrInboundWebhookServiceProvider = seerrInboundWebhookServiceProvider,
                probeRateLimiter = probeRateLimiter,
                leadershipState = leadershipState,
            )
        }
    }
}

fun Route.mediaRequestAnalyticsRoutes(
    zombieRequestService: ZombieRequestService? = null,
    requestFunnelService: RequestFunnelService? = null,
) {
    requireAdmin {
        requireFeatureFlag(MiruFeature.MEDIA_REQUESTS) {
            registerZombieRequestsRoute(zombieRequestService = zombieRequestService)
            registerRequestFunnelRoutes(requestFunnelService = requestFunnelService)
        }
    }
    requireAuth {
        requireFeatureFlag(MiruFeature.MEDIA_REQUESTS) {
            registerPersonalRequestFunnelRoute(requestFunnelService = requestFunnelService)
        }
    }
}

fun Route.externalIntegrationRoutes(
    seerrIntegrationService: SeerrIntegrationService? = null,
    seerrInboundWebhookService: SeerrInboundWebhookService? = null,
    zombieRequestService: ZombieRequestService? = null,
    requestFunnelService: RequestFunnelService? = null,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    seerrAdminIntegrationRoutes(
        seerrIntegrationService = seerrIntegrationService,
        seerrInboundWebhookService = seerrInboundWebhookService,
        probeRateLimiter = probeRateLimiter,
        leadershipState = leadershipState,
    )
    mediaRequestAnalyticsRoutes(
        zombieRequestService = zombieRequestService,
        requestFunnelService = requestFunnelService,
    )
}

private fun Route.registerSeerrAdminRoutes(
    seerrIntegrationService: SeerrIntegrationService?,
    seerrInboundWebhookServiceProvider: () -> SeerrInboundWebhookService?,
    probeRateLimiter: AdminProbeRateLimiter,
    leadershipState: LeadershipState,
) {
    route("/api/v1/admin/integrations/seerr") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    call.requireMiruPrincipal().bind().requireAdmin().bind()
                    val service = requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrIntegrationService).bind()
                    service.getConfig().bind().toDto()
                }
            call.respondEither(result)
        }

        get("/inbound-webhook") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service =
                        requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrInboundWebhookServiceProvider()).bind()
                    probeRateLimiter.checkAndRecord(SEERR_WEBHOOK_STATUS_PROBE_SCOPE, principal.accountId).bind()
                    service.getStatus(principal).bind().toResponse()
                }
            call.respondEither(result)
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = SEERR_LEADER_ONLY_DETAIL,
        ) {
            put {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        val service = requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrIntegrationService).bind()
                        val request = call.receive<UpsertSeerrConfigRequest>()
                        service
                            .saveConfig(
                                baseUrl = request.baseUrl,
                                apiKey = request.apiKey,
                                enabled = request.enabled,
                                externalUrl = request.externalUrl,
                                showExternalUrlToViewers = request.showExternalUrlToViewers,
                                requestsEnabled = request.requestsEnabled,
                                issuesEnabled = request.issuesEnabled,
                                allowTriage = request.allowTriage,
                            ).bind()
                            .toDto()
                    }
                call.respondEither(result)
            }

            delete {
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        val service = requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrIntegrationService).bind()
                        val clearCache =
                            parseBooleanQueryParam(
                                params = call.request.queryParameters,
                                name = "clearCache",
                                defaultValue = true,
                                message = "Invalid clearCache query parameter",
                            ).bind()
                        service.deleteConfig(clearCache = clearCache).bind()
                    }
                result.fold(
                    ifLeft = { error -> call.respondError(error) },
                    ifRight = { call.respond(HttpStatusCode.NoContent) },
                )
            }

            post("/test") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        val service = requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrIntegrationService).bind()
                        probeRateLimiter.checkAndRecord(SEERR_TEST_PROBE_SCOPE, principal.accountId).bind()
                        val request = call.receiveOptionalTestSeerrRequest().bind()
                        service
                            .testConnection(
                                baseUrlOverride = request.baseUrl,
                                apiKeyOverride = request.apiKey,
                            ).bind()
                            .toDto()
                    }
                call.respondEither(result)
            }

            registerSeerrInboundWebhookMutationRoutes(
                seerrInboundWebhookServiceProvider = seerrInboundWebhookServiceProvider,
                probeRateLimiter = probeRateLimiter,
            )
        }
    }
}

private fun Route.registerSeerrInboundWebhookMutationRoutes(
    seerrInboundWebhookServiceProvider: () -> SeerrInboundWebhookService?,
    probeRateLimiter: AdminProbeRateLimiter,
) {
    route("/inbound-webhook") {
        post("/auto-configure") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service =
                        requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrInboundWebhookServiceProvider()).bind()
                    probeRateLimiter.checkAndRecord(SEERR_WEBHOOK_AUTOCONFIG_PROBE_SCOPE, principal.accountId).bind()
                    val request = call.receive<AutoConfigureSeerrInboundWebhookRequest>()
                    service
                        .autoConfigure(
                            principal = principal,
                            command =
                                AutoConfigureSeerrWebhookCommand(
                                    miruBaseUrl = request.miruBaseUrl,
                                    overwriteExisting = request.overwriteExisting,
                                    sendTest = request.sendTest,
                                ),
                        ).bind()
                        .toResponse()
                }
            call.respondEither(result, successStatus = HttpStatusCode.Created)
        }

        put {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service =
                        requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrInboundWebhookServiceProvider()).bind()
                    probeRateLimiter.checkAndRecord(SEERR_WEBHOOK_AUTOCONFIG_PROBE_SCOPE, principal.accountId).bind()
                    val request = call.receive<AutoConfigureSeerrInboundWebhookRequest>()
                    service
                        .reconfigure(
                            principal = principal,
                            command =
                                AutoConfigureSeerrWebhookCommand(
                                    miruBaseUrl = request.miruBaseUrl,
                                    overwriteExisting = request.overwriteExisting,
                                    sendTest = request.sendTest,
                                ),
                        ).bind()
                        .toResponse()
                }
            call.respondEither(result)
        }

        post("/test") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service =
                        requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrInboundWebhookServiceProvider()).bind()
                    probeRateLimiter.checkAndRecord(SEERR_WEBHOOK_TEST_PROBE_SCOPE, principal.accountId).bind()
                    service.testConfiguredWebhook(principal).bind().toResponse()
                }
            call.respondEither(result)
        }

        post("/rotate-secret") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service =
                        requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrInboundWebhookServiceProvider()).bind()
                    probeRateLimiter.checkAndRecord(SEERR_WEBHOOK_ROTATE_PROBE_SCOPE, principal.accountId).bind()
                    service.rotateConfiguredWebhookSecret(principal).bind().toDto()
                }
            call.respondEither(result)
        }

        delete {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service =
                        requireFeatureService(MiruFeature.SEERR_INTEGRATION, seerrInboundWebhookServiceProvider()).bind()
                    probeRateLimiter.checkAndRecord(SEERR_WEBHOOK_DELETE_PROBE_SCOPE, principal.accountId).bind()
                    service.removeConfiguredWebhook(principal).bind().toResponse()
                }
            call.respondEither(result)
        }
    }
}

private fun Route.registerZombieRequestsRoute(zombieRequestService: ZombieRequestService?) {
    route("/api/v1/libraries") {
        get("/zombie-requests") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val query = call.request.queryParameters
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service = requireFeatureService(MiruFeature.MEDIA_REQUESTS, zombieRequestService).bind()
                    val unwatchedDays =
                        parseIntQueryParam(
                            params = query,
                            name = "unwatchedDays",
                            defaultValue = ZombieRequestService.DEFAULT_UNWATCHED_DAYS,
                        ).bind()
                    val limit =
                        parseIntQueryParam(
                            params = query,
                            name = "limit",
                            defaultValue = ZombieRequestService.DEFAULT_LIMIT,
                        ).bind()
                    val offset =
                        parseIntQueryParam(
                            params = query,
                            name = "offset",
                            defaultValue = 0,
                        ).bind()
                    service
                        .getZombieRequests(
                            principal = principal,
                            serverId = query["serverId"],
                            unwatchedDays = unwatchedDays,
                            scopeRaw = query["scope"],
                            requesterId = query["requesterId"],
                            mediaTypeRaw = query["mediaType"],
                            sortRaw = query["sort"],
                            limit = limit,
                            offset = offset,
                        ).bind()
                        .toResponse()
                }
            call.respondEither(result)
        }
    }
}

private fun Route.registerRequestFunnelRoutes(requestFunnelService: RequestFunnelService?) {
    route("/api/v1/stats/request-funnel") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val query = call.request.queryParameters
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service = requireFeatureService(MiruFeature.MEDIA_REQUESTS, requestFunnelService).bind()
                    service
                        .getRequestFunnelEncoded(
                            principal = principal,
                            rangeRaw = query["range"],
                            serverId = query["serverId"],
                            mediaTypeRaw = query["mediaType"],
                        ).bind()
                }
            call.respondCachedStats(result)
        }

        get("/requesters") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val query = call.request.queryParameters
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    principal.requireAdmin().bind()
                    val service = requireFeatureService(MiruFeature.MEDIA_REQUESTS, requestFunnelService).bind()
                    val limit =
                        parseIntQueryParam(
                            params = query,
                            name = "limit",
                            defaultValue = RequestFunnelService.DEFAULT_LIMIT,
                        ).bind()
                    val offset =
                        parseIntQueryParam(
                            params = query,
                            name = "offset",
                            defaultValue = 0,
                        ).bind()
                    service
                        .getRequestFunnelRequestersEncoded(
                            principal = principal,
                            rangeRaw = query["range"],
                            serverId = query["serverId"],
                            mediaTypeRaw = query["mediaType"],
                            sortRaw = query["sort"],
                            limit = limit,
                            offset = offset,
                        ).bind()
                }
            call.respondCachedStats(result)
        }
    }
}

private fun Route.registerPersonalRequestFunnelRoute(requestFunnelService: RequestFunnelService?) {
    route("/api/v1/stats/request-funnel") {
        get("/me") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val query = call.request.queryParameters
            val result =
                either {
                    val principal = call.requireMiruPrincipal().bind()
                    val service = requireFeatureService(MiruFeature.MEDIA_REQUESTS, requestFunnelService).bind()
                    val limit =
                        parseIntQueryParam(
                            params = query,
                            name = "limit",
                            defaultValue = RequestFunnelService.DEFAULT_PERSONAL_WAITING_LIMIT,
                        ).bind()
                    service
                        .getPersonalRequestFunnelEncoded(
                            principal = principal,
                            rangeRaw = query["range"],
                            limit = limit,
                        ).bind()
                }
            call.respondCachedStats(result)
        }
    }
}

private fun <T : Any> requireFeatureService(
    feature: MiruFeature,
    service: T?,
): Either<MiruError, T> =
    either {
        service ?: raise(feature.disabledError())
    }

private suspend fun ApplicationCall.receiveOptionalTestSeerrRequest(): Either<MiruError.ValidationError, TestSeerrConnectionRequest> =
    either {
        val rawBody = receiveText().trim()
        if (rawBody.isEmpty()) {
            TestSeerrConnectionRequest()
        } else {
            Either
                .catch { MiruJson.decodeFromString(TestSeerrConnectionRequest.serializer(), rawBody) }
                .mapLeft { ex ->
                    MiruError.ValidationError(
                        message = "Invalid Seerr test payload: ${ex.message ?: "malformed JSON"}",
                    )
                }.bind()
        }
    }
