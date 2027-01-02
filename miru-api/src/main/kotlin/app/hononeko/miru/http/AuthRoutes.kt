package app.hononeko.miru.http

import app.hononeko.miru.artwork.AvatarImageValidator
import app.hononeko.miru.http.auth.AuthCapability
import app.hononeko.miru.auth.service.AuthRateLimiter
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.service.ProfileImportSources
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.auth.oidc.OidcAuthService
import app.hononeko.miru.http.auth.publicApi
import app.hononeko.miru.http.auth.requireAdmin
import app.hononeko.miru.http.auth.requireAuth
import app.hononeko.miru.http.auth.requireMiruPrincipal
import app.hononeko.miru.http.auth.resolveAuthClientIp
import app.hononeko.miru.config.CookieSecureMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray

private const val DEFAULT_COOKIE_MAX_AGE_SECONDS = 7 * 24 * 60 * 60
private const val OIDC_TX_COOKIE_NAME = "miru_oidc_tx"
private const val OIDC_HINT_COOKIE_NAME = "miru_oidc_hint"
private const val OIDC_COOKIE_PATH = "/api/v1/auth/oidc"
private const val OIDC_TX_COOKIE_MAX_AGE_SECONDS = 600
private const val ACCOUNT_PROFILE_LEADER_ONLY_DETAIL =
    "Account profile and preference updates are temporarily unavailable while this instance is standing by " +
        "during a rolling update; please retry shortly."
private const val ACCOUNT_MANAGEMENT_LEADER_ONLY_DETAIL =
    "Account management is temporarily unavailable while this instance is a standby follower"
private const val API_KEYS_LEADER_ONLY_DETAIL =
    "API key management is temporarily unavailable while this instance is standing by " +
        "during a rolling update; please retry shortly."

fun Route.authRoutes(
    authService: AuthService,
    sessionMaxAgeSeconds: Int = DEFAULT_COOKIE_MAX_AGE_SECONDS,
    cookieSecureMode: CookieSecureMode = CookieSecureMode.AUTO,
    authRateLimiter: AuthRateLimiter = AuthRateLimiter(),
    trustProxyHeaders: Boolean = false,
    oidcAuthService: OidcAuthService? = null,
    profileImport: ProfileImportSources? = null,
    webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    appVersion: String? = null,
) {
    route("/api/v1/auth") {
        publicAuthRoutes(
            authService = authService,
            sessionMaxAgeSeconds = sessionMaxAgeSeconds,
            cookieSecureMode = cookieSecureMode,
            authRateLimiter = authRateLimiter,
            trustProxyHeaders = trustProxyHeaders,
            oidcAuthService = oidcAuthService,
            webhookEmitter = webhookEmitter,
            leadershipState = leadershipState,
            appVersion = appVersion,
        )
        requireAuth {
            get("/me") {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        authService.accountProfiles.resolvePrincipalProfile(principal).bind().toResponse()
                    }
                call.respondEither(result)
            }

            get("/me/preferences") {
                val result =
                    either {
                        val principal = call.requireMiruPrincipal().bind()
                        authService.preferences.getPreferences(principal).bind().toResponse()
                    }
                call.respondEither(result)
            }

            leaderOnly(
                leadershipState = leadershipState,
                detail = ACCOUNT_PROFILE_LEADER_ONLY_DETAIL,
            ) {
                patch("/me/profile") {
                    val request = call.receive<UpdateProfileRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            authService.accountProfiles
                                .updateOwnProfile(principal = principal, command = request.toCommand())
                                .bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }

                routeBodyLimit(maxBytes = Long.MAX_VALUE) {
                    put("/me/avatar") {
                        val result =
                            either {
                                val principal = call.requireMiruPrincipal().bind()
                                val bytes = call.receiveBoundedAvatarBytes().bind()
                                val declaredContentType = call.request.headers[HttpHeaders.ContentType]
                                authService.accountProfiles
                                    .uploadOwnAvatar(
                                        principal = principal,
                                        bytes = bytes,
                                        declaredContentType = declaredContentType,
                                    ).bind()
                                    .toResponse()
                            }
                        call.respondEither(result)
                    }
                }

                delete("/me/avatar") {
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            authService.accountProfiles.deleteOwnAvatar(principal).bind().toResponse()
                        }
                    call.respondEither(result)
                }

                put("/me/preferences") {
                    val request = call.receive<UpdateUserPreferencesRequest>()
                    val result =
                        either {
                            val principal = call.requireMiruPrincipal().bind()
                            authService.preferences
                                .updatePreferences(principal, request.toCommand())
                                .bind()
                                .toResponse()
                        }
                    call.respondEither(result)
                }
            }
        }

        requireAuth(AuthCapability.LOCAL_LOGIN) {
            passwordChangeRoutes(
                authService = authService,
                sessionMaxAgeSeconds = sessionMaxAgeSeconds,
                cookieSecureMode = cookieSecureMode,
                authRateLimiter = authRateLimiter,
                trustProxyHeaders = trustProxyHeaders,
                webhookEmitter = webhookEmitter,
                leadershipState = leadershipState,
            )
        }
    }

    route("/api/v1/admin") {
        adminAccountRoutes(
            authService = authService,
            profileImport = profileImport,
            leadershipState = leadershipState,
        )
        requireAdmin {
            adminApiKeyRoutes(authService = authService, leadershipState = leadershipState)
        }
    }
}

