package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_DEFAULT_PLATFORM
import app.hononeko.miru.adapter.SiloDeviceLoginClientPort
import app.hononeko.miru.adapter.SiloDeviceLoginPollOutcome
import app.hononeko.miru.adapter.SiloDeviceSessionBinding
import app.hononeko.miru.adapter.SiloProfilesOutcome
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import app.hononeko.miru.auth.selflink.SelfLinkProviderPollOutcome
import app.hononeko.miru.auth.selflink.SelfLinkProviderSession
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartRequest
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartResult
import app.hononeko.miru.auth.selflink.SelfLinkVerificationProvider
import app.hononeko.miru.domain.OutboundUrlSafety
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.net.URI

private const val DEFAULT_POLL_INTERVAL_SECONDS = 3
private const val MIN_POLL_INTERVAL_SECONDS = 2
private const val MAX_POLL_INTERVAL_SECONDS = 10
private const val MAX_VERIFICATION_URL_LENGTH = 2_048
private const val MAX_PORT = 65_535
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val PASSWORD_CHANGE_REQUIRED_MESSAGE =
    "Your Silo account requires a password change before linking. " +
        "Sign in to Silo to update your password, then try again."

/**
 * Passwordless self-service verification provider for Silo using API v2 Device Login.
 *
 * Supports cryptographic session binding when advertised by `/api/v2/auth/device/capability`,
 * strict same-origin validation for `verificationUrl` against `server.externalUrl`, household
 * multi-profile inspection with PIN-protected profile exclusion, and guaranteed session logout
 * inside `finally` so no Silo user tokens are ever persisted or retained.
 */
