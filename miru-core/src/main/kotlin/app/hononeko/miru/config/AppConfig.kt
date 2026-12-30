package app.hononeko.miru.config

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.DeclaredExternalIntegration
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrConfigSettings

data class ServerConfig(
    val host: String,
    val port: Int,
    val corsAllowedOrigins: List<String> = emptyList(),
    val staticWebDir: String? = null,
    val trustProxyHeaders: Boolean = false,
    val maxHeaderSizeBytes: Int = DEFAULT_MAX_HEADER_SIZE_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_HEADER_SIZE_BYTES = 32_768
        const val MIN_MAX_HEADER_SIZE_BYTES = 8_192
        const val MAX_MAX_HEADER_SIZE_BYTES = 65_536
    }
}

data class SecurityConfig(
    val encryptionKey: String? = null,
) {
    override fun toString(): String =
        "SecurityConfig(encryptionKey=${if (encryptionKey != null) "***" else "null"})"
}

data class SessionConfig(
    val minPlayDurationSeconds: Int = DEFAULT_MIN_PLAY_DURATION_SECONDS,
    val resumeMergeWindowSeconds: Int = DEFAULT_RESUME_MERGE_WINDOW_SECONDS,
    val continuationMergeWindowSeconds: Int = DEFAULT_CONTINUATION_MERGE_WINDOW_SECONDS,
    val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
) {
    companion object {
        const val DEFAULT_MIN_PLAY_DURATION_SECONDS = 120
        const val DEFAULT_RESUME_MERGE_WINDOW_SECONDS = 120
        const val DEFAULT_CONTINUATION_MERGE_WINDOW_SECONDS = 1_800
        const val DEFAULT_WATCHED_THRESHOLD_PERCENT = 85
    }
}

enum class MiruFeature(
    val displayName: String,
    val envVar: String? = null,
) {
    TAUTULLI_COMPAT("Tautulli compatibility API", "ENABLE_TAUTULLI_COMPAT_API"),
    SEERR_INTEGRATION("Seerr integration", "ENABLE_SEERR_INTEGRATION"),
    MUSIC("Music", "ENABLE_MUSIC"),
    LIVE_TV("Live TV", "ENABLE_LIVE_TV"),
    NOTIFICATIONS("Notifications", "ENABLE_NOTIFICATIONS"),
    MEDIA_REQUESTS("Media requests", "ENABLE_MEDIA_REQUESTS"),
    MEDIA_REQUEST_TRIAGE("Inline request triage", "MEDIA_REQUESTS_ALLOW_TRIAGE"),
    REPORTED_ISSUES("Reported issues", "ENABLE_REPORTED_ISSUES"),
    ;

    fun disabledError(): MiruError.Conflict = MiruError.Conflict("$displayName is disabled")
}

data class TautulliCompatConfig(
    val enabled: Boolean = false,
)

data class NotificationsConfig(
    val enabled: Boolean = true,
)

data class MediaRequestsConfig(
    val enabled: Boolean = true,
    val allowTriage: Boolean = true,
)

data class ReportedIssuesConfig(
    val enabled: Boolean = true,
)

data class SeerrIntegrationConfig(
    val enabled: Boolean = false,
    val url: String? = null,
    val apiKey: String? = null,
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
    val requestsEnabled: Boolean = true,
    val issuesEnabled: Boolean = true,
    val isDeclared: Boolean = false,
) {
    fun toDeclaredIntegrationOrNull(): DeclaredExternalIntegration? {
        if (!enabled || !isDeclared) return null
        val baseUrl = url?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val settings =
            SeerrConfigSettings(
                externalUrl = externalUrl,
                showExternalUrlToViewers = externalUrl != null && showExternalUrlToViewers,
                requestsEnabled = requestsEnabled,
                issuesEnabled = issuesEnabled,
            )
        return DeclaredExternalIntegration(
            type = IntegrationType.SEERR,
            baseUrl = baseUrl,
            secret = apiKey,
            enabled = settings.anyFeatureEnabled,
            configJson = SeerrConfigJson.serialize(settings),
        )
    }

    override fun toString(): String =
        "SeerrIntegrationConfig(enabled=$enabled, url=$url, " +
            "apiKey=${if (apiKey != null) "***" else "null"}, externalUrl=$externalUrl, " +
            "showExternalUrlToViewers=$showExternalUrlToViewers, requestsEnabled=$requestsEnabled, " +
            "issuesEnabled=$issuesEnabled, isDeclared=$isDeclared)"
}

data class IntegrationsConfig(
    val seerr: SeerrIntegrationConfig = SeerrIntegrationConfig(),
) {
    fun declaredIntegrations(): Map<IntegrationType, DeclaredExternalIntegration> =
        buildMap {
            seerr.toDeclaredIntegrationOrNull()?.let { put(IntegrationType.SEERR, it) }
        }
}

data class UpdateCheckConfig(
    val enabled: Boolean = true,
)

data class TelemetryConfig(
    val enabled: Boolean = true,
)

data class WebPushConfig(
    val enabled: Boolean = true,
    val subject: String = DEFAULT_SUBJECT,
) {
    companion object {
        const val DEFAULT_SUBJECT = "mailto:notifications@miru.hononeko.app"
        const val MAX_SUBJECT_LENGTH = 256
    }
}

data class DatabaseAndSessionConfig(
    val database: DatabaseConfig,
    val session: SessionConfig,
)

data class AppConfig(
    val server: ServerConfig,
    val database: DatabaseConfig,
    val session: SessionConfig,
    val auth: AuthConfig,
    val mediaServers: MediaServersConfig = MediaServersConfig(),
    val security: SecurityConfig = SecurityConfig(),
    val guardrails: GuardrailsConfig = GuardrailsConfig(),
    val tautulliCompat: TautulliCompatConfig = TautulliCompatConfig(),
    val integrations: IntegrationsConfig = IntegrationsConfig(),
    val notifications: NotificationsConfig = NotificationsConfig(),
    val requests: MediaRequestsConfig = MediaRequestsConfig(),
    val issues: ReportedIssuesConfig = ReportedIssuesConfig(),
    val metrics: MetricsConfig = MetricsConfig(),
    val statsCache: StatsCacheConfig = StatsCacheConfig(),
    val analytics: AnalyticsConfig = AnalyticsConfig(),
    val artworkCache: ArtworkCacheConfig = ArtworkCacheConfig(),
    val tautulliImport: TautulliImportConfig = TautulliImportConfig(),
    val backup: BackupConfig = BackupConfig(),
    val leaderElection: LeaderElectionConfig = LeaderElectionConfig(),
    val updateCheck: UpdateCheckConfig = UpdateCheckConfig(),
    val telemetry: TelemetryConfig = TelemetryConfig(),
    val webPush: WebPushConfig = WebPushConfig(),
) {
    fun enabledFeatures(): Set<MiruFeature> =
        buildSet {
            if (tautulliCompat.enabled) add(MiruFeature.TAUTULLI_COMPAT)
            if (integrations.seerr.enabled) add(MiruFeature.SEERR_INTEGRATION)
            if (mediaServers.features.music) add(MiruFeature.MUSIC)
            if (mediaServers.features.liveTv) add(MiruFeature.LIVE_TV)
            if (notifications.enabled) add(MiruFeature.NOTIFICATIONS)
            if (requests.enabled) add(MiruFeature.MEDIA_REQUESTS)
            if (requests.enabled && requests.allowTriage) add(MiruFeature.MEDIA_REQUEST_TRIAGE)
            if (issues.enabled) add(MiruFeature.REPORTED_ISSUES)
        }
}