private fun Route.passwordChangeRoutes(
    authService: AuthService,
    sessionMaxAgeSeconds: Int,
    cookieSecureMode: CookieSecureMode,
    authRateLimiter: AuthRateLimiter,
    trustProxyHeaders: Boolean,
    webhookEmitter: WebhookEmitter,
    leadershipState: LeadershipState,
) {
    leaderOnly(
        leadershipState = leadershipState,
        detail = ACCOUNT_PROFILE_LEADER_ONLY_DETAIL,
    ) {
        post("/me/password") {
            val principal =
                call.requireMiruPrincipal().fold(
                    ifLeft = {
                        call.respondError(it)
                        return@post
                    },
                    ifRight = { it },
                )
            val clientIp = resolveAuthClientIp(call, trustProxyHeaders)
            authRateLimiter.checkAndConsumePasswordChangeIpAttempt(clientIp).onLeft { err ->
                webhookEmitter.emitRateLimited("password_change", "ip", clientIp, principal.username, err)
                call.respondError(err)
                return@post
            }
            authRateLimiter.checkPasswordChangeAccountAllowed(principal.accountId).onLeft { err ->
                webhookEmitter.emitRateLimited("password_change", "account", clientIp, principal.username, err)
                call.respondError(err)
                return@post
            }

            val request = call.receive<ChangePasswordRequest>()
            val result =
                authService.localAuth.changeOwnPassword(
                    principal = principal,
                    currentPassword = request.currentPassword,
                    newPassword = request.newPassword,
                )
            result.fold(
                ifLeft = { err ->
                    if (err is MiruError.Unauthorized) {
                        authRateLimiter.recordPasswordChangeFailure(principal.accountId)
                    }
                    call.respondError(err)
                },
                ifRight = { rotatedLogin ->
                    authRateLimiter.recordPasswordChangeSuccess(principal.accountId)
                    if (rotatedLogin != null) {
                        val secure = call.shouldUseSecureCookies(cookieSecureMode, trustProxyHeaders)
                        call.appendSessionCookie(rotatedLogin.signedToken, sessionMaxAgeSeconds, secure = secure)
                    }
                    call.respond(HttpStatusCode.NoContent)
                },
            )
        }
    }
}

private fun WebhookEmitter.emitRateLimited(
    endpoint: String,
    limitType: String,
    clientIp: String,
    username: String? = null,
    error: MiruError.TooManyRequests,
) {
    emit(
        WebhookEvent.AuthRateLimited(
            endpoint = endpoint,
            limitType = limitType,
            clientIp = clientIp,
            username = username,
            retryAfterSeconds = error.retryAfterSeconds.toInt(),
            timestampMs = System.currentTimeMillis(),
        ),
    )
}

