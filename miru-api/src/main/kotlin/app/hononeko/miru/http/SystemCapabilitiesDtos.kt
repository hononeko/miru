package app.hononeko.miru.http

import app.hononeko.miru.config.MiruFeature
import kotlinx.serialization.Serializable

@Serializable
data class SystemFeatureFlagsDto(
    val seerrIntegration: Boolean,
    val tautulliCompatApi: Boolean,
    val music: Boolean = false,
    val liveTv: Boolean = false,
    val notifications: Boolean = true,
    val mediaRequests: Boolean = true,
    val reportedIssues: Boolean = true,
    val mediaRequestTriage: Boolean = true,
)

@Serializable
data class SystemCapabilitiesResponse(
    val features: SystemFeatureFlagsDto,
)

fun Set<MiruFeature>.toSystemCapabilitiesResponse(): SystemCapabilitiesResponse =
    SystemCapabilitiesResponse(
        features =
            SystemFeatureFlagsDto(
                seerrIntegration = MiruFeature.SEERR_INTEGRATION in this,
                tautulliCompatApi = MiruFeature.TAUTULLI_COMPAT in this,
                music = MiruFeature.MUSIC in this,
                liveTv = MiruFeature.LIVE_TV in this,
                notifications = MiruFeature.NOTIFICATIONS in this,
                mediaRequests = MiruFeature.MEDIA_REQUESTS in this,
                reportedIssues = MiruFeature.REPORTED_ISSUES in this,
                mediaRequestTriage = MiruFeature.MEDIA_REQUEST_TRIAGE in this,
            ),
    )
