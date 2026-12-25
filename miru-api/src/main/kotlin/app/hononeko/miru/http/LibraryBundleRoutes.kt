package app.hononeko.miru.http

import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.service.LibraryBundleService
import arrow.core.raise.either
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route

fun Route.libraryBundleRoutes(
    libraryBundleService: LibraryBundleService,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    route("/api/v1/admin/library-bundles") {
        requireAdmin {
            get {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        call.requireMiruPrincipal().map {}.bind()
                        AdminLibraryBundlesResponse(
                            bundles = libraryBundleService.listBundles().bind().map { it.toDto() },
                        )
                    }
                call.respondEither(result)
            }

            get("/suggestions") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val result =
                    either {
                        call.requireMiruPrincipal().map {}.bind()
                        AdminLibraryBundleSuggestionsResponse(
                            suggestions = libraryBundleService.suggestBundles().bind().map { it.toDto() },
                        )
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = "Creating a library bundle is temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                post {
                    val request = call.receive<CreateLibraryBundleRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            libraryBundleService
                                .createBundle(
                                    principal = principal,
                                    rawName = request.name,
                                    rawMembers = request.members.map { it.toRecord() },
                                ).bind()
                                .toDto()
                        }
                    call.respondEither(result, successStatus = HttpStatusCode.Created)
                }
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = "Updating a library bundle is temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                patch("/{id}") {
                    val request = call.receive<UpdateLibraryBundleRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            libraryBundleService
                                .updateBundle(
                                    principal = principal,
                                    bundleId = call.parameters["id"].orEmpty(),
                                    rawName = request.name,
                                    rawMembers = request.members?.map { it.toRecord() },
                                ).bind()
                                .toDto()
                        }
                    call.respondEither(result)
                }
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = "Deleting a library bundle is temporarily unavailable while this instance is standing by " +
                    "during a rolling update; please retry shortly.",
            ) {
                delete("/{id}") {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            libraryBundleService
                                .deleteBundle(
                                    principal = principal,
                                    bundleId = call.parameters["id"].orEmpty(),
                                ).bind()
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
