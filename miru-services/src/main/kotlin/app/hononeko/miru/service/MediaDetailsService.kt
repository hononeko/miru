package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import app.hononeko.miru.access.MediaSectionAccessChecker

data class MediaRecentPlayEntry(
    val record: PlaybackHistoryRecord,
    val user: UserRecord?,
)

data class ResolvedMediaTargetEntry(
    val serverId: String,
    val serverSlug: String?,
    val serverName: String?,
    val serverType: String?,
    val ratingKey: String,
    val sectionKey: String?,
    val available: Boolean,
    val thumbPath: String?,
    val externalUrl: String?,
)

data class ResolvedMediaEntityEntry(
    val mediaType: String,
    val title: String,
    val year: Int?,
    val available: Boolean,
    val guids: List<String>,
    val targets: List<ResolvedMediaTargetEntry>,
)

data class MediaResolveResult(
    val guid: String,
    val matches: List<ResolvedMediaEntityEntry>,
)

data class MediaChildrenResult(
    val serverId: String?,
    val server: MediaServerRecord? = null,
    val parentRatingKey: String,
    val allLeaves: Boolean,
    val children: List<MediaItemDetails>,
)

data class MediaStatsWindowEntry(
    val days: Int,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
)

data class MediaStatsUserEntry(
    val userId: String,
    val externalUserId: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val userDeactivated: Boolean = false,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val lastWatchedAtMs: Long,
)

data class MediaStatsResult(
    val serverId: String?,
    val server: MediaServerRecord? = null,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val windows: List<MediaStatsWindowEntry>,
    val users: List<MediaStatsUserEntry>,
    val removedFromServer: Boolean = false,
)

sealed interface MediaDetailsResult {
    val serverId: String?
    val ratingKey: String
    val mediaType: String
    val title: String
    val playSummary: MediaPlaySummary
    val seriesPlaySummary: MediaPlaySummary?
    val recentPlays: List<MediaRecentPlayEntry>
    val removedFromServer: Boolean
    val seerr: MediaSeerrContext?
    val reportedIssues: MediaReportedIssuesContext?

    data class Live(
        val details: MediaItemDetails,
        override val playSummary: MediaPlaySummary,
        override val seriesPlaySummary: MediaPlaySummary? = null,
        override val recentPlays: List<MediaRecentPlayEntry> = emptyList(),
        val server: MediaServerRecord? = null,
        val externalUrl: String? = null,
        override val seerr: MediaSeerrContext? = null,
        override val reportedIssues: MediaReportedIssuesContext? = null,
    ) : MediaDetailsResult {
        override val serverId: String? get() = server?.id
        override val ratingKey: String get() = details.ratingKey
        override val mediaType: String get() = details.mediaType.name.lowercase()
        override val title: String get() = details.title
        override val removedFromServer: Boolean get() = false
    }

    data class Archived(
        override val serverId: String,
        val server: MediaServerRecord? = null,
        override val ratingKey: String,
        override val mediaType: String,
        override val title: String,
        val year: Int? = null,
        val durationMs: Long? = null,
        val librarySectionKey: String? = null,
        val librarySectionTitle: String? = null,
        val parentTitle: String? = null,
        val grandparentTitle: String? = null,
        val parentIndex: Int? = null,
        val mediaIndex: Int? = null,
        override val playSummary: MediaPlaySummary,
        override val seriesPlaySummary: MediaPlaySummary? = null,
        override val recentPlays: List<MediaRecentPlayEntry> = emptyList(),
        override val seerr: MediaSeerrContext? = null,
        override val reportedIssues: MediaReportedIssuesContext? = null,
    ) : MediaDetailsResult {
        override val removedFromServer: Boolean get() = true
    }
}

/**
 * Thin delegating facade coordinating [MediaDetailsQueryService], [MediaChildrenService],
 * [MediaGuidResolveService], and [MediaItemStatsService].
 */
