package app.hononeko.miru.oidc.client

import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.adapter.http.readBoundedBodyText
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.config.OidcConfig
import app.hononeko.miru.domain.BlockedOutboundHostException
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URI
import app.hononeko.miru.auth.oidc.JwkSet
import app.hononeko.miru.auth.oidc.JwtVerificationFailure
import app.hononeko.miru.auth.oidc.OidcClientPort
import app.hononeko.miru.auth.oidc.OidcDiscoveryDocument
import app.hononeko.miru.auth.oidc.OidcErrorResponse
import app.hononeko.miru.auth.oidc.OidcIdTokenClaims
import app.hononeko.miru.auth.oidc.OidcJwtVerifier
import app.hononeko.miru.auth.oidc.OidcTokenResponse

class OidcClient(
    private val config: OidcConfig,
    private val jwtVerifier: OidcJwtVerifier = OidcJwtVerifier(),
    engine: HttpClientEngine? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val discoveryCacheTtlMs: Long = DEFAULT_DISCOVERY_CACHE_TTL_MS,
    private val jwksCacheTtlMs: Long = DEFAULT_JWKS_CACHE_TTL_MS,
    private val unknownKidRefreshCooldownMs: Long = DEFAULT_UNKNOWN_KID_REFRESH_COOLDOWN_MS,
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val validateSsrfDns: Boolean = engine == null,
    private val maxResponseBodyBytes: Int = DEFAULT_MAX_RESPONSE_BODY_BYTES,
    private val ipPolicy: OutboundIpPolicy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
) : OidcClientPort {
    private val httpClient =
        HardenedHttpClientFactory.createKtorClient(
            engine = engine,
            policy = ipPolicy,
            dnsResolver = if (validateSsrfDns) dnsResolver else SystemDnsResolver,
            targetLabel = "OIDC endpoint",
            fieldName = "issuerUrl",
            provider = PROVIDER_NAME,
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            readTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
            writeTimeoutMs = DEFAULT_REQUEST_TIMEOUT_MS,
        ) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = DEFAULT_REQUEST_TIMEOUT_MS
                connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
            }
        }

    private val discoveryMutex = Mutex()
    private var cachedDiscovery: CachedDiscovery? = null

    private val jwksMutex = Mutex()
    private var cachedJwks: CachedJwks? = null
    private var lastForcedJwksRefreshAtMs: Long? = null

    override fun close() {
        httpClient.close()
    }

    override suspend fun getDiscovery(): Either<MiruError, OidcDiscoveryDocument> =
        discoveryMutex.withLock {
            val now = clock()
            val current = cachedDiscovery
            if (current != null && now - current.fetchedAtMs < discoveryCacheTtlMs) {
                return@withLock Either.Right(current.document)
            }

            fetchDiscovery().onRight { doc ->
                cachedDiscovery = CachedDiscovery(document = doc, fetchedAtMs = now)
            }
        }

    override suspend fun verifyIdToken(
        idToken: String,
        expectedNonce: String?,
    ): Either<MiruError, OidcIdTokenClaims> =
        either {
            val discovery = getDiscovery().bind()
            val initialJwks = getOrFetchJwks(discovery.jwksUri, forceRefresh = false).bind()

            val firstAttempt =
                jwtVerifier.verifyDetailed(
                    idToken = idToken,
                    jwkSet = initialJwks,
                    expectedIssuer = discovery.issuer,
                    expectedClientId = config.clientId,
                    expectedNonce = expectedNonce,
                    groupsClaim = config.groupsClaim,
                )

            when (firstAttempt) {
                is Either.Right -> firstAttempt.value
                is Either.Left -> {
                    when (val failure = firstAttempt.value) {
                        is JwtVerificationFailure.UnknownKeyId -> {
                            val refreshedJwks = getOrFetchJwks(discovery.jwksUri, forceRefresh = true).bind()
                            jwtVerifier
                                .verify(
                                    idToken = idToken,
                                    jwkSet = refreshedJwks,
                                    expectedIssuer = discovery.issuer,
                                    expectedClientId = config.clientId,
                                    expectedNonce = expectedNonce,
                                    groupsClaim = config.groupsClaim,
                                ).bind()
                        }

                        is JwtVerificationFailure.Rejected -> raise(failure.error)
                    }
                }
            }
        }

    override suspend fun exchangeCode(
        code: String,
        codeVerifier: String,
    ): Either<MiruError, OidcTokenResponse> =
        either {
            val discovery = getDiscovery().bind()
            val tokenEndpoint =
                validateEndpointUrl(
                    rawUrl = discovery.tokenEndpoint,
                    fieldLabel = "token_endpoint",
                    resolveDns = true,
                ).bind()
            val (status, body) =
                try {
                    httpClient
                        .preparePost(tokenEndpoint) {
                            header(HttpHeaders.Accept, "application/json")
                            setBody(
                                FormDataContent(
                                    parameters {
                                        append("grant_type", "authorization_code")
                                        append("code", code)
                                        append("redirect_uri", config.redirectUri)
                                        append("client_id", config.clientId)
                                        append("code_verifier", codeVerifier)
                                        if (config.clientSecret.isNotBlank()) {
                                            append("client_secret", config.clientSecret)
                                        }
                                    },
                                ),
                            )
                        }.execute { response ->
                            readBodyText(response, "token", extraSecrets = listOf(code, codeVerifier))
                                .map { text -> response.status to text }
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BlockedOutboundHostException) {
                    raise(mapBlockedHostError(e, "token_endpoint"))
                } catch (e: Exception) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message =
                                redactSecrets(
                                    "Failed to reach OIDC token endpoint: ${e.message ?: "network error"}",
                                    listOf(code, codeVerifier),
                                ),
                            cause = null,
                        ),
                    )
                }.bind()

            if (!status.isSuccess()) {
                val parsedError = Either.catch { MiruJson.decodeFromString<OidcErrorResponse>(body) }.getOrNull()
                val detail =
                    parsedError?.error?.takeIf { it.isNotBlank() }
                        ?: "HTTP ${status.value}"
                raise(
                    MiruError.UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = redactSecrets("OIDC token exchange failed ($detail)"),
                    ),
                )
            }

            try {
                MiruJson.decodeFromString<OidcTokenResponse>(body)
            } catch (_: SerializationException) {
                raise(
                    MiruError.UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = "OIDC token endpoint returned invalid JSON",
                    ),
                )
            } catch (_: IllegalArgumentException) {
                raise(
                    MiruError.UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = "OIDC token endpoint returned invalid JSON",
                    ),
                )
            }
        }

    override suspend fun fetchUserInfo(accessToken: String): Either<MiruError, JsonObject?> =
        either {
            val discovery = getDiscovery().bind()
            val rawUserinfoEndpoint = discovery.userinfoEndpoint?.takeIf { it.isNotBlank() } ?: return@either null
            val userinfoEndpoint =
                validateEndpointUrl(
                    rawUrl = rawUserinfoEndpoint,
                    fieldLabel = "userinfo_endpoint",
                    resolveDns = true,
                ).bind()

            val body =
                try {
                    httpClient
                        .prepareGet(userinfoEndpoint) {
                            header(HttpHeaders.Authorization, "Bearer $accessToken")
                            header(HttpHeaders.Accept, "application/json")
                        }.execute { response ->
                            if (!response.status.isSuccess()) {
                                MiruError
                                    .UpstreamAuthError(
                                        provider = PROVIDER_NAME,
                                        message = "OIDC userinfo endpoint returned HTTP ${response.status.value}",
                                    ).left()
                            } else {
                                readBodyText(response, "userinfo", extraSecrets = listOf(accessToken))
                            }
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BlockedOutboundHostException) {
                    raise(mapBlockedHostError(e, "userinfo_endpoint"))
                } catch (e: Exception) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message =
                                redactSecrets(
                                    "Failed to reach OIDC userinfo endpoint: ${e.message ?: "network error"}",
                                    listOf(accessToken),
                                ),
                            cause = null,
                        ),
                    )
                }.bind()

            try {
                MiruJson.parseToJsonElement(body).jsonObject
            } catch (_: SerializationException) {
                raise(
                    MiruError.UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = "OIDC userinfo endpoint returned invalid JSON",
                    ),
                )
            } catch (_: IllegalArgumentException) {
                raise(
                    MiruError.UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = "OIDC userinfo endpoint returned invalid JSON",
                    ),
                )
            }
        }

    private suspend fun fetchDiscovery(): Either<MiruError, OidcDiscoveryDocument> =
        either {
            val rawDiscoveryUrl = "${config.issuerUrl.trimEnd('/')}/.well-known/openid-configuration"
            val discoveryUrl =
                validateEndpointUrl(
                    rawUrl = rawDiscoveryUrl,
                    fieldLabel = "discovery",
                    resolveDns = true,
                ).bind()

            val body =
                try {
                    httpClient
                        .prepareGet(discoveryUrl) {
                            header(HttpHeaders.Accept, "application/json")
                        }.execute { response ->
                            if (!response.status.isSuccess()) {
                                MiruError
                                    .UpstreamUnavailable(
                                        provider = PROVIDER_NAME,
                                        message = "OIDC discovery endpoint returned HTTP ${response.status.value}",
                                    ).left()
                            } else {
                                readBodyText(response, "discovery")
                            }
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BlockedOutboundHostException) {
                    raise(mapBlockedHostError(e, "discovery"))
                } catch (e: Exception) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = redactSecrets("Failed to fetch OIDC discovery metadata: ${e.message ?: "network error"}"),
                            cause = null,
                        ),
                    )
                }.bind()

            val document =
                try {
                    MiruJson.decodeFromString<OidcDiscoveryDocument>(body)
                } catch (_: SerializationException) {
                    raise(
                        MiruError.UpstreamAuthError(
                            provider = PROVIDER_NAME,
                            message = "OIDC discovery endpoint returned invalid JSON",
                        ),
                    )
                } catch (_: IllegalArgumentException) {
                    raise(
                        MiruError.UpstreamAuthError(
                            provider = PROVIDER_NAME,
                            message = "OIDC discovery endpoint returned invalid JSON",
                        ),
                    )
                }

            ensure(document.issuer.trimEnd('/') == config.issuerUrl.trimEnd('/')) {
                MiruError.UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "OIDC discovery issuer does not match configured OIDC_ISSUER_URL",
                )
            }
            validateDiscoveryEndpoints(document).bind()
            document
        }

    private fun validateDiscoveryEndpoints(document: OidcDiscoveryDocument): Either<MiruError, Unit> =
        either {
            val browserEndpoints =
                listOfNotNull(
                    "authorization_endpoint" to document.authorizationEndpoint,
                    document.endSessionEndpoint?.takeIf { it.isNotBlank() }?.let { "end_session_endpoint" to it },
                )
            val serverEndpoints =
                listOfNotNull(
                    "token_endpoint" to document.tokenEndpoint,
                    "jwks_uri" to document.jwksUri,
                    document.userinfoEndpoint?.takeIf { it.isNotBlank() }?.let { "userinfo_endpoint" to it },
                )
            for ((field, url) in browserEndpoints) {
                validateEndpointUrl(rawUrl = url, fieldLabel = field, resolveDns = false).map {}.bind()
            }
            for ((field, url) in serverEndpoints) {
                validateEndpointUrl(rawUrl = url, fieldLabel = field, resolveDns = true).map {}.bind()
            }
        }

    private fun validateEndpointUrl(
        rawUrl: String,
        fieldLabel: String,
        resolveDns: Boolean,
    ): Either<MiruError, String> =
        either {
            val validated =
                OutboundUrlSafety
                    .validateUrlSyntax(
                        rawUrl = rawUrl,
                        policy = ipPolicy,
                        urlLabel = "OIDC '$fieldLabel' URL",
                        fieldName = fieldLabel,
                        allowQueryAndFragment = true,
                        stripTrailingSlash = false,
                    ).mapLeft { err ->
                        val detail = err.fieldErrors[fieldLabel] ?: err.message
                        MiruError.UpstreamAuthError(
                            provider = PROVIDER_NAME,
                            message = "OIDC discovery '$fieldLabel' is invalid or blocked for SSRF protection: $detail",
                        )
                    }.bind()

            if (resolveDns && validateSsrfDns) {
                val host = URI(validated).host.orEmpty()
                OutboundUrlSafety
                    .resolveAndValidateHost(
                        host = host,
                        policy = ipPolicy,
                        targetLabel = "OIDC $fieldLabel",
                        fieldName = fieldLabel,
                        provider = PROVIDER_NAME,
                        resolveAll = dnsResolver::resolveAll,
                    ).mapLeft { err ->
                        when (err) {
                            is MiruError.ValidationError ->
                                MiruError.UpstreamAuthError(
                                    provider = PROVIDER_NAME,
                                    message =
                                        "OIDC '$fieldLabel' host is blocked for SSRF protection: " +
                                            (err.fieldErrors[fieldLabel] ?: err.message),
                                )

                            else -> err
                        }
                    }.map {}
                    .bind()
            }
            validated
        }

    private suspend fun getOrFetchJwks(
        jwksUri: String,
        forceRefresh: Boolean,
    ): Either<MiruError, JwkSet> =
        jwksMutex.withLock {
            val now = clock()
            val current = cachedJwks
            if (!forceRefresh && current != null && now - current.fetchedAtMs < jwksCacheTtlMs) {
                return@withLock Either.Right(current.jwkSet)
            }
            if (forceRefresh && current != null) {
                val lastForced = lastForcedJwksRefreshAtMs
                if (lastForced != null && now - lastForced < unknownKidRefreshCooldownMs) {
                    return@withLock Either.Right(current.jwkSet)
                }
                lastForcedJwksRefreshAtMs = now
            }

            fetchJwks(jwksUri).onRight { jwks ->
                cachedJwks = CachedJwks(jwkSet = jwks, fetchedAtMs = now)
            }
        }

    private suspend fun fetchJwks(jwksUri: String): Either<MiruError, JwkSet> =
        either {
            val safeJwksUri =
                validateEndpointUrl(
                    rawUrl = jwksUri,
                    fieldLabel = "jwks_uri",
                    resolveDns = true,
                ).bind()

            val body =
                try {
                    httpClient
                        .prepareGet(safeJwksUri) {
                            header(HttpHeaders.Accept, "application/json")
                        }.execute { response ->
                            if (!response.status.isSuccess()) {
                                MiruError
                                    .UpstreamUnavailable(
                                        provider = PROVIDER_NAME,
                                        message = "OIDC JWKS endpoint returned HTTP ${response.status.value}",
                                    ).left()
                            } else {
                                readBodyText(response, "JWKS")
                            }
                        }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BlockedOutboundHostException) {
                    raise(mapBlockedHostError(e, "jwks_uri"))
                } catch (e: Exception) {
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = redactSecrets("Failed to fetch OIDC JWKS: ${e.message ?: "network error"}"),
                            cause = null,
                        ),
                    )
                }.bind()

            try {
                MiruJson.decodeFromString<JwkSet>(body)
            } catch (_: SerializationException) {
                raise(
                    MiruError.UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = "OIDC JWKS endpoint returned invalid JSON",
                    ),
                )
            } catch (_: IllegalArgumentException) {
                raise(
                    MiruError.UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = "OIDC JWKS endpoint returned invalid JSON",
                    ),
                )
            }
        }

    private suspend fun readBodyText(
        response: HttpResponse,
        endpointLabel: String,
        extraSecrets: Collection<String> = emptyList(),
    ): Either<MiruError, String> =
        readBoundedBodyText(
            response = response,
            provider = PROVIDER_NAME,
            maxBytes = maxResponseBodyBytes,
            payloadLabel = "OIDC $endpointLabel response",
            sanitizeMessage = { msg -> redactSecrets(msg ?: "network error", extraSecrets) },
        )

    private fun mapBlockedHostError(
        exception: BlockedOutboundHostException,
        fieldLabel: String,
    ): MiruError =
        when (val err = exception.error) {
            is MiruError.ValidationError -> {
                val detail =
                    err.fieldErrors[fieldLabel]
                        ?: err.fieldErrors["issuerUrl"]
                        ?: err.fieldErrors.values.firstOrNull()
                        ?: err.message
                MiruError.UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "OIDC '$fieldLabel' host is blocked for SSRF protection: $detail",
                )
            }

            else -> err
        }

    private fun redactSecrets(
        message: String,
        extraSecrets: Collection<String> = emptyList(),
    ): String {
        var sanitized = message
        if (config.clientSecret.isNotBlank()) {
            sanitized = sanitized.replace(config.clientSecret, "***")
        }
        for (secret in extraSecrets) {
            if (secret.isNotBlank()) {
                sanitized = sanitized.replace(secret, "***")
            }
        }
        return sanitized
    }

    private data class CachedDiscovery(
        val document: OidcDiscoveryDocument,
        val fetchedAtMs: Long,
    )

    private data class CachedJwks(
        val jwkSet: JwkSet,
        val fetchedAtMs: Long,
    )

    companion object {
        private const val PROVIDER_NAME = "oidc"
        private const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000L
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000L
        const val DEFAULT_MAX_RESPONSE_BODY_BYTES = 1 * 1024 * 1024
        const val DEFAULT_DISCOVERY_CACHE_TTL_MS = 60L * 60L * 1000L
        const val DEFAULT_JWKS_CACHE_TTL_MS = 60L * 60L * 1000L
        const val DEFAULT_UNKNOWN_KID_REFRESH_COOLDOWN_MS = 30L * 1000L
    }
}
