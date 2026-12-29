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
import app.hononeko.miru.miruModule
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.engine.WebPushCrypto
import app.hononeko.miru.notification.engine.WebPushHttpRequest
import app.hononeko.miru.notification.delivery.OkHttpWebPushHttpPoster
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.ExposedWebPushRepository
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.StreamingRouteDeps
import app.hononeko.miru.service.WebPushService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.cookie
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

class WebPushRoutesTest :
    FunSpec({
        val base64Url = Base64.getUrlEncoder().withoutPadding()
        var tempDir: Path? = null
        var dbHandle: DatabaseHandle? = null

        beforeEach {
            val dir = Files.createTempDirectory("miru-webpush-routes-")
            tempDir = dir
            dbHandle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
        }

        afterEach {
            dbHandle?.close()
            dbHandle = null
            tempDir?.toFile()?.deleteRecursively()
            tempDir = null
        }

        test("provisions VAPID key, registers/lists/deletes interactive subscriptions, enforces SSRF & RBAC isolation") {
            val handle = checkNotNull(dbHandle)
            val sessionSecret = TestCredentials.sessionSecret()
            val encryptionKey = TestCredentials.encryptionKey()
            val authService =
                AuthService(
                    accountRepository = ExposedAuthAccountRepository(handle),
                    sessionRepository = ExposedAuthSessionRepository(handle),
                    apiKeyRepository = ExposedApiKeyRepository(handle),
                    userRepository = ExposedUserRepository(handle),
                    authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = sessionSecret),
                    passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
                )
            val adminLogin = authService.setupInitialAdmin("admin", TestCredentials.password()).shouldBeRight()
            val viewerPassword = TestCredentials.password()
            val viewerAccount =
                authService
                    .createAccount(
                        username = "viewer",
                        password = viewerPassword,
                        role = MiruRole.USER,
                    ).shouldBeRight()
            val viewerLogin =
                authService.login(viewerAccount.account.username, viewerPassword).shouldBeRight()
            val createdApiKey =
                authService.createApiKey(accountId = adminLogin.principal.accountId, name = "ci-key", role = MiruRole.ADMIN).shouldBeRight()

            val webPushService =
                WebPushService(
                    repository = ExposedWebPushRepository(handle),
                    config = WebPushConfig(enabled = true),
                    encryptionKey = encryptionKey,
                )
            val config =
                AppConfig(
                    server = ServerConfig(host = "127.0.0.1", port = 8080),
                    database = DatabaseConfig.Sqlite(":memory:"),
                    session = SessionConfig(),
                    auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = sessionSecret),
                    security = SecurityConfig(encryptionKey = encryptionKey),
                    webPush = WebPushConfig(enabled = true),
                )

            val p256dh = WebPushCrypto.generateVapidKeyPair().publicKeyBase64Url
            val authSecret = base64Url.encodeToString(ByteArray(16) { (it + 3).toByte() })

            testApplication {
                application {
                    miruModule(
                        config = config,
                        serverOptions = HttpServerOptions(manageRealtimeLifecycle = false),
                        auth = AuthRouteDeps(authService = authService),
                        streaming =
                            StreamingRouteDeps(
                                userNotificationBus = UserNotificationBus(),
                                webPushService = webPushService,
                            ),
                    )
                }

                // Unauthenticated callers are rejected
                client.get("/api/v1/auth/me/push-subscriptions").status shouldBe HttpStatusCode.Unauthorized

                // Interactive session retrieves provisioned VAPID public key
                val configRes =
                    client.get("/api/v1/auth/me/push-subscriptions") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                    }
                configRes.status shouldBe HttpStatusCode.OK
                val parsedConfig = MiruJson.decodeFromString<WebPushConfigResponse>(configRes.bodyAsText())
                parsedConfig.enabled shouldBe true
                parsedConfig.vapidPublicKey.shouldNotBeNull()
                parsedConfig.subscriptions.shouldBeEmpty()

                // API key cannot subscribe to interactive browser push
                val apiKeySubRes =
                    client.post("/api/v1/auth/me/push-subscriptions") {
                        header("X-Api-Key", createdApiKey.rawKey)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                SubscribeWebPushRequest(
                                    endpoint = "https://push.example/api-device",
                                    keys = WebPushSubscriptionKeysDto(p256dh = p256dh, auth = authSecret),
                                ),
                            ),
                        )
                    }
                apiKeySubRes.status shouldBe HttpStatusCode.Forbidden

                // SSRF / insecure endpoint rejected with 400
                val badEndpointRes =
                    client.post("/api/v1/auth/me/push-subscriptions") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                SubscribeWebPushRequest(
                                    endpoint = "http://127.0.0.1:9999/push",
                                    keys = WebPushSubscriptionKeysDto(p256dh = p256dh, auth = authSecret),
                                ),
                            ),
                        )
                    }
                badEndpointRes.status shouldBe HttpStatusCode.BadRequest

                // Valid subscription succeeds
                val subRes =
                    client.post("/api/v1/auth/me/push-subscriptions") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                SubscribeWebPushRequest(
                                    endpoint = "https://fcm.googleapis.com/fcm/send/demo-token-1",
                                    keys = WebPushSubscriptionKeysDto(p256dh = p256dh, auth = authSecret),
                                ),
                            ),
                        )
                    }
                subRes.status shouldBe HttpStatusCode.OK
                val createdSub = MiruJson.decodeFromString<WebPushSubscriptionDto>(subRes.bodyAsText())

                // Another user cannot delete admin's subscription
                val crossDeleteRes =
                    client.delete("/api/v1/auth/me/push-subscriptions/${createdSub.id}") {
                        cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken)
                    }
                crossDeleteRes.status shouldBe HttpStatusCode.NotFound

                // Unsubscribe by endpoint succeeds
                val unsubRes =
                    client.post("/api/v1/auth/me/push-subscriptions/unsubscribe") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                UnsubscribeWebPushRequest(endpoint = "https://fcm.googleapis.com/fcm/send/demo-token-1"),
                            ),
                        )
                    }
                unsubRes.status shouldBe HttpStatusCode.NoContent

                // Re-subscribe and delete by ID
                val sub2Res =
                    client.post("/api/v1/auth/me/push-subscriptions") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                SubscribeWebPushRequest(
                                    endpoint = "https://fcm.googleapis.com/fcm/send/demo-token-2",
                                    keys = WebPushSubscriptionKeysDto(p256dh = p256dh, auth = authSecret),
                                ),
                            ),
                        )
                    }
                val sub2 = MiruJson.decodeFromString<WebPushSubscriptionDto>(sub2Res.bodyAsText())
                val listAfter =
                    MiruJson.decodeFromString<WebPushConfigResponse>(
                        client
                            .get("/api/v1/auth/me/push-subscriptions") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                    )
                listAfter.subscriptions shouldHaveSize 1
                listAfter.subscriptions.single().id shouldBe sub2.id

                val deleteByIdRes =
                    client.delete("/api/v1/auth/me/push-subscriptions/${sub2.id}") {
                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                    }
                deleteByIdRes.status shouldBe HttpStatusCode.NoContent
            }
        }

        test("OkHttpWebPushHttpPoster rejects non-HTTPS URLs, empty pinned lists, and loopback under PUBLIC_ONLY") {
            OkHttpWebPushHttpPoster().use { poster ->
                shouldThrow<IOException> {
                    poster.post(
                        WebPushHttpRequest(
                            endpointUrl = "http://push.example/send",
                            encryptedBody = byteArrayOf(1, 2, 3),
                            authorizationHeader = "vapid t=a.b.c, k=d",
                        ),
                        pinnedAddresses = emptyList(),
                    )
                }
                shouldThrow<IOException> {
                    poster.post(
                        WebPushHttpRequest(
                            endpointUrl = "https://push.example/send",
                            encryptedBody = byteArrayOf(1, 2, 3),
                            authorizationHeader = "vapid t=a.b.c, k=d",
                        ),
                        pinnedAddresses = emptyList(),
                    )
                }
                shouldThrow<IOException> {
                    poster.post(
                        WebPushHttpRequest(
                            endpointUrl = "https://push.example/send",
                            encryptedBody = byteArrayOf(1, 2, 3),
                            authorizationHeader = "vapid t=a.b.c, k=d",
                        ),
                        pinnedAddresses = listOf(java.net.InetAddress.getLoopbackAddress()),
                    )
                }
            }
        }
    })
