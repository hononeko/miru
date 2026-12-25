package app.hononeko.miru.http

import app.hononeko.miru.http.auth.publicApi
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.health.HealthResponse
import app.hononeko.miru.health.ReadinessService
import app.hononeko.miru.service.ReleaseCheckService
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

private val yamlContentType = ContentType("application", "yaml")

fun Route.healthRoutes(
    readinessService: ReadinessService,
    appVersion: String,
) {
    get("/healthz") {
        call.respond(
            HttpStatusCode.OK,
            HealthResponse(
                status = "ok",
                service = "miru",
                version = appVersion,
            ),
        )
    }

    get("/readyz") {
        val (ready, response) = readinessService.evaluate()
        val status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
        call.respond(status, response)
    }
}

fun Route.openApiRoutes(specResourcePath: String = "openapi/openapi.yaml") {
    publicApi {
        get("/api/v1/openapi.yaml") {
            val spec =
                Thread.currentThread()
                    .contextClassLoader
                    .getResourceAsStream(specResourcePath)
                    ?.bufferedReader()
                    ?.use { it.readText() }

            if (spec == null) {
                call.respondError(MiruError.NotFound(resource = "OpenAPI specification"))
                return@get
            }

            call.respondText(
                text = spec,
                contentType = yamlContentType,
                status = HttpStatusCode.OK,
            )
        }
    }
}

fun Route.systemCapabilitiesRoutes(enabledFeatures: Set<MiruFeature>) {
    val response = enabledFeatures.toSystemCapabilitiesResponse()
    requireAuth {
        get("/api/v1/system/capabilities") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(HttpStatusCode.OK, response)
        }
    }
}

fun Route.systemUpdateRoutes(releaseCheckService: ReleaseCheckService) {
    requireAdmin {
        get("/api/v1/admin/system/update") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondEither(releaseCheckService.getUpdateStatus().map { it.toResponse() })
        }
    }
}
