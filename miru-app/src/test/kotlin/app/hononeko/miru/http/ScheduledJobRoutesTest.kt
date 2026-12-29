package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.engine.ScheduledJobService
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.OperationsRouteDeps

private class ScheduledJobRoutesHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val scope: CoroutineScope,
    val authService: AuthService,
    val scheduledJobService: ScheduledJobService,
    val appConfig: AppConfig,
    val leadershipFlow: MutableStateFlow<Boolean>,
) : AutoCloseable {
    val leadershipState: LeadershipState =
        object : LeadershipState {
            override val isLeader: Boolean
                get() = leadershipFlow.value
            override val state: StateFlow<Boolean> = leadershipFlow.asStateFlow()
        }

    override fun close() {
        scope.cancel()
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createScheduledJobRoutesHarness(
    definitions: List<ScheduledJobDefinition>,
    isLeader: Boolean = true,
): ScheduledJobRoutesHarness {
    val dir = Files.createTempDirectory("miru-jobs-routes-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = "super-secret-session-signing-key-32-chars",
        )
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = ExposedUserRepository(handle),
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val service =
        ScheduledJobService(
            repository = ExposedScheduledJobRepository(handle),
            definitions = definitions,
            scope = scope,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )
    return ScheduledJobRoutesHarness(
        tempDir = dir,
        dbHandle = handle,
        scope = scope,
        authService = authService,
        scheduledJobService = service,
        appConfig = appConfig,
        leadershipFlow = MutableStateFlow(isLeader),
    )
}

class ScheduledJobRoutesTest :
    FunSpec({
        test("enforces 401/403 RBAC, lists jobs, updates schedule, triggers manual run, lists runs, and rejects invalid inputs") {
            val definitions =
                listOf(
                    ScheduledJobDefinition(
                        id = "session_cleanup",
                        name = "Auth Session Cleanup",
                        description = "Prunes expired sessions",
                        category = "maintenance",
                        defaultCron = "0 * * * *",
                        action = { "Removed 2 expired sessions".right() },
                    ),
                )
            createScheduledJobRoutesHarness(definitions).use { harness ->
                val adminSession = harness.authService.setupInitialAdmin("admin", "AdminPass123!").shouldBeRight().signedToken
                harness.authService
                    .createAccount(username = "viewer", password = "ViewerPass123!", role = MiruRole.USER)
                    .shouldBeRight()
                val viewerSession = harness.authService.login("viewer", "ViewerPass123!").shouldBeRight().signedToken

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations = OperationsRouteDeps(scheduledJobService = harness.scheduledJobService),
                        )
                    }

                    // 401 unauthenticated
                    client.get("/api/v1/admin/jobs").status shouldBe HttpStatusCode.Unauthorized

                    // 403 USER role
                    client.get("/api/v1/admin/jobs") {
                        cookie(SESSION_COOKIE_NAME, viewerSession)
                    }.status shouldBe HttpStatusCode.Forbidden

                    // 200 ADMIN list jobs
                    val listRes =
                        client.get("/api/v1/admin/jobs") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                        }
                    listRes.status shouldBe HttpStatusCode.OK
                    val jobsBody = MiruJson.decodeFromString<ScheduledJobsResponse>(listRes.bodyAsText())
                    jobsBody.jobs shouldHaveSize 1
                    jobsBody.jobs.single().id shouldBe "session_cleanup"
                    jobsBody.jobs.single().cronExpression shouldBe "0 * * * *"
                    jobsBody.jobs.single().runOnStartup shouldBe false
                    jobsBody.jobs.single().defaultRunOnStartup shouldBe false

                    // 400 invalid cron on PATCH
                    val badCron =
                        client.patch("/api/v1/admin/jobs/session_cleanup") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                            contentType(ContentType.Application.Json)
                            setBody("""{"cronExpression":"not-a-cron"}""")
                        }
                    badCron.status shouldBe HttpStatusCode.BadRequest
                    badCron.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    // 200 PATCH toggle, custom cron, and runOnStartup
                    val patchRes =
                        client.patch("/api/v1/admin/jobs/session_cleanup") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                            contentType(ContentType.Application.Json)
                            setBody("""{"enabled":false,"cronExpression":"*/15 * * * *","runOnStartup":true}""")
                        }
                    patchRes.status shouldBe HttpStatusCode.OK
                    val patched = MiruJson.decodeFromString<ScheduledJobDto>(patchRes.bodyAsText())
                    patched.enabled shouldBe false
                    patched.cronExpression shouldBe "*/15 * * * *"
                    patched.runOnStartup shouldBe true
                    patched.defaultRunOnStartup shouldBe false

                    // 200 PATCH empty cron resets to default
                    val resetRes =
                        client.patch("/api/v1/admin/jobs/session_cleanup") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                            contentType(ContentType.Application.Json)
                            setBody("""{"enabled":true,"cronExpression":"","runOnStartup":false}""")
                        }
                    resetRes.status shouldBe HttpStatusCode.OK
                    val reset = MiruJson.decodeFromString<ScheduledJobDto>(resetRes.bodyAsText())
                    reset.enabled shouldBe true
                    reset.cronExpression shouldBe "0 * * * *"
                    reset.runOnStartup shouldBe false

                    // 200 POST manual run
                    val runRes =
                        client.post("/api/v1/admin/jobs/session_cleanup/run") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                        }
                    runRes.status shouldBe HttpStatusCode.OK
                    val runDto = MiruJson.decodeFromString<ScheduledJobRunDto>(runRes.bodyAsText())
                    runDto.triggerType shouldBe "MANUAL"
                    runDto.status shouldBe "SUCCEEDED"
                    runDto.summary shouldBe "Removed 2 expired sessions"

                    // 200 GET runs + 400 invalid limit + 404 unknown job
                    val runsRes =
                        client.get("/api/v1/admin/jobs/session_cleanup/runs?limit=10") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                        }
                    runsRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<ScheduledJobRunsResponse>(runsRes.bodyAsText()).runs shouldHaveSize 1

                    client.get("/api/v1/admin/jobs/session_cleanup/runs?limit=0") {
                        cookie(SESSION_COOKIE_NAME, adminSession)
                    }.status shouldBe HttpStatusCode.BadRequest

                    client.get("/api/v1/admin/jobs/session_cleanup/runs?limit=abc") {
                        cookie(SESSION_COOKIE_NAME, adminSession)
                    }.status shouldBe HttpStatusCode.BadRequest

                    client.post("/api/v1/admin/jobs/nonexistent/run") {
                        cookie(SESSION_COOKIE_NAME, adminSession)
                    }.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("returns 409 Conflict when triggering an already-running job and 503 on standby follower") {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val definitions =
                listOf(
                    ScheduledJobDefinition(
                        id = "slow_job",
                        name = "Slow Job",
                        description = "Blocks",
                        category = "library",
                        defaultCron = "0 4 * * *",
                        action = {
                            started.complete(Unit)
                            release.await()
                            "Done".right()
                        },
                    ),
                )
            createScheduledJobRoutesHarness(definitions).use { harness ->
                val adminSession = harness.authService.setupInitialAdmin("admin", "AdminPass123!").shouldBeRight().signedToken

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations = OperationsRouteDeps(scheduledJobService = harness.scheduledJobService),
                        )
                    }

                    val firstRun =
                        async {
                            client.post("/api/v1/admin/jobs/slow_job/run") {
                                cookie(SESSION_COOKIE_NAME, adminSession)
                            }
                        }
                    withTimeout(5_000L) { started.await() }

                    val conflictRes =
                        client.post("/api/v1/admin/jobs/slow_job/run") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                        }
                    conflictRes.status shouldBe HttpStatusCode.Conflict
                    conflictRes.bodyAsText() shouldContain "already running"

                    release.complete(Unit)
                    firstRun.await().status shouldBe HttpStatusCode.OK

                    // Standby follower rejects PATCH & POST with 503 Service Unavailable, while GET still works
                    harness.leadershipFlow.value = false

                    client.get("/api/v1/admin/jobs") {
                        cookie(SESSION_COOKIE_NAME, adminSession)
                    }.status shouldBe HttpStatusCode.OK

                    client.patch("/api/v1/admin/jobs/slow_job") {
                        cookie(SESSION_COOKIE_NAME, adminSession)
                        contentType(ContentType.Application.Json)
                        setBody("""{"enabled":false}""")
                    }.status shouldBe HttpStatusCode.ServiceUnavailable

                    client.post("/api/v1/admin/jobs/slow_job/run") {
                        cookie(SESSION_COOKIE_NAME, adminSession)
                    }.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }
        }

        test("paginates job runs with cursor and rejects malformed cursors") {
            var counter = 0
            val definitions =
                listOf(
                    ScheduledJobDefinition(
                        id = "session_cleanup",
                        name = "Auth Session Cleanup",
                        description = "Prunes expired sessions",
                        category = "maintenance",
                        defaultCron = "0 * * * *",
                        action = {
                            counter += 1
                            "Run #$counter".right()
                        },
                    ),
                )
            createScheduledJobRoutesHarness(definitions).use { harness ->
                val adminSession = harness.authService.setupInitialAdmin("admin", "AdminPass123!").shouldBeRight().signedToken

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            serverOptions = HttpServerOptions(leadershipState = harness.leadershipState),
                            auth = AuthRouteDeps(authService = harness.authService),
                            operations = OperationsRouteDeps(scheduledJobService = harness.scheduledJobService),
                        )
                    }

                    repeat(5) {
                        client.post("/api/v1/admin/jobs/session_cleanup/run") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                        }.status shouldBe HttpStatusCode.OK
                    }

                    val collectedIds = mutableListOf<String>()
                    var cursor: String? = null
                    var pages = 0

                    do {
                        val url =
                            if (cursor == null) {
                                "/api/v1/admin/jobs/session_cleanup/runs?limit=2"
                            } else {
                                "/api/v1/admin/jobs/session_cleanup/runs?limit=2&cursor=$cursor"
                            }
                        val res =
                            client.get(url) {
                                cookie(SESSION_COOKIE_NAME, adminSession)
                            }
                        res.status shouldBe HttpStatusCode.OK
                        val page = MiruJson.decodeFromString<ScheduledJobRunsResponse>(res.bodyAsText())
                        pages += 1
                        collectedIds.addAll(page.runs.map { it.id })
                        if (pages < 3) {
                            page.runs shouldHaveSize 2
                            page.hasMore shouldBe true
                            cursor = page.nextCursor.shouldNotBeNull()
                        } else {
                            page.runs shouldHaveSize 1
                            page.hasMore shouldBe false
                            page.nextCursor.shouldBeNull()
                            cursor = null
                        }
                    } while (cursor != null)

                    pages shouldBe 3
                    collectedIds.distinct() shouldHaveSize 5

                    // Malformed cursor returns 400 Problem Details
                    val badCursor =
                        client.get("/api/v1/admin/jobs/session_cleanup/runs?cursor=not-valid-cursor") {
                            cookie(SESSION_COOKIE_NAME, adminSession)
                        }
                    badCursor.status shouldBe HttpStatusCode.BadRequest
                    badCursor.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                    badCursor.bodyAsText() shouldContain "cursor"
                }
            }
        }
    })
