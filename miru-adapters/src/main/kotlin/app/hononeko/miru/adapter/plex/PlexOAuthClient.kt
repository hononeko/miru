package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.DiscoveredPlexConnection
import app.hononeko.miru.adapter.DiscoveredPlexServer
import app.hononeko.miru.adapter.PlexOAuthClientPort
import app.hononeko.miru.adapter.PlexPinPollResult
import app.hononeko.miru.adapter.PlexPinStart
import app.hononeko.miru.adapter.PlexVerifiedUser
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant

private const val DEFAULT_PLEX_TV_BASE_URL = "https://plex.tv"
private const val PLEX_AUTH_BASE_URL = "https://app.plex.tv/auth"
private const val PLEX_TV_PROVIDER = "plex.tv"
private const val DEFAULT_PIN_TTL_MS = 15 * 60 * 1000L
private const val MILLIS_PER_SECOND = 1_000L
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

@Serializable
internal data class PlexIdentityEnvelopeDto(
    @SerialName("MediaContainer")
    val mediaContainer: PlexIdentityContainerDto? = null,
)

@Serializable
internal data class PlexIdentityContainerDto(
    val machineIdentifier: String? = null,
)

@Serializable
internal data class PlexPinDto(
    val id: Long,
    val code: String,
    val clientIdentifier: String? = null,
    val expiresIn: Long? = null,
    val expiresAt: String? = null,
    val authToken: String? = null,
) {
    override fun toString(): String =
        "PlexPinDto(id=$id, code=***, clientIdentifier=$clientIdentifier, expiresIn=$expiresIn, expiresAt=$expiresAt, " +
            "authToken=${if (authToken != null) "***" else "null"})"
}

@Serializable
internal data class PlexOAuthUserDto(
    val id: Long? = null,
    val username: String? = null,
    val title: String? = null,
    val email: String? = null,
) {
    override fun toString(): String =
        "PlexOAuthUserDto(id=$id, username=$username, title=$title, email=${if (email != null) "***" else "null"})"
}

@Serializable
internal data class PlexResourceDto(
    val name: String,
    val product: String? = null,
    val productVersion: String? = null,
    val platform: String? = null,
    val clientIdentifier: String,
    val provides: String? = null,
    val owned: FlexibleBoolean? = null,
    val accessToken: String? = null,
    val presence: FlexibleBoolean? = null,
    val connections: List<PlexResourceConnectionDto>? = null,
) {
    override fun toString(): String =
        "PlexResourceDto(name=$name, clientIdentifier=$clientIdentifier, provides=$provides, owned=$owned, " +
            "accessToken=${if (accessToken != null) "***" else "null"}, presence=$presence)"
}

@Serializable
internal data class PlexResourceConnectionDto(
    val protocol: String? = null,
    val address: String? = null,
    val port: Int? = null,
    val uri: String,
    val local: FlexibleBoolean? = null,
    val relay: FlexibleBoolean? = null,
    @SerialName("IPv6")
    val ipv6: FlexibleBoolean? = null,
)

/**
 * Client for Plex.tv PIN OAuth (`POST /api/v2/pins`, `GET /api/v2/pins/{id}`) and server resource discovery
 * (`GET /api/v2/resources`). Accepts a lazy [httpClientProvider] so no HTTP client pool or selector thread
 * is allocated until OAuth is actually invoked.
 */
