package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SecurityConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.config.WebPushConfig
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.miruModule
import app.hononeko.miru.notification.NotificationRoutingOutcome
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.engine.WebPushCrypto
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedAccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedNotificationPolicyRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebPushRepository
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.model.ScheduledJobRunStatus
import app.hononeko.miru.persistence.model.ScheduledJobTriggerType
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.StreamingRouteDeps
import app.hononeko.miru.runtime.createAutomatedJobFailureNotifier
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.service.AccountNotificationPreferencesService
import app.hononeko.miru.service.NotificationCapabilityContext
import app.hononeko.miru.service.NotificationPolicyService
import app.hononeko.miru.service.WebPushService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

class NotificationRoutesTest :
    FunSpec({
        var tempDir: Path? = null
        var dbHandle: DatabaseHandle? = null

        beforeEach {
            val dir = Files.createTempDirectory("miru-notif-routes-")
            tempDir = dir
            dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
        }

        afterEach {
            dbHandle?.close()
            dbHandle = null
            tempDir?.toFile()?.deleteRecursively()
            tempDir = null
        }

        test(
            "serves admin policy and account preferences routes with RBAC, leaderOnly/followerSafe, " +
                "409 conflicts, and WebPush disabledReason",
        ) {
            val handle = checkNotNull(dbHandle)
            val sessionSecret = TestCredentials.sessionSecret()
            val encryptionKey = TestCredentials.encryptionKey()
            val accountRepo = ExposedAuthAccountRepository(handle)
            val authService =
                AuthService(
                    accountRepository = accountRepo,
                    sessionRepository = ExposedAuthSessionRepository(handle),
                    apiKeyRepository = ExposedApiKeyRepository(handle),
                    userRepository = ExposedUserRepository(handle),
                    authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = sessionSecret),
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
                )
            val adminLogin = authService.setupInitialAdmin("admin", TestCredentials.password()).shouldBeRight()
            val viewerPassword = TestCredentials.password()
            val viewerAccount = authService.createAccount("viewer", viewerPassword, role = MiruRole.USER).shouldBeRight()
            val viewerLogin = authService.login(viewerAccount.account.username, viewerPassword).shouldBeRight()

            val policyRepo = ExposedNotificationPolicyRepository(handle)
            val prefsRepo = ExposedAccountNotificationPreferencesRepository(handle)
            val webPushService =
                WebPushService(
                    repository = ExposedWebPushRepository(handle),
                    config = WebPushConfig(enabled = true),
                    encryptionKey = encryptionKey,
                    isWebPushPolicyEnabled = { policyRepo.getPolicySnapshot().map { it.webPushEnabled } },
                )
            val capability = NotificationCapabilityContext(isSqliteBackupsSupported = true)
            val policyService = NotificationPolicyService(policyRepo, capability, webPushService)
            val prefsService = AccountNotificationPreferencesService(policyRepo, prefsRepo, capability, webPushService)
            val leadership = MutableLeadershipState(initialLeader = true)
            val config =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = sessionSecret),
                    security = SecurityConfig(encryptionKey = encryptionKey),
                    webPush = WebPushConfig(enabled = true),
                )

            // Register one push subscription while enabled
            val p256dh = WebPushCrypto.generateVapidKeyPair().publicKeyBase64Url
            val authSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16) { (it + 5).toByte() })
            webPushService.subscribe(viewerLogin.principal, "https://fcm.googleapis.com/fcm/send/route-test", p256dh, authSecret)
                .shouldBeRight()

            testApplication {
                application {
                    miruModule(
                        config = config,
                        serverOptions = HttpServerOptions(manageRealtimeLifecycle = false, leadershipState = leadership),
                        auth = AuthRouteDeps(authService = authService),
                        streaming =
                            StreamingRouteDeps(
                                webPushService = webPushService,
                                notificationPolicyService = policyService,
                                accountNotificationPreferencesService = prefsService,
                            ),
                    )
                }

                // Unauthenticated rejected
                client.get("/api/v1/admin/notifications/policy").status shouldBe HttpStatusCode.Unauthorized
                client.get("/api/v1/auth/me/notifications/preferences").status shouldBe HttpStatusCode.Unauthorized

                // USER forbidden on admin policy; admin GET and viewer GET succeed
                client.get("/api/v1/admin/notifications/policy") {
                    cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                }.status shouldBe HttpStatusCode.Forbidden
                client.get("/api/v1/admin/notifications/policy") {
                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                }.status shouldBe HttpStatusCode.OK
                client.get("/api/v1/auth/me/notifications/preferences") {
                    cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                }.status shouldBe HttpStatusCode.OK

                // Admin disables Web Push and lowers media_requests_available to in_app
                val updatePolicyRes =
                    client.put("/api/v1/admin/notifications/policy") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"webPushEnabled":false,"topics":{"media_requests_available":"in_app"}}""")
                    }
                updatePolicyRes.status shouldBe HttpStatusCode.OK
                val parsedPolicy = MiruJson.decodeFromString<AdminNotificationPolicyResponse>(updatePolicyRes.bodyAsText())
                parsedPolicy.webPush.disabledReason shouldBe "admin_policy_disabled"
                parsedPolicy.hasCustomizations shouldBe true

                // WebPushConfigResponse reports disabledReason while still returning existing subscriptions
                val pushCfgRes =
                    client.get("/api/v1/auth/me/push-subscriptions") {
                        cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                    }
                pushCfgRes.status shouldBe HttpStatusCode.OK
                val pushCfg = MiruJson.decodeFromString<WebPushConfigResponse>(pushCfgRes.bodyAsText())
                pushCfg.enabled shouldBe false
                pushCfg.disabledReason shouldBe "admin_policy_disabled"
                pushCfg.subscriptions shouldHaveSize 1

                // WebPush /test returns clear 409 Conflict when dispatcher is absent
                val testPushRes =
                    client.post("/api/v1/auth/me/push-subscriptions/test") {
                        cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }
                testPushRes.status shouldBe HttpStatusCode.Conflict
                testPushRes.bodyAsText() shouldContain "notification policy"

                // Stale preference update above ceiling returns 409 Conflict
                val conflictRes =
                    client.put("/api/v1/auth/me/notifications/preferences") {
                        cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"topics":{"media_requests_available":"in_app_and_push"}}""")
                    }
                conflictRes.status shouldBe HttpStatusCode.Conflict

                // Standby follower rejects admin policy mutations (503) but allows personal preference writes (200)
                leadership.setLeader(false)
                client.put("/api/v1/admin/notifications/policy") {
                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                    contentType(ContentType.Application.Json)
                    setBody("""{"webPushEnabled":true}""")
                }.status shouldBe HttpStatusCode.ServiceUnavailable
                client.post("/api/v1/admin/notifications/policy/reset") {
                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                }.status shouldBe HttpStatusCode.ServiceUnavailable

                val followerPrefPut =
                    client.put("/api/v1/auth/me/notifications/preferences") {
                        cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"topics":{"media_requests_available":"in_app"}}""")
                    }
                followerPrefPut.status shouldBe HttpStatusCode.OK
                val parsedPrefs = MiruJson.decodeFromString<AccountNotificationPreferencesResponse>(followerPrefPut.bodyAsText())
                parsedPrefs.topics.map { it.topic } shouldContainExactly listOf("media_requests_available")
                parsedPrefs.hasCustomizations shouldBe true

                val followerPrefReset =
                    client.post("/api/v1/auth/me/notifications/preferences/reset") {
                        cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                    }
                followerPrefReset.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<AccountNotificationPreferencesResponse>(followerPrefReset.bodyAsText())
                    .hasCustomizations shouldBe false

                // Restore leadership and reset policy
                leadership.setLeader(true)
                val resetRes =
                    client.post("/api/v1/admin/notifications/policy/reset") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                    }
                resetRes.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<AdminNotificationPolicyResponse>(resetRes.bodyAsText())
                    .webPush.effectiveEnabled shouldBe true
            }
        }

        test("records miru_user_notifications_routed_total and dispatches automated job failure alerts only to active admins") {
            val telemetry = MiruMetricsTelemetry()
            telemetry.notificationRoutingMetricsListener().onRouted(
                NotificationTopic.MEDIA_REQUESTS_PENDING,
                NotificationRoutingOutcome.SUPPRESSED_PREFERENCE,
            )
            val scraped = telemetry.registry.scrape()
            scraped shouldContain
                """miru_user_notifications_routed_total{outcome="suppressed_preference",topic="media_requests_pending"} 1.0"""

            val handle = checkNotNull(dbHandle)
            val accountRepo = ExposedAuthAccountRepository(handle)
            val authService =
                AuthService(
                    accountRepository = accountRepo,
                    sessionRepository = ExposedAuthSessionRepository(handle),
                    apiKeyRepository = ExposedApiKeyRepository(handle),
                    userRepository = ExposedUserRepository(handle),
                    authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = TestCredentials.sessionSecret()),
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
                )
            val adminLogin = authService.setupInitialAdmin("admin", TestCredentials.password()).shouldBeRight()
            authService.createAccount("viewer", TestCredentials.password(), role = MiruRole.USER).shouldBeRight()
            val emitted = mutableListOf<UserNotification>()
            val notifier =
                createAutomatedJobFailureNotifier(
                    authAccountRepository = accountRepo,
                    userNotificationEmitter = UserNotificationEmitter { emitted += it },
                )

            val backupDef =
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.DATABASE_BACKUP,
                    name = "Automatic Database Backup",
                    description = "desc",
                    category = "maintenance",
                    defaultCron = "0 3 * * *",
                )
            val syncDef =
                ScheduledJobDefinition(
                    id = BuiltInScheduledJobs.MEDIA_REQUESTS_SYNC,
                    name = "Media Requests Sync",
                    description = "desc",
                    category = "sync",
                    defaultCron = "*/10 * * * *",
                )
            val run =
                ScheduledJobRunRecord(
                    id = "run-1",
                    jobId = backupDef.id,
                    triggerType = ScheduledJobTriggerType.CRON,
                    startedAtMs = 1_000L,
                    finishedAtMs = 2_000L,
                    status = ScheduledJobRunStatus.FAILED,
                    errorDetail = "disk full",
                )
            notifier(backupDef, run)
            notifier(syncDef, run.copy(id = "run-2", jobId = syncDef.id))

            emitted shouldHaveSize 2
            emitted.map { it.targetAccountId }.toSet() shouldBe setOf(adminLogin.principal.accountId)
            emitted[0].kind shouldBe UserNotificationKind.BACKUP_FAILED
            emitted[0].topic shouldBe NotificationTopic.BACKUPS_FAILED
            emitted[0].actionHref shouldBe "/admin#backups"
            emitted[0].inlineScope shouldBe "admin:backups"
            emitted[1].kind shouldBe UserNotificationKind.SCHEDULED_JOB_FAILED
            emitted[1].topic shouldBe NotificationTopic.SCHEDULED_TASKS_FAILED
            emitted[1].actionHref shouldBe "/admin#tasks"
            emitted[1].inlineScope shouldBe "admin:tasks"
        }
    })
