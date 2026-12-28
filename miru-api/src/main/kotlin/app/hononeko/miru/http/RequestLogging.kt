package app.hononeko.miru.http

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallSetup
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.application.install
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.util.AttributeKey

private const val NANOS_PER_MILLISECOND = 1_000_000L
private val RequestStartNanosKey = AttributeKey<Long>("miru.request.startNanos")

fun Application.installRequestLogging() {
    install(RequestLogging)
}

/**
 * Lightweight replacement for Ktor's `CallLogging` (avoids pulling in `org.fusesource.jansi` native libraries).
 * Skips `/healthz`, logs passing `/readyz` probes at DEBUG, and logs failing probes and all other requests at INFO.
 */
private val RequestLogging =
    createApplicationPlugin("RequestLogging") {
        val log = application.environment.log
        on(CallSetup) { call ->
            call.attributes.put(RequestStartNanosKey, System.nanoTime())
        }
        on(ResponseSent) { call ->
            if (call.request.path() == "/healthz") return@on
            if (call.isPassingReadinessProbe()) {
                if (log.isDebugEnabled) {
                    log.debug(requestLogLine(call))
                }
            } else if (log.isInfoEnabled) {
                log.info(requestLogLine(call))
            }
        }
    }

private fun ApplicationCall.isPassingReadinessProbe(): Boolean =
    request.httpMethod == HttpMethod.Get && request.path() == "/readyz" && response.status() == HttpStatusCode.OK

/**
 * Formats request logs with redirect targets stripped of query and fragment: those carry the OIDC `state` and
 * `nonce` on login and the ID token on logout. The request's own query string is never logged.
 */
private fun requestLogLine(call: ApplicationCall): String {
    val startNanos = call.attributes.getOrNull(RequestStartNanosKey)
    val elapsedMs = if (startNanos != null) (System.nanoTime() - startNanos) / NANOS_PER_MILLISECOND else 0L
    val status = call.response.status()?.toString() ?: "Unhandled"
    val request = "${call.request.httpMethod.value} - ${call.request.path()} in ${elapsedMs}ms"
    val target = call.response.headers[HttpHeaders.Location]?.substringBefore('?')?.substringBefore('#')?.takeIf { it.isNotEmpty() }
    return listOfNotNull("$status: $request", target).joinToString(" -> ")
}
