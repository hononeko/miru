package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.adapter.JellyfinQuickConnectClientPort
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import app.hononeko.miru.auth.selflink.SelfLinkProviderPollOutcome
import app.hononeko.miru.auth.selflink.SelfLinkProviderSession
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartRequest
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartResult
import app.hononeko.miru.auth.selflink.SelfLinkVerificationProvider
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Passwordless self-service verification provider for Jellyfin using Quick Connect.
 *
 * Unlike admin onboarding, any Jellyfin viewer (administrator or non-administrator) may approve
 * the code; Miru extracts the verified `userId`, mints no API key, and logs out the ephemeral
 * Quick Connect session immediately inside `finally`.
 */
class JellyfinSelfLinkVerificationProvider(
    private val quickConnectClient: JellyfinQuickConnectClientPort,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) : SelfLinkVerificationProvider {
    override val serverType: String = MediaServerProviderCatalog.JELLYFIN
    override val flowType: SelfLinkFlowType = SelfLinkFlowType.QUICK_CONNECT

    private data class JellyfinSelfLinkSession(
        override val serverId: String,
        val baseUrl: String,
        val secret: String,
        val deviceId: String,
        val deviceName: String,
    ) : SelfLinkProviderSession {
        override val serverType: String = MediaServerProviderCatalog.JELLYFIN

        override fun toString(): String =
            "JellyfinSelfLinkSession(serverId=$serverId, serverType=$serverType, baseUrl=$baseUrl, " +
                "secret=***, deviceId=$deviceId, deviceName=$deviceName)"
    }

    override suspend fun checkCapabilityWarning(server: MediaServerRecord): String? =
        quickConnectClient.isQuickConnectEnabled(server.baseUrl).fold(
            ifLeft = {
                "Could not verify Quick Connect status on '${server.name}'. " +
                    "Make sure Quick Connect is enabled in Jellyfin Dashboard -> General -> Enable Quick Connect."
            },
            ifRight = { enabled ->
                if (enabled) {
                    null
                } else {
                    "Quick Connect is currently disabled on this Jellyfin server. " +
                        "Enable it in Jellyfin Dashboard -> General -> Enable Quick Connect so viewers can link their accounts."
                }
            },
        )

    override suspend fun start(request: SelfLinkProviderStartRequest): Either<MiruError, SelfLinkProviderStartResult> =
        either {
            val enabled = quickConnectClient.isQuickConnectEnabled(request.server.baseUrl).bind()
            ensure(enabled) {
                MiruError.Conflict(
                    "Quick Connect is disabled on this Jellyfin server. " +
                        "Ask your administrator to enable it or link your profile manually.",
                )
            }
            val deviceId = "miru-self-link-${idGenerator()}"
            val initiated =
                quickConnectClient
                    .initiateQuickConnect(
                        baseUrl = request.server.baseUrl,
                        deviceId = deviceId,
                        deviceName = request.deviceName,
                    ).bind()
            val verificationUrl = buildQuickConnectVerificationUrl(request.server.externalUrl, initiated.code)
            SelfLinkProviderStartResult(
                session =
                    JellyfinSelfLinkSession(
                        serverId = request.server.id,
                        baseUrl = request.server.baseUrl,
                        secret = initiated.secret,
                        deviceId = deviceId,
                        deviceName = request.deviceName,
                    ),
                code = initiated.code,
                verificationUrl = verificationUrl,
                expiresAtMs = null,
                pollIntervalSeconds = SelfLinkProviderStartResult.DEFAULT_POLL_INTERVAL_SECONDS,
            )
        }

    override suspend fun poll(session: SelfLinkProviderSession): Either<MiruError, SelfLinkProviderPollOutcome> =
        either {
            val jellyfinSession =
                session as? JellyfinSelfLinkSession
                    ?: raise(MiruError.InternalError("Invalid Jellyfin self-link session state"))

            when (
                quickConnectClient
                    .checkQuickConnect(
                        baseUrl = jellyfinSession.baseUrl,
                        secret = jellyfinSession.secret,
                        deviceId = jellyfinSession.deviceId,
                        deviceName = jellyfinSession.deviceName,
                    ).bind()
            ) {
                app.hononeko.miru.adapter.JellyfinQuickConnectPollOutcome.Pending ->
                    SelfLinkProviderPollOutcome.Pending()

                app.hononeko.miru.adapter.JellyfinQuickConnectPollOutcome.Expired ->
                    SelfLinkProviderPollOutcome.Expired("Quick Connect code expired. Start again to generate a new code.")

                app.hononeko.miru.adapter.JellyfinQuickConnectPollOutcome.Authenticated ->
                    authenticateAndLogout(jellyfinSession)
            }
        }

    private suspend fun authenticateAndLogout(session: JellyfinSelfLinkSession): SelfLinkProviderPollOutcome {
        val authSession =
            quickConnectClient
                .authenticateWithQuickConnect(
                    baseUrl = session.baseUrl,
                    secret = session.secret,
                    deviceId = session.deviceId,
                    deviceName = session.deviceName,
                ).fold(
                    ifLeft = {
                        return SelfLinkProviderPollOutcome.Failed(
                            "Failed to verify your Jellyfin Quick Connect approval. Please try again.",
                        )
                    },
                    ifRight = { it },
                )

        val verifiedUserId =
            try {
                authSession.userId?.trim()?.takeIf { it.isNotEmpty() }
            } finally {
                withContext(NonCancellable) {
                    quickConnectClient.logoutSessionBestEffort(
                        baseUrl = session.baseUrl,
                        accessToken = authSession.accessToken,
                        deviceId = session.deviceId,
                        deviceName = session.deviceName,
                    )
                }
            }

        return if (verifiedUserId == null) {
            SelfLinkProviderPollOutcome.Failed(
                "Jellyfin did not return a user identifier for this Quick Connect approval.",
            )
        } else {
            SelfLinkProviderPollOutcome.Verified(externalUserIds = listOf(verifiedUserId))
        }
    }

    private fun buildQuickConnectVerificationUrl(
        rawExternalUrl: String?,
        rawCode: String,
    ): String? {
        val normalizedExternalUrl = MediaServerExternalUrl.validate(rawExternalUrl).getOrNull() ?: return null
        val trimmedCode = rawCode.trim()
        if (trimmedCode.isEmpty()) return null
        val encodedCode = URLEncoder.encode(trimmedCode, StandardCharsets.UTF_8)
        return "$normalizedExternalUrl/web/#/quickconnect?code=$encodedCode"
    }
}