class SiloSelfLinkVerificationProvider(
    private val deviceLoginClient: SiloDeviceLoginClientPort,
    private val bindingGenerator: () -> SiloDeviceSessionBinding = SiloDeviceSessionBinding::generate,
) : SelfLinkVerificationProvider {
    override val serverType: String = MediaServerProviderCatalog.SILO
    override val flowType: SelfLinkFlowType = SelfLinkFlowType.SILO_DEVICE_LOGIN

    private data class SiloSelfLinkSession(
        override val serverId: String,
        val baseUrl: String,
        val deviceCode: String,
        val bindingSecret: String?,
        val supportsCancel: Boolean,
    ) : SelfLinkProviderSession {
        override val serverType: String = MediaServerProviderCatalog.SILO

        override fun toString(): String =
            "SiloSelfLinkSession(serverId=$serverId, serverType=$serverType, baseUrl=$baseUrl, " +
                "deviceCode=***, bindingSecret=${if (bindingSecret != null) "***" else "null"}, " +
                "supportsCancel=$supportsCancel)"
    }

    override suspend fun checkCapabilityWarning(server: MediaServerRecord): String? =
        deviceLoginClient.getCapability(server.baseUrl).fold(
            ifLeft = {
                "Could not verify Device Login status on '${server.name}'. " +
                    "Make sure Device Login is enabled and reachable on this Silo server."
            },
            ifRight = { capability ->
                if (capability.isAvailable) {
                    null
                } else {
                    "Device Login is currently disabled or unavailable on this Silo server. " +
                        "Enable Device Login in Silo so viewers can link their accounts."
                }
            },
        )

    override suspend fun start(request: SelfLinkProviderStartRequest): Either<MiruError, SelfLinkProviderStartResult> =
        either {
            val capability = deviceLoginClient.getCapability(request.server.baseUrl).bind()
            ensure(capability.isAvailable) {
                MiruError.Conflict(
                    "Device login is not available on this Silo server. " +
                        "Ask your administrator to enable it or link your profile manually.",
                )
            }
            val bindingPair = if (capability.sessionBinding) bindingGenerator() else null
            val started =
                deviceLoginClient
                    .startDeviceLogin(
                        baseUrl = request.server.baseUrl,
                        deviceName = request.deviceName,
                        devicePlatform = SILO_DEVICE_LOGIN_DEFAULT_PLATFORM,
                        binding = bindingPair?.binding,
                    ).bind()

            val safeVerificationUrl =
                resolveSafeVerificationUrl(
                    verificationUriComplete = started.verificationUriComplete,
                    verificationUri = started.verificationUri,
                    externalUrl = request.server.externalUrl,
                )

            SelfLinkProviderStartResult(
                session =
                    SiloSelfLinkSession(
                        serverId = request.server.id,
                        baseUrl = request.server.baseUrl,
                        deviceCode = started.deviceCode,
                        bindingSecret = bindingPair?.bindingSecret,
                        supportsCancel = capability.cancel,
                    ),
                code = started.userCode,
                verificationUrl = safeVerificationUrl,
                expiresAtMs = started.expiresAtMs,
                pollIntervalSeconds =
                    (started.pollIntervalSeconds ?: DEFAULT_POLL_INTERVAL_SECONDS)
                        .coerceIn(MIN_POLL_INTERVAL_SECONDS, MAX_POLL_INTERVAL_SECONDS),
            )
        }

    override suspend fun poll(session: SelfLinkProviderSession): Either<MiruError, SelfLinkProviderPollOutcome> =
        either {
            val siloSession =
                session as? SiloSelfLinkSession
                    ?: raise(MiruError.InternalError("Invalid Silo self-link session state"))

            when (
                val outcome =
                    deviceLoginClient
                        .pollDeviceLogin(
                            baseUrl = siloSession.baseUrl,
                            deviceCode = siloSession.deviceCode,
                            bindingSecret = siloSession.bindingSecret,
                        ).bind()
            ) {
                is SiloDeviceLoginPollOutcome.Pending ->
                    SelfLinkProviderPollOutcome.Pending(
                        expiresAtMs = outcome.expiresAtMs,
                        pollIntervalSeconds =
                            outcome.pollAfterSeconds?.coerceIn(MIN_POLL_INTERVAL_SECONDS, MAX_POLL_INTERVAL_SECONDS),
                        opened = outcome.opened,
                    )

                SiloDeviceLoginPollOutcome.Denied ->
                    SelfLinkProviderPollOutcome.Denied("Device login request was denied in Silo.")

                SiloDeviceLoginPollOutcome.Canceled ->
                    SelfLinkProviderPollOutcome.Canceled("Device login request was canceled.")

                SiloDeviceLoginPollOutcome.Expired,
                SiloDeviceLoginPollOutcome.Consumed,
                ->
                    SelfLinkProviderPollOutcome.Expired(
                        "Silo device login code expired. Start again to generate a new code.",
                    )

                is SiloDeviceLoginPollOutcome.Approved ->
                    inspectApprovedSessionAndLogout(siloSession.baseUrl, outcome)
            }
        }

    override suspend fun cancelBestEffort(session: SelfLinkProviderSession) {
        val siloSession = session as? SiloSelfLinkSession ?: return
        if (siloSession.supportsCancel) {
            deviceLoginClient.cancelBestEffort(siloSession.baseUrl, siloSession.deviceCode)
        }
    }

    private suspend fun inspectApprovedSessionAndLogout(
        baseUrl: String,
        approved: SiloDeviceLoginPollOutcome.Approved,
    ): SelfLinkProviderPollOutcome =
        try {
            if (approved.user?.passwordChangeRequired == true) {
                SelfLinkProviderPollOutcome.Failed(PASSWORD_CHANGE_REQUIRED_MESSAGE)
            } else {
                val boundProfileId = approved.profileId?.trim()?.takeIf { it.isNotEmpty() }
                if (boundProfileId != null) {
                    SelfLinkProviderPollOutcome.Verified(externalUserIds = listOf(boundProfileId))
                } else {
                    val account =
                        approved.user
                            ?: deviceLoginClient
                                .getCurrentAccount(baseUrl, approved.accessToken)
                                .fold(
                                    ifLeft = {
                                        return SelfLinkProviderPollOutcome.Failed(
                                            "Failed to verify your Silo account identity. Please try again.",
                                        )
                                    },
                                    ifRight = { it },
                                )
                    if (account.passwordChangeRequired) {
                        SelfLinkProviderPollOutcome.Failed(PASSWORD_CHANGE_REQUIRED_MESSAGE)
                    } else {
                        resolveProfileCandidates(baseUrl, approved.accessToken, account.id)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                deviceLoginClient.logoutBestEffort(baseUrl, approved.accessToken)
            }
        }

    private suspend fun resolveProfileCandidates(
        baseUrl: String,
        accessToken: String,
        accountId: String,
    ): SelfLinkProviderPollOutcome =
        when (
            val profilesOutcome =
                deviceLoginClient.listProfiles(baseUrl, accessToken).fold(
                    ifLeft = {
                        return SelfLinkProviderPollOutcome.Failed(
                            "Failed to inspect your Silo household profiles. Please try again.",
                        )
                    },
                    ifRight = { it },
                )
        ) {
            SiloProfilesOutcome.PasswordChangeRequired ->
                SelfLinkProviderPollOutcome.Failed(PASSWORD_CHANGE_REQUIRED_MESSAGE)

            is SiloProfilesOutcome.Loaded -> {
                val profiles = profilesOutcome.profiles
                if (profiles.isEmpty()) {
                    SelfLinkProviderPollOutcome.Verified(externalUserIds = listOf(accountId))
                } else {
                    val (pinProtected, eligible) = profiles.partition { it.hasPin }
                    SelfLinkProviderPollOutcome.Verified(
                        externalUserIds = eligible.map { it.id },
                        pinProtectedProfilesExcluded = pinProtected.isNotEmpty(),
                    )
                }
            }
        }

    private fun resolveSafeVerificationUrl(
        verificationUriComplete: String?,
        verificationUri: String?,
        externalUrl: String?,
    ): String? {
        val trimmedExternal = externalUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return listOfNotNull(
            verificationUriComplete?.trim()?.takeIf { it.isNotEmpty() },
            verificationUri?.trim()?.takeIf { it.isNotEmpty() },
        ).firstOrNull { isSafeSameOriginVerificationUrl(it, trimmedExternal) }
    }

    private fun isSafeSameOriginVerificationUrl(
        candidateUrl: String,
        externalUrl: String,
    ): Boolean {
        if (candidateUrl.length > MAX_VERIFICATION_URL_LENGTH) return false
        if (candidateUrl.any { it.code <= ASCII_SPACE || it.code == ASCII_DEL }) return false
        val uri = Either.catch { URI(candidateUrl) }.getOrNull() ?: return false
        if (uri.isOpaque) return false
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return false
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return false
        if (uri.host.isNullOrBlank()) return false
        if (uri.port != -1 && uri.port !in 1..MAX_PORT) return false
        return OutboundUrlSafety.isSameOrigin(candidateUrl, externalUrl)
    }
}