class PlexOAuthClient(
    private val httpClientProvider: () -> HttpClient,
    plexTvBaseUrl: String = DEFAULT_PLEX_TV_BASE_URL,
    private val appVersion: String = "0.1.0",
    private val clock: () -> Long = System::currentTimeMillis,
    private val identityHttpClientFactory: ((String) -> HttpClient)? = null,
) : PlexOAuthClientPort {
    constructor(
        httpClient: HttpClient,
        plexTvBaseUrl: String = DEFAULT_PLEX_TV_BASE_URL,
        appVersion: String = "0.1.0",
        clock: () -> Long = System::currentTimeMillis,
        identityHttpClientFactory: ((String) -> HttpClient)? = null,
    ) : this({ httpClient }, plexTvBaseUrl, appVersion, clock, identityHttpClientFactory)

    private val httpClient: HttpClient
        get() = httpClientProvider()
    private val baseUrl: String = plexTvBaseUrl.trim().trimEnd('/')
    private val allowedPlexTvOrigins: Set<ServerOrigin> = setOfNotNull(ServerOrigin.fromHttpUrl(baseUrl))

    private fun plexTvHttp(secretToRedact: String? = null): MediaServerHttpClient =
        MediaServerHttpClient(
            provider = PLEX_TV_PROVIDER,
            displayName = "Plex.tv",
            httpClient = httpClient,
            allowedOrigins = allowedPlexTvOrigins,
            forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
            sanitizeMessage = { raw -> sanitizeMessage(raw, secretToRedact) },
        )

    override suspend fun createPin(
        clientIdentifier: String,
        deviceName: String?,
    ): Either<MiruError, PlexPinStart> =
        either {
            ensure(clientIdentifier.isNotBlank()) {
                MiruError.ValidationError(
                    message = "Plex client identifier must not be blank",
                    fieldErrors = mapOf("clientIdentifier" to "must not be blank"),
                )
            }

            val dto =
                plexTvHttp()
                    .executeJson<PlexPinDto>(
                        url = "$baseUrl/api/v2/pins",
                        method = HttpMethod.Post,
                        operation = "create Plex OAuth PIN",
                        notFoundResource = "Plex.tv resource",
                    ) {
                        applyPlexHeaders(clientIdentifier, deviceName)
                        parameter("strong", true)
                    }.bind()

            val expiresAtMs = resolveExpiresAtMs(dto.expiresAt, dto.expiresIn)
            PlexPinStart(
                pinId = dto.id,
                code = dto.code,
                authUrl = buildAuthUrl(clientIdentifier = clientIdentifier, code = dto.code, deviceName = deviceName),
                expiresAtMs = expiresAtMs,
            )
        }

    override suspend fun pollPin(
        pinId: Long,
        code: String,
        clientIdentifier: String,
        deviceName: String?,
    ): Either<MiruError, PlexPinPollResult> =
        either {
            val client = plexTvHttp(secretToRedact = code)
            val response =
                client
                    .executeRaw(
                        url = "$baseUrl/api/v2/pins/$pinId",
                        method = HttpMethod.Get,
                        operation = "poll Plex OAuth PIN",
                        notFoundResource = "Plex.tv resource",
                    ) {
                        applyPlexHeaders(clientIdentifier, deviceName)
                        parameter("code", code)
                    }.bind()

            if (response.status == HttpStatusCode.NotFound) {
                return@either PlexPinPollResult.Expired
            }
            if (response.status.value !in 200..299) {
                raise(client.mapStatusError(response.status, "poll Plex OAuth PIN", "Plex.tv resource"))
            }

            val bodyText = client.readBodyText(response, "poll Plex OAuth PIN").bind()
            val dto = client.decodeJson<PlexPinDto>(bodyText, "poll Plex OAuth PIN").bind()
            val token = dto.authToken?.trim()?.takeIf { it.isNotEmpty() }
            if (token != null) {
                return@either PlexPinPollResult.Authorized(token)
            }

            val expiresAtMs = resolveExpiresAtMs(dto.expiresAt, dto.expiresIn)
            if (expiresAtMs <= clock() || (dto.expiresIn != null && dto.expiresIn <= 0L)) {
                PlexPinPollResult.Expired
            } else {
                PlexPinPollResult.Pending(expiresAtMs)
            }
        }

    override suspend fun fetchUser(
        authToken: String,
        clientIdentifier: String,
        deviceName: String?,
    ): Either<MiruError, PlexVerifiedUser> =
        either {
            ensure(authToken.isNotBlank()) {
                MiruError.Unauthorized("Plex OAuth token is missing")
            }
            val dto =
                plexTvHttp(secretToRedact = authToken)
                    .executeJson<PlexOAuthUserDto>(
                        url = "$baseUrl/api/v2/user",
                        method = HttpMethod.Get,
                        operation = "fetch Plex user identity",
                        notFoundResource = "Plex.tv user",
                    ) {
                        applyPlexHeaders(clientIdentifier, deviceName)
                        header(PLEX_TOKEN_HEADER, authToken)
                    }.bind()
            val userId =
                dto.id?.takeIf { it > 0L }
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = PLEX_TV_PROVIDER,
                            message = "Plex.tv user response did not include a valid account id",
                        ),
                    )
            PlexVerifiedUser(
                id = userId,
                username = dto.username?.trim()?.takeIf { it.isNotEmpty() },
                title = dto.title?.trim()?.takeIf { it.isNotEmpty() },
                email = dto.email?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

    override suspend fun fetchResources(
        authToken: String,
        clientIdentifier: String,
    ): Either<MiruError, List<DiscoveredPlexServer>> =
        either {
            ensure(authToken.isNotBlank()) {
                MiruError.Unauthorized("Plex OAuth token is missing")
            }

            val resources =
                plexTvHttp(secretToRedact = authToken)
                    .executeJson<List<PlexResourceDto>>(
                        url = "$baseUrl/api/v2/resources",
                        method = HttpMethod.Get,
                        operation = "fetch Plex server resources",
                        notFoundResource = "Plex.tv resource",
                    ) {
                        applyPlexHeaders(clientIdentifier)
                        header(PLEX_TOKEN_HEADER, authToken)
                        parameter("includeHttps", 1)
                        parameter("includeRelay", 1)
                    }.bind()

            resources
                .filter(::providesServer)
                .map { resource ->
                    DiscoveredPlexServer(
                        name = resource.name,
                        machineId = resource.clientIdentifier,
                        productVersion = resource.productVersion,
                        platform = resource.platform,
                        owned = resource.owned ?: false,
                        presence = resource.presence ?: true,
                        accessToken = resource.accessToken?.trim()?.takeIf { it.isNotEmpty() },
                        connections = mapAndSortConnections(resource.connections.orEmpty()),
                    )
                }
        }

    private fun HttpRequestBuilder.applyPlexHeaders(
        clientIdentifier: String,
        deviceName: String? = null,
    ) {
        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        header("X-Plex-Product", "Miru")
        header("X-Plex-Version", appVersion)
        header("X-Plex-Client-Identifier", clientIdentifier)
        header("X-Plex-Device", sanitizePlexDeviceName(deviceName) ?: "Miru Server")
        header("X-Plex-Platform", "Web")
    }

    private fun resolveExpiresAtMs(
        expiresAt: String?,
        expiresInSeconds: Long?,
    ): Long {
        val parsed =
            expiresAt
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { raw -> Either.catch { Instant.parse(raw).toEpochMilli() }.getOrNull() }
        if (parsed != null) return parsed
        val ttlMs = expiresInSeconds?.let { it * MILLIS_PER_SECOND } ?: DEFAULT_PIN_TTL_MS
        return clock() + ttlMs
    }

    private fun buildAuthUrl(
        clientIdentifier: String,
        code: String,
        deviceName: String? = null,
    ): String {
        val encodedClientId = urlEncode(clientIdentifier)
        val encodedCode = urlEncode(code)
        val base = "$PLEX_AUTH_BASE_URL#?clientID=$encodedClientId&code=$encodedCode&context%5Bdevice%5D%5Bproduct%5D=Miru"
        val normalizedDevice = sanitizePlexDeviceName(deviceName)
        return if (normalizedDevice != null) {
            "$base&context%5Bdevice%5D%5BdeviceName%5D=${urlEncode(normalizedDevice)}"
        } else {
            base
        }
    }

    private fun sanitizePlexDeviceName(deviceName: String?): String? =
        deviceName
            ?.filter { ch -> ch.code >= ASCII_SPACE && ch.code != ASCII_DEL }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private fun providesServer(resource: PlexResourceDto): Boolean =
        resource.provides
            ?.split(',')
            ?.any { it.trim().equals("server", ignoreCase = true) }
            ?: false

    private fun mapAndSortConnections(connections: List<PlexResourceConnectionDto>): List<DiscoveredPlexConnection> =
        connections
            .mapNotNull { conn ->
                val normalizedUri = conn.uri.trim().trimEnd('/')
                if (!isValidHttpUri(normalizedUri)) return@mapNotNull null
                val protocol =
                    conn.protocol?.trim()?.lowercase()?.takeIf { it == "http" || it == "https" }
                        ?: if (normalizedUri.startsWith("https://", ignoreCase = true)) "https" else "http"
                DiscoveredPlexConnection(
                    uri = normalizedUri,
                    protocol = protocol,
                    local = conn.local ?: false,
                    relay = conn.relay ?: false,
                    ipv6 = conn.ipv6 ?: false,
                )
            }.distinctBy { it.uri }
            .sortedWith(
                compareBy<DiscoveredPlexConnection>(
                    { connectionTier(it) },
                    { if (it.protocol == "https") 0 else 1 },
                    { if (it.ipv6) 1 else 0 },
                    { it.uri },
                ),
            )

    /**
     * Queries a Plex Media Server's unauthenticated `/identity` endpoint (without sending any
     * `X-Plex-Token`) to verify that a custom connection URI actually serves the expected
     * `machineIdentifier` before Miru stores or transmits Plex credentials to it.
     */
    override suspend fun verifyServerIdentity(baseUrl: String): Either<MiruError, String> =
        either {
            val normalizedBaseUrl = baseUrl.trimEnd('/')
            val targetUrl = "$normalizedBaseUrl/identity"
            val dedicatedClient = identityHttpClientFactory?.invoke(normalizedBaseUrl)
            val body =
                try {
                    val activeClient = dedicatedClient ?: httpClient
                    val identityHttp =
                        MediaServerHttpClient(
                            provider = "plex",
                            displayName = "Plex",
                            httpClient = activeClient,
                            allowedOrigins = setOfNotNull(ServerOrigin.fromHttpUrl(normalizedBaseUrl)),
                            forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
                            sanitizeMessage = { raw -> sanitizeMessage(raw, null) },
                        )
                    val response =
                        identityHttp
                            .executeRaw(
                                url = targetUrl,
                                method = HttpMethod.Get,
                                operation = "verify Plex server identity",
                                notFoundResource = "Plex server identity",
                            ) {
                                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                            }.mapLeft { err ->
                                MiruError.ValidationError(
                                    message = "Unable to verify Plex server identity at custom connection URI",
                                    fieldErrors =
                                        mapOf(
                                            "connectionUri" to
                                                "could not reach Plex /identity endpoint: ${sanitizeMessage(err.message, null)}",
                                        ),
                                )
                            }.bind()

                    ensure(response.status.value in 200..299) {
                        MiruError.ValidationError(
                            message =
                                "Custom Plex connection URI did not return a valid Plex server identity (HTTP ${response.status.value})",
                            fieldErrors =
                                mapOf("connectionUri" to "failed Plex /identity verification (HTTP ${response.status.value})"),
                        )
                    }
                    identityHttp
                        .readBodyText(response, "verify Plex server identity")
                        .mapLeft { err ->
                            MiruError.ValidationError(
                                message = "Unable to verify Plex server identity at custom connection URI",
                                fieldErrors =
                                    mapOf(
                                        "connectionUri" to
                                            "could not read Plex /identity response: ${sanitizeMessage(err.message, null)}",
                                    ),
                            )
                        }.bind()
                } finally {
                    dedicatedClient?.close()
                }
            val machineId =
                Either
                    .catch {
                        MiruJson
                            .decodeFromString<PlexIdentityEnvelopeDto>(body)
                            .mediaContainer
                            ?.machineIdentifier
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    }.getOrNull()
            ensure(machineId != null) {
                MiruError.ValidationError(
                    message = "Custom Plex connection URI did not return a Plex machineIdentifier",
                    fieldErrors = mapOf("connectionUri" to "response from /identity did not include machineIdentifier"),
                )
            }
            machineId
        }

    private fun connectionTier(conn: DiscoveredPlexConnection): Int =
        when {
            conn.relay -> TIER_RELAY
            conn.local -> TIER_LOCAL_LAN
            else -> TIER_DIRECT_REMOTE
        }

    private fun isValidHttpUri(raw: String): Boolean =
        Either.catch {
            val uri = URI(raw)
            (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
                !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null
        }.getOrElse { false }

    private fun sanitizeMessage(
        raw: String?,
        secretToRedact: String?,
    ): String {
        val text = raw?.takeIf { it.isNotBlank() } ?: "unexpected upstream error"
        return if (!secretToRedact.isNullOrEmpty()) {
            text.replace(secretToRedact, "***")
        } else {
            text
        }
    }

    private companion object {
        const val PLEX_TOKEN_HEADER = "X-Plex-Token"
        const val TIER_LOCAL_LAN = 0
        const val TIER_DIRECT_REMOTE = 1
        const val TIER_RELAY = 2
    }
}