private fun Route.publicAuthRoutes(
    authService: AuthService,
    sessionMaxAgeSeconds: Int,
    cookieSecureMode: CookieSecureMode,
    authRateLimiter: AuthRateLimiter,
    trustProxyHeaders: Boolean,
    oidcAuthService: OidcAuthService?,
    webhookEmitter: WebhookEmitter,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    appVersion: String? = null,
) {
    publicApi {
        get("/providers") {
            val result = authService.localAuth.getAuthProviders().map { it.toResponse(version = appVersion) }
            call.respondEither(result)
        }

        followerSafe {
            post("/logout") {
                val signedToken = call.request.cookies[SESSION_COOKIE_NAME]
                authService.credentialAuth.logout(signedToken).fold(
                    ifLeft = { call.respondError(it) },
                    ifRight = {
                        val secure = call.shouldUseSecureCookies(cookieSecureMode, trustProxyHeaders)
                        call.clearSessionCookie(secure = secure)
                        call.clearOidcHintCookie(secure = secure)
                        call.response.header("Clear-Site-Data", "\"cache\"")
                        call.respond(HttpStatusCode.NoContent)
                    },
                )
            }
        }
    }

    publicApi(AuthCapability.LOCAL_LOGIN) {
        leaderOnly(
            leadershipState = leadershipState,
            detail = "First-run setup is only available on the active leader instance",
        ) {
            post("/setup") {
                val clientIp = resolveAuthClientIp(call, trustProxyHeaders)
                authRateLimiter.checkAndConsumeSetupAttempt(clientIp).onLeft { err ->
                    webhookEmitter.emitRateLimited("setup", "ip", clientIp, error = err)
                    call.respondError(err)
                    return@post
                }

                val request = call.receive<SetupAdminRequest>()
                val result =
                    authService.localAuth.setupInitialAdmin(
                        username = request.username,
                        password = request.password,
                        email = request.email,
                    )
                result.fold(
                    ifLeft = { call.respondError(it) },
                    ifRight = { loginResult ->
                        val secure = call.shouldUseSecureCookies(cookieSecureMode, trustProxyHeaders)
                        call.appendSessionCookie(loginResult.signedToken, sessionMaxAgeSeconds, secure = secure)
                        call.respond(HttpStatusCode.Created, loginResult.principal.toResponse())
                    },
                )
            }
        }

        followerSafe {
            post("/login") {
                val clientIp = resolveAuthClientIp(call, trustProxyHeaders)
                authRateLimiter.checkAndConsumeLoginIpAttempt(clientIp).onLeft { err ->
                    webhookEmitter.emitRateLimited("login", "ip", clientIp, error = err)
                    call.respondError(err)
                    return@post
                }

                val request = call.receive<LoginRequest>()
                val normalizedUsername = request.username.trim().lowercase()
                authRateLimiter.checkLoginAccountAllowed(normalizedUsername).onLeft { err ->
                    webhookEmitter.emitRateLimited("login", "account", clientIp, normalizedUsername, err)
                    call.respondError(err)
                    return@post
                }

                val result =
                    either {
                        val loginResult = authService.localAuth.login(username = request.username, password = request.password).bind()
                        val response = authService.accountProfiles.resolvePrincipalProfile(loginResult.principal).bind().toResponse()
                        loginResult to response
                    }
                result.fold(
                    ifLeft = { err ->
                        if (err is MiruError.Unauthorized) {
                            authRateLimiter.recordLoginFailure(normalizedUsername)
                        }
                        call.respondError(err)
                    },
                    ifRight = { (loginResult, response) ->
                        authRateLimiter.recordLoginSuccess(normalizedUsername)
                        val secure = call.shouldUseSecureCookies(cookieSecureMode, trustProxyHeaders)
                        call.appendSessionCookie(loginResult.signedToken, sessionMaxAgeSeconds, secure = secure)
                        call.respond(HttpStatusCode.OK, response)
                    },
                )
            }
        }
    }

    oidcRoutes(
        authService = authService,
        oidcAuthService = oidcAuthService,
        sessionMaxAgeSeconds = sessionMaxAgeSeconds,
        cookieSecureMode = cookieSecureMode,
        authRateLimiter = authRateLimiter,
        trustProxyHeaders = trustProxyHeaders,
        webhookEmitter = webhookEmitter,
    )
}

