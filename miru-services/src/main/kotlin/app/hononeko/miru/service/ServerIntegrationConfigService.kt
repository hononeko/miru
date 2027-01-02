package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceSettingsRecord
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

data class ServerIntegrationConfigItem(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String,
    val hasExternalUrl: Boolean,
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean,
    val supportsRequests: Boolean,
    val requestsEnabled: Boolean,
    val requestsAccessMode: CanonicalAccessMode? = null,
    val requestsEffectiveDecisions: Set<CanonicalRequestDecisionKind> = emptySet(),
    val requestsSupportedDecisions: Set<CanonicalRequestDecisionKind> = emptySet(),
    val cachedRequestCount: Long = 0L,
    val requestsLastSyncedAtMs: Long? = null,
    val requestsLastError: String? = null,
    val supportsIssues: Boolean,
    val issuesEnabled: Boolean,
    val issuesAccessMode: CanonicalAccessMode? = null,
    val cachedIssueCount: Long = 0L,
    val issuesLastSyncedAtMs: Long? = null,
    val issuesLastError: String? = null,
    val updatedAtMs: Long? = null,
    val usesManagedRealtimeKey: Boolean = false,
    val supportsInboundWebhookAutoConfig: Boolean = false,
    val supportsCompanionPlugin: Boolean = false,
)

data class ServerIntegrationConfigResult(
    val servers: List<ServerIntegrationConfigItem>,
)

/**
 * Capability-agnostic admin configuration service managing per-integration feature flags
 * (`requestsEnabled`, `issuesEnabled`, viewer deep-links) for connected media servers (e.g. Silo)
 * surfaced in the reworked Admin -> Integrations hub.
 */
