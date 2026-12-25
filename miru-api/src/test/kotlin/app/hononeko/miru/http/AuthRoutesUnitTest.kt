package app.hononeko.miru.http

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.service.AccountManagementService
import app.hononeko.miru.auth.service.AccountProfileService
import app.hononeko.miru.auth.service.AccountWithLinks
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.LinkedMediaUserSummary
import app.hononeko.miru.auth.service.ResolvedPrincipalProfile
import app.hononeko.miru.auth.service.UpdateOwnProfileCommand
import app.hononeko.miru.auth.service.UpdateUserPreferencesCommand
import app.hononeko.miru.auth.service.UserPreferences
import app.hononeko.miru.auth.service.UserPreferencesService
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.http.auth.installMiruAuthForTests
import app.hononeko.miru.persistence.model.AuthAccountRecord
import arrow.core.Either
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk

class AuthRoutesUnitTest :
    FunSpec({
        test("authRoutes maps domain profiles, preferences, and accounts cleanly to HTTP DTOs without persistence") {
            val adminPrincipal =
                MiruPrincipal(
                    accountId = "acc-1",
                    username = "admin",
                    email = "admin@miru.test",
                    role = MiruRole.ADMIN,
                    linkedMediaUserIds = setOf("mu-1"),
                    authSource = AuthSource.NO_AUTH,
                    displayName = "Owner",
                )
            val resolvedProfile =
                ResolvedPrincipalProfile(
                    principal = adminPrincipal,
                    avatarUrl = null,
                    resolvedDisplayName = "Owner",
                    linkedMediaUsers =
                        listOf(
                            LinkedMediaUserSummary(
                                id = "mu-1",
                                serverId = "srv-1",
                                username = "plex_owner",
                                displayName = "Plex Owner",
                            ),
                        ),
                )
            val accountManagement = mockk<AccountManagementService>()
            val accountProfiles = mockk<AccountProfileService>()
            val preferences = mockk<UserPreferencesService>()
            val authService = mockk<AuthService>()

            every { authService.accountManagement } returns accountManagement
            every { authService.accountProfiles } returns accountProfiles
            every { authService.preferences } returns preferences
            every { authService.emailLinkingEnabled } returns false
            coEvery { authService.resolveNoAuthAdmin() } returns Either.Right(adminPrincipal)
            coEvery { accountProfiles.resolvePrincipalProfile(adminPrincipal) } returns Either.Right(resolvedProfile)
            coEvery {
                accountProfiles.updateOwnProfile(
                    principal = adminPrincipal,
                    command = UpdateOwnProfileCommand(displayName = "Renamed Owner"),
                )
            } returns Either.Right(resolvedProfile.copy(resolvedDisplayName = "Renamed Owner"))
            coEvery { preferences.getPreferences(adminPrincipal) } returns
                Either.Right(
                    UserPreferences(
                        theme = "dark",
                        palette = "nord",
                        timeFormat = "24h",
                        dateFormat = "iso",
                        defaultStatsRange = "30d",
                        relativeTimestamps = true,
                        timeZone = "UTC",
                    ),
                )
            coEvery {
                preferences.updatePreferences(
                    adminPrincipal,
                    UpdateUserPreferencesCommand(theme = "light", timeZone = "America/New_York"),
                )
            } returns
                Either.Right(
                    UserPreferences(
                        theme = "light",
                        palette = "nord",
                        timeFormat = "24h",
                        dateFormat = "iso",
                        defaultStatsRange = "30d",
                        relativeTimestamps = true,
                        timeZone = "America/New_York",
                        updatedAtMs = 1_760_000_000_000L,
                    ),
                )
            coEvery { accountManagement.listAccounts() } returns
                Either.Right(
                    listOf(
                        AccountWithLinks(
                            account =
                                AuthAccountRecord(
                                    id = "acc-1",
                                    username = "admin",
                                    usernameNormalized = "admin",
                                    email = "admin@miru.test",
                                    passwordHash = "",
                                    role = MiruRole.ADMIN.name,
                                    disabled = false,
                                    displayName = "Owner",
                                    createdAtMs = 1_000L,
                                    updatedAtMs = 2_000L,
                                ),
                            linkedMediaUserIds = setOf("mu-1"),
                        ),
                    ),
                )

            testApplication {
                application {
                    install(ContentNegotiation) { json(MiruJson) }
                    installMiruAuthForTests(authService = authService, authMode = AuthMode.NONE)
                    routing { authRoutes(authService = authService) }
                }

                val meResp = client.get("/api/v1/auth/me")
                meResp.status shouldBe HttpStatusCode.OK
                val meDto = MiruJson.decodeFromString<PrincipalResponse>(meResp.bodyAsText())
                meDto.displayName shouldBe "Owner"
                meDto.linkedMediaUsers shouldHaveSize 1
                meDto.linkedMediaUsers.first().username shouldBe "plex_owner"

                val patchResp =
                    client.patch("/api/v1/auth/me/profile") {
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(UpdateProfileRequest(displayName = "Renamed Owner")))
                    }
                patchResp.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<PrincipalResponse>(patchResp.bodyAsText()).displayName shouldBe "Renamed Owner"

                val prefsResp = client.get("/api/v1/auth/me/preferences")
                prefsResp.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<UserPreferencesResponse>(prefsResp.bodyAsText()).palette shouldBe "nord"

                val putPrefsResp =
                    client.put("/api/v1/auth/me/preferences") {
                        contentType(ContentType.Application.Json)
                        setBody(
                            MiruJson.encodeToString(
                                UpdateUserPreferencesRequest(theme = "light", timeZone = "America/New_York"),
                            ),
                        )
                    }
                putPrefsResp.status shouldBe HttpStatusCode.OK
                MiruJson.decodeFromString<UserPreferencesResponse>(putPrefsResp.bodyAsText()).timeZone shouldBe "America/New_York"

                val accountsResp = client.get("/api/v1/admin/accounts")
                accountsResp.status shouldBe HttpStatusCode.OK
                val accountsDto = MiruJson.decodeFromString<AccountListResponse>(accountsResp.bodyAsText())
                accountsDto.accounts shouldHaveSize 1
                accountsDto.accounts.first().linkedMediaUserIds shouldBe listOf("mu-1")
            }
        }

        test("SseShutdownController supports pre-construction installation, cancellation, and leader reset") {
            val controller = SseShutdownController()
            testApplication {
                application {
                    installSseShutdownController(controller)
                    ensureSseShutdownJob() shouldBe controller.current()
                }
                startApplication()
                controller.current().isCancelled.shouldBeFalse()
                controller.cancelCurrent(markAppStopping = false)
                controller.current().isCancelled.shouldBeTrue()
                controller.resetIfNotStopping()
                controller.current().isCancelled.shouldBeFalse()
            }
            controller.current().isCancelled.shouldBeTrue()
        }
    })