private fun Route.oidcRoutes(
    authService: AuthService,
    oidcAuthService: OidcAuthService?,
    sessionMaxAgeSeconds: Int,
    cookieSecureMode: CookieSecureMode,
    authRateLimiter: AuthRateLimiter,
    trustProxyHeaders: Boolean,
    webhookEmitter: WebhookEmitter,
) {
    route("/oidc") {
        publicApi(AuthCapability.OIDC) {
            get("/login") {
                val clientIp = resolveAuthClientIp(call, trustProxyHeaders)
                authRateLimiter.checkAndConsumeOidcLoginAttempt(clientIp).onLeft { err ->
                    webhookEmitter.emit(
                        WebhookEvent.AuthRateLimited(
                            endpoint = "oidc_login",
                            limitType = "ip",
                            clientIp = clientIp,
                            retryAfterSeconds = err.retryAfterSeconds.toInt(),
                            timestampMs = System.currentTimeMillis(),
                        ),
                    )
                    call.respondError(err)
                    return@get
                }
                if (oidcAuthService == null) {
                    call.respondError(MiruError.Conflict("OIDC authentication is disabled"))
                    return@get
                }
                oidcAuthService.startAuthorization().fold(
                    ifLeft = { call.respondError(it) },
                    ifRight = { start ->
                        val secure = call.shouldUseSecureCookies(cookieSecureMode, trustProxyHeaders)
                        call.appendOidcTxCookie(start.txCookieValue, secure = secure)
                        call.respondRedirect(start.authorizationUrl, permanent = false)
                    },
                )
            }
        }

        publicApi(AuthCapability.OIDC, onError = { call, error -> call.respondOidcFailure(error) }) {
            get("/callback") {
                val clientIp = resolveAuthClientIp(call, trustProxyHeaders)
                authRateLimiter.checkAndConsumeOidcCallbackAttempt(clientIp).onLeft { err ->
                    webhookEmitter.emit(
                        WebhookEvent.AuthRateLimited(
                            endpoint = "oidc_callback",
                            limitType = "ip",
                            clientIp = clientIp,
                            retryAfterSeconds = err.retryAfterSeconds.toInt(),
                            timestampMs = System.currentTimeMillis(),
                        ),
                    )
                    call.respondError(err)
                    return@get
                }
                if (oidcAuthService == null) {
                    call.respondOidcFailure(MiruError.Conflict("OIDC authentication is disabled"))
                    return@get
                }

                val code = call.request.queryParameters["code"]
                val state = call.request.queryParameters["state"]
                val errorParam = call.request.queryParameters["error"]
                val errorDescription = call.request.queryParameters["error_description"]
                val txCookie = call.request.cookies[OIDC_TX_COOKIE_NAME]
                val secure = call.shouldUseSecureCookies(cookieSecureMode, trustProxyHeaders)

                val result =
                    oidcAuthService.handleCallback(
                        code = code,
                        state = state,
                        txCookie = txCookie,
                        errorParam = errorParam,
                        errorDescription = errorDescription,
                    )
                call.clearOidcTxCookie(secure = secure)

                result.fold(
                    ifLeft = { err -> call.respondOidcFailure(err) },
                    ifRight = { callbackResult ->
                        call.appendSessionCookie(callbackResult.loginResult.signedToken, sessionMaxAgeSeconds, secure = secure)
                        val hint = callbackResult.idTokenHint
                        if (!hint.isNullOrBlank() && oidcAuthService.hasEndSessionEndpoint()) {
                            call.appendOidcHintCookie(hint, sessionMaxAgeSeconds, secure = secure)
                        }
                        call.respondRedirect("/", permanent = false)
                    },
                )
            }
        }

        publicApi(AuthCapability.OIDC) {
            followerSafe {
                post("/logout") {
                    val signedToken = call.request.cookies[SESSION_COOKIE_NAME]
                    val idTokenHint = call.request.cookies[OIDC_HINT_COOKIE_NAME]
                    authService.credentialAuth.logout(signedToken).fold(
                        ifLeft = { call.respondError(it) },
                        ifRight = {
                            val secure = call.shouldUseSecureCookies(cookieSecureMode, trustProxyHeaders)
                            call.clearSessionCookie(secure = secure)
                            call.clearOidcHintCookie(secure = secure)
                            call.response.header("Clear-Site-Data", "\"cache\"")
                            val endSessionUrl = oidcAuthService?.buildEndSessionUrl(idTokenHint)
                            call.respond(HttpStatusCode.OK, OidcLogoutResponse(endSessionUrl = endSessionUrl))
                        },
                    )
                }
            }
        }
    }
}

