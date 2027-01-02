package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.adapter.JellyfinCreatedAuthKey
import app.hononeko.miru.adapter.JellyfinPublicServerInfo
import app.hononeko.miru.adapter.JellyfinQuickConnectAuthSession
import app.hononeko.miru.adapter.JellyfinQuickConnectClientPort
import app.hononeko.miru.adapter.JellyfinQuickConnectInitiateResult
import app.hononeko.miru.adapter.JellyfinQuickConnectPollOutcome
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.domain.IsoTimestampParser
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.parameter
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

private val quickConnectLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.jellyfin.JellyfinQuickConnectClient")

/**
 * Client for Jellyfin Quick Connect endpoints (`/System/Info/Public`, `/QuickConnect/Enabled`,
 * `/QuickConnect/Initiate`, `/QuickConnect/Connect`, `/Users/AuthenticateWithQuickConnect`,
 * `/Auth/Keys`, and `/Sessions/Logout`).
 */
class JellyfinQuickConnectClient(
    private val httpClientProvider: () -> HttpClient,
    private val appVersion: String = "1.0.0",
) : JellyfinQuickConnectClientPort {
    constructor(
        httpClient: HttpClient,
        appVersion: String = "1.0.0",
    ) : this({ httpClient }, appVersion)

    private val httpClient: HttpClient
        get() = httpClientProvider()

    private fun clientFor(
        normalizedBaseUrl: String,
        secretsToRedact: List<String> = emptyList(),
    ): MediaServerHttpClient =
        MediaServerHttpClient(
            provider = JellyfinMediaServerAdapter.PROVIDER_NAME,
            displayName = "Jellyfin",
            httpClient = httpClient,
            allowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(normalizedBaseUrl)),
            forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
            sanitizeMessage = { raw -> sanitizeMessage(raw, secretsToRedact) },
        )

    override suspend fun fetchPublicSystemInfo(baseUrl: String): Either<MiruError, JellyfinPublicServerInfo> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            val client = clientFor(normalizedBaseUrl)
            val response =
                client
                    .executeRaw(
                        url = "$normalizedBaseUrl/System/Info/Public",
                        method = HttpMethod.Get,
                        operation = "inspect Jellyfin public system info",
                        notFoundResource = "Jellyfin Quick Connect resource",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            if (response.status == HttpStatusCode.NotFound) {
                raise(notJellyfinServerError())
            }
            if (!response.status.isSuccess()) {
                raise(client.mapStatusError(response.status, "inspect Jellyfin public system info", "Jellyfin Quick Connect resource"))
            }

            val bodyText = client.readBodyText(response, "inspect Jellyfin public system info").bind()
            val dto =
                client
                    .decodeJson<JellyfinSystemInfoDto>(bodyText, "inspect Jellyfin public system info")
                    .mapLeft { notJellyfinServerError() }
                    .bind()

            val id = dto.id?.trim()?.takeIf { it.isNotEmpty() } ?: raise(notJellyfinServerError())
            val serverName = dto.serverName?.trim()?.takeIf { it.isNotEmpty() } ?: raise(notJellyfinServerError())
            val version = dto.version?.trim()?.takeIf { it.isNotEmpty() }

            JellyfinPublicServerInfo(
                id = id,
                serverName = serverName,
                version = version,
            )
        }

    override suspend fun isQuickConnectEnabled(baseUrl: String): Either<MiruError, Boolean> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            val client = clientFor(normalizedBaseUrl)
            val response =
                client
                    .executeRaw(
                        url = "$normalizedBaseUrl/QuickConnect/Enabled",
                        method = HttpMethod.Get,
                        operation = "check Jellyfin Quick Connect status",
                        notFoundResource = "Jellyfin Quick Connect resource",
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            if (response.status == HttpStatusCode.NotFound) {
                return@either false
            }
            if (!response.status.isSuccess()) {
                raise(client.mapStatusError(response.status, "check Jellyfin Quick Connect status", "Jellyfin Quick Connect resource"))
            }

            val bodyText = client.readBodyText(response, "check Jellyfin Quick Connect status").bind()
            client.decodeJson<Boolean>(bodyText, "check Jellyfin Quick Connect status").bind()
        }

    override suspend fun initiateQuickConnect(
        baseUrl: String,
        deviceId: String,
        deviceName: String,
    ): Either<MiruError, JellyfinQuickConnectInitiateResult> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            val dto =
                clientFor(normalizedBaseUrl)
                    .executeJson<JellyfinQuickConnectResultDto>(
                        url = "$normalizedBaseUrl/QuickConnect/Initiate",
                        method = HttpMethod.Post,
                        operation = "initiate Jellyfin Quick Connect",
                        notFoundResource = "Jellyfin Quick Connect resource",
                    ) {
                        header(HttpHeaders.Authorization, buildMediaBrowserAuthHeader(null, deviceId, appVersion, deviceName))
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            val secret = dto.secret?.trim()?.takeIf { it.isNotEmpty() }
            val code = dto.code?.trim()?.takeIf { it.isNotEmpty() }
            ensure(secret != null && code != null) {
                MiruError.UpstreamUnavailable(
                    provider = JellyfinMediaServerAdapter.PROVIDER_NAME,
                    message = "Jellyfin Quick Connect initiation response was missing secret or code",
                )
            }

            JellyfinQuickConnectInitiateResult(
                secret = secret,
                code = code,
                dateAddedMs = parseIsoTimestampMs(dto.dateAdded),
            )
        }

    override suspend fun checkQuickConnect(
        baseUrl: String,
        secret: String,
        deviceId: String,
        deviceName: String,
    ): Either<MiruError, JellyfinQuickConnectPollOutcome> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            val client = clientFor(normalizedBaseUrl, listOf(secret))
            val response =
                client
                    .executeRaw(
                        url = "$normalizedBaseUrl/QuickConnect/Connect",
                        method = HttpMethod.Get,
                        operation = "poll Jellyfin Quick Connect",
                        notFoundResource = "Jellyfin Quick Connect resource",
                    ) {
                        header(HttpHeaders.Authorization, buildMediaBrowserAuthHeader(null, deviceId, appVersion, deviceName))
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        parameter("secret", secret)
                    }.bind()

            if (response.status == HttpStatusCode.NotFound) {
                return@either JellyfinQuickConnectPollOutcome.Expired
            }
            if (!response.status.isSuccess()) {
                raise(client.mapStatusError(response.status, "poll Jellyfin Quick Connect", "Jellyfin Quick Connect resource"))
            }

            val bodyText = client.readBodyText(response, "poll Jellyfin Quick Connect").bind()
            val dto = client.decodeJson<JellyfinQuickConnectResultDto>(bodyText, "poll Jellyfin Quick Connect").bind()

            if (dto.authenticated == true) {
                JellyfinQuickConnectPollOutcome.Authenticated
            } else {
                JellyfinQuickConnectPollOutcome.Pending
            }
        }

    override suspend fun authenticateWithQuickConnect(
        baseUrl: String,
        secret: String,
        deviceId: String,
        deviceName: String,
    ): Either<MiruError, JellyfinQuickConnectAuthSession> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            val dto =
                clientFor(normalizedBaseUrl, listOf(secret))
                    .executeJson<JellyfinAuthenticationResultDto>(
                        url = "$normalizedBaseUrl/Users/AuthenticateWithQuickConnect",
                        method = HttpMethod.Post,
                        operation = "authenticate with Jellyfin Quick Connect",
                        notFoundResource = "Jellyfin Quick Connect resource",
                    ) {
                        header(HttpHeaders.Authorization, buildMediaBrowserAuthHeader(null, deviceId, appVersion, deviceName))
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        contentType(ContentType.Application.Json)
                        setBody(MiruJson.encodeToString(JellyfinQuickConnectAuthRequest(secret = secret)))
                    }.bind()

            val accessToken = dto.accessToken?.trim()?.takeIf { it.isNotEmpty() }
            ensure(accessToken != null) {
                MiruError.UpstreamAuthError(
                    provider = JellyfinMediaServerAdapter.PROVIDER_NAME,
                    message = "Jellyfin authentication response did not include an access token",
                )
            }

            JellyfinQuickConnectAuthSession(
                accessToken = accessToken,
                userId = dto.user?.id?.trim()?.takeIf { it.isNotEmpty() },
                userName = dto.user?.name?.trim()?.takeIf { it.isNotEmpty() },
                isAdministrator = dto.user?.policy?.isAdministrator == true,
            )
        }

    override suspend fun createApiKey(
        baseUrl: String,
        accessToken: String,
        deviceId: String,
        appName: String,
    ): Either<MiruError, Unit> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            clientFor(normalizedBaseUrl, listOf(accessToken))
                .executeRequest(
                    url = "$normalizedBaseUrl/Auth/Keys",
                    method = HttpMethod.Post,
                    operation = "create Jellyfin API key",
                    notFoundResource = "Jellyfin Quick Connect resource",
                ) {
                    header(HttpHeaders.Authorization, buildMediaBrowserAuthHeader(accessToken, deviceId, appVersion))
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    parameter("app", appName)
                }.map {}
                .bind()
        }

    override suspend fun listApiKeys(
        baseUrl: String,
        accessToken: String,
        deviceId: String,
    ): Either<MiruError, List<JellyfinCreatedAuthKey>> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            val response =
                clientFor(normalizedBaseUrl, listOf(accessToken))
                    .executeJson<JellyfinAuthKeysQueryResponse>(
                        url = "$normalizedBaseUrl/Auth/Keys",
                        method = HttpMethod.Get,
                        operation = "list Jellyfin API keys",
                        notFoundResource = "Jellyfin Quick Connect resource",
                    ) {
                        header(HttpHeaders.Authorization, buildMediaBrowserAuthHeader(accessToken, deviceId, appVersion))
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            // Jellyfin builds this list from its API key table and fills in only AppName, AccessToken
            // and DateCreated (AuthenticationManager.GetApiKeys in 10.11): Id is 0 and IsActive is
            // false for every key, and a deleted key is simply absent. Those fields carry no
            // information here, so they are ignored rather than used as filters.
            response.items.orEmpty().mapNotNull { item ->
                val token = item.accessToken?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val app = item.appName?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                JellyfinCreatedAuthKey(
                    accessToken = token,
                    appName = app,
                    dateCreatedMs = parseIsoTimestampMs(item.dateCreated),
                )
            }
        }

    override suspend fun logoutSessionBestEffort(
        baseUrl: String,
        accessToken: String,
        deviceId: String,
        deviceName: String,
    ) {
        val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
        clientFor(normalizedBaseUrl, listOf(accessToken))
            .executeRaw(
                url = "$normalizedBaseUrl/Sessions/Logout",
                method = HttpMethod.Post,
                operation = "logout Jellyfin temporary session",
                notFoundResource = "Jellyfin session",
            ) {
                header(HttpHeaders.Authorization, buildMediaBrowserAuthHeader(accessToken, deviceId, appVersion, deviceName))
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            }.fold(
                ifLeft = { err ->
                    quickConnectLogger.debug(
                        "Best-effort Jellyfin temporary session logout failed: {}",
                        err.message,
                    )
                },
                ifRight = { response ->
                    if (!response.status.isSuccess()) {
                        quickConnectLogger.debug("Best-effort Jellyfin temporary session logout returned HTTP {}", response.status.value)
                    }
                },
            )
    }

    suspend fun deleteApiKey(
        baseUrl: String,
        workingApiKey: String,
        keyToDelete: String,
        deviceId: String,
    ): Either<MiruError, Unit> =
        either {
            val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
            val encodedKey = URLEncoder.encode(keyToDelete, StandardCharsets.UTF_8).replace("+", "%20")
            val secretsToRedact = listOf(workingApiKey, keyToDelete, encodedKey)
            val client = clientFor(normalizedBaseUrl, secretsToRedact)
            val response =
                client
                    .executeRaw(
                        url = "$normalizedBaseUrl/Auth/Keys/$encodedKey",
                        method = HttpMethod.Delete,
                        operation = "revoke Jellyfin API key",
                        notFoundResource = "Jellyfin Quick Connect resource",
                    ) {
                        header(HttpHeaders.Authorization, buildMediaBrowserAuthHeader(workingApiKey, deviceId, appVersion))
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }.bind()

            if (!response.status.isSuccess() && response.status != HttpStatusCode.NotFound) {
                raise(client.mapStatusError(response.status, "revoke Jellyfin API key", "Jellyfin Quick Connect resource"))
            }
        }

    override suspend fun deleteApiKeyBestEffort(
        baseUrl: String,
        workingApiKey: String,
        keyToDelete: String,
        deviceId: String,
    ) {
        deleteApiKey(
            baseUrl = baseUrl,
            workingApiKey = workingApiKey,
            keyToDelete = keyToDelete,
            deviceId = deviceId,
        ).onLeft { err ->
            val encodedKey = URLEncoder.encode(keyToDelete, StandardCharsets.UTF_8).replace("+", "%20")
            quickConnectLogger.debug(
                "Best-effort Jellyfin API key deletion failed: {}",
                sanitizeMessage(err.message, listOf(workingApiKey, keyToDelete, encodedKey)),
            )
        }
    }

    private fun notJellyfinServerError(): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "The specified URL did not respond as a Jellyfin server",
            fieldErrors = mapOf("baseUrl" to "did not return valid Jellyfin /System/Info/Public metadata"),
        )

    private fun parseIsoTimestampMs(raw: String?): Long? =
        IsoTimestampParser.parseEpochMillis(raw, allowUtcLocalDateTime = true)

    private fun sanitizeMessage(
        raw: String?,
        secretsToRedact: List<String>,
    ): String {
        var text = raw?.takeIf { it.isNotBlank() } ?: "unexpected upstream error"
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

    companion object {
        const val MIRU_APP_NAME = "Miru"
    }
}
