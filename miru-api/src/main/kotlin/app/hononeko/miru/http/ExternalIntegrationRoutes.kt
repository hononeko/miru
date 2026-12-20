package app.hononeko.miru.http

import app.hononeko.miru.analytics.service.RequestFunnelService
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.requireAdmin
import app.hononeko.miru.auth.requireAuth
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.SeerrIntegrationService
import app.hononeko.miru.service.ZombieRequestService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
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

fun Route.externalIntegrationRoutes(
    seerrIntegrationService: SeerrIntegrationService? = null,
    zombieRequestService: ZombieRequestService? = null,
    requestFunnelService: RequestFunnelService? = null,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
        registerSeerrAdminRoutes(
            seerrIntegrationService = seerrIntegrationService,
            probeRateLimiter = probeRateLimiter,
            leadershipState = leadershipState,
        )
        registerZombieRequestsRoute(zombieRequestService = zombieRequestService)
        registerRequestFunnelRoutes(requestFunnelService = requestFunnelService)
    }
    requireAuth(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
        registerPersonalRequestFunnelRoute(requestFunnelService = requestFunnelService)
    }
}

private fun Route.registerSeerrAdminRoutes(
    seerrIntegrationService: SeerrIntegrationService?,
    probeRateLimiter: AdminProbeRateLimiter,
    leadershipState: LeadershipState,
) {
    route("/api/v1/admin/integrations/seerr") {
        get {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val result =
                either {
                    call.requireMiruPrincipal().bind().requireAdmin().bind()
                    val service = requireSeerrService(seerrIntegrationService).bind()
                    service.getConfig().bind().toDto()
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
                        val service = requireSeerrService(seerrIntegrationService).bind()
                        val request = call.receive<UpsertSeerrConfigRequest>()
                        service
                            .saveConfig(
                                baseUrl = request.baseUrl,
                                apiKey = request.apiKey,
                                enabled = request.enabled,
                                externalUrl = request.externalUrl,
                                showExternalUrlToViewers = request.showExternalUrlToViewers,
                            ).bind()
                            .toDto()
                    }
                call.respondEither(result)
            }

            delete {
                val result =
                    either {
                        call.requireMiruPrincipal().bind().requireAdmin().bind()
                        val service = requireSeerrService(seerrIntegrationService).bind()
                        val clearCache = call.parseClearCacheQueryParam().bind()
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
                        val service = requireSeerrService(seerrIntegrationService).bind()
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
                    val service = requireZombieRequestService(zombieRequestService).bind()
                    val unwatchedDays =
                        parseOptionalSeerrIntParam(
                            params = query,
                            name = "unwatchedDays",
                            defaultValue = ZombieRequestService.DEFAULT_UNWATCHED_DAYS,
                        ).bind()
                    val limit =
                        parseOptionalSeerrIntParam(
                            params = query,
                            name = "limit",
                            defaultValue = ZombieRequestService.DEFAULT_LIMIT,
                        ).bind()
                    val offset =
                        parseOptionalSeerrIntParam(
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
                    val service = requireRequestFunnelService(requestFunnelService).bind()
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
                    val service = requireRequestFunnelService(requestFunnelService).bind()
                    val limit =
                        parseOptionalSeerrIntParam(
                            params = query,
                            name = "limit",
                            defaultValue = RequestFunnelService.DEFAULT_LIMIT,
                        ).bind()
                    val offset =
                        parseOptionalSeerrIntParam(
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
                    val service = requireRequestFunnelService(requestFunnelService).bind()
                    val limit =
                        parseOptionalSeerrIntParam(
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

private fun requireSeerrService(service: SeerrIntegrationService?): Either<MiruError, SeerrIntegrationService> =
    either {
        service ?: raise(MiruError.Conflict("Seerr integration is disabled"))
    }

private fun requireZombieRequestService(service: ZombieRequestService?): Either<MiruError, ZombieRequestService> =
    either {
        service ?: raise(MiruError.Conflict("Seerr integration is disabled"))
    }

private fun requireRequestFunnelService(service: RequestFunnelService?): Either<MiruError, RequestFunnelService> =
    either {
        service ?: raise(MiruError.Conflict("Seerr integration is disabled"))
    }

private fun parseOptionalSeerrIntParam(
    params: Parameters,
    name: String,
    defaultValue: Int,
): Either<MiruError.ValidationError, Int> =
    either {
        val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@either defaultValue
        raw.toIntOrNull()
            ?: raise(
                MiruError.ValidationError(
                    message = "Invalid query parameter '$name'",
                    fieldErrors = mapOf(name to "must be a valid integer"),
                ),
            )
    }

private fun ApplicationCall.parseClearCacheQueryParam(): Either<MiruError.ValidationError, Boolean> =
    either {
        val raw = request.queryParameters["clearCache"]?.trim()?.takeIf { it.isNotEmpty() }
        when (raw?.lowercase()) {
            null, "true" -> true
            "false" -> false
            else ->
                raise(
                    MiruError.ValidationError(
                        message = "Invalid clearCache query parameter",
                        fieldErrors = mapOf("clearCache" to "must be 'true' or 'false'"),
                    ),
                )
        }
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