private fun Route.adminAccountRoutes(
    authService: AuthService,
    profileImport: ProfileImportSources? = null,
    leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
) {
    route("/accounts") {
        requireAdmin {
            get {
                val result =
                    authService.accountManagement.listAccounts().map { accounts ->
                        AccountListResponse(
                            accounts = accounts.map { it.toAccountResponse() },
                            emailLinkingEnabled = authService.emailLinkingEnabled,
                        )
                    }
                call.respondEither(result)
            }

            adminUnclaimedAccountRoutes(
                authService = authService,
                leadershipState = leadershipState,
                profileImport = profileImport,
            )

            leaderOnly(
                leadershipState = leadershipState,
                detail = ACCOUNT_MANAGEMENT_LEADER_ONLY_DETAIL,
            ) {
                patch("/{id}") {
                    val targetId = call.parameters["id"].orEmpty()
                    val request = call.receive<UpdateAccountRequest>()
                    val result =
                        either {
                            val acting = call.requireMiruPrincipal().bind()
                            val updated =
                                authService.accountManagement
                                    .updateAccount(
                                        id = targetId,
                                        actingAccountId = acting.accountId,
                                        role = request.role,
                                        roleMode = request.roleMode,
                                        disabled = request.disabled,
                                        password = request.password,
                                        selfLinkLocked = request.selfLinkLocked,
                                        displayName = request.displayName,
                                        clearDisplayName = request.clearDisplayName,
                                        clearAvatar = request.clearAvatar,
                                        importDisplayNameFromServerId = request.importDisplayNameFromServerId,
                                        importAvatarFromServerId = request.importAvatarFromServerId,
                                        profileImport = profileImport,
                                    ).bind()
                            updated.toAccountResponse()
                        }
                    call.respondEither(result)
                }

                routeBodyLimit(maxBytes = Long.MAX_VALUE) {
                    put("/{id}/avatar") {
                        val targetId = call.parameters["id"].orEmpty()
                        val result =
                            either {
                                val bytes = call.receiveBoundedAvatarBytes().bind()
                                val declaredContentType = call.request.headers[HttpHeaders.ContentType]
                                val updated =
                                    authService.accountProfiles
                                        .uploadAccountAvatar(
                                            id = targetId,
                                            bytes = bytes,
                                            declaredContentType = declaredContentType,
                                        ).bind()
                                updated.toAccountResponse()
                            }
                        call.respondEither(result)
                    }
                }

                delete("/{id}/avatar") {
                    val targetId = call.parameters["id"].orEmpty()
                    val result =
                        either {
                            val updated = authService.accountProfiles.deleteAccountAvatar(targetId).bind()
                            updated.toAccountResponse()
                        }
                    call.respondEither(result)
                }

                adminAccountLifecycleAndLinkRoutes(authService = authService, profileImport = profileImport)
            }
        }

        adminLocalAccountRoutes(
            authService = authService,
            profileImport = profileImport,
            leadershipState = leadershipState,
        )
    }
}

