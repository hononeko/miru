package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_MAX_DEVICE_NAME_LENGTH
import app.hononeko.miru.adapter.SiloDeviceLoginCapability
import app.hononeko.miru.adapter.SiloDeviceLoginPollOutcome
import app.hononeko.miru.adapter.SiloDeviceSessionBinding
import app.hononeko.miru.adapter.SiloProfilesOutcome
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

class SiloDeviceLoginClientTest :
    FunSpec({
        val baseUrl = "https://silo.example.test"
        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        val problemHeaders = headersOf(HttpHeaders.ContentType, "application/problem+json")
        val fixedNowMs = Instant.parse("2027-01-02T10:30:00Z").toEpochMilli()

        fun createClient(
            engine: MockEngine,
            pinnedBaseUrl: String? = null,
            clock: () -> Long = { fixedNowMs },
        ): SiloDeviceLoginClient =
            SiloDeviceLoginClient(
                httpClient =
                    createSiloHttpClient(
                        engine = engine,
                        allowedOrigins = pinnedBaseUrl?.let(::siloAllowedRestOrigins),
                    ),
                clock = clock,
            )

        test("getCapability parses available, not_configured, and 404 fallback responses") {
            var mode = "available"
            val client =
                createClient(
                    MockEngine { req ->
                        req.method shouldBe HttpMethod.Get
                        req.url.encodedPath shouldBe "/api/v2/auth/device/capability"
                        req.headers[HttpHeaders.Authorization].shouldBeNull()
                        when (mode) {
                            "available" ->
                                respond(
                                    """
                                    {
                                      "state": "available",
                                      "remote_playback_handoff": true,
                                      "jellyfin_quick_connect": false,
                                      "protocol_versions": [1, 2],
                                      "cancel": true,
                                      "opened_signal": true,
                                      "session_binding": true,
                                      "preapprove": true
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "not_configured" ->
                                respond(
                                    """
                                    {
                                      "state": "not_configured",
                                      "remote_playback_handoff": false,
                                      "jellyfin_quick_connect": false,
                                      "protocol_versions": [],
                                      "cancel": false,
                                      "opened_signal": false,
                                      "session_binding": false,
                                      "preapprove": false
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "404" -> respond("Not found", HttpStatusCode.NotFound)
                            else -> respond("Internal Server Error", HttpStatusCode.InternalServerError)
                        }
                    },
                )

            val available = client.getCapability("$baseUrl/").shouldBeRight()
            assertSoftly(available) {
                state shouldBe SiloDeviceLoginCapability.STATE_AVAILABLE
                isAvailable.shouldBeTrue()
                cancel.shouldBeTrue()
                openedSignal.shouldBeTrue()
                sessionBinding.shouldBeTrue()
                remotePlaybackHandoff.shouldBeTrue()
                jellyfinQuickConnect.shouldBeFalse()
                protocolVersions shouldContainExactly listOf(1, 2)
                preapprove.shouldBeTrue()
            }

            mode = "not_configured"
            val notConfigured = client.getCapability(baseUrl).shouldBeRight()
            assertSoftly(notConfigured) {
                state shouldBe SiloDeviceLoginCapability.STATE_NOT_CONFIGURED
                isAvailable.shouldBeFalse()
                cancel.shouldBeFalse()
                openedSignal.shouldBeFalse()
                sessionBinding.shouldBeFalse()
            }

            mode = "404"
            val fallback = client.getCapability(baseUrl).shouldBeRight()
            fallback shouldBe SiloDeviceLoginCapability.NOT_CONFIGURED
            fallback.isAvailable.shouldBeFalse()

            mode = "500"
            val err = client.getCapability(baseUrl).shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.reason shouldBe UpstreamFailureReason.SERVER_ERROR
            err.httpStatusCode shouldBe 500
        }

        test("startDeviceLogin accepts 201 Created, clamps device_name, includes/omits binding, and validates response") {
            val capturedBodies = mutableListOf<String>()
            val binding = SiloDeviceSessionBinding.generate()
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "start-device-code")
            var responseMode = "created-with-expires-at"

            val client =
                createClient(
                    MockEngine { req ->
                        req.method shouldBe HttpMethod.Post
                        req.url.encodedPath shouldBe "/api/v2/auth/device/start"
                        req.headers[HttpHeaders.Authorization].shouldBeNull()
                        capturedBodies += (req.body as TextContent).text
                        when (responseMode) {
                            "created-with-expires-at" ->
                                respond(
                                    """
                                    {
                                      "device_code": "$deviceCode",
                                      "user_code": "ABCD-EFGH",
                                      "match_code": "7788",
                                      "verification_uri": "$baseUrl/activate",
                                      "verification_uri_complete": "$baseUrl/activate?user_code=ABCD-EFGH",
                                      "expires_at": "2027-01-02T10:40:00Z",
                                      "expires_in": 600,
                                      "interval": 5,
                                      "device_name": "Miru",
                                      "device_platform": "web",
                                      "client_purpose": "device_login",
                                      "temporary": false
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.Created,
                                    jsonHeaders,
                                )

                            "expires-in-fallback" ->
                                respond(
                                    """
                                    {
                                      "device_code": "$deviceCode",
                                      "user_code": "JKLM-NPQR",
                                      "verification_uri": "$baseUrl/activate",
                                      "expires_in": 300,
                                      "interval": 4
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.Created,
                                    jsonHeaders,
                                )

                            else ->
                                respond(
                                    """{"user_code":"ONLY-USER"}""",
                                    HttpStatusCode.Created,
                                    jsonHeaders,
                                )
                        }
                    },
                )

            val longDeviceName = "Miru-" + "x".repeat(150)
            val startedBound =
                client
                    .startDeviceLogin(
                        baseUrl = baseUrl,
                        deviceName = longDeviceName,
                        binding = binding.binding,
                    ).shouldBeRight()

            val boundJson = Json.parseToJsonElement(capturedBodies[0]).jsonObject
            boundJson["device_name"]?.jsonPrimitive?.content?.length shouldBe SILO_DEVICE_LOGIN_MAX_DEVICE_NAME_LENGTH
            boundJson["device_platform"]?.jsonPrimitive?.content shouldBe "web"
            boundJson["client_purpose"]?.jsonPrimitive?.content shouldBe "device_login"
            boundJson["temporary"]?.jsonPrimitive?.boolean shouldBe false
            boundJson["binding"]?.jsonPrimitive?.content shouldBe binding.binding

            assertSoftly(startedBound) {
                this.deviceCode shouldBe deviceCode
                userCode shouldBe "ABCD-EFGH"
                matchCode shouldBe "7788"
                verificationUri shouldBe "$baseUrl/activate"
                verificationUriComplete shouldBe "$baseUrl/activate?user_code=ABCD-EFGH"
                expiresAtMs shouldBe Instant.parse("2027-01-02T10:40:00Z").toEpochMilli()
                pollIntervalSeconds shouldBe 5
            }

            // When binding is null, binding key must be omitted from JSON (Silo rejects "" with 422)
            responseMode = "expires-in-fallback"
            val startedUnbound =
                client
                    .startDeviceLogin(
                        baseUrl = baseUrl,
                        deviceName = "   ",
                        binding = null,
                    ).shouldBeRight()

            val unboundJson = Json.parseToJsonElement(capturedBodies[1]).jsonObject
            unboundJson["device_name"]?.jsonPrimitive?.content shouldBe "Miru"
            ("binding" in unboundJson).shouldBeFalse()
            startedUnbound.expiresAtMs shouldBe (fixedNowMs + 300_000L)
            startedUnbound.pollIntervalSeconds shouldBe 4

            // Missing required device_code fails with INVALID_RESPONSE
            responseMode = "missing-fields"
            val missingErr =
                client
                    .startDeviceLogin(baseUrl = baseUrl, deviceName = "Miru")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            missingErr.reason shouldBe UpstreamFailureReason.INVALID_RESPONSE
        }

        test("pollDeviceLogin handles all statuses, 404 Expired, 403 binding mismatch, and binding_secret inclusion/omission") {
            val capturedBodies = mutableListOf<String>()
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "poll-device-code")
            val binding = SiloDeviceSessionBinding.generate()
            val accessToken = TestCredentials.token(prefix = "acc", seed = "poll-access-token")
            val refreshToken = TestCredentials.token(prefix = "ref", seed = "poll-refresh-token")
            val profileToken = TestCredentials.token(prefix = "prof", seed = "poll-profile-token")
            var phase = "pending-opened"

            val client =
                createClient(
                    MockEngine { req ->
                        req.method shouldBe HttpMethod.Post
                        req.url.encodedPath shouldBe "/api/v2/auth/device/poll"
                        capturedBodies += (req.body as TextContent).text
                        when (phase) {
                            "pending-opened" ->
                                respond(
                                    """
                                    {
                                      "status": "pending",
                                      "poll_after": 6,
                                      "opened": true,
                                      "expires_at": "2027-01-02T10:40:00Z"
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "pending-unopened" ->
                                respond(
                                    """{"status":"pending","opened":false}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "approved-full" ->
                                respond(
                                    """
                                    {
                                      "status": "approved",
                                      "tokens": {
                                        "access_token": "$accessToken",
                                        "refresh_token": "$refreshToken",
                                        "expires_in": 900,
                                        "user": {
                                          "id": "u-42",
                                          "username": "alice",
                                          "email": "alice@example.test",
                                          "role": "user",
                                          "password_change_required": false
                                        }
                                      },
                                      "profile_id": "prof-1",
                                      "profile_token": "$profileToken",
                                      "temporary": false,
                                      "session_expires_at": "2027-01-02T12:00:00Z"
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "approved-no-user" ->
                                respond(
                                    """
                                    {
                                      "status": "approved",
                                      "tokens": { "access_token": "$accessToken" }
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "approved-missing-token" ->
                                respond("""{"status":"approved","tokens":{}}""", HttpStatusCode.OK, jsonHeaders)

                            "denied" -> respond("""{"status":"denied"}""", HttpStatusCode.OK, jsonHeaders)
                            "canceled" -> respond("""{"status":"canceled"}""", HttpStatusCode.OK, jsonHeaders)
                            "expired" -> respond("""{"status":"expired"}""", HttpStatusCode.OK, jsonHeaders)
                            "consumed" -> respond("""{"status":"consumed"}""", HttpStatusCode.OK, jsonHeaders)
                            "404" -> respond("Not found", HttpStatusCode.NotFound)
                            "403-binding-mismatch" ->
                                respond(
                                    """
                                    {
                                      "type": "https://silo.example.test/problems/device_binding_mismatch",
                                      "title": "Forbidden",
                                      "detail": "device login binding mismatch"
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.Forbidden,
                                    problemHeaders,
                                )

                            "403-other" ->
                                respond(
                                    """{"type":"https://silo.example.test/problems/forbidden","detail":"denied"}""",
                                    HttpStatusCode.Forbidden,
                                    problemHeaders,
                                )

                            "unknown" -> respond("""{"status":"mystery"}""", HttpStatusCode.OK, jsonHeaders)
                            else -> respond("Server error", HttpStatusCode.InternalServerError)
                        }
                    },
                )

            // Pending with binding_secret sent
            val pendingOpened =
                client
                    .pollDeviceLogin(baseUrl, deviceCode, binding.bindingSecret)
                    .shouldBeRight()
                    .shouldBeInstanceOf<SiloDeviceLoginPollOutcome.Pending>()
            assertSoftly(pendingOpened) {
                opened.shouldBeTrue()
                pollAfterSeconds shouldBe 6
                expiresAtMs shouldBe Instant.parse("2027-01-02T10:40:00Z").toEpochMilli()
            }
            val boundPollJson = Json.parseToJsonElement(capturedBodies[0]).jsonObject
            boundPollJson["device_code"]?.jsonPrimitive?.content shouldBe deviceCode
            boundPollJson["binding_secret"]?.jsonPrimitive?.content shouldBe binding.bindingSecret

            // Pending without binding_secret omits binding_secret on the wire
            phase = "pending-unopened"
            val pendingUnopened =
                client
                    .pollDeviceLogin(baseUrl, deviceCode, bindingSecret = null)
                    .shouldBeRight()
                    .shouldBeInstanceOf<SiloDeviceLoginPollOutcome.Pending>()
            pendingUnopened.opened.shouldBeFalse()
            pendingUnopened.pollAfterSeconds.shouldBeNull()
            val unboundPollJson = Json.parseToJsonElement(capturedBodies[1]).jsonObject
            ("binding_secret" in unboundPollJson).shouldBeFalse()

            // Approved with user + profile_id
            phase = "approved-full"
            val approvedFull =
                client
                    .pollDeviceLogin(baseUrl, deviceCode, binding.bindingSecret)
                    .shouldBeRight()
                    .shouldBeInstanceOf<SiloDeviceLoginPollOutcome.Approved>()
            assertSoftly(approvedFull) {
                this.accessToken shouldBe accessToken
                this.refreshToken shouldBe refreshToken
                this.profileToken shouldBe profileToken
                profileId shouldBe "prof-1"
                sessionExpiresAtMs shouldBe Instant.parse("2027-01-02T12:00:00Z").toEpochMilli()
                user?.id shouldBe "u-42"
                user?.username shouldBe "alice"
                user?.email shouldBe "alice@example.test"
                user?.role shouldBe "user"
                user?.passwordChangeRequired shouldBe false
            }

            // Approved without nested user falls back to null user for /account/me lookup
            phase = "approved-no-user"
            val approvedNoUser =
                client
                    .pollDeviceLogin(baseUrl, deviceCode)
                    .shouldBeRight()
                    .shouldBeInstanceOf<SiloDeviceLoginPollOutcome.Approved>()
            approvedNoUser.user.shouldBeNull()
            approvedNoUser.profileId.shouldBeNull()

            // Approved without access_token fails cleanly
            phase = "approved-missing-token"
            client
                .pollDeviceLogin(baseUrl, deviceCode)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            // Terminal statuses
            phase = "denied"
            client.pollDeviceLogin(baseUrl, deviceCode).shouldBeRight() shouldBe SiloDeviceLoginPollOutcome.Denied

            phase = "canceled"
            client.pollDeviceLogin(baseUrl, deviceCode).shouldBeRight() shouldBe SiloDeviceLoginPollOutcome.Canceled

            phase = "expired"
            client.pollDeviceLogin(baseUrl, deviceCode).shouldBeRight() shouldBe SiloDeviceLoginPollOutcome.Expired

            phase = "consumed"
            client.pollDeviceLogin(baseUrl, deviceCode).shouldBeRight() shouldBe SiloDeviceLoginPollOutcome.Consumed

            // 404 maps to Expired
            phase = "404"
            client.pollDeviceLogin(baseUrl, deviceCode).shouldBeRight() shouldBe SiloDeviceLoginPollOutcome.Expired

            // 403 device_binding_mismatch maps to UpstreamAuthError(INVALID_CREDENTIALS)
            phase = "403-binding-mismatch"
            val mismatchErr =
                client
                    .pollDeviceLogin(baseUrl, deviceCode, binding.bindingSecret)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            mismatchErr.reason shouldBe UpstreamAuthReason.INVALID_CREDENTIALS
            mismatchErr.httpStatusCode shouldBe 403

            // Other 403 maps to UpstreamAuthError(INSUFFICIENT_SCOPE) and 500 maps to UpstreamUnavailable(SERVER_ERROR)
            phase = "403-other"
            val forbiddenErr =
                client
                    .pollDeviceLogin(baseUrl, deviceCode)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            forbiddenErr.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE
            forbiddenErr.httpStatusCode shouldBe 403

            phase = "500"
            val serverErr =
                client
                    .pollDeviceLogin(baseUrl, deviceCode)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            serverErr.reason shouldBe UpstreamFailureReason.SERVER_ERROR
            serverErr.httpStatusCode shouldBe 500

            // Unknown status fails with INVALID_RESPONSE
            phase = "unknown"
            val unknownErr =
                client
                    .pollDeviceLogin(baseUrl, deviceCode)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            unknownErr.reason shouldBe UpstreamFailureReason.INVALID_RESPONSE
        }

        test("getCurrentAccount sends Bearer token and parses /api/v2/account/me") {
            val accessToken = TestCredentials.token(prefix = "acc", seed = "account-me")
            var mode = "ok"
            val client =
                createClient(
                    MockEngine { req ->
                        req.method shouldBe HttpMethod.Get
                        req.url.encodedPath shouldBe "/api/v2/account/me"
                        req.headers[HttpHeaders.Authorization] shouldBe "Bearer $accessToken"
                        when (mode) {
                            "ok" ->
                                respond(
                                    """
                                    {
                                      "id": "u-99",
                                      "username": "bob",
                                      "email": "bob@example.test",
                                      "role": "admin",
                                      "password_change_required": true
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "missing-fields" -> respond("""{"id":"u-99"}""", HttpStatusCode.OK, jsonHeaders)
                            else -> respond("Unauthorized", HttpStatusCode.Unauthorized)
                        }
                    },
                )

            val account = client.getCurrentAccount(baseUrl, accessToken).shouldBeRight()
            assertSoftly(account) {
                id shouldBe "u-99"
                username shouldBe "bob"
                email shouldBe "bob@example.test"
                role shouldBe "admin"
                passwordChangeRequired.shouldBeTrue()
            }

            mode = "missing-fields"
            client
                .getCurrentAccount(baseUrl, accessToken)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .reason shouldBe UpstreamFailureReason.INVALID_RESPONSE

            mode = "401"
            client
                .getCurrentAccount(baseUrl, accessToken)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                .reason shouldBe UpstreamAuthReason.INVALID_CREDENTIALS
        }

        test("listProfiles parses profile items and distinguishes 403 password_change_required from other 403 errors") {
            val accessToken = TestCredentials.token(prefix = "acc", seed = "profiles")
            var mode = "loaded"
            val client =
                createClient(
                    MockEngine { req ->
                        req.method shouldBe HttpMethod.Get
                        req.url.encodedPath shouldBe "/api/v2/profiles"
                        req.headers[HttpHeaders.Authorization] shouldBe "Bearer $accessToken"
                        req.headers["X-Profile-Id"].shouldBeNull()
                        when (mode) {
                            "loaded" ->
                                respond(
                                    """
                                    {
                                      "items": [
                                        {
                                          "id": "p-1",
                                          "name": "Alice",
                                          "has_pin": true,
                                          "is_primary": true,
                                          "is_child": false,
                                          "avatar_url": "/api/v2/profiles/p-1/avatar"
                                        },
                                        {
                                          "id": "p-2",
                                          "name": "Kids",
                                          "has_pin": false,
                                          "is_primary": false,
                                          "is_child": true
                                        },
                                        {
                                          "id": "",
                                          "name": "Ignored"
                                        }
                                      ]
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.OK,
                                    jsonHeaders,
                                )

                            "403-password-change-uri" ->
                                respond(
                                    """
                                    {
                                      "type": "https://silo.example.test/problems/password_change_required",
                                      "title": "Password change required",
                                      "detail": "Account must change temporary password before accessing profiles"
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.Forbidden,
                                    problemHeaders,
                                )

                            "403-password-change-bare" ->
                                respond(
                                    """{"type":"password_change_required","detail":"temporary password"}""",
                                    HttpStatusCode.Forbidden,
                                    problemHeaders,
                                )

                            "403-other" ->
                                respond(
                                    """
                                    {
                                      "type": "https://silo.example.test/problems/insufficient_scope",
                                      "title": "Forbidden",
                                      "detail": "Missing required scope"
                                    }
                                    """.trimIndent(),
                                    HttpStatusCode.Forbidden,
                                    problemHeaders,
                                )

                            else -> respond("Unauthorized", HttpStatusCode.Unauthorized)
                        }
                    },
                )

            val loaded =
                client
                    .listProfiles(baseUrl, accessToken)
                    .shouldBeRight()
                    .shouldBeInstanceOf<SiloProfilesOutcome.Loaded>()
            loaded.profiles.shouldHaveSize(2)
            assertSoftly(loaded.profiles[0]) {
                id shouldBe "p-1"
                name shouldBe "Alice"
                hasPin.shouldBeTrue()
                isPrimary.shouldBeTrue()
                isChild.shouldBeFalse()
                avatarUrl shouldBe "/api/v2/profiles/p-1/avatar"
            }
            assertSoftly(loaded.profiles[1]) {
                id shouldBe "p-2"
                name shouldBe "Kids"
                hasPin.shouldBeFalse()
                isPrimary.shouldBeFalse()
                isChild.shouldBeTrue()
                avatarUrl.shouldBeNull()
            }

            mode = "403-password-change-uri"
            client.listProfiles(baseUrl, accessToken).shouldBeRight() shouldBe SiloProfilesOutcome.PasswordChangeRequired

            mode = "403-password-change-bare"
            client.listProfiles(baseUrl, accessToken).shouldBeRight() shouldBe SiloProfilesOutcome.PasswordChangeRequired

            mode = "403-other"
            val otherForbidden =
                client
                    .listProfiles(baseUrl, accessToken)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            otherForbidden.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE
            otherForbidden.httpStatusCode shouldBe 403

            mode = "401"
            val unauthorized =
                client
                    .listProfiles(baseUrl, accessToken)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            unauthorized.reason shouldBe UpstreamAuthReason.INVALID_CREDENTIALS
            unauthorized.httpStatusCode shouldBe 401
        }

        test("logoutBestEffort and cancelBestEffort send expected requests and swallow upstream failures") {
            val accessToken = TestCredentials.token(prefix = "acc", seed = "logout-token")
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "cancel-code")
            var logoutCalled = false
            var cancelBody = ""

            val okClient =
                createClient(
                    MockEngine { req ->
                        when (req.url.encodedPath) {
                            "/api/v2/auth/logout" -> {
                                req.method shouldBe HttpMethod.Post
                                req.headers[HttpHeaders.Authorization] shouldBe "Bearer $accessToken"
                                logoutCalled = true
                                respond("", HttpStatusCode.NoContent)
                            }

                            "/api/v2/auth/device/cancel" -> {
                                req.method shouldBe HttpMethod.Post
                                req.headers[HttpHeaders.Authorization].shouldBeNull()
                                cancelBody = (req.body as TextContent).text
                                respond("""{"status":"canceled"}""", HttpStatusCode.OK, jsonHeaders)
                            }

                            else -> error("Unexpected path: ${req.url.encodedPath}")
                        }
                    },
                )

            okClient.logoutBestEffort(baseUrl, accessToken)
            logoutCalled.shouldBeTrue()

            okClient.cancelBestEffort(baseUrl, deviceCode)
            Json.parseToJsonElement(cancelBody).jsonObject["device_code"]?.jsonPrimitive?.content shouldBe deviceCode

            // Non-throwing on transport failures or 500 responses
            val failClient =
                createClient(
                    MockEngine {
                        error("connection reset leaking $accessToken and $deviceCode")
                    },
                )
            failClient.logoutBestEffort(baseUrl, accessToken)
            failClient.cancelBestEffort(baseUrl, deviceCode)

            val serverErrorClient =
                createClient(
                    MockEngine { respond("Internal error", HttpStatusCode.InternalServerError) },
                )
            serverErrorClient.logoutBestEffort(baseUrl, accessToken)
            serverErrorClient.cancelBestEffort(baseUrl, deviceCode)
        }

        test("redacts deviceCode, bindingSecret, and accessToken from upstream errors and DTO toStrings") {
            val deviceCode = TestCredentials.token(prefix = "dev", seed = "redact-dev")
            val binding = SiloDeviceSessionBinding.generate()
            val accessToken = TestCredentials.token(prefix = "acc", seed = "redact-acc")
            val refreshToken = TestCredentials.token(prefix = "ref", seed = "redact-ref")
            val profileToken = TestCredentials.token(prefix = "prof", seed = "redact-prof")

            val failClient =
                createClient(
                    MockEngine {
                        error(
                            "upstream failed with device_code=$deviceCode binding_secret=${binding.bindingSecret} " +
                                "Bearer $accessToken",
                        )
                    },
                )

            val pollErr = failClient.pollDeviceLogin(baseUrl, deviceCode, binding.bindingSecret).shouldBeLeft()
            pollErr.message shouldNotContain deviceCode
            pollErr.message shouldNotContain binding.bindingSecret
            pollErr.message shouldContain "***"

            val accountErr = failClient.getCurrentAccount(baseUrl, accessToken).shouldBeLeft()
            accountErr.message shouldNotContain accessToken
            accountErr.message shouldContain "***"

            val profilesErr = failClient.listProfiles(baseUrl, accessToken).shouldBeLeft()
            profilesErr.message shouldNotContain accessToken
            profilesErr.message shouldContain "***"

            SiloDeviceLoginStartResponseDto(
                deviceCode = deviceCode,
                userCode = "USER-1234",
                matchCode = "MATCH-9",
                verificationUriComplete = "$baseUrl/activate?code=USER-1234",
            ).toString().let { rendered ->
                rendered shouldNotContain deviceCode
                rendered shouldNotContain "USER-1234"
                rendered shouldNotContain "MATCH-9"
            }
            SiloDeviceLoginPollRequestDto(deviceCode = deviceCode, bindingSecret = binding.bindingSecret).toString().let {
                it shouldNotContain deviceCode
                it shouldNotContain binding.bindingSecret
            }
            SiloDeviceLoginTokensDto(accessToken = accessToken, refreshToken = refreshToken).toString().let {
                it shouldNotContain accessToken
                it shouldNotContain refreshToken
            }
            SiloDeviceLoginPollResponseDto(
                status = "approved",
                tokens = SiloDeviceLoginTokensDto(accessToken = accessToken, refreshToken = refreshToken),
                profileToken = profileToken,
            ).toString().let { rendered ->
                rendered shouldNotContain accessToken
                rendered shouldNotContain refreshToken
                rendered shouldNotContain profileToken
            }
            SiloDeviceLoginCancelRequestDto(deviceCode = deviceCode).toString() shouldNotContain deviceCode
        }

        test("ServerOriginGuard pins requests to allowed origin and refuses off-origin URLs and redirects") {
            var engineHits = 0
            val pinnedClient =
                createClient(
                    engine =
                        MockEngine { req ->
                            engineHits++
                            when (req.url.encodedPath) {
                                "/api/v2/auth/device/capability" ->
                                    respond(
                                        content = "",
                                        status = HttpStatusCode.Found,
                                        headers = headersOf(HttpHeaders.Location, "https://evil.example.test/steal"),
                                    )

                                else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                            }
                        },
                    pinnedBaseUrl = baseUrl,
                )

            // Off-origin URL blocked by ServerOriginGuard before hitting the engine
            val offOriginErr =
                pinnedClient
                    .getCapability("https://attacker.example.test")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            offOriginErr.reason shouldBe UpstreamFailureReason.CLIENT_ERROR
            engineHits shouldBe 0

            // Invalid / non-HTTP URL blocked fail-closed before hitting the engine
            val invalidUrlErr =
                pinnedClient
                    .getCapability("http://user:pass@silo.example.test")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            invalidUrlErr.message shouldContain "blocked"
            engineHits shouldBe 0

            // 302 redirect to off-origin location is NOT followed and returns INVALID_RESPONSE
            val redirectErr =
                pinnedClient
                    .getCapability(baseUrl)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            redirectErr.reason shouldBe UpstreamFailureReason.INVALID_RESPONSE
            redirectErr.httpStatusCode shouldBe 302
            engineHits shouldBe 1
        }
    })
