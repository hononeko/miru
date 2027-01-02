package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_CLIENT_PURPOSE
import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_DEFAULT_PLATFORM
import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_MAX_DEVICE_NAME_LENGTH
import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_MAX_DEVICE_PLATFORM_LENGTH
import app.hononeko.miru.adapter.SiloDeviceAccountInfo
import app.hononeko.miru.adapter.SiloDeviceLoginCapability
import app.hononeko.miru.adapter.SiloDeviceLoginClientPort
import app.hononeko.miru.adapter.SiloDeviceLoginPollOutcome
import app.hononeko.miru.adapter.SiloDeviceLoginStartResult
import app.hononeko.miru.adapter.SiloDeviceProfileInfo
import app.hononeko.miru.adapter.SiloProfilesOutcome
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.domain.IsoTimestampParser
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

private val siloDeviceLoginLogger =
    LoggerFactory.getLogger("app.hononeko.miru.adapter.silo.SiloDeviceLoginClient")

private const val DEVICE_CAPABILITY_PATH = "/api/v2/auth/device/capability"
private const val DEVICE_START_PATH = "/api/v2/auth/device/start"
private const val DEVICE_POLL_PATH = "/api/v2/auth/device/poll"
private const val DEVICE_CANCEL_PATH = "/api/v2/auth/device/cancel"
private const val ACCOUNT_ME_PATH = "/api/v2/account/me"
private const val PROFILES_PATH = "/api/v2/profiles"
private const val LOGOUT_PATH = "/api/v2/auth/logout"
private const val DEFAULT_DEVICE_NAME = "Miru"
private const val MILLIS_PER_SECOND = 1_000L
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val PROBLEM_DEVICE_BINDING_MISMATCH = "device_binding_mismatch"
private const val PROBLEM_PASSWORD_CHANGE_REQUIRED = "password_change_required"
private val DEVICE_LOGIN_JSON_SECRET_REGEX =
    Regex(
        """("(?:device_code|user_code|match_code|binding_secret|access_token|refresh_token|profile_token)"\s*:\s*")([^"]*)(")""",
        RegexOption.IGNORE_CASE,
    )

/**
 * Client for Silo API v2 device login, account verification, profile inspection, and session
 * cleanup endpoints (`/api/v2/auth/device/{capability,start,poll,cancel}`,
 * `/api/v2/account/me`, `/api/v2/profiles`, and `/api/v2/auth/logout`).
 */
