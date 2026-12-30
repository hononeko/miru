package app.hononeko.miru.http.auth

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.formatBinarySize
import app.hononeko.miru.http.findPayloadTooLargeCause
import app.hononeko.miru.http.respondError
import app.hononeko.miru.service.InboundWebhookRateLimiter
import app.hononeko.miru.service.InboundWebhookService
import app.hononeko.miru.service.VerifiedInboundWebhook
import app.hononeko.miru.webhook.inbound.InboundWebhookRequestOutcome
import arrow.core.Either
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.request.receiveChannel
import io.ktor.server.routing.Route
import io.ktor.util.AttributeKey
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

private const val UNKNOWN_CLASSIFIER_TAG = "unknown"
private const val INITIAL_BODY_BUFFER_BYTES = 1_024
private const val BODY_READ_CHUNK_BYTES = 4_096

val VerifiedInboundWebhookKey = AttributeKey<VerifiedInboundWebhook>("MiruVerifiedInboundWebhook")

fun ApplicationCall.requireVerifiedInboundWebhook(): Either<MiruError.Unauthorized, VerifiedInboundWebhook> =
    attributes.getOrNull(VerifiedInboundWebhookKey)?.let { Either.Right(it) }
        ?: Either.Left(MiruError.Unauthorized("Invalid webhook credentials"))

private class InboundWebhookAuthPluginConfig {
    var service: InboundWebhookService? = null
    var rateLimiter: InboundWebhookRateLimiter? = null
    var trustProxyHeaders: Boolean = false
    var maxBodyBytes: Long = InboundWebhookService.MAX_RAW_BODY_BYTES
    var endpointIdParam: String = "endpointId"
}

private val InboundWebhookAuthPlugin =
    createRouteScopedPlugin(
        name = "MiruInboundWebhookAuthPlugin",
        createConfiguration = ::InboundWebhookAuthPluginConfig,
    ) {
        val service = requireNotNull(pluginConfig.service) { "service must be configured" }
        val rateLimiter = requireNotNull(pluginConfig.rateLimiter) { "rateLimiter must be configured" }
        val trustProxyHeaders = pluginConfig.trustProxyHeaders
        val maxBodyBytes = pluginConfig.maxBodyBytes
        val endpointIdParam = pluginConfig.endpointIdParam

        onCall { call ->
            if (call.isHandled) {
                return@onCall
            }

            // 1. Reject non-identity Content-Encoding before reading any body bytes.
            val contentEncodings = call.request.headers.getAll(HttpHeaders.ContentEncoding).orEmpty()
            if (hasUnsupportedContentEncoding(contentEncodings)) {
                service.recordIngressMetric(UNKNOWN_CLASSIFIER_TAG, InboundWebhookRequestOutcome.UNSUPPORTED_ENCODING)
                call.respondError(
                    MiruError.UnsupportedMediaType("Compressed or non-identity Content-Encoding is not supported"),
                )
                return@onCall
            }

            // 2. Pre-auth per-IP rate limit (failure-weighted) before allocating body bytes.
            val clientIp = resolveAuthClientIp(call, trustProxyHeaders)
            rateLimiter.checkPreAuthIp(clientIp).onLeft { err ->
                service.recordIngressMetric(UNKNOWN_CLASSIFIER_TAG, InboundWebhookRequestOutcome.RATE_LIMITED)
                call.respondError(err)
                return@onCall
            }

            // 3. Single-pass bounded raw byte read (<= 16 KiB) bypassing ContentNegotiation.
            val rawBody =
                readBoundedRequestBytes(call, maxBodyBytes).fold(
                    ifLeft = { err ->
                        if (err is MiruError.PayloadTooLarge) {
                            service.recordIngressMetric(UNKNOWN_CLASSIFIER_TAG, InboundWebhookRequestOutcome.PAYLOAD_TOO_LARGE)
                        }
                        call.respondError(err)
                        return@onCall
                    },
                    ifRight = { it },
                )

            // 4. Constant-time credential / raw-byte HMAC verification (uniform 401 on any auth failure).
            val endpointId = call.parameters[endpointIdParam].orEmpty()
            val rawHeaders = extractRawHeaders(call)
            val verified =
                service.authenticate(endpointId = endpointId, rawHeaders = rawHeaders, rawBody = rawBody).fold(
                    ifLeft = { err ->
                        if (err is MiruError.Unauthorized) {
                            rateLimiter.recordPreAuthFailure(clientIp)
                        }
                        call.respondError(err)
                        return@onCall
                    },
                    ifRight = { it },
                )

            // 5. Post-auth per-endpoint rate limit strictly after credential verification succeeds.
            rateLimiter.checkPostAuthEndpoint(verified.endpoint.id).onLeft { err ->
                service.recordIngressMetric(verified.classifierTag, InboundWebhookRequestOutcome.RATE_LIMITED)
                call.respondError(err)
                return@onCall
            }

            call.attributes.put(VerifiedInboundWebhookKey, verified)
        }
    }

