package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.PlexOAuthClientPort
import app.hononeko.miru.adapter.PlexPinPollResult
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import app.hononeko.miru.auth.selflink.SelfLinkProviderPollOutcome
import app.hononeko.miru.auth.selflink.SelfLinkProviderSession
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartRequest
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartResult
import app.hononeko.miru.auth.selflink.SelfLinkVerificationProvider
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

private const val CLIENT_ID_HMAC_HEX_LENGTH = 24
private const val PLEX_LOCAL_OWNER_PLACEHOLDER_ID = 1L

/**
 * Passwordless self-service verification provider for Plex using Plex.tv PIN OAuth.
 *
 * Uses a deterministic per-account HMAC-derived `X-Plex-Client-Identifier` so repeated link
 * attempts do not clutter the viewer's Plex Authorized Devices list. Exchanges the authorized
 * PIN's `authToken` once against `GET /api/v2/user` to verify the viewer's Plex.tv account ID,
 * immediately discards `authToken` without storing it, and never matches Plex's local owner
 * placeholder ID `"1"`.
 */
class PlexSelfLinkVerificationProvider(
    private val oauthClient: PlexOAuthClientPort,
    private val sessionSecret: String,
    private val plexTvBaseUrl: String,
) : SelfLinkVerificationProvider {
    override val serverType: String = MediaServerProviderCatalog.PLEX
    override val flowType: SelfLinkFlowType = SelfLinkFlowType.PLEX_PIN_OAUTH

    private data class PlexSelfLinkSession(
        override val serverId: String,
        val pinId: Long,
        val code: String,
        val clientIdentifier: String,
        val deviceName: String,
    ) : SelfLinkProviderSession {
        override val serverType: String = MediaServerProviderCatalog.PLEX

        override fun toString(): String =
            "PlexSelfLinkSession(serverId=$serverId, serverType=$serverType, pinId=$pinId, " +
                "code=***, clientIdentifier=$clientIdentifier, deviceName=$deviceName)"
    }

    override fun isAvailable(): Boolean = plexTvBaseUrl.isNotBlank()

    override suspend fun start(request: SelfLinkProviderStartRequest): Either<MiruError, SelfLinkProviderStartResult> =
        either {
            ensure(isAvailable()) {
                MiruError.Conflict("Plex.tv verification is unavailable on this Miru instance.")
            }
            ensure(sessionSecret.isNotBlank()) {
                MiruError.Conflict("Plex self-service linking requires authentication to be configured.")
            }
            val clientIdentifier = deriveClientIdentifier(request.accountId)
            val pinStart =
                oauthClient
                    .createPin(
                        clientIdentifier = clientIdentifier,
                        deviceName = request.deviceName,
                    ).bind()
            SelfLinkProviderStartResult(
                session =
                    PlexSelfLinkSession(
                        serverId = request.server.id,
                        pinId = pinStart.pinId,
                        code = pinStart.code,
                        clientIdentifier = clientIdentifier,
                        deviceName = request.deviceName,
                    ),
                authUrl = pinStart.authUrl,
                expiresAtMs = pinStart.expiresAtMs,
                pollIntervalSeconds = SelfLinkProviderStartResult.DEFAULT_POLL_INTERVAL_SECONDS,
            )
        }

    override suspend fun poll(session: SelfLinkProviderSession): Either<MiruError, SelfLinkProviderPollOutcome> =
        either {
            val plexSession =
                session as? PlexSelfLinkSession
                    ?: raise(MiruError.InternalError("Invalid Plex self-link session state"))

            when (
                val outcome =
                    oauthClient
                        .pollPin(
                            pinId = plexSession.pinId,
                            code = plexSession.code,
                            clientIdentifier = plexSession.clientIdentifier,
                            deviceName = plexSession.deviceName,
                        ).bind()
            ) {
                is PlexPinPollResult.Pending ->
                    SelfLinkProviderPollOutcome.Pending(expiresAtMs = outcome.expiresAtMs)

                PlexPinPollResult.Expired ->
                    SelfLinkProviderPollOutcome.Expired("Plex sign-in expired. Start again to try again.")

                is PlexPinPollResult.Authorized ->
                    verifyUserAndDiscardToken(
                        authToken = outcome.authToken,
                        clientIdentifier = plexSession.clientIdentifier,
                        deviceName = plexSession.deviceName,
                    )
            }
        }

    private suspend fun verifyUserAndDiscardToken(
        authToken: String,
        clientIdentifier: String,
        deviceName: String,
    ): SelfLinkProviderPollOutcome {
        val verifiedUser =
            oauthClient
                .fetchUser(
                    authToken = authToken,
                    clientIdentifier = clientIdentifier,
                    deviceName = deviceName,
                ).fold(
                    ifLeft = {
                        return SelfLinkProviderPollOutcome.Failed(
                            "Failed to verify your Plex account identity. Please try again.",
                        )
                    },
                    ifRight = { it },
                )
        if (verifiedUser.id <= PLEX_LOCAL_OWNER_PLACEHOLDER_ID) {
            return SelfLinkProviderPollOutcome.Failed(
                "Plex did not return a valid Plex.tv account identifier.",
            )
        }
        return SelfLinkProviderPollOutcome.Verified(externalUserIds = listOf(verifiedUser.id.toString()))
    }

    internal fun deriveClientIdentifier(accountId: String): String {
        val digest = TokenCrypto.hmacSha256Hex("self-link:plex:$accountId", sessionSecret)
        return "miru-link-${digest.take(CLIENT_ID_HMAC_HEX_LENGTH)}"
    }
}