@Suppress("LongParameterList")
class ServerIntegrationConfigService(
    private val requestSourceRegistry: CanonicalRequestSourceRegistry,
    private val issueSourceRegistry: CanonicalIssueSourceRegistry,
    private val mediaRequestRepository: MediaRequestRepository,
    private val reportedIssueRepository: ReportedIssueRepository,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val usesManagedRealtimeKeyProvider: (serverId: String) -> Boolean = { false },
    private val supportsInboundWebhookAutoConfigProvider: suspend (serverId: String) -> Boolean = { false },
    private val supportsCompanionPluginProvider: suspend (serverId: String) -> Boolean = { false },
    private val onConfigChanged: () -> Unit = {},
    private val onRequestsEnabled: () -> Unit = {},
    private val onIssuesEnabled: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val allowTriageByConfig: Boolean = true,
    private val mediaRequestsEnabledByConfig: Boolean = true,
    private val reportedIssuesEnabledByConfig: Boolean = true,
) {
    suspend fun listServerConfigs(principal: MiruPrincipal): Either<MiruError, ServerIntegrationConfigResult> =
        either {
            principal.requireAdmin().bind()
            val reqProviders =
                requestSourceRegistry
                    .listSources()
                    .bind()
                    .filter { it.source.serverId != null }
                    .associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }
            val issueProviders =
                issueSourceRegistry
                    .listSources()
                    .bind()
                    .filter { it.source.serverId != null }
                    .associateBy { it.source.providerType.lowercase(Locale.ROOT) to it.source.instanceId }

            val allKeys = LinkedHashSet<Pair<String, String>>()
            allKeys += reqProviders.keys
            allKeys += issueProviders.keys

            if (allKeys.isEmpty()) {
                return@either ServerIntegrationConfigResult(servers = emptyList())
            }

            val reqStatuses =
                if (mediaRequestsEnabledByConfig) {
                    mediaRequestRepository
                        .findAllSourceStatuses()
                        .bind()
                        .associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
                } else {
                    emptyMap()
                }
            val reqSettings =
                if (mediaRequestsEnabledByConfig) {
                    mediaRequestRepository
                        .findAllSourceSettings()
                        .bind()
                        .associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
                } else {
                    emptyMap()
                }
            val reqCounts = if (mediaRequestsEnabledByConfig) mediaRequestRepository.countBySource().bind() else emptyMap()

            val issueStatuses =
                if (reportedIssuesEnabledByConfig) {
                    reportedIssueRepository
                        .findAllSourceStatuses()
                        .bind()
                        .associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
                } else {
                    emptyMap()
                }
            val issueSettings =
                if (reportedIssuesEnabledByConfig) {
                    reportedIssueRepository
                        .findAllSourceSettings()
                        .bind()
                        .associateBy { it.sourceType.lowercase(Locale.ROOT) to it.sourceInstanceId }
                } else {
                    emptyMap()
                }
            val issueCounts = if (reportedIssuesEnabledByConfig) reportedIssueRepository.countBySource().bind() else emptyMap()

            val items =
                allKeys.map { key ->
                    buildItem(
                        reqProvider = reqProviders[key],
                        issueProvider = issueProviders[key],
                        reqStatus = reqStatuses[key],
                        reqSettings = reqSettings[key],
                        cachedRequestCount = reqCounts[key] ?: 0L,
                        issueStatus = issueStatuses[key],
                        issueSettings = issueSettings[key],
                        cachedIssueCount = issueCounts[key] ?: 0L,
                    )
                }
            ServerIntegrationConfigResult(servers = items)
        }

    @Suppress("LongMethod")
    suspend fun updateServerConfig(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
        requestsEnabled: Boolean? = null,
        issuesEnabled: Boolean? = null,
        showExternalUrlToViewers: Boolean? = null,
    ): Either<MiruError, ServerIntegrationConfigItem> =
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
            ensure(requestsEnabled != null || issuesEnabled != null || showExternalUrlToViewers != null) {
                MiruError.ValidationError(
                    message = "Provide at least one setting to update",
                    fieldErrors = mapOf("requestsEnabled" to "provide requestsEnabled, issuesEnabled, or showExternalUrlToViewers"),
                )
            }
            if ((requestsEnabled != null || showExternalUrlToViewers != null) && !mediaRequestsEnabledByConfig) {
                raise(
                    MiruError.Conflict(
                        "Media requests are disabled by server configuration (ENABLE_MEDIA_REQUESTS=false)",
                    ),
                )
            }
            if (issuesEnabled != null && !reportedIssuesEnabledByConfig) {
                raise(
                    MiruError.Conflict(
                        "Reported issues are disabled by server configuration (ENABLE_REPORTED_ISSUES=false)",
                    ),
                )
            }

            val reqProvider = requestSourceRegistry.findSource(normalizedType, normalizedId).bind()
            val issueProvider = issueSourceRegistry.findSource(normalizedType, normalizedId).bind()
            if (reqProvider == null && issueProvider == null) {
                raise(MiruError.NotFound("Media server integration", "$normalizedType/$normalizedId"))
            }
            val serverId =
                reqProvider?.source?.serverId
                    ?: issueProvider?.source?.serverId
                    ?: raise(
                        MiruError.ValidationError(
                            message = "External integrations are managed via their dedicated integration endpoints",
                            fieldErrors = mapOf("sourceType" to "only media-server integrations are managed here"),
                        ),
                    )
            val hasExternalUrl =
                (reqProvider?.source?.validatedExternalBaseUrl ?: issueProvider?.source?.validatedExternalBaseUrl) != null
            val nowMs = clock()

            val (savedReqSettings, requestsTurnedOn, savedIssueSettings, issuesTurnedOn) =
                transactionRunner
                    .withTransaction("server_integration_update_config") {
                        val existingReqSettings = mediaRequestRepository.findSourceSettings(normalizedType, normalizedId).bind()
                        val existingIssueSettings = reportedIssueRepository.findSourceSettings(normalizedType, normalizedId).bind()

                        val (reqSaved, reqTurnedOn) =
                            if (reqProvider != null && (requestsEnabled != null || showExternalUrlToViewers != null)) {
                                persistRequestSettings(
                                    sourceType = normalizedType,
                                    sourceInstanceId = normalizedId,
                                    serverId = serverId,
                                    hasExternalUrl = hasExternalUrl,
                                    existing = existingReqSettings,
                                    requestsEnabled = requestsEnabled,
                                    showExternalUrlToViewers = showExternalUrlToViewers,
                                    nowMs = nowMs,
                                ).bind()
                            } else {
                                existingReqSettings to false
                            }

                        val (issueSaved, issueTurnedOn) =
                            if (issueProvider != null && issuesEnabled != null) {
                                persistIssueSettings(
                                    sourceType = normalizedType,
                                    sourceInstanceId = normalizedId,
                                    serverId = serverId,
                                    existing = existingIssueSettings,
                                    issuesEnabled = issuesEnabled,
                                    nowMs = nowMs,
                                ).bind()
                            } else {
                                existingIssueSettings to false
                            }

                        PersistedServerSettingsResult(
                            requestSettings = reqSaved,
                            requestsTurnedOn = reqTurnedOn,
                            issueSettings = issueSaved,
                            issuesTurnedOn = issueTurnedOn,
                        )
                    }.bind()

            val reqStatus = mediaRequestRepository.findSourceStatus(normalizedType, normalizedId).bind()
            val issueStatus = reportedIssueRepository.findSourceStatus(normalizedType, normalizedId).bind()
            val cachedReqCount =
                mediaRequestRepository.countBySource().bind()[normalizedType to normalizedId] ?: 0L
            val cachedIssueCount =
                reportedIssueRepository.countBySource().bind()[normalizedType to normalizedId] ?: 0L

            onConfigChanged()
            if (requestsTurnedOn) onRequestsEnabled()
            if (issuesTurnedOn) onIssuesEnabled()

            buildItem(
                reqProvider = reqProvider,
                issueProvider = issueProvider,
                reqStatus = reqStatus,
                reqSettings = savedReqSettings,
                cachedRequestCount = cachedReqCount,
                issueStatus = issueStatus,
                issueSettings = savedIssueSettings,
                cachedIssueCount = cachedIssueCount,
            )
        }

    @Suppress("LongParameterList")
    private suspend fun persistRequestSettings(
        sourceType: String,
        sourceInstanceId: String,
        serverId: String,
        hasExternalUrl: Boolean,
        existing: MediaRequestSourceSettingsRecord?,
        requestsEnabled: Boolean?,
        showExternalUrlToViewers: Boolean?,
        nowMs: Long,
    ): Either<MiruError, Pair<MediaRequestSourceSettingsRecord, Boolean>> =
        either {
            val prevEnabled = existing?.syncEnabled ?: true
            val nextEnabled = requestsEnabled ?: prevEnabled
            val nextShow =
                if (hasExternalUrl) {
                    showExternalUrlToViewers ?: (existing?.showExternalUrlToViewers == true)
                } else {
                    false
                }
            val reEnabled = !prevEnabled && nextEnabled
            val nextBaseline =
                when {
                    !nextEnabled -> true
                    reEnabled -> true
                    else -> existing?.baselineRequired == true
                }
            val saved =
                mediaRequestRepository
                    .upsertSourceSettings(
                        MediaRequestSourceSettingsRecord(
                            sourceType = sourceType,
                            sourceInstanceId = sourceInstanceId,
                            serverId = serverId,
                            syncEnabled = nextEnabled,
                            allowTriage = true,
                            showExternalUrlToViewers = nextShow,
                            baselineRequired = nextBaseline,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()
            saved to reEnabled
        }

    @Suppress("LongParameterList")
    private suspend fun persistIssueSettings(
        sourceType: String,
        sourceInstanceId: String,
        serverId: String,
        existing: ReportedIssueSourceSettingsRecord?,
        issuesEnabled: Boolean,
        nowMs: Long,
    ): Either<MiruError, Pair<ReportedIssueSourceSettingsRecord, Boolean>> =
        either {
            val prevEnabled = existing?.enabled ?: true
            val reEnabled = !prevEnabled && issuesEnabled
            val nextBaseline =
                when {
                    !issuesEnabled -> true
                    reEnabled -> true
                    else -> existing?.baselineRequired == true
                }
            val saved =
                reportedIssueRepository
                    .upsertSourceSettings(
                        ReportedIssueSourceSettingsRecord(
                            sourceType = sourceType,
                            sourceInstanceId = sourceInstanceId,
                            serverId = serverId,
                            enabled = issuesEnabled,
                            baselineRequired = nextBaseline,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()
            saved to reEnabled
        }

    @Suppress("LongParameterList")
    private suspend fun buildItem(
        reqProvider: CanonicalRequestProvider?,
        issueProvider: CanonicalIssueProvider?,
        reqStatus: MediaRequestSourceStatusRecord?,
        reqSettings: MediaRequestSourceSettingsRecord?,
        cachedRequestCount: Long,
        issueStatus: ReportedIssueSourceStatusRecord?,
        issueSettings: ReportedIssueSourceSettingsRecord?,
        cachedIssueCount: Long,
    ): ServerIntegrationConfigItem {
        val src = requireNotNull(reqProvider?.source ?: issueProvider?.source)
        val serverId = requireNotNull(src.serverId)
        val hasExternalUrl = src.validatedExternalBaseUrl != null
        val externalUrl = reqProvider?.buildDeepLinkUrl() ?: issueProvider?.buildDeepLinkUrl(null)

        val supportsRequests = reqProvider != null && mediaRequestsEnabledByConfig
        val requestsEnabled = supportsRequests && (reqSettings?.syncEnabled ?: true)
        val showToViewers = supportsRequests && hasExternalUrl && (reqSettings?.showExternalUrlToViewers == true)
        val (effectiveReqMode, effectiveDecisions) =
            resolveRequestAccess(supportsRequests, requestsEnabled, reqProvider, reqStatus)

        val supportsIssues = issueProvider != null && reportedIssuesEnabledByConfig
        val issuesEnabled = supportsIssues && (issueSettings?.enabled ?: true)
        val effectiveIssueMode = resolveIssueAccess(supportsIssues, issuesEnabled, issueStatus)

        val updatedAtMs =
            listOfNotNull(reqSettings?.updatedAtMs, issueSettings?.updatedAtMs).maxOrNull()

        return ServerIntegrationConfigItem(
            sourceType = src.providerType.lowercase(Locale.ROOT),
            sourceInstanceId = src.instanceId,
            displayName = src.displayName,
            serverId = serverId,
            hasExternalUrl = hasExternalUrl,
            externalUrl = externalUrl,
            showExternalUrlToViewers = showToViewers,
            supportsRequests = supportsRequests,
            requestsEnabled = requestsEnabled,
            requestsAccessMode = effectiveReqMode,
            requestsEffectiveDecisions = effectiveDecisions,
            requestsSupportedDecisions = if (supportsRequests) reqProvider.capabilities.supportedDecisions else emptySet(),
            cachedRequestCount = if (supportsRequests) cachedRequestCount else 0L,
            requestsLastSyncedAtMs = if (supportsRequests) reqStatus?.lastSyncedAtMs else null,
            requestsLastError = if (supportsRequests) reqStatus?.lastError else null,
            supportsIssues = supportsIssues,
            issuesEnabled = issuesEnabled,
            issuesAccessMode = effectiveIssueMode,
            cachedIssueCount = if (supportsIssues) cachedIssueCount else 0L,
            issuesLastSyncedAtMs = if (supportsIssues) issueStatus?.lastSyncedAtMs else null,
            issuesLastError = if (supportsIssues) issueStatus?.lastError else null,
            updatedAtMs = updatedAtMs,
            usesManagedRealtimeKey = usesManagedRealtimeKeyProvider(serverId),
            supportsInboundWebhookAutoConfig = supportsInboundWebhookAutoConfigProvider(serverId),
            supportsCompanionPlugin = supportsCompanionPluginProvider(serverId),
        )
    }

    private fun resolveRequestAccess(
        supportsRequests: Boolean,
        requestsEnabled: Boolean,
        reqProvider: CanonicalRequestProvider?,
        reqStatus: MediaRequestSourceStatusRecord?,
    ): Pair<CanonicalAccessMode?, Set<CanonicalRequestDecisionKind>> {
        if (!supportsRequests || reqProvider == null) return null to emptySet()
        val baseReqMode =
            reqStatus?.accessMode ?: if (reqProvider.capabilities.supportedDecisions.isEmpty()) {
                CanonicalAccessMode.READ_ONLY
            } else {
                CanonicalAccessMode.FULL
            }
        val effectiveReqMode =
            when {
                !requestsEnabled -> CanonicalAccessMode.DISABLED
                !allowTriageByConfig && baseReqMode == CanonicalAccessMode.FULL -> CanonicalAccessMode.READ_ONLY
                else -> baseReqMode
            }
        val baseDecisions = reqStatus?.effectiveDecisions ?: reqProvider.capabilities.supportedDecisions
        val effectiveDecisions =
            if (requestsEnabled && allowTriageByConfig && effectiveReqMode == CanonicalAccessMode.FULL) {
                baseDecisions
            } else {
                emptySet()
            }
        return effectiveReqMode to effectiveDecisions
    }

    private fun resolveIssueAccess(
        supportsIssues: Boolean,
        issuesEnabled: Boolean,
        issueStatus: ReportedIssueSourceStatusRecord?,
    ): CanonicalAccessMode? =
        when {
            !supportsIssues -> null
            !issuesEnabled -> CanonicalAccessMode.DISABLED
            else -> issueStatus?.accessMode ?: CanonicalAccessMode.FULL
        }

    private data class PersistedServerSettingsResult(
        val requestSettings: MediaRequestSourceSettingsRecord?,
        val requestsTurnedOn: Boolean,
        val issueSettings: ReportedIssueSourceSettingsRecord?,
        val issuesTurnedOn: Boolean,
    )
}
