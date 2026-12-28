package app.hononeko.miru.http

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.service.MediaRequestConfigService
import app.hononeko.miru.service.MediaRequestQueryService
import app.hononeko.miru.service.MediaRequestSyncService
import app.hononeko.miru.service.MediaRequestTriageService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

private const val REQUESTS_LEADER_ONLY_DETAIL =
    "Media request sync and triage actions are only accepted by the active leader instance."

fun Route.mediaRequestRoutes(
    queryService: MediaRequestQueryService,
    triageService: MediaRequestTriageService,
    syncService: MediaRequestSyncService,
    configService: MediaRequestConfigService? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    requireAdmin {
        route("/api/v1/admin/requests") {
            get {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val query = call.request.queryParameters
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        val page = parseOptionalRequestsIntParam(query, "page", 1).bind()
                        val pageSize =
                            parseOptionalRequestsIntParam(
                                query,
                                "pageSize",
                                MediaRequestQueryService.DEFAULT_PAGE_SIZE,
                            ).bind()
                        queryService
                            .listRequests(
                                principal = principal,
                                viewRaw = query["view"],
                                sourceRaw = query["source"],
                                serverId = query["serverId"],
                                mediaTypeRaw = query["mediaType"],
                                requesterId = query["requesterId"],
                                q = query["q"],
                                sortRaw = query["sort"],
                                page = page,
                                pageSize = pageSize,
                            ).bind()
                            .toResponse()
                    }
                call.respondEither(result)
            }

            get("/summary") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        queryService.getSummary(principal).bind().toResponse()
                    }
                call.respondEither(result)
            }

            if (configService != null) {
                get("/config") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            principal.requireAdmin().bind()
                            configService.listSourceConfigs(principal).bind().toResponse()
                        }
                    call.respondEither(result)
                }
            }

            get("/{id}") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        principal.requireAdmin().bind()
                        val id = call.parameters["id"].orEmpty()
                        queryService.getRequestDetail(principal, id).bind().toResponse()
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = REQUESTS_LEADER_ONLY_DETAIL,
            ) {
                if (configService != null) {
                    put("/config/{sourceType}/{sourceInstanceId}") {
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                principal.requireAdmin().bind()
                                val sourceType = call.parameters["sourceType"].orEmpty()
                                val sourceInstanceId = call.parameters["sourceInstanceId"].orEmpty()
                                val request = call.receive<UpdateMediaRequestSourceConfigRequest>()
                                configService
                                    .updateSourceConfig(
                                        principal = principal,
                                        sourceType = sourceType,
                                        sourceInstanceId = sourceInstanceId,
                                        syncEnabled = request.syncEnabled,
                                        allowTriage = request.allowTriage,
                                        showExternalUrlToViewers = request.showExternalUrlToViewers,
                                    ).bind()
                                    .toDto()
                            }
                        call.respondEither(result)
                    }
                }

                post("/sync") {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val result =
                        either {
                            call.requireMiruPrincipal().bind().requireAdmin().bind()
                            syncService.syncAll().bind().toResponse()
                        }
                    call.respondEither(result)
                }

                post("/{id}/approve") {
                    call.handleDecision(triageService, CanonicalRequestDecisionKind.APPROVE, acceptsBody = false)
                }

                post("/{id}/decline") {
                    call.handleDecision(triageService, CanonicalRequestDecisionKind.DECLINE, acceptsBody = true)
                }

                post("/{id}/retry") {
                    call.handleDecision(triageService, CanonicalRequestDecisionKind.RETRY, acceptsBody = false)
                }

                post("/{id}/cancel") {
                    call.handleDecision(triageService, CanonicalRequestDecisionKind.CANCEL, acceptsBody = true)
                }
            }
        }
    }
}

private suspend fun ApplicationCall.handleDecision(
    triageService: MediaRequestTriageService,
    kind: CanonicalRequestDecisionKind,
    acceptsBody: Boolean,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    val result =
        either {
            val principal = requireMiruPrincipal().bind()
            principal.requireAdmin().bind()
            val id = parameters["id"].orEmpty()
            val reason =
                if (acceptsBody) {
                    receiveOptionalDecisionRequest().bind().reason
                } else {
                    null
                }
            triageService
                .applyDecision(
                    principal = principal,
                    requestId = id,
                    kind = kind,
                    reason = reason,
                ).bind()
                .toDto()
        }
    respondEither(result)
}

private suspend fun ApplicationCall.receiveOptionalDecisionRequest(): Either<MiruError.ValidationError, MediaRequestDecisionRequest> =
    either {
        val rawBody = receiveText().trim()
        if (rawBody.isEmpty()) {
            MediaRequestDecisionRequest()
        } else {
            Either
                .catch { MiruJson.decodeFromString(MediaRequestDecisionRequest.serializer(), rawBody) }
                .mapLeft { ex ->
                    MiruError.ValidationError(
                        message = "Invalid request decision payload: ${ex.message ?: "malformed JSON"}",
                    )
                }.bind()
        }
    }

private fun parseOptionalRequestsIntParam(
    params: Parameters,
    name: String,
    defaultValue: Int,
): Either<MiruError.ValidationError, Int> =
    either {
        val raw = params[name]?.trim()?.takeIf(String::isNotEmpty) ?: return@either defaultValue
        raw.toIntOrNull()
            ?: raise(
                MiruError.ValidationError(
                    message = "Invalid query parameter '$name'",
                    fieldErrors = mapOf(name to "must be a valid integer"),
                ),
            )
    }
