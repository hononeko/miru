package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

data class MediaRequestSourceConfigItem(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String,
    val syncEnabled: Boolean,
    val allowTriage: Boolean,
    val showExternalUrlToViewers: Boolean,
    val hasExternalUrl: Boolean,
    val externalUrl: String? = null,
    val requestsEnabled: Boolean,
    val accessMode: CanonicalAccessMode,
    val effectiveDecisions: Set<CanonicalRequestDecisionKind>,
    val supportedDecisions: Set<CanonicalRequestDecisionKind>,
    val cachedRequestCount: Long,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
    val updatedAtMs: Long? = null,
    val usesManagedRealtimeKey: Boolean = false,
)

data class MediaRequestConfigResult(
    val sources: List<MediaRequestSourceConfigItem>,
)

/**
 * Provider-agnostic admin configuration service for media-server request sources (e.g., Silo)
 * surfaced in Admin -> Integrations (MRU-327).
 */
class MediaRequestConfigService(
    private val sourceRegistry: CanonicalRequestSourceRegistry,
    private val mediaRequestRepository: MediaRequestRepository,
    private val usesManagedRealtimeKeyProvider: (serverId: String) -> Boolean = { false },
    private val onConfigChanged: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun listSourceConfigs(principal: MiruPrincipal): Either<MiruError, MediaRequestConfigResult> =
        either {
            principal.requireAdmin().bind()
            val serverProviders =
                sourceRegistry
                    .listSources()
                    .bind()
                    .filter { it.source.serverId != null }
            val statuses =
                mediaRequestRepository
                    .findAllSourceStatuses()
                    .bind()
                    .associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val settingsByKey =
                mediaRequestRepository
                    .findAllSourceSettings()
                    .bind()
                    .associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
            val countsBySource = mediaRequestRepository.countBySource().bind()

            val items =
                serverProviders.map { provider ->
                    val key = provider.source.providerType.lowercase(Locale.ROOT) to provider.source.instanceId
                    buildConfigItem(
                        provider = provider,
                        status = statuses[key],
                        settings = settingsByKey[key],
                        cachedCount = countsBySource[key] ?: 0L,
                    )
                }
            MediaRequestConfigResult(sources = items)
        }

    suspend fun updateSourceConfig(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
        syncEnabled: Boolean,
        allowTriage: Boolean,
        showExternalUrlToViewers: Boolean,
    ): Either<MiruError, MediaRequestSourceConfigItem> =
        either {
            principal.requireAdmin().bind()
            val normalizedType = sourceType.trim().lowercase(Locale.ROOT)
            val normalizedId = sourceInstanceId.trim()
            ensure(normalizedType.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid sourceType parameter",
                    fieldErrors = mapOf("sourceType" to "must not be blank"),
                )
            }
            ensure(normalizedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid sourceInstanceId parameter",
                    fieldErrors = mapOf("sourceInstanceId" to "must not be blank"),
                )
            }

            val provider =
                sourceRegistry.findSource(normalizedType, normalizedId).bind()
                    ?: raise(MiruError.NotFound("Media request source", "$normalizedType/$normalizedId"))
            val serverId =
                provider.source.serverId
                    ?: raise(
                        MiruError.ValidationError(
                            message =
                                "External integration '${provider.source.displayName}' is configured via its dedicated " +
                                    "integration endpoint",
                            fieldErrors = mapOf("sourceType" to "only media-server request sources are managed here"),
                        ),
                    )

            val hasExternalUrl = provider.source.validatedExternalBaseUrl != null
            val effectiveShowToViewers = hasExternalUrl && showExternalUrlToViewers
            val nowMs = clock()
            val savedSettings =
                mediaRequestRepository
                    .upsertSourceSettings(
                        MediaRequestSourceSettingsRecord(
                            sourceType = normalizedType,
                            sourceInstanceId = normalizedId,
                            serverId = serverId,
                            syncEnabled = syncEnabled,
                            allowTriage = allowTriage,
                            showExternalUrlToViewers = effectiveShowToViewers,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()

            val existingStatus = mediaRequestRepository.findSourceStatus(normalizedType, normalizedId).bind()
            val updatedStatus =
                syncStatusWithSettings(
                    provider = provider,
                    existingStatus = existingStatus,
                    settings = savedSettings,
                ).bind()
            val cachedCount =
                mediaRequestRepository
                    .countBySource()
                    .bind()[normalizedType to normalizedId]
                    ?: 0L

            onConfigChanged()
            buildConfigItem(
                provider = provider,
                status = updatedStatus,
                settings = savedSettings,
                cachedCount = cachedCount,
            )
        }

    private suspend fun syncStatusWithSettings(
        provider: CanonicalRequestProvider,
        existingStatus: MediaRequestSourceStatusRecord?,
        settings: MediaRequestSourceSettingsRecord,
    ): Either<MiruError.PersistenceError, MediaRequestSourceStatusRecord?> =
        either {
            val source = provider.source
            if (!settings.syncEnabled) {
                return@either mediaRequestRepository
                    .upsertSourceStatus(
                        MediaRequestSourceStatusRecord(
                            sourceType = source.providerType,
                            sourceInstanceId = source.instanceId,
                            serverId = source.serverId,
                            requestsEnabled = false,
                            accessMode = CanonicalAccessMode.DISABLED,
                            effectiveDecisions = emptySet(),
                            needsApprovalCount = existingStatus?.needsApprovalCount,
                            inProgressCount = existingStatus?.inProgressCount,
                            failedCount = existingStatus?.failedCount,
                            doneCount = existingStatus?.doneCount,
                            lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                            lastError = null,
                        ),
                    ).bind()
            }
            if (existingStatus != null && existingStatus.accessMode == CanonicalAccessMode.DISABLED && !existingStatus.requestsEnabled) {
                val restoredMode =
                    when {
                        !settings.allowTriage || provider.capabilities.supportedDecisions.isEmpty() -> CanonicalAccessMode.READ_ONLY
                        else -> CanonicalAccessMode.FULL
                    }
                val restoredDecisions =
                    if (restoredMode == CanonicalAccessMode.FULL) provider.capabilities.supportedDecisions else emptySet()
                return@either mediaRequestRepository
                    .upsertSourceStatus(
                        existingStatus.copy(
                            requestsEnabled = true,
                            accessMode = restoredMode,
                            effectiveDecisions = restoredDecisions,
                            lastError = null,
                        ),
                    ).bind()
            }
            existingStatus
        }

    private fun buildConfigItem(
        provider: CanonicalRequestProvider,
        status: MediaRequestSourceStatusRecord?,
        settings: MediaRequestSourceSettingsRecord?,
        cachedCount: Long,
    ): MediaRequestSourceConfigItem {
        val src = provider.source
        val serverId = requireNotNull(src.serverId)
        val syncEnabled = settings?.syncEnabled ?: true
        val allowTriage = settings?.allowTriage ?: true
        val externalUrl = provider.buildDeepLinkUrl()
        val hasExternalUrl = src.validatedExternalBaseUrl != null
        val showToViewers = hasExternalUrl && (settings?.showExternalUrlToViewers == true)

        val baseAccessMode =
            status?.accessMode ?: if (provider.capabilities.supportedDecisions.isEmpty()) {
                CanonicalAccessMode.READ_ONLY
            } else {
                CanonicalAccessMode.FULL
            }
        val baseDecisions = status?.effectiveDecisions ?: provider.capabilities.supportedDecisions
        val effectiveAccessMode =
            when {
                !syncEnabled -> CanonicalAccessMode.DISABLED
                !allowTriage && baseAccessMode == CanonicalAccessMode.FULL -> CanonicalAccessMode.READ_ONLY
                else -> baseAccessMode
            }
        val effectiveDecisions =
            if (syncEnabled && allowTriage && effectiveAccessMode == CanonicalAccessMode.FULL) {
                baseDecisions
            } else {
                emptySet()
            }

        return MediaRequestSourceConfigItem(
            sourceType = src.providerType.lowercase(Locale.ROOT),
            sourceInstanceId = src.instanceId,
            displayName = src.displayName,
            serverId = serverId,
            syncEnabled = syncEnabled,
            allowTriage = allowTriage,
            showExternalUrlToViewers = showToViewers,
            hasExternalUrl = hasExternalUrl,
            externalUrl = externalUrl,
            requestsEnabled = syncEnabled && (status?.requestsEnabled ?: true),
            accessMode = effectiveAccessMode,
            effectiveDecisions = effectiveDecisions,
            supportedDecisions = provider.capabilities.supportedDecisions,
            cachedRequestCount = cachedCount,
            lastSyncedAtMs = status?.lastSyncedAtMs,
            lastError = status?.lastError,
            updatedAtMs = settings?.updatedAtMs,
            usesManagedRealtimeKey = usesManagedRealtimeKeyProvider(serverId),
        )
    }
}
