package app.hononeko.miru.http

import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.auth.inboundWebhookApi
import app.hononeko.miru.http.auth.requireFeatureFlag
import app.hononeko.miru.http.auth.requireVerifiedInboundWebhook
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.IssueTrackerReceiverService
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route

private const val ISSUE_TRACKER_MAX_BODY_BYTES = 64L * 1024L
private const val ISSUE_TRACKER_POST_AUTH_PER_MINUTE = 600
private const val ISSUE_TRACKER_LEADER_ONLY_DETAIL =
    "Native issue tracker writes are only accepted by the active leader instance."

/**
 * Authenticated, least-privilege `issue_tracker.v1` + `IssueTrackerMessages` receiver routes
 * mounted under `/api/v1/webhooks/inbound/{endpointId}/issue-tracker`, reusing ADR-006
 * endpoint credential/HMAC verification and per-server topic isolation (MRU-380).
 */
fun Route.issueTrackerRoutes(
    inboundWebhookService: InboundWebhookService,
    issueTrackerReceiverService: IssueTrackerReceiverService,
    rateLimiter: InboundWebhookRateLimiter =
        InboundWebhookRateLimiter(postAuthMaxRequestsPerEndpoint = ISSUE_TRACKER_POST_AUTH_PER_MINUTE),
    trustProxyHeaders: Boolean = false,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    route("/api/v1/webhooks/inbound/{endpointId}/issue-tracker") {
        inboundWebhookApi(
            inboundWebhookService = inboundWebhookService,
            rateLimiter = rateLimiter,
            trustProxyHeaders = trustProxyHeaders,
            maxBodyBytes = ISSUE_TRACKER_MAX_BODY_BYTES,
            bindRequestTargetToHmac = true,
        ) {
            requireFeatureFlag(MiruFeature.REPORTED_ISSUES) {
                routeBodyLimit(maxBytes = Long.MAX_VALUE) {
                    followerSafe {
                        post("/test") {
                            call.response.header(HttpHeaders.CacheControl, "no-store")
                            val result =
                                either {
                                    val verified = call.requireVerifiedInboundWebhook().bind()
                                    issueTrackerReceiverService.testConnection(verified).bind().toResponse()
                                }
                            call.respondEither(result)
                        }

                        post("/issues/batch") {
                            call.response.header(HttpHeaders.CacheControl, "no-store")
                            val result =
                                either {
                                    val verified = call.requireVerifiedInboundWebhook().bind()
                                    val request = decodeVerifiedJson<GetTrackerIssuesRequestDto>(verified.rawBody).bind()
                                    val states = issueTrackerReceiverService.getIssues(verified, request.externalIds).bind()
                                    GetTrackerIssuesResponseDto(states = states.map { it.toDto() })
                                }
                            call.respondEither(result)
                        }
                    }

                    get("/issues/{externalId}/messages") {
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        val result =
                            either {
                                val verified = call.requireVerifiedInboundWebhook().bind()
                                val externalId = call.parameters["externalId"].orEmpty()
                                val cursor = call.request.queryParameters["cursor"]
                                val limit = parseIntQueryParam(call.request.queryParameters, "limit", 50).bind()
                                issueTrackerReceiverService
                                    .getMessages(verified, externalId, cursor, limit)
                                    .bind()
                                    .toResponse()
                            }
                        call.respondEither(result)
                    }

                    leaderOnly(
                        leadershipState = leadershipState,
                        detail = ISSUE_TRACKER_LEADER_ONLY_DETAIL,
                    ) {
                        post("/issues") {
                            call.response.header(HttpHeaders.CacheControl, "no-store")
                            val result =
                                either {
                                    val verified = call.requireVerifiedInboundWebhook().bind()
                                    val request = decodeVerifiedJson<CreateTrackerIssueRequestDto>(verified.rawBody).bind()
                                    issueTrackerReceiverService.createIssue(verified, request.toInput()).bind().toResponse()
                                }
                            call.respondEither(result)
                        }

                        post("/issues/find") {
                            call.response.header(HttpHeaders.CacheControl, "no-store")
                            val result =
                                either {
                                    val verified = call.requireVerifiedInboundWebhook().bind()
                                    val request = decodeVerifiedJson<CreateTrackerIssueRequestDto>(verified.rawBody).bind()
                                    issueTrackerReceiverService.findIssue(verified, request.toInput()).bind().toResponse()
                                }
                            call.respondEither(result)
                        }

                        post("/issues/{externalId}/status") {
                            call.response.header(HttpHeaders.CacheControl, "no-store")
                            val result =
                                either {
                                    val verified = call.requireVerifiedInboundWebhook().bind()
                                    val externalId = call.parameters["externalId"].orEmpty()
                                    val request = decodeVerifiedJson<SetTrackerIssueStatusRequestDto>(verified.rawBody).bind()
                                    issueTrackerReceiverService
                                        .setIssueStatus(verified, externalId, request.toInput())
                                        .bind()
                                        .toResponse()
                                }
                            call.respondEither(result)
                        }

                        post("/issues/{externalId}/messages") {
                            call.response.header(HttpHeaders.CacheControl, "no-store")
                            val result =
                                either {
                                    val verified = call.requireVerifiedInboundWebhook().bind()
                                    val externalId = call.parameters["externalId"].orEmpty()
                                    val request = decodeVerifiedJson<PostTrackerMessageRequestDto>(verified.rawBody).bind()
                                    issueTrackerReceiverService
                                        .postMessage(verified, externalId, request.toInput())
                                        .bind()
                                        .toResponse()
                                }
                            call.respondEither(result)
                        }
                    }
                }
            }
        }
    }
}

private inline fun <reified T> decodeVerifiedJson(rawBody: ByteArray): Either<MiruError.ValidationError, T> =
    Either
        .catch { MiruJson.decodeFromString<T>(rawBody.decodeToString()) }
        .mapLeft { MiruError.ValidationError("Invalid JSON request body") }
