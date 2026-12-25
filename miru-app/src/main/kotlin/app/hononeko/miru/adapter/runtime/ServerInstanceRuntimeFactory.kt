package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.SecretDecryptor
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerProvider
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.navidrome.NavidromeMediaServerProvider
import app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.ExposedTransactionRunner
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import java.util.Locale
import java.util.UUID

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

/**
 * Convenience composition-root factory constructing a [ServerInstanceRuntime] backed by Exposed
 * repositories and [DatabaseHandle] telemetry.
 */
@Suppress("LongParameterList")
fun ServerInstanceRuntime(
    provider: MediaServerProvider,
    options: ServerRuntimeOptions = ServerRuntimeOptions(),
    databaseHandle: DatabaseHandle,
    sessionConfig: SessionConfig = SessionConfig(),
    mediaServerRepository: MediaServerRepository = ExposedMediaServerRepository(databaseHandle),
    secretDecryptor: SecretDecryptor =
        SecretDecryptor { _, _ ->
            Either.Left(MiruError.ValidationError("MIRU_ENCRYPTION_KEY is not configured"))
        },
    clock: () -> Long = System::currentTimeMillis,
    idGenerator: () -> String = { UUID.randomUUID().toString() },
    userRepository: UserRepository = ExposedUserRepository(databaseHandle),
    playbackHistoryRepository: PlaybackWriteRepository = ExposedPlaybackWriteRepository(databaseHandle),
    transactionRunner: DatabaseTransactionRunner = ExposedTransactionRunner(databaseHandle),
    targetServerId: String? = null,
    runtimeKey: String =
        options.staticConfig?.envKey?.let { "env:$it" } ?: targetServerId ?: provider.serverType,
    onServerIdResolved: (suspend (runtimeKey: String, serverId: String, machineId: String?) -> Unit)? = null,
    excludedSectionsProvider: suspend (String) -> Set<String> = { emptySet() },
    libraryRepository: LibraryRepository? = null,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): ServerInstanceRuntime =
    ServerInstanceRuntime(
        provider = provider,
        options = options,
        sessionConfig = sessionConfig,
        mediaServerRepository = mediaServerRepository,
        secretDecryptor = secretDecryptor,
        clock = clock,
        idGenerator = idGenerator,
        userRepository = userRepository,
        activeSessionRepository = ExposedActiveSessionRepository(databaseHandle),
        playbackHistoryRepository = playbackHistoryRepository,
        transactionRunner = transactionRunner,
        targetServerId = targetServerId,
        runtimeKey = runtimeKey,
        onServerIdResolved = onServerIdResolved,
        onReconcileCompleted = { trigger, durationNanos ->
            databaseHandle.telemetry.recordSessionReconcile(trigger.name.lowercase(), durationNanos)
        },
        excludedSectionsProvider = excludedSectionsProvider,
        libraryRepository = libraryRepository,
        featurePolicy = featurePolicy,
    )
