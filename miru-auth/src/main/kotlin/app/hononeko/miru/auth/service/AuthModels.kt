package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.persistence.model.ApiKeyRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.UserPreferencesRecord

data class LoginResult(
    val principal: MiruPrincipal,
    val signedToken: String,
    val expiresAtMs: Long,
) {
    override fun toString(): String =
        "LoginResult(principal=$principal, signedToken=***, expiresAtMs=$expiresAtMs)"
}

data class AccountWithLinks(
    val account: AuthAccountRecord,
    val linkedMediaUserIds: Set<String>,
    val linkedMediaUserSources: Map<String, MediaUserLinkSource> = emptyMap(),
)

data class CreatedApiKey(
    val record: ApiKeyRecord,
    val rawKey: String,
) {
    override fun toString(): String =
        "CreatedApiKey(record=$record, rawKey=***)"
}

data class AuthProvidersInfo(
    val authMode: String,
    val localEnabled: Boolean,
    val oidcEnabled: Boolean,
    val oidcDisplayName: String,
    val oidcLoginUrl: String?,
    val oidcLogoutUrl: String?,
    val setupRequired: Boolean,
)

sealed interface AuthInvalidationEvent {
    data class CredentialRevoked(
        val kind: CachedCredentialKind,
        val credentialHash: String,
    ) : AuthInvalidationEvent

    data class AccountSessionsRevoked(
        val accountId: String,
    ) : AuthInvalidationEvent

    data class AccountChanged(
        val accountId: String,
    ) : AuthInvalidationEvent

    data object AllInvalidated : AuthInvalidationEvent
}

data class LinkedMediaUserSummary(
    val id: String,
    val serverId: String,
    val username: String,
    val displayName: String? = null,
    val linkSource: MediaUserLinkSource = MediaUserLinkSource.ADMIN_MANUAL,
)

data class ResolvedPrincipalProfile(
    val principal: MiruPrincipal,
    val avatarUrl: String?,
    val resolvedDisplayName: String?,
    val linkedMediaUsers: List<LinkedMediaUserSummary>,
)

data class UpdateOwnProfileCommand(
    val displayName: String? = null,
    val clearDisplayName: Boolean = false,
    val clearAvatar: Boolean = false,
)

data class UserPreferences(
    val theme: String,
    val palette: String = UserPreferencesService.DEFAULT_PALETTE,
    val timeFormat: String,
    val dateFormat: String,
    val defaultStatsRange: String,
    val relativeTimestamps: Boolean,
    val analyticsMetric: String = UserPreferencesService.DEFAULT_ANALYTICS_METRIC,
    val motionPreference: String = UserPreferencesService.DEFAULT_MOTION_PREFERENCE,
    val smoothLiveProgress: Boolean = UserPreferencesService.DEFAULT_SMOOTH_LIVE_PROGRESS,
    val showDashboardHighlights: Boolean = UserPreferencesService.DEFAULT_SHOW_DASHBOARD_HIGHLIGHTS,
    val timeZone: String? = null,
    val updatedAtMs: Long? = null,
)

data class UpdateUserPreferencesCommand(
    val theme: String? = null,
    val palette: String? = null,
    val timeFormat: String? = null,
    val dateFormat: String? = null,
    val defaultStatsRange: String? = null,
    val relativeTimestamps: Boolean? = null,
    val analyticsMetric: String? = null,
    val motionPreference: String? = null,
    val smoothLiveProgress: Boolean? = null,
    val showDashboardHighlights: Boolean? = null,
    val timeZone: String? = null,
)

fun UserPreferencesRecord.toDomain(): UserPreferences =
    UserPreferences(
        theme = theme,
        palette = palette,
        timeFormat = timeFormat,
        dateFormat = dateFormat,
        defaultStatsRange = defaultStatsRange,
        relativeTimestamps = relativeTimestamps,
        analyticsMetric = analyticsMetric,
        motionPreference = motionPreference,
        smoothLiveProgress = smoothLiveProgress,
        showDashboardHighlights = showDashboardHighlights,
        timeZone = timeZone,
        updatedAtMs = updatedAtMs,
    )
