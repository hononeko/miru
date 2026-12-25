package app.hononeko.miru.adapter.providers

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerProvider
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.navidrome.NavidromeMediaServerProvider
import app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import java.util.Locale

/**
 * Constructs the canonical built-in [MediaServerProvider] registry keyed by lowercase `serverType`
 * covering every descriptor in [app.hononeko.miru.adapter.MediaServerProviderCatalog.ALL_SERVER_TYPES].
 *
 * When [enabledFeatures] is non-null, feature-gated providers whose [MediaServerProvider.requiredFeature]
 * is not in [enabledFeatures] are omitted. When `null`, all cataloged providers are returned.
 */
fun createBuiltInMediaServerProviders(
    sharedHttpEngine: SharedMediaServerHttpEngine,
    plexTvBaseUrl: String? = null,
    jellyfinRevokeApiKey: (suspend (baseUrl: String, apiKey: String, deviceId: String) -> Either<MiruError, Unit>)? = null,
    jellyfinDefaultDeviceId: String = "miru",
    enabledFeatures: Set<MiruFeature>? = null,
): Map<String, MediaServerProvider> {
    val plexProvider =
        if (plexTvBaseUrl != null) {
            PlexMediaServerProvider(sharedHttpEngine = sharedHttpEngine, plexTvBaseUrl = plexTvBaseUrl)
        } else {
            PlexMediaServerProvider(sharedHttpEngine = sharedHttpEngine)
        }
    val jellyfinProvider =
        if (jellyfinRevokeApiKey != null) {
            JellyfinMediaServerProvider(
                revokeApiKey = jellyfinRevokeApiKey,
                defaultDeviceId = jellyfinDefaultDeviceId,
                sharedHttpEngine = sharedHttpEngine,
            )
        } else {
            JellyfinMediaServerProvider(
                defaultDeviceId = jellyfinDefaultDeviceId,
                sharedHttpEngine = sharedHttpEngine,
            )
        }
    val allProviders: List<MediaServerProvider> =
        listOf(
            plexProvider,
            jellyfinProvider,
            SiloMediaServerProvider(sharedHttpEngine = sharedHttpEngine),
            NavidromeMediaServerProvider(sharedHttpEngine = sharedHttpEngine),
            OpenSubsonicMediaServerProvider(sharedHttpEngine = sharedHttpEngine),
            DispatcharrMediaServerProvider(sharedHttpEngine = sharedHttpEngine),
        )
    val policy = enabledFeatures?.let(::MediaFeaturePolicy)
    return allProviders
        .filter { provider -> policy == null || policy.isProviderEnabled(provider) }
        .associateByTo(LinkedHashMap()) { it.serverType.lowercase(Locale.ROOT) }
}