private fun Route.adminLocalAccountRoutes(
    authService: AuthService,
    profileImport: ProfileImportSources?,
    leadershipState: LeadershipState,
) {
    requireAdmin(AuthCapability.LOCAL_LOGIN) {
        leaderOnly(
            leadershipState = leadershipState,
            detail = ACCOUNT_MANAGEMENT_LEADER_ONLY_DETAIL,
        ) {
            post {
                val result =
                    either {
                        val request = call.receive<CreateAccountRequest>()
                        val created =
                            authService.accountManagement
                                .createAccount(
                                    username = request.username,
                                    password = request.password,
                                    email = request.email,
                                    role = request.role,
                                    linkedMediaUserIds = request.linkedMediaUserIds,
                                    displayName = request.displayName,
                                    profileImport = profileImport,
                                ).bind()
                        created.toAccountResponse()
                    }
                call.respondEither(result, HttpStatusCode.Created)
            }

            post("/{id}/activate") {
                val targetId = call.parameters["id"].orEmpty()
                val request = call.receive<ActivateUnclaimedProfileRequest>()
                val result =
                    either {
                        val activated =
                            authService.accountManagement
                                .activateUnclaimedProfile(
                                    id = targetId,
                                    username = request.username,
                                    password = request.password,
                                    email = request.email,
                                    role = request.role,
                                ).bind()
                        activated.toAccountResponse()
                    }
                call.respondEither(result)
            }
        }
    }
}

private fun Route.adminUnclaimedAccountRoutes(
    authService: AuthService,
    leadershipState: LeadershipState,
    profileImport: ProfileImportSources?,
) {
    leaderOnly(
        leadershipState = leadershipState,
        detail = ACCOUNT_MANAGEMENT_LEADER_ONLY_DETAIL,
    ) {
        post("/unclaimed") {
            val request = call.receive<CreateUnclaimedProfileRequest>()
            val result =
                either {
                    val created =
                        authService.accountManagement
                            .createUnclaimedProfile(
                                displayName = request.displayName,
                                linkedMediaUserIds = request.linkedMediaUserIds,
                                profileImport = profileImport,
                            ).bind()
                    created.toAccountResponse()
                }
            call.respondEither(result, HttpStatusCode.Created)
        }

        post("/{id}/merge") {
            val sourceId = call.parameters["id"].orEmpty()
            val request = call.receive<MergeUnclaimedProfileRequest>()
            val result =
                either {
                    val merged =
                        authService.accountManagement
                            .mergeUnclaimedProfile(
                                sourceId = sourceId,
                                targetAccountId = request.targetAccountId,
                                replaceConflictingServerLinks = request.replaceConflictingServerLinks,
                                profileImport = profileImport,
                            ).bind()
                    merged.toAccountResponse()
                }
            call.respondEither(result)
        }
    }
}

private fun Route.adminAccountLifecycleAndLinkRoutes(
    authService: AuthService,
    profileImport: ProfileImportSources?,
) {
    delete("/{id}") {
        val targetId = call.parameters["id"].orEmpty()
        val result: Either<MiruError, Unit> =
            either {
                val acting = call.requireMiruPrincipal().bind()
                authService.accountManagement.deleteAccount(id = targetId, actingAccountId = acting.accountId).bind()
            }
        result.fold(
            ifLeft = { call.respondError(it) },
            ifRight = { call.respond(HttpStatusCode.NoContent) },
        )
    }

    put("/{id}/media-users") {
        val targetId = call.parameters["id"].orEmpty()
        val request = call.receive<SetLinkedMediaUsersRequest>()
        val result =
            either {
                val updated =
                    authService.accountManagement
                        .setLinkedMediaUsers(
                            accountId = targetId,
                            mediaUserIds = request.linkedMediaUserIds,
                            profileImport = profileImport,
                        ).bind()
                updated.toAccountResponse()
            }
        call.respondEither(result)
    }

    put("/{id}/media-user-link-mode") {
        val targetId = call.parameters["id"].orEmpty()
        val request = call.receive<SetMediaUserLinkModeRequest>()
        val result =
            either {
                val updated =
                    authService.accountManagement
                        .setMediaUserLinkMode(
                            accountId = targetId,
                            mode = request.mode,
                            profileImport = profileImport,
                        ).bind()
                updated.toAccountResponse()
            }
        call.respondEither(result)
    }
}

