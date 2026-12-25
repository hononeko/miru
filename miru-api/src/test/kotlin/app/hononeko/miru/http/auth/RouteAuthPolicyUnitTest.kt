package app.hononeko.miru.http.auth

import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.http.RouteLeadershipPolicy
import app.hononeko.miru.http.followerSafe
import app.hononeko.miru.http.leaderOnly
import app.hononeko.miru.http.openApiRoutes
import app.hononeko.miru.http.walkLeafRoutes
import app.hononeko.miru.leadership.LeadershipState
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.server.testing.testApplication
import io.mockk.mockk

class RouteAuthPolicyUnitTest :
    FunSpec({
        test("fail-closed route-tree audit rejects unguarded HTTP and SSE /api routes and conflicting nested policies") {
            val authService = mockk<AuthService>(relaxed = true)

            // 1. Unguarded HTTP /api and /tautulli routes fail audit
            testApplication {
                application {
                    installMiruAuthForTests(authService)
                    routing {
                        get("/healthz") { call.respondText("ok") }
                        get("/api/v1/unguarded") { call.respondText("oops") }
                        get("/tautulli/{serverRef}/unguarded") { call.respondText("oops") }
                    }
                    val ex = shouldThrow<IllegalStateException> { verifyApiRouteAuthPolicies(this) }
                    ex.message shouldContain "GET /api/v1/unguarded"
                    ex.message shouldContain "GET /tautulli/{serverRef}/unguarded"
                    ex.message shouldContain "missing explicit RouteAuthPolicy"
                }
                startApplication()
            }

            // 2. Unguarded SSE /api route fails audit
            testApplication {
                application {
                    install(SSE)
                    installMiruAuthForTests(authService)
                    routing {
                        sse("/api/v1/unguarded/events") {}
                    }
                    val ex = shouldThrow<IllegalStateException> { verifyApiRouteAuthPolicies(this) }
                    ex.message shouldContain "/api/v1/unguarded/events"
                    ex.message shouldContain "missing explicit RouteAuthPolicy"
                }
                startApplication()
            }

            // 3. Conflicting/nested policies and misplaced requireFeatureFlag fail audit
            testApplication {
                application {
                    installMiruAuthForTests(authService)
                    routing {
                        requireAdmin {
                            route("/api/v1/nested") {
                                publicApi {
                                    get("/conflict") { call.respondText("bad") }
                                }
                            }
                        }
                        requireAuth {
                            requireAdmin {
                                get("/api/v1/double-wrapped") { call.respondText("bad") }
                            }
                        }
                        requireFeatureFlag(MiruFeature.SEERR_INTEGRATION) {
                            requireAdmin {
                                get("/api/v1/misordered-flag") { call.respondText("bad") }
                            }
                        }
                    }
                    val report = inspectApiRouteAuthPolicies(this)
                    report.auditedRoutes.shouldBeEmpty()
                    report.violations.map { "${it.method} ${it.path}" } shouldContain "GET /api/v1/nested/conflict"
                    report.violations.map { "${it.method} ${it.path}" } shouldContain "GET /api/v1/double-wrapped"
                    report.violations.map { "${it.method} ${it.path}" } shouldContain "GET /api/v1/misordered-flag"
                    val ex = shouldThrow<IllegalStateException> { verifyApiRouteAuthPolicies(this) }
                    ex.message shouldContain "conflicting/nested RouteAuthPolicy"
                    ex.message shouldContain "ADMIN -> PUBLIC"
                    ex.message shouldContain "AUTHENTICATED -> ADMIN"
                    ex.message shouldContain "requireFeatureFlag must be nested inside"
                }
                startApplication()
            }

            // 4. App with no RoutingRoot returns empty audit report cleanly
            testApplication {
                application {
                    inspectApiRouteAuthPolicies(this).let { report ->
                        report.auditedRoutes.shouldBeEmpty()
                        report.violations.shouldBeEmpty()
                    }
                }
                startApplication()
            }
        }

        test("fails fast when protected routes are registered without installMiruAuth, while plain publicApi needs no auth context") {
            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    routing {
                        openApiRoutes()
                    }
                    verifyApiRouteAuthPolicies(this).map { it.path } shouldContain "/api/v1/openapi.yaml"
                }
                client.get("/api/v1/openapi.yaml").status shouldBe HttpStatusCode.OK
            }

            testApplication {
                application {
                    routing {
                        shouldThrow<IllegalStateException> {
                            requireAuth {
                                get("/api/v1/missing-context") { call.respondText("never") }
                            }
                        }.message shouldContain "installMiruAuth"

                        shouldThrow<IllegalStateException> {
                            publicApi(AuthCapability.OIDC) {
                                get("/api/v1/missing-context-cap") { call.respondText("never") }
                            }
                        }.message shouldContain "installMiruAuth"
                    }
                }
                startApplication()
            }
        }

        test("fail-closed leadership policy audit rejects unmarked non-GET /api routes and conflicting nested policies") {
            val authService = mockk<AuthService>(relaxed = true)

            testApplication {
                application {
                    installMiruAuthForTests(authService)
                    routing {
                        requireAdmin {
                            get("/api/v1/test/read") { call.respondText("ok") }
                            post("/api/v1/test/unmarked-mutation") { call.respondText("bad") }
                            patch("/api/v1/test/unmarked-patch") { call.respondText("bad") }
                        }
                    }
                    val report = inspectApiRouteLeadershipPolicies(this)
                    report.auditedRoutes.shouldBeEmpty()
                    report.violations.map { "${it.method} ${it.path}" } shouldContain "POST /api/v1/test/unmarked-mutation"
                    report.violations.map { "${it.method} ${it.path}" } shouldContain "PATCH /api/v1/test/unmarked-patch"
                    val ex = shouldThrow<IllegalStateException> { verifyApiRouteLeadershipPolicies(this) }
                    ex.message shouldContain "POST /api/v1/test/unmarked-mutation"
                    ex.message shouldContain "missing explicit RouteLeadershipPolicy"
                }
                startApplication()
            }

            testApplication {
                application {
                    installMiruAuthForTests(authService)
                    routing {
                        requireAdmin {
                            leaderOnly(LeadershipState.ALWAYS_LEADER, detail = "leader only") {
                                followerSafe {
                                    post("/api/v1/test/conflicting") { call.respondText("bad") }
                                }
                            }
                        }
                    }
                    val ex = shouldThrow<IllegalStateException> { verifyApiRouteLeadershipPolicies(this) }
                    ex.message shouldContain "POST /api/v1/test/conflicting"
                    ex.message shouldContain "conflicting/nested RouteLeadershipPolicy"
                    ex.message shouldContain "LEADER_ONLY -> FOLLOWER_SAFE"
                }
                startApplication()
            }

            testApplication {
                application {
                    installMiruAuthForTests(authService)
                    routing {
                        publicApi {
                            followerSafe {
                                post("/api/v1/test/safe-post") { call.respondText("ok") }
                            }
                        }
                        requireAdmin {
                            leaderOnly(LeadershipState.ALWAYS_LEADER, detail = "leader only") {
                                post("/api/v1/test/leader-post") { call.respondText("ok") }
                            }
                        }
                    }
                    val audited = verifyApiRouteLeadershipPolicies(this).associateBy { "${it.method} ${it.path}" }
                    audited["POST /api/v1/test/safe-post"]?.policy shouldBe RouteLeadershipPolicy.FOLLOWER_SAFE
                    audited["POST /api/v1/test/leader-post"]?.policy shouldBe RouteLeadershipPolicy.LEADER_ONLY
                }
                startApplication()
            }
        }

        test("shared walkLeafRoutes traverses nested HTTP and SSE routes, accumulates state, and formats paths") {
            testApplication {
                application {
                    install(SSE)
                    routing {
                        get("/healthz") { call.respondText("ok") }
                        route("/api/v1") {
                            get("/items/{id}") { call.respondText("item") }
                            post("/items/{id}") { call.respondText("update") }
                            sse("/events") {}
                        }
                    }
                    val visited = mutableListOf<Triple<String, HttpMethod?, Boolean>>()
                    walkLeafRoutes(initialState = 0, advanceState = { depth, _ -> depth + 1 }) { leaf ->
                        visited += Triple(leaf.formatPath(), leaf.method, leaf.hasFirstConstantSegmentIn(setOf("api")))
                        leaf.state shouldBe leaf.segments.size + if (leaf.method != null) 2 else 1
                    }
                    visited shouldContainExactlyInAnyOrder
                        listOf(
                            Triple("/healthz", HttpMethod.Get, false),
                            Triple("/api/v1/items/{id}", HttpMethod.Get, true),
                            Triple("/api/v1/items/{id}", HttpMethod.Post, true),
                            Triple("/api/v1/events", HttpMethod.Get, true),
                        )
                }
                startApplication()
            }

            // Missing RoutingRoot returns cleanly with zero callbacks
            testApplication {
                application {
                    var count = 0
                    walkLeafRoutes { count += 1 }
                    count shouldBe 0
                }
                startApplication()
            }
        }
    })
