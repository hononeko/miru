package app.hononeko.miru.http

import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.requireAdmin
import app.hononeko.miru.auth.requireMiruPrincipal
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.SeerrIntegrationService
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

fun Route.externalIntegrationRoutes(
    seerrIntegrationService: SeerrIntegrationService? = null,
    probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin(features = setOf(MiruFeature.SEERR_INTEGRATION)) {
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
}

private fun requireSeerrService(service: SeerrIntegrationService?): Either<MiruError, SeerrIntegrationService> =
    either {
        service ?: raise(MiruError.Conflict("Seerr integration is disabled"))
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
