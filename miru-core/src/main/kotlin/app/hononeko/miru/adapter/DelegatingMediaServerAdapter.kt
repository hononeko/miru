package app.hononeko.miru.adapter

import app.hononeko.miru.canonical.CanonicalPage
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueDecision
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceStatus
import app.hononeko.miru.issues.CanonicalMediaIssue
import app.hononeko.miru.issues.CanonicalMediaIssueDetail
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalMediaTitleInfo
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceStatus
import arrow.core.Either
import arrow.core.left
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.atomic.AtomicReference

/**
 * Thread-safe delegating [MediaServerAdapter] with a stable [realtimeEvents] flow so downstream
 * consumers ([app.hononeko.miru.session.SessionReconciler],
 * [app.hononeko.miru.library.collector.LibraryStatsCollector], SSE routes) stay subscribed across hot-reloads
 * while capability facets dynamically reflect the active delegate.
 */
class DelegatingMediaServerAdapter(
    initialDelegate: MediaServerAdapter? = null,
    override val serverType: String = DEFAULT_SERVER_TYPE,
    private val defaultCapabilities: MediaServerCapabilities = MediaServerCapabilities.FULL,
) : MediaServerAdapter {
    private val delegateRef = AtomicReference<MediaServerAdapter?>(initialDelegate)

    override val capabilities: MediaServerCapabilities
        get() = delegateRef.get()?.capabilities ?: defaultCapabilities

    override val localOwnerPolicy: LocalOwnerPolicy?
        get() = delegateRef.get()?.localOwnerPolicy ?: MediaServerProviderCatalog.localOwnerPolicyFor(serverType)

    private val _events =
        MutableSharedFlow<MediaServerEvent>(
            extraBufferCapacity = EVENT_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    private val stableRealtimeEventSource = RealtimeEventSource { _events.asSharedFlow() }

    private val unconfiguredLibraryCatalog =
        object : LibraryCatalogCapability {
            override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
                notConfiguredError().left()

            override suspend fun fetchLibraryCount(
                sectionKey: String,
                itemType: LibraryItemType?,
            ): Either<MiruError, Int> = notConfiguredError().left()

            override suspend fun fetchSectionCounts(
                section: LibrarySectionInfo,
            ): Either<MiruError, LibrarySectionCounts> = notConfiguredError().left()

            override suspend fun fetchLibraryItems(
                sectionKey: String,
                start: Int,
                size: Int,
                itemType: LibraryItemType?,
            ): Either<MiruError, LibraryItemsPage> = notConfiguredError().left()

            override suspend fun fetchLibraryItemsPage(
                sectionKey: String,
                cursor: String?,
                size: Int,
                itemType: LibraryItemType?,
            ): Either<MiruError, LibraryCursorPage> = notConfiguredError().left()

            override suspend fun fetchRecentLibraryItemsPage(
                sectionKey: String,
                cursor: String?,
                size: Int,
                itemType: LibraryItemType?,
            ): Either<MiruError, LibraryCursorPage> = notConfiguredError().left()

            override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
                notConfiguredError().left()
        }

    private val unconfiguredUserRoster =
        object : UserRosterCapability {
            override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = notConfiguredError().left()

            override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> = notConfiguredError().left()
        }

    private val unconfiguredSessionControl =
        object : SessionControlCapability {
            override suspend fun terminateSession(
                sessionId: String,
                reason: String,
            ): Either<MiruError, Unit> = notConfiguredError().left()
        }

    private val unconfiguredMediaDetails =
        object : MediaDetailsCapability {
            override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
                notConfiguredError().left()

            override suspend fun fetchMediaChildren(
                ratingKey: String,
                allLeaves: Boolean,
            ): Either<MiruError, List<MediaItemDetails>> = notConfiguredError().left()

            override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
                notConfiguredError().left()
        }

    private val unconfiguredHistoryExport =
        object : HistoryExportCapability {
            override suspend fun probePlaybackHistoryAvailability(): Either<MiruError, Unit> =
                notConfiguredError().left()

            override suspend fun fetchPlaybackHistory(
                cursor: String?,
                pageSize: Int,
                sinceMs: Long?,
                excludedSectionKeys: Set<String>,
                allowedExternalUserIds: Set<String>?,
            ): Either<MiruError, MediaServerHistoryPage> = notConfiguredError().left()
        }

    fun setDelegate(adapter: MediaServerAdapter?) {
        delegateRef.set(adapter)
    }

    fun currentDelegate(): MediaServerAdapter? = delegateRef.get()

    fun isConfigured(): Boolean = delegateRef.get() != null

    /** Stable forwarded event stream for runtime consumers subscribed before delegate activation. */
    fun stableEvents(): Flow<MediaServerEvent> = _events.asSharedFlow()

    suspend fun emitEvent(event: MediaServerEvent) {
        _events.emit(event)
    }

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        withDelegate { it.checkHealth() }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        withDelegate { it.fetchActiveSessions() }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = delegateRef.get()?.mediaArtworkPath(ratingKey, isBackdrop)

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> =
        withDelegate { it.fetchArtwork(path, width, height) }

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
        options: ArtworkFetchOptions,
    ): Either<MiruError, ArtworkData> =
        withDelegate { it.fetchArtwork(path, width, height, options) }

    override val libraryCatalog: LibraryCatalogCapability?
        get() {
            val current = delegateRef.get()
            return if (current != null) {
                current.libraryCatalog
            } else if (defaultCapabilities.supportsLibraries) {
                unconfiguredLibraryCatalog
            } else {
                null
            }
        }

    override val userRoster: UserRosterCapability?
        get() {
            val current = delegateRef.get()
            return if (current != null) {
                current.userRoster
            } else if (defaultCapabilities.supportsUserRoster) {
                unconfiguredUserRoster
            } else {
                null
            }
        }

    override val sessionControl: SessionControlCapability?
        get() {
            val current = delegateRef.get()
            return if (current != null) {
                current.sessionControl
            } else if (defaultCapabilities.supportsTermination) {
                unconfiguredSessionControl
            } else {
                null
            }
        }

    override val mediaDetails: MediaDetailsCapability?
        get() {
            val current = delegateRef.get()
            return if (current != null) {
                current.mediaDetails
            } else if (defaultCapabilities.supportsMediaDetails) {
                unconfiguredMediaDetails
            } else {
                null
            }
        }

    override val historyExport: HistoryExportCapability?
        get() {
            val current = delegateRef.get()
            return if (current != null) {
                current.historyExport
            } else if (defaultCapabilities.historyExportMode != HistoryExportMode.NONE) {
                unconfiguredHistoryExport
            } else {
                null
            }
        }

    override val imageScaling: ImageScalingCapability?
        get() = delegateRef.get()?.imageScaling

    override val realtimeEvents: RealtimeEventSource?
        get() {
            val current = delegateRef.get()
            return if (current != null) {
                if (current.realtimeEvents != null) stableRealtimeEventSource else null
            } else if (defaultCapabilities.supportsRealtime) {
                stableRealtimeEventSource
            } else {
                null
            }
        }

    override val mediaRequests: MediaRequestsCapability?
        get() {
            val current = delegateRef.get()
            val supported =
                if (current != null) {
                    current.mediaRequests != null
                } else {
                    defaultCapabilities.supportsMediaRequests
                }
            return if (supported) {
                MediaRequestsCapability { source -> DelegatingCanonicalRequestProvider(source) }
            } else {
                null
            }
        }

    override val mediaIssues: MediaIssuesCapability?
        get() {
            val current = delegateRef.get()
            val supported =
                if (current != null) {
                    current.mediaIssues != null
                } else {
                    defaultCapabilities.supportsReportedIssues
                }
            return if (supported) {
                MediaIssuesCapability { source -> DelegatingCanonicalIssueProvider(source) }
            } else {
                null
            }
        }

    override val webhookAutoConfig: ServerWebhookAutoConfigCapability?
        get() = delegateRef.get()?.webhookAutoConfig

    override val companionPlugin: ServerCompanionPluginCapability?
        get() = delegateRef.get()?.companionPlugin

    private inner class DelegatingCanonicalRequestProvider(
        override val source: CanonicalSourceRef,
    ) : CanonicalRequestProvider {
        private fun currentProvider(): CanonicalRequestProvider? =
            delegateRef.get()?.mediaRequests?.bindMediaRequests(source)

        override val capabilities: CanonicalRequestCapabilities
            get() = currentProvider()?.capabilities ?: CanonicalRequestCapabilities(supportsQueueRead = false, supportsCounts = false)

        override val isEnabled: Boolean
            get() = currentProvider()?.isEnabled ?: true

        override val isTriageAllowed: Boolean
            get() = currentProvider()?.isTriageAllowed ?: true

        override suspend fun fetchStatus(): Either<MiruError, CanonicalRequestSourceStatus> =
            currentProvider()?.fetchStatus() ?: notConfiguredError().left()

        override suspend fun fetchRequestsPage(
            cursor: String?,
            pageSize: Int,
        ): Either<MiruError, CanonicalPage<CanonicalMediaRequest>> =
            currentProvider()?.fetchRequestsPage(cursor = cursor, pageSize = pageSize) ?: notConfiguredError().left()

        override suspend fun fetchRequestEvents(externalRequestId: String): Either<MiruError, List<CanonicalRequestEvent>> =
            currentProvider()?.fetchRequestEvents(externalRequestId) ?: notConfiguredError().left()

        override suspend fun fetchMediaTitleInfo(
            mediaType: CanonicalRequestMediaType,
            tmdbId: Long,
        ): Either<MiruError, CanonicalMediaTitleInfo?> =
            currentProvider()?.fetchMediaTitleInfo(mediaType, tmdbId) ?: notConfiguredError().left()

        override fun buildDeepLinkUrl(
            externalRequestId: String?,
            mediaType: CanonicalRequestMediaType?,
            tmdbId: Long?,
            forAdmin: Boolean,
        ): String? =
            currentProvider()?.buildDeepLinkUrl(
                externalRequestId = externalRequestId,
                mediaType = mediaType,
                tmdbId = tmdbId,
                forAdmin = forAdmin,
            )

        override suspend fun applyDecision(
            decision: CanonicalRequestDecision,
        ): Either<MiruError, CanonicalRequestDecisionOutcome> =
            currentProvider()?.applyDecision(decision) ?: notConfiguredError().left()
    }

    private inner class DelegatingCanonicalIssueProvider(
        override val source: CanonicalSourceRef,
    ) : CanonicalIssueProvider {
        private fun currentProvider(): CanonicalIssueProvider? =
            delegateRef.get()?.mediaIssues?.bindMediaIssues(source)

        override val capabilities: CanonicalIssueCapabilities
            get() =
                currentProvider()?.capabilities
                    ?: CanonicalIssueCapabilities(supportsQueueRead = false, supportsCounts = false, supportsDetail = false)

        override suspend fun fetchStatus(): Either<MiruError, CanonicalIssueSourceStatus> =
            currentProvider()?.fetchStatus() ?: notConfiguredError().left()

        override suspend fun fetchIssuesPage(
            cursor: String?,
            pageSize: Int,
        ): Either<MiruError, CanonicalPage<CanonicalMediaIssue>> =
            currentProvider()?.fetchIssuesPage(cursor = cursor, pageSize = pageSize) ?: notConfiguredError().left()

        override suspend fun fetchIssueDetail(externalIssueId: String): Either<MiruError, CanonicalMediaIssueDetail> =
            currentProvider()?.fetchIssueDetail(externalIssueId) ?: notConfiguredError().left()

        override fun buildDeepLinkUrl(externalIssueId: String?): String? =
            currentProvider()?.buildDeepLinkUrl(externalIssueId)

        override suspend fun applyDecision(decision: CanonicalIssueDecision): Either<MiruError, CanonicalMediaIssue> =
            currentProvider()?.applyDecision(decision) ?: notConfiguredError().left()
    }

    private inline fun <T> withDelegate(block: (MediaServerAdapter) -> Either<MiruError, T>): Either<MiruError, T> {
        val current = delegateRef.get() ?: return notConfiguredError().left()
        return block(current)
    }

    private fun notConfiguredError(): MiruError.UpstreamUnavailable =
        MiruError.UpstreamUnavailable(
            provider = serverType,
            message = "Media server ($serverType) is not configured",
            reason = UpstreamFailureReason.NOT_CONFIGURED,
        )

    private companion object {
        const val DEFAULT_SERVER_TYPE = "unknown"
        const val EVENT_BUFFER_CAPACITY = 256
    }
}