private suspend fun ApplicationCall.receiveBoundedAvatarBytes(): Either<MiruError.PayloadTooLarge, ByteArray> =
    either {
        val declaredLength = request.contentLength()
        ensure(declaredLength == null || declaredLength <= AvatarImageValidator.MAX_AVATAR_BYTES) {
            MiruError.PayloadTooLarge(
                maxBytes = AvatarImageValidator.MAX_AVATAR_BYTES.toLong(),
                message = "Avatar image exceeds maximum allowed size of 512 KiB",
                field = "avatar",
            )
        }
        val packet = receiveChannel().readBuffer((AvatarImageValidator.MAX_AVATAR_BYTES + 1).toLong())
        val bytes = packet.readByteArray()
        ensure(bytes.size <= AvatarImageValidator.MAX_AVATAR_BYTES) {
            MiruError.PayloadTooLarge(
                maxBytes = AvatarImageValidator.MAX_AVATAR_BYTES.toLong(),
                message = "Avatar image exceeds maximum allowed size of 512 KiB",
                field = "avatar",
            )
        }
        bytes
    }

private fun Route.adminApiKeyRoutes(
    authService: AuthService,
    leadershipState: LeadershipState,
) {
    route("/api-keys") {
        get {
            val accountId = call.request.queryParameters["accountId"]?.takeIf { it.isNotBlank() }
            val result =
                authService.apiKeys.listApiKeys(accountId).map { keys ->
                    ApiKeyListResponse(apiKeys = keys.map { it.toResponse() })
                }
            call.respondEither(result)
        }

        leaderOnly(
            leadershipState = leadershipState,
            detail = API_KEYS_LEADER_ONLY_DETAIL,
        ) {
            post {
                val request = call.receive<CreateApiKeyRequest>()
                val result: Either<MiruError, CreateApiKeyResponse> =
                    either {
                        val acting = call.requireMiruPrincipal().bind()
                        val targetAccountId =
                            request.accountId?.takeIf { it.isNotBlank() } ?: acting.accountId
                        val created =
                            authService.apiKeys
                                .createApiKey(
                                    accountId = targetAccountId,
                                    name = request.name,
                                    role = request.role,
                                    expiresAtMs = request.expiresAtMs,
                                    expiresIn = request.expiresIn,
                                ).bind()
                        CreateApiKeyResponse(
                            apiKey = created.record.toResponse(),
                            rawKey = created.rawKey,
                        )
                    }
                call.respondEither(result, HttpStatusCode.Created)
            }

            post("/{id}/rotate") {
                val targetId = call.parameters["id"].orEmpty()
                val request = call.receiveOptionalRotateApiKeyRequest()
                val result: Either<MiruError, CreateApiKeyResponse> =
                    authService.apiKeys
                        .rotateApiKey(
                            id = targetId,
                            expiresAtMs = request.expiresAtMs,
                            expiresIn = request.expiresIn,
                        ).map { created ->
                            CreateApiKeyResponse(
                                apiKey = created.record.toResponse(),
                                rawKey = created.rawKey,
                            )
                        }
                call.respondEither(result, HttpStatusCode.Created)
            }

            delete("/{id}") {
                val targetId = call.parameters["id"].orEmpty()
                authService.apiKeys.revokeApiKey(targetId).fold(
                    ifLeft = { call.respondError(it) },
                    ifRight = { call.respond(HttpStatusCode.NoContent) },
                )
            }
        }
    }
}

