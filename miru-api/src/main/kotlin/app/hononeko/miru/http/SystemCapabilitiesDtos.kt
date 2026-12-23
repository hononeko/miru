package app.hononeko.miru.http

import app.hononeko.miru.config.MiruFeature
import kotlinx.serialization.Serializable

@Serializable
data class SystemFeatureFlagsDto(
    val seerrIntegration: Boolean,
    val tautulliCompatApi: Boolean,
    val musicServers: Boolean = false,
    val liveTvServers: Boolean = false,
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
                musicServers = MiruFeature.MUSIC_SERVERS in this,
                liveTvServers = MiruFeature.LIVE_TV_SERVERS in this,
            ),
    )