class MediaDetailsService(
    adapterResolver: ServerAdapterResolver,
    playbackHistoryRepository: HistoryReadRepository,
    libraryCatalogRepository: LibraryCatalogRepository,
    libraryAccessRepository: LibraryAccessRepository,
    mediaGraphReadRepository: MediaGraphReadRepository,
    sectionAccessChecker: MediaSectionAccessChecker =
        MediaSectionAccessChecker(
            libraryAccessRepository = libraryAccessRepository,
            libraryCatalogRepository = libraryCatalogRepository,
            adapterResolver = adapterResolver,
        ),
    mediaServerRepository: MediaServerRepository? = null,
    /** With [authAccountRepository], names who watched last the way the rest of Miru names them. */
    userRepository: UserRepository? = null,
    authAccountRepository: AuthAccountRepository? = null,
    seerrContextResolver: MediaSeerrContextResolver? = null,
    reportedIssueQueryService: ReportedIssueQueryService? = null,
    clock: () -> Long = System::currentTimeMillis,
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
    constructor(
        adapterResolver: ServerAdapterResolver,
        playbackHistoryRepository: HistoryReadRepository,
        libraryRepository: LibraryRepository,
        sectionAccessChecker: MediaSectionAccessChecker =
            MediaSectionAccessChecker(libraryRepository = libraryRepository, adapterResolver = adapterResolver),
        mediaServerRepository: MediaServerRepository? = null,
        userRepository: UserRepository? = null,
        authAccountRepository: AuthAccountRepository? = null,
        seerrContextResolver: MediaSeerrContextResolver? = null,
        reportedIssueQueryService: ReportedIssueQueryService? = null,
        clock: () -> Long = System::currentTimeMillis,
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    ) : this(
        adapterResolver = adapterResolver,
        playbackHistoryRepository = playbackHistoryRepository,
        libraryCatalogRepository = libraryRepository,
        libraryAccessRepository = libraryRepository,
        mediaGraphReadRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        authAccountRepository = authAccountRepository,
        seerrContextResolver = seerrContextResolver,
        reportedIssueQueryService = reportedIssueQueryService,
        clock = clock,
        featurePolicy = featurePolicy,
    )

    constructor(
        mediaServerAdapter: MediaServerAdapter,
        playbackHistoryRepository: HistoryReadRepository,
        libraryRepository: LibraryRepository,
        sectionAccessChecker: MediaSectionAccessChecker =
            MediaSectionAccessChecker(libraryRepository = libraryRepository, adapter = mediaServerAdapter),
        mediaServerRepository: MediaServerRepository? = null,
        userRepository: UserRepository? = null,
        authAccountRepository: AuthAccountRepository? = null,
        seerrContextResolver: MediaSeerrContextResolver? = null,
        clock: () -> Long = System::currentTimeMillis,
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    ) : this(
        adapterResolver = ServerAdapterResolver.single(mediaServerAdapter),
        playbackHistoryRepository = playbackHistoryRepository,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        mediaServerRepository = mediaServerRepository,
        userRepository = userRepository,
        authAccountRepository = authAccountRepository,
        seerrContextResolver = seerrContextResolver,
        clock = clock,
        featurePolicy = featurePolicy,
    )

    val queryService =
        MediaDetailsQueryService(
            adapterResolver = adapterResolver,
            playbackHistoryRepository = playbackHistoryRepository,
            libraryCatalogRepository = libraryCatalogRepository,
            libraryAccessRepository = libraryAccessRepository,
            mediaGraphReadRepository = mediaGraphReadRepository,
            sectionAccessChecker = sectionAccessChecker,
            mediaServerRepository = mediaServerRepository,
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            seerrContextResolver = seerrContextResolver,
            reportedIssueQueryService = reportedIssueQueryService,
            featurePolicy = featurePolicy,
        )

    val childrenService =
        MediaChildrenService(
            adapterResolver = adapterResolver,
            libraryCatalogRepository = libraryCatalogRepository,
            libraryAccessRepository = libraryAccessRepository,
            mediaGraphReadRepository = mediaGraphReadRepository,
            sectionAccessChecker = sectionAccessChecker,
            mediaServerRepository = mediaServerRepository,
            featurePolicy = featurePolicy,
        )

    val guidResolveService =
        MediaGuidResolveService(
            adapterResolver = adapterResolver,
            mediaGraphReadRepository = mediaGraphReadRepository,
            sectionAccessChecker = sectionAccessChecker,
            mediaServerRepository = mediaServerRepository,
            featurePolicy = featurePolicy,
        )

    val itemStatsService =
        MediaItemStatsService(
            mediaDetailsQueryService = queryService,
            playbackHistoryRepository = playbackHistoryRepository,
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            clock = clock,
        )

    suspend fun getMediaDetails(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        archivedOnly: Boolean = false,
    ): Either<MiruError, MediaDetailsResult> =
        queryService.getMediaDetails(
            principal = principal,
            ratingKey = ratingKey,
            serverId = serverId,
            archivedOnly = archivedOnly,
        )

    suspend fun resolveMediaByGuid(
        principal: MiruPrincipal,
        guidRaw: String?,
        mediaTypeRaw: String? = null,
        serverId: String? = null,
    ): Either<MiruError, MediaResolveResult> =
        guidResolveService.resolveMediaByGuid(
            principal = principal,
            guidRaw = guidRaw,
            mediaTypeRaw = mediaTypeRaw,
            serverId = serverId,
        )

    suspend fun getMediaChildren(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        allLeaves: Boolean = false,
    ): Either<MiruError, MediaChildrenResult> =
        childrenService.getMediaChildren(
            principal = principal,
            ratingKey = ratingKey,
            serverId = serverId,
            allLeaves = allLeaves,
        )

    suspend fun getMediaStats(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
        daysRaw: String? = null,
    ): Either<MiruError, MediaStatsResult> =
        itemStatsService.getMediaStats(
            principal = principal,
            ratingKey = ratingKey,
            serverId = serverId,
            daysRaw = daysRaw,
        )
}