private suspend fun ApplicationCall.receiveOptionalRotateApiKeyRequest(): RotateApiKeyRequest {
    val contentLength = request.contentLength()
    val hasContentType = request.contentType() != ContentType.Any
    if ((contentLength == null || contentLength == 0L) && !hasContentType) {
        return RotateApiKeyRequest()
    }
    if (contentLength == 0L) {
        return RotateApiKeyRequest()
    }
    return receive<RotateApiKeyRequest?>() ?: RotateApiKeyRequest()
}

internal fun ApplicationCall.shouldUseSecureCookies(
    mode: CookieSecureMode,
    trustProxyHeaders: Boolean = false,
): Boolean =
    when (mode) {
        CookieSecureMode.ALWAYS -> true
        CookieSecureMode.NEVER -> false
        CookieSecureMode.AUTO ->
            request.local.scheme.equals("https", ignoreCase = true) ||
                isForwardedHttps(this, trustProxyHeaders)
    }

private fun isForwardedHttps(
    call: ApplicationCall,
    trustProxyHeaders: Boolean,
): Boolean {
    if (!trustProxyHeaders) return false

    val xForwardedProto = extractRightmostHeaderToken(call.request.headers.getAll("X-Forwarded-Proto"))
    if (xForwardedProto != null) {
        return xForwardedProto.equals("https", ignoreCase = true)
    }

    val forwardedProto = extractRightmostForwardedParam(call.request.headers.getAll(HttpHeaders.Forwarded), "proto")
    return forwardedProto.equals("https", ignoreCase = true)
}

private fun ApplicationCall.appendSessionCookie(
    value: String,
    maxAgeSeconds: Int,
    secure: Boolean,
) {
    response.cookies.append(
        Cookie(
            name = SESSION_COOKIE_NAME,
            value = value,
            maxAge = maxAgeSeconds,
            path = "/",
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun ApplicationCall.clearSessionCookie(secure: Boolean) {
    response.cookies.append(
        Cookie(
            name = SESSION_COOKIE_NAME,
            value = "",
            maxAge = 0,
            path = "/",
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun ApplicationCall.appendOidcTxCookie(
    value: String,
    secure: Boolean,
) {
    response.cookies.append(
        Cookie(
            name = OIDC_TX_COOKIE_NAME,
            value = value,
            maxAge = OIDC_TX_COOKIE_MAX_AGE_SECONDS,
            path = OIDC_COOKIE_PATH,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun ApplicationCall.clearOidcTxCookie(secure: Boolean) {
    response.cookies.append(
        Cookie(
            name = OIDC_TX_COOKIE_NAME,
            value = "",
            maxAge = 0,
            path = OIDC_COOKIE_PATH,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun ApplicationCall.appendOidcHintCookie(
    value: String,
    maxAgeSeconds: Int,
    secure: Boolean,
) {
    response.cookies.append(
        Cookie(
            name = OIDC_HINT_COOKIE_NAME,
            value = value,
            maxAge = maxAgeSeconds,
            path = OIDC_COOKIE_PATH,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun ApplicationCall.clearOidcHintCookie(secure: Boolean) {
    response.cookies.append(
        Cookie(
            name = OIDC_HINT_COOKIE_NAME,
            value = "",
            maxAge = 0,
            path = OIDC_COOKIE_PATH,
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private suspend fun ApplicationCall.respondOidcFailure(error: MiruError) {
    val accept = request.headers[HttpHeaders.Accept].orEmpty()
    if (accept.contains("text/html", ignoreCase = true)) {
        val code =
            when (error) {
                is MiruError.Forbidden -> "forbidden"
                is MiruError.Unauthorized ->
                    if (error.message.contains("disabled", ignoreCase = true)) {
                        "disabled"
                    } else {
                        "invalid_state"
                    }
                else -> "oidc_error"
            }
        respondRedirect("/login?error=$code", permanent = false)
    } else {
        respondError(error)
    }
}
