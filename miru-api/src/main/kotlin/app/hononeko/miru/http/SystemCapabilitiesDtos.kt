package app.hononeko.miru.http

import app.hononeko.miru.config.MiruFeature
import kotlinx.serialization.Serializable

@Serializable
data class SystemFeatureFlagsDto(
    val seerrIntegration: Boolean,
    val tautulliCompatApi: Boolean,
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
            ),
    )