class SiloDeviceLoginClient(
    private val httpClientProvider: () -> HttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
) : SiloDeviceLoginClientPort {
    constructor(
        httpClient: HttpClient,
        clock: () -> Long = System::currentTimeMillis,
    ) : this({ httpClient }, clock)

    private val httpClient: HttpClient
        get() = httpClientProvider()

    private fun clientFor(
        normalizedBaseUrl: String,
        secretsToRedact: List<String> = emptyList(),
    ): MediaServerHttpClient =
        MediaServerHttpClient(
            provider = SiloMediaServerAdapter.PROVIDER_NAME,
            displayName = "Silo",
            httpClient = httpClient,
            allowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(normalizedBaseUrl)),
            forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
            sanitizeMessage = { raw -> sanitizeMessage(raw, secretsToRedact) },
        )

    override suspend fun getCapability(baseUrl: String): Either<MiruError, SiloDeviceLoginCapability> =
        either {
            val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
            val client = clientFor(normalizedBaseUrl)
            val response =
                client
                    .executeRaw(
                        url = "$normalizedBaseUrl$DEVICE_CAPABILITY_PATH",
                        method = HttpMethod.Get,
                        operation = "check Silo device login capability",
                        notFoundResource = "Silo device login capability",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            if (response.status == HttpStatusCode.NotFound) {
                return@either SiloDeviceLoginCapability.NOT_CONFIGURED
            }
            if (!response.status.isSuccess()) {
                raise(
                    client.mapStatusError(
                        status = response.status,
                        operation = "check Silo device login capability",
                        notFoundResource = "Silo device login capability",
                    ),
                )
            }

            val bodyText = client.readBodyText(response, "check Silo device login capability").bind()
            val dto = client.decodeJson<SiloDeviceLoginCapabilityDto>(bodyText, "check Silo device login capability").bind()
            SiloDeviceLoginCapability(
                state = dto.state?.trim()?.takeIf { it.isNotEmpty() } ?: SiloDeviceLoginCapability.STATE_NOT_CONFIGURED,
                cancel = dto.cancel,
                openedSignal = dto.openedSignal,
                sessionBinding = dto.sessionBinding,
            )
        }

    override suspend fun startDeviceLogin(
        baseUrl: String,
        deviceName: String,
        devicePlatform: String,
        binding: String?,
    ): Either<MiruError, SiloDeviceLoginStartResult> =
        either {
            val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
            val normalizedDeviceName = normalizeDeviceName(deviceName)
            val normalizedPlatform = normalizeDevicePlatform(devicePlatform)
            val normalizedBinding = binding?.trim()?.takeIf { it.isNotEmpty() }
            val requestBody =
                SiloDeviceLoginStartRequestDto(
                    deviceName = normalizedDeviceName,
                    devicePlatform = normalizedPlatform,
                    clientPurpose = SILO_DEVICE_LOGIN_CLIENT_PURPOSE,
                    temporary = false,
                    binding = normalizedBinding,
                )

            val dto =
                clientFor(normalizedBaseUrl)
                    .executeJson<SiloDeviceLoginStartResponseDto>(
                        url = "$normalizedBaseUrl$DEVICE_START_PATH",
                        method = HttpMethod.Post,
                        operation = "start Silo device login",
                        notFoundResource = "Silo device login",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(requestBody))
                    }.bind()

            val deviceCode = dto.deviceCode?.trim()?.takeIf { it.isNotEmpty() }
            val userCode = dto.userCode?.trim()?.takeIf { it.isNotEmpty() }
            ensure(deviceCode != null && userCode != null) {
                MiruError.UpstreamUnavailable(
                    provider = SiloMediaServerAdapter.PROVIDER_NAME,
                    message = "Silo device login start response was missing device_code or user_code",
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }

            val expiresAtMs =
                IsoTimestampParser.parsePositiveEpochMillis(dto.expiresAt)
                    ?: dto.expiresIn?.takeIf { it > 0L }?.let { seconds -> clock() + seconds * MILLIS_PER_SECOND }

            SiloDeviceLoginStartResult(
                deviceCode = deviceCode,
                userCode = userCode,
                verificationUri = dto.verificationUri?.trim()?.takeIf { it.isNotEmpty() },
                verificationUriComplete = dto.verificationUriComplete?.trim()?.takeIf { it.isNotEmpty() },
                expiresAtMs = expiresAtMs,
                pollIntervalSeconds = dto.interval?.takeIf { it > 0 },
            )
        }

    override suspend fun pollDeviceLogin(
        baseUrl: String,
        deviceCode: String,
        bindingSecret: String?,
    ): Either<MiruError, SiloDeviceLoginPollOutcome> =
        either {
            val normalizedDeviceCode = deviceCode.trim()
            ensure(normalizedDeviceCode.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Silo device code must not be blank",
                    fieldErrors = mapOf("deviceCode" to "must not be blank"),
                )
            }
            val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
            val normalizedBindingSecret = bindingSecret?.trim()?.takeIf { it.isNotEmpty() }
            val secrets = listOfNotNull(normalizedDeviceCode, normalizedBindingSecret)
            val client = clientFor(normalizedBaseUrl, secrets)
            val requestBody =
                SiloDeviceLoginPollRequestDto(
                    deviceCode = normalizedDeviceCode,
                    bindingSecret = normalizedBindingSecret,
                )

            val response =
                client
                    .executeRaw(
                        url = "$normalizedBaseUrl$DEVICE_POLL_PATH",
                        method = HttpMethod.Post,
                        operation = "poll Silo device login",
                        notFoundResource = "Silo device login session",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(requestBody))
                    }.bind()

            if (response.status == HttpStatusCode.NotFound) {
                return@either SiloDeviceLoginPollOutcome.Expired
            }
            if (response.status == HttpStatusCode.Forbidden) {
                val errorBody = client.readBodyText(response, "poll Silo device login").getOrNull().orEmpty()
                if (hasProblemCode(errorBody, PROBLEM_DEVICE_BINDING_MISMATCH)) {
                    raise(
                        MiruError.UpstreamAuthError(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message = "Silo rejected device login poll due to session binding mismatch (HTTP 403)",
                            detail = "Device login session binding did not match. Please start a new sign-in attempt.",
                            reason = UpstreamAuthReason.INVALID_CREDENTIALS,
                            httpStatusCode = response.status.value,
                        ),
                    )
                }
                raise(
                    client.mapStatusError(
                        status = response.status,
                        operation = "poll Silo device login",
                        notFoundResource = "Silo device login session",
                    ),
                )
            }
            if (!response.status.isSuccess()) {
                raise(
                    client.mapStatusError(
                        status = response.status,
                        operation = "poll Silo device login",
                        notFoundResource = "Silo device login session",
                    ),
                )
            }

            val bodyText = client.readBodyText(response, "poll Silo device login").bind()
            val dto = client.decodeJson<SiloDeviceLoginPollResponseDto>(bodyText, "poll Silo device login").bind()
            mapPollOutcome(dto, secrets).bind()
        }

    override suspend fun getCurrentAccount(
        baseUrl: String,
        accessToken: String,
    ): Either<MiruError, SiloDeviceAccountInfo> =
        either {
            val normalizedAccessToken = accessToken.trim()
            ensure(normalizedAccessToken.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Silo access token must not be blank",
                    fieldErrors = mapOf("accessToken" to "must not be blank"),
                )
            }
            val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
            val dto =
                clientFor(normalizedBaseUrl, listOf(normalizedAccessToken))
                    .executeJson<SiloDeviceLoginUserDto>(
                        url = "$normalizedBaseUrl$ACCOUNT_ME_PATH",
                        method = HttpMethod.Get,
                        operation = "fetch Silo account profile",
                        notFoundResource = "Silo account",
                    ) {
                        header(HttpHeaders.Authorization, "Bearer $normalizedAccessToken")
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            dto.toDomainAccountInfoOrNull()
                ?: raise(
                    MiruError.UpstreamUnavailable(
                        provider = SiloMediaServerAdapter.PROVIDER_NAME,
                        message = "Silo account response was missing id or username",
                        reason = UpstreamFailureReason.INVALID_RESPONSE,
                    ),
                )
        }

    override suspend fun listProfiles(
        baseUrl: String,
        accessToken: String,
    ): Either<MiruError, SiloProfilesOutcome> =
        either {
            val normalizedAccessToken = accessToken.trim()
            ensure(normalizedAccessToken.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Silo access token must not be blank",
                    fieldErrors = mapOf("accessToken" to "must not be blank"),
                )
            }
            val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
            val client = clientFor(normalizedBaseUrl, listOf(normalizedAccessToken))
            val response =
                client
                    .executeRaw(
                        url = "$normalizedBaseUrl$PROFILES_PATH",
                        method = HttpMethod.Get,
                        operation = "list Silo account profiles",
                        notFoundResource = "Silo profiles",
                    ) {
                        header(HttpHeaders.Authorization, "Bearer $normalizedAccessToken")
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            if (response.status == HttpStatusCode.Forbidden) {
                val errorBody = client.readBodyText(response, "list Silo account profiles").getOrNull().orEmpty()
                if (hasProblemCode(errorBody, PROBLEM_PASSWORD_CHANGE_REQUIRED)) {
                    return@either SiloProfilesOutcome.PasswordChangeRequired
                }
                raise(
                    client.mapStatusError(
                        status = response.status,
                        operation = "list Silo account profiles",
                        notFoundResource = "Silo profiles",
                    ),
                )
            }
            if (!response.status.isSuccess()) {
                raise(
                    client.mapStatusError(
                        status = response.status,
                        operation = "list Silo account profiles",
                        notFoundResource = "Silo profiles",
                    ),
                )
            }

            val bodyText = client.readBodyText(response, "list Silo account profiles").bind()
            val dto = client.decodeJson<SiloDeviceProfileCollectionDto>(bodyText, "list Silo account profiles").bind()
            val profiles =
                dto.items.orEmpty().mapNotNull { item ->
                    val id = item.id?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    SiloDeviceProfileInfo(
                        id = id,
                        name = item.name?.trim().orEmpty(),
                        hasPin = item.hasPin,
                        isPrimary = item.isPrimary,
                        isChild = item.isChild,
                        avatarUrl = item.avatarUrl?.trim()?.takeIf { it.isNotEmpty() },
                    )
                }
            SiloProfilesOutcome.Loaded(profiles)
        }

    override suspend fun logoutBestEffort(
        baseUrl: String,
        accessToken: String,
    ) {
        val trimmedToken = accessToken.trim()
        if (trimmedToken.isEmpty()) return
        val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
        val secrets = listOf(trimmedToken)
        clientFor(normalizedBaseUrl, secrets)
            .executeRaw(
                url = "$normalizedBaseUrl$LOGOUT_PATH",
                method = HttpMethod.Post,
                operation = "logout Silo temporary device login session",
                notFoundResource = "Silo device login session",
            ) {
                header(HttpHeaders.Authorization, "Bearer $trimmedToken")
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            }.fold(
                ifLeft = { err ->
                    siloDeviceLoginLogger.debug(
                        "Best-effort Silo device login logout failed: {}",
                        sanitizeMessage(err.message, secrets),
                    )
                },
                ifRight = { response ->
                    if (!response.status.isSuccess()) {
                        siloDeviceLoginLogger.debug(
                            "Best-effort Silo device login logout returned HTTP {}",
                            response.status.value,
                        )
                    }
                },
            )
    }

    override suspend fun cancelBestEffort(
        baseUrl: String,
        deviceCode: String,
    ) {
        val trimmedCode = deviceCode.trim()
        if (trimmedCode.isEmpty()) return
        val normalizedBaseUrl = normalizeBaseUrl(baseUrl)
        val secrets = listOf(trimmedCode)
        clientFor(normalizedBaseUrl, secrets)
            .executeRaw(
                url = "$normalizedBaseUrl$DEVICE_CANCEL_PATH",
                method = HttpMethod.Post,
                operation = "cancel Silo device login session",
                notFoundResource = "Silo device login session",
            ) {
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                contentType(ContentType.Application.Json)
                setBody(MiruJson.encodeToString(SiloDeviceLoginCancelRequestDto(deviceCode = trimmedCode)))
            }.fold(
                ifLeft = { err ->
                    siloDeviceLoginLogger.debug(
                        "Best-effort Silo device login cancel failed: {}",
                        sanitizeMessage(err.message, secrets),
                    )
                },
                ifRight = { response ->
                    if (!response.status.isSuccess() && response.status != HttpStatusCode.NotFound) {
                        siloDeviceLoginLogger.debug(
                            "Best-effort Silo device login cancel returned HTTP {}",
                            response.status.value,
                        )
                    }
                },
            )
    }

    private fun mapPollOutcome(
        dto: SiloDeviceLoginPollResponseDto,
        secretsToRedact: List<String>,
    ): Either<MiruError, SiloDeviceLoginPollOutcome> =
        either {
            when (val status = dto.status?.trim()?.lowercase(Locale.ROOT)) {
                "pending" ->
                    SiloDeviceLoginPollOutcome.Pending(
                        opened = dto.opened == true,
                        pollAfterSeconds = dto.pollAfter?.takeIf { it > 0 },
                        expiresAtMs = IsoTimestampParser.parsePositiveEpochMillis(dto.expiresAt),
                    )

                "approved" -> {
                    val accessToken = dto.tokens?.accessToken?.trim()?.takeIf { it.isNotEmpty() }
                    ensure(accessToken != null) {
                        MiruError.UpstreamAuthError(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message = "Silo device login approval response did not include an access token",
                            reason = UpstreamAuthReason.INVALID_CREDENTIALS,
                        )
                    }
                    SiloDeviceLoginPollOutcome.Approved(
                        accessToken = accessToken,
                        user = dto.tokens.user?.toDomainAccountInfoOrNull(),
                        profileId = dto.profileId?.trim()?.takeIf { it.isNotEmpty() },
                    )
                }

                "denied" -> SiloDeviceLoginPollOutcome.Denied
                "canceled", "cancelled" -> SiloDeviceLoginPollOutcome.Canceled
                "expired" -> SiloDeviceLoginPollOutcome.Expired
                "consumed" -> SiloDeviceLoginPollOutcome.Consumed
                else ->
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = SiloMediaServerAdapter.PROVIDER_NAME,
                            message =
                                "Silo returned an unexpected device login poll status " +
                                    "'${sanitizeMessage(status ?: "<missing>", secretsToRedact)}'",
                            reason = UpstreamFailureReason.INVALID_RESPONSE,
                        ),
                    )
            }
        }

    private fun SiloDeviceLoginUserDto.toDomainAccountInfoOrNull(): SiloDeviceAccountInfo? {
        val normalizedId = id?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val normalizedUsername = username?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return SiloDeviceAccountInfo(
            id = normalizedId,
            username = normalizedUsername,
            email = email?.trim()?.takeIf { it.isNotEmpty() },
            passwordChangeRequired = passwordChangeRequired,
            role = role?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun hasProblemCode(
        bodyText: String,
        expectedCode: String,
    ): Boolean {
        if (bodyText.isBlank()) return false
        val dto = Either.catch { MiruJson.decodeFromString<SiloDeviceProblemDto>(bodyText) }.getOrNull() ?: return false
        return matchesProblemIdentifier(dto.type, expectedCode) ||
            matchesProblemIdentifier(dto.code, expectedCode) ||
            dto.errors.orEmpty().any { err -> matchesProblemIdentifier(err.code, expectedCode) }
    }

    private fun matchesProblemIdentifier(
        raw: String?,
        expectedCode: String,
    ): Boolean {
        val normalized = raw?.trim()?.trimEnd('/')?.lowercase(Locale.ROOT) ?: return false
        if (normalized == expectedCode) return true
        return normalized.substringAfterLast('/') == expectedCode ||
            normalized.substringAfterLast(':') == expectedCode
    }

    private fun normalizeBaseUrl(baseUrl: String): String = baseUrl.trim().trimEnd('/')

    private fun normalizeDeviceName(deviceName: String): String =
        deviceName
            .filterNot(::isControlChar)
            .trim()
            .ifEmpty { DEFAULT_DEVICE_NAME }
            .take(SILO_DEVICE_LOGIN_MAX_DEVICE_NAME_LENGTH)

    private fun normalizeDevicePlatform(devicePlatform: String): String =
        devicePlatform
            .filterNot(::isControlChar)
            .trim()
            .ifEmpty { SILO_DEVICE_LOGIN_DEFAULT_PLATFORM }
            .take(SILO_DEVICE_LOGIN_MAX_DEVICE_PLATFORM_LENGTH)

    private fun isControlChar(ch: Char): Boolean = ch.code < ASCII_SPACE || ch.code == ASCII_DEL

    private fun sanitizeMessage(
        raw: String?,
        secretsToRedact: List<String>,
    ): String {
        val nonBlank = raw?.takeIf { it.isNotBlank() } ?: "unexpected upstream error"
        var text = redactSiloSecrets(nonBlank)
        text = DEVICE_LOGIN_JSON_SECRET_REGEX.replace(text, "$1***$3")
        for (secret in secretsToRedact) {
            if (secret.isNotEmpty()) {
                text = text.replace(secret, "***")
                val encoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
                if (encoded.isNotEmpty()) {
                    text = text.replace(encoded, "***")
                }
            }
        }
        return text
    }
}