/**
 * Guards an inbound webhook ingress route with [AuthAccess.INBOUND_WEBHOOK] — never reading
 * `miru_session` cookies, Miru API keys, or relaxing under `AUTH_MODE=NONE`.
 *
 * Runs `Content-Encoding` defense (`415`), pre-auth per-IP rate limiting (`429`), single-pass
 * bounded raw-byte reading (`413`), constant-time credential verification (`401`), and post-auth
 * per-endpoint rate limiting (`429`) before invoking the leaf handler.
 */
fun Route.inboundWebhookApi(
    inboundWebhookService: InboundWebhookService,
    rateLimiter: InboundWebhookRateLimiter,
    trustProxyHeaders: Boolean = false,
    maxBodyBytes: Long = InboundWebhookService.MAX_RAW_BODY_BYTES,
    endpointIdParam: String = "endpointId",
    build: Route.() -> Unit,
): Route {
    val policy = RouteAuthPolicy(access = AuthAccess.INBOUND_WEBHOOK)
    val policyRoute = createChild(AuthPolicyRouteSelector(policy))
    policyRoute.attributes.put(RouteAuthPolicyKey, policy)
    policyRoute.install(InboundWebhookAuthPlugin) {
        this.service = inboundWebhookService
        this.rateLimiter = rateLimiter
        this.trustProxyHeaders = trustProxyHeaders
        this.maxBodyBytes = maxBodyBytes
        this.endpointIdParam = endpointIdParam
    }
    policyRoute.build()
    return policyRoute
}

internal fun hasUnsupportedContentEncoding(contentEncodingHeaders: List<String>): Boolean {
    if (contentEncodingHeaders.isEmpty()) return false
    for (raw in contentEncodingHeaders) {
        val tokens = raw.split(',').map { it.trim().lowercase(Locale.ROOT) }
        if (tokens.isEmpty() || tokens.any { it.isEmpty() || it != "identity" }) {
            return true
        }
    }
    return false
}

private fun extractRawHeaders(call: ApplicationCall): Map<String, List<String>> =
    buildMap {
        call.request.headers.forEach { name, values ->
            put(name, values.toList())
        }
    }

private suspend fun readBoundedRequestBytes(
    call: ApplicationCall,
    maxBodyBytes: Long,
): Either<MiruError, ByteArray> {
    val declaredLength = call.request.headers[HttpHeaders.ContentLength]?.trim()?.toLongOrNull()
    if (declaredLength != null && declaredLength > maxBodyBytes) {
        return Either.Left(inboundPayloadTooLargeError(maxBodyBytes))
    }
    val channel =
        try {
            call.receiveChannel()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (io: IOException) {
            return Either.Left(mapBodyReadFailure(io, maxBodyBytes))
        } catch (cause: Throwable) {
            if (findPayloadTooLargeCause(cause) != null) {
                return Either.Left(inboundPayloadTooLargeError(maxBodyBytes))
            }
            throw cause
        }
    return readBoundedChannel(channel, maxBodyBytes)
}

internal suspend fun readBoundedChannel(
    channel: ByteReadChannel,
    maxBodyBytes: Long,
): Either<MiruError, ByteArray> {
    val initialCapacity = minOf(maxBodyBytes, INITIAL_BODY_BUFFER_BYTES.toLong()).toInt().coerceAtLeast(0)
    val buffer = ByteArrayOutputStream(initialCapacity)
    val chunk = ByteArray(BODY_READ_CHUNK_BYTES)
    var total = 0L
    while (!channel.isClosedForRead) {
        val read =
            try {
                channel.readAvailable(chunk, 0, chunk.size)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (io: IOException) {
                return Either.Left(mapBodyReadFailure(io, maxBodyBytes))
            } catch (cause: Throwable) {
                if (findPayloadTooLargeCause(cause) != null) {
                    return Either.Left(inboundPayloadTooLargeError(maxBodyBytes))
                }
                throw cause
            }
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBodyBytes) {
            return Either.Left(inboundPayloadTooLargeError(maxBodyBytes))
        }
        buffer.write(chunk, 0, read)
    }
    channel.closedCause?.let { closedCause ->
        if (closedCause is CancellationException) throw closedCause
        return Either.Left(
            if (findPayloadTooLargeCause(closedCause) != null) {
                inboundPayloadTooLargeError(maxBodyBytes)
            } else {
                MiruError.ValidationError("Malformed or interrupted inbound webhook request body")
            },
        )
    }
    return Either.Right(buffer.toByteArray())
}

private fun mapBodyReadFailure(
    io: IOException,
    maxBodyBytes: Long,
): MiruError =
    if (findPayloadTooLargeCause(io) != null) {
        inboundPayloadTooLargeError(maxBodyBytes)
    } else {
        MiruError.ValidationError("Malformed or interrupted inbound webhook request body")
    }

private fun inboundPayloadTooLargeError(maxBodyBytes: Long): MiruError.PayloadTooLarge =
    MiruError.PayloadTooLarge(
        maxBytes = maxBodyBytes,
        message = "Inbound webhook body exceeds maximum allowed size of ${formatBinarySize(maxBodyBytes)}",
    )
