package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaServerHistoryPlayer
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.adapter.MediaTechnicalSpecs
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.adapter.SeasonDetailsInfo
import app.hononeko.miru.adapter.SeriesOverviewInfo
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.domain.TranscodeCauseClassifier

private const val STREAM_TYPE_VIDEO = 1
private const val STREAM_TYPE_AUDIO = 2
private const val STREAM_TYPE_SUBTITLE = 3
private const val LOCAL_OWNER_ACCOUNT_ID = 1L
private const val LOCAL_OWNER_USER_ID = "1"

object PlexMapper {
    fun mapServerIdentity(container: PlexServerInfoContainer): ServerIdentity {
        val machineId = container.machineIdentifier?.takeIf { it.isNotBlank() } ?: "unknown"
        val friendlyName =
            container.friendlyName?.takeIf { it.isNotBlank() }
                ?: container.machineIdentifier?.takeIf { it.isNotBlank() }
                ?: "Plex Media Server"
        val version = container.version?.takeIf { it.isNotBlank() } ?: "unknown"
        val platform = container.platform?.takeIf { it.isNotBlank() }

        return ServerIdentity(
            machineIdentifier = machineId,
            friendlyName = friendlyName,
            version = version,
            platform = platform,
        )
    }

    fun mapSessions(
        container: PlexSessionsContainer,
        ownerUser: MediaUser? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): List<ActiveStreamSnapshot> =
        container.metadata
            .orEmpty()
            .map { metadata -> mapSession(metadata = metadata, ownerUser = ownerUser, nowMs = nowMs) }

    fun mapSession(
        metadata: PlexMetadataDto,
        ownerUser: MediaUser? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ActiveStreamSnapshot {
        val selectedMedia = selectPrimaryMedia(metadata.media)
        val mediaType = mapPlexMediaType(metadata, selectedMedia)
        val selectedPart = selectPrimaryPart(selectedMedia?.part)
        val videoStream = selectPrimaryStream(selectedPart?.stream, STREAM_TYPE_VIDEO)
        val audioStream = selectPrimaryStream(selectedPart?.stream, STREAM_TYPE_AUDIO)
        val subtitleStream = selectSelectedSubtitleStream(selectedPart?.stream)
        val location = mapStreamLocation(metadata.player?.local, metadata.session?.location)
        val liveTvWindow =
            if (mediaType == MediaType.LIVE_TV) resolvePlexLiveTvWindow(metadata, selectedMedia, nowMs) else null
        val viewOffsetMs =
            if (mediaType == MediaType.LIVE_TV) {
                liveTvWindow?.second ?: metadata.viewOffset?.takeIf { it > 0L } ?: 0L
            } else {
                metadata.viewOffset ?: 0L
            }

        return ActiveStreamSnapshot(
            sessionId = metadata.session?.id?.takeIf { it.isNotBlank() },
            sessionKey = metadata.sessionKey?.takeIf { it.isNotBlank() },
            state = mapPlaybackState(metadata.player?.state),
            viewOffsetMs = viewOffsetMs,
            media = mapStreamMedia(metadata, mediaType, selectedMedia, selectedPart, liveTvWindow?.first),
            user = mapStreamUser(metadata.user, ownerUser),
            player = mapStreamPlayer(metadata.player, location),
            technical =
                mapStreamTechnicalInfo(
                    metadata = metadata,
                    selectedMedia = selectedMedia,
                    selectedPart = selectedPart,
                    videoStream = videoStream,
                    audioStream = audioStream,
                    subtitleStream = subtitleStream,
                ),
        )
    }

    /**
     * Maps the server's `/accounts` list, the optional plex.tv owner, friends roster, and share list to media users, keeping
     * only people who have access to this server now.
     *
     * Plex keeps an account in `/accounts` after the owner stops sharing the server with that person or removes them as a
     * friend, so `/accounts` alone cannot tell current users from former ones. Who counts as having access, from the best
     * information available:
     * - [sharedUserIds] known: the owner, users the server is shared with, and members of the owner's Plex Home.
     * - Only [plexTvFriends] known: the owner and the owner's plex.tv friends.
     * - Neither known (plex.tv not configured, or both lookups failed): every named account, so an outage cannot hide users.
     *
     * Null means a lookup is unavailable; an empty list or set is a real answer.
     */
    fun mapUsers(
        accounts: List<PlexAccountDto>,
        plexTvUser: PlexTvUserDto? = null,
        plexTvFriends: List<PlexTvFriendDto>? = null,
        sharedUserIds: Set<Long>? = null,
        fallbackOwner: MediaUser? = null,
        allowLocalOwnerFallback: Boolean = true,
    ): List<MediaUser> {
        val friendsById = plexTvFriends.orEmpty().associateBy { it.id }
        val accessibleUserIds: Set<Long>? =
            when {
                plexTvFriends == null -> null
                sharedUserIds != null -> sharedUserIds + plexTvFriends.filter { it.home }.map { it.id }
                else -> friendsById.keys
            }
        val hasAccess = { userId: Long -> accessibleUserIds?.contains(userId) ?: true }
        val seenIds = linkedSetOf<String>()
        val users = mutableListOf<MediaUser>()

        accounts
            .filter { it.id > 0L }
            .forEach { account ->
                val mapped =
                    if (account.id == LOCAL_OWNER_ACCOUNT_ID) {
                        resolveMappedOwner(
                            account = account,
                            plexTvUser = plexTvUser,
                            fallbackOwner = fallbackOwner,
                            allowLocalOwnerFallback = allowLocalOwnerFallback,
                        ) ?: return@forEach
                    } else {
                        val friend = friendsById[account.id]
                        if (!hasAccess(account.id) || (friend == null && isUnnamedOrPlaceholderAccount(account))) {
                            return@forEach
                        }
                        mergeFriendAccount(account = account, friend = friend)
                    }
                if (seenIds.add(mapped.externalId)) {
                    users += mapped
                }
            }

        if (plexTvUser != null && plexTvUser.id > 0L && seenIds.add(plexTvUser.id.toString())) {
            users += mergeOwnerAccount(account = null, plexTvUser = plexTvUser)
        } else if (plexTvUser == null && fallbackOwner != null && seenIds.add(fallbackOwner.externalId)) {
            users += fallbackOwner
        }

        plexTvFriends
            .orEmpty()
            .filter { it.id > 0L && hasAccess(it.id) }
            .forEach { friend ->
                val hasIdentity =
                    !friend.username.isNullOrBlank() ||
                        !friend.title.isNullOrBlank() ||
                        !friend.email.isNullOrBlank()
                if (!hasIdentity) return@forEach
                if (seenIds.add(friend.id.toString())) {
                    users += mergeFriendAccount(account = null, friend = friend)
                }
            }

        return users
    }

    private fun resolveMappedOwner(
        account: PlexAccountDto,
        plexTvUser: PlexTvUserDto?,
        fallbackOwner: MediaUser?,
        allowLocalOwnerFallback: Boolean,
    ): MediaUser? =
        when {
            plexTvUser != null -> mergeOwnerAccount(account = account, plexTvUser = plexTvUser)
            fallbackOwner != null ->
                fallbackOwner.copy(
                    thumbUrl = fallbackOwner.thumbUrl ?: account.thumb?.trim()?.takeIf { it.isNotEmpty() },
                )
            allowLocalOwnerFallback -> mergeOwnerAccount(account = account, plexTvUser = null)
            else -> null
        }

    private fun isUnnamedOrPlaceholderAccount(account: PlexAccountDto): Boolean {
        val trimmedName = account.name?.trim().orEmpty()
        return trimmedName.isEmpty() || trimmedName == account.id.toString()
    }

    fun resolveOwnerUser(
        accounts: List<PlexAccountDto>,
        plexTvUser: PlexTvUserDto? = null,
    ): MediaUser? {
        val ownerAccount = accounts.firstOrNull { it.id == LOCAL_OWNER_ACCOUNT_ID }
        if (ownerAccount == null && plexTvUser == null) return null
        return mergeOwnerAccount(account = ownerAccount, plexTvUser = plexTvUser)
    }

    fun mapLibrarySections(container: PlexLibrarySectionsContainer): List<LibrarySectionInfo> =
        container.directory
            .orEmpty()
            .mapNotNull { directory ->
                val key = directory.key?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                LibrarySectionInfo(
                    sectionKey = key,
                    title = directory.title?.takeIf { it.isNotBlank() } ?: "Library $key",
                    type = mapSectionType(directory.type),
                    count = directory.count,
                )
            }

    fun mapLibraryItemsPage(
        sectionKey: String,
        requestedStart: Int,
        container: PlexLibraryItemsContainer,
    ): LibraryItemsPage {
        val items = container.metadata.orEmpty().map { mapLibraryItem(sectionKey, it) }
        val totalSize = container.totalSize ?: container.size ?: items.size
        val offset = container.offset ?: requestedStart
        return LibraryItemsPage(
            totalSize = totalSize,
            offset = offset,
            items = items,
        )
    }

    fun mapLibraryItem(
        sectionKey: String,
        metadata: PlexMetadataDto,
    ): LibraryItemInfo {
        val primaryMedia = selectPrimaryMedia(metadata.media)
        val primaryPart = selectPrimaryPart(primaryMedia?.part)
        val videoStream = selectPrimaryStream(primaryPart?.stream, STREAM_TYPE_VIDEO)
        val audioStream = selectPrimaryStream(primaryPart?.stream, STREAM_TYPE_AUDIO)
        val fileSizeBytes =
            primaryMedia?.part
                ?.mapNotNull { it.size }
                ?.takeIf { it.isNotEmpty() }
                ?.sum()

        val mediaType = mapPlexMediaType(metadata, primaryMedia)
        val externalGuids = MediaProviderGuid.fromPlexGuids(metadata.guid, metadata.guids?.map { it.id })
        val grandparentProviderGuid =
            if (mediaType == MediaType.EPISODE || mediaType == MediaType.TRACK) {
                MediaProviderGuid.extractShowGuid(metadata.grandparentGuid, metadata.guid)
            } else {
                null
            }

        return LibraryItemInfo(
            ratingKey = metadata.ratingKey.orEmpty(),
            sectionKey = metadata.librarySectionID?.takeIf { it.isNotBlank() } ?: sectionKey,
            mediaType = mediaType,
            title = metadata.title?.takeIf { it.isNotBlank() } ?: "Unknown",
            parentTitle = metadata.parentTitle?.takeIf { it.isNotBlank() },
            grandparentTitle = metadata.grandparentTitle?.takeIf { it.isNotBlank() },
            year = metadata.year,
            thumbPath = metadata.thumb?.takeIf { it.isNotBlank() },
            durationMs = metadata.duration ?: primaryMedia?.duration ?: primaryPart?.duration,
            fileSizeBytes = fileSizeBytes,
            videoResolution = primaryMedia?.videoResolution?.takeIf { it.isNotBlank() },
            videoCodec = primaryMedia?.videoCodec?.takeIf { it.isNotBlank() } ?: videoStream?.codec?.takeIf { it.isNotBlank() },
            audioCodec = primaryMedia?.audioCodec?.takeIf { it.isNotBlank() } ?: audioStream?.codec?.takeIf { it.isNotBlank() },
            addedAtEpochSeconds = metadata.addedAt,
            grandparentRatingKey = metadata.grandparentRatingKey?.takeIf { it.isNotBlank() },
            genres = extractTags(metadata.genre),
            directors = extractTags(metadata.director),
            cast = extractTags(metadata.role).take(MAX_LIBRARY_CAST_MEMBERS),
            studio = metadata.studio?.trim()?.takeIf { it.isNotEmpty() },
            providerGuid = MediaProviderGuid.selectPrimary(externalGuids),
            externalGuids = externalGuids,
            grandparentProviderGuid = grandparentProviderGuid,
            parentIndex = metadata.parentIndex,
            index = metadata.index,
        )
    }

    fun mapMediaType(metadata: PlexMetadataDto): MediaType =
        mapPlexMediaType(metadata, selectPrimaryMedia(metadata.media))

    /**
     * Maps a `/status/sessions/history/all` page into [MediaServerHistoryPage], filtering unsupported
     * media types, excluded library sections, and entries older than [sinceMs].
     */
    @Suppress("LongParameterList")
    fun mapHistoryPage(
        container: PlexHistoryContainer,
        offset: Int,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
        devicesById: Map<String, PlexDeviceDto>,
        ownerUser: MediaUser?,
    ): MediaServerHistoryPage {
        val rawRows = container.metadata.orEmpty()
        val entries = ArrayList<MediaServerHistoryEntry>(rawRows.size)
        var skippedExcluded = 0
        var skippedUnsupported = 0
        var hitSinceBoundary = false

        for (row in rawRows) {
            val sectionId = row.librarySectionID?.trim()?.takeIf { it.isNotEmpty() }
            if (sectionId != null && sectionId in excludedSectionKeys) {
                skippedExcluded++
                continue
            }
            val mediaType = mapPlexHistoryMediaType(row.type)
            if (mediaType !in SUPPORTED_HISTORY_MEDIA_TYPES) {
                skippedUnsupported++
                continue
            }
            val viewedAtMs = row.viewedAt?.takeIf { it > 0L }?.times(MILLIS_PER_SECOND)
            if (sinceMs != null && viewedAtMs != null && viewedAtMs < sinceMs) {
                hitSinceBoundary = true
                continue
            }
            entries +=
                mapHistoryEntry(
                    row = row,
                    mediaType = mediaType,
                    sectionId = sectionId,
                    viewedAtMs = viewedAtMs,
                    devicesById = devicesById,
                    ownerUser = ownerUser,
                )
        }

        val nextOffset = offset + rawRows.size
        val totalSize = container.totalSize
        val hasMore =
            !hitSinceBoundary &&
                rawRows.isNotEmpty() &&
                if (totalSize != null) nextOffset < totalSize else rawRows.size >= pageSize

        return MediaServerHistoryPage(
            items = entries,
            nextCursor = if (hasMore) nextOffset.toString() else null,
            totalEstimated = totalSize,
            skippedExcludedLibrary = skippedExcluded,
            skippedUnsupportedMedia = skippedUnsupported,
        )
    }

    @Suppress("LongParameterList")
    private fun mapHistoryEntry(
        row: PlexHistoryMetadataDto,
        mediaType: MediaType,
        sectionId: String?,
        viewedAtMs: Long?,
        devicesById: Map<String, PlexDeviceDto>,
        ownerUser: MediaUser?,
    ): MediaServerHistoryEntry {
        val rawAccountId = row.accountID?.trim()?.takeIf { it.isNotEmpty() }
        val isLocalOwner = rawAccountId == LOCAL_OWNER_USER_ID
        val userExternalId =
            when {
                isLocalOwner -> ownerUser?.externalId?.takeIf { it.isNotBlank() } ?: LOCAL_OWNER_USER_ID
                rawAccountId != null -> rawAccountId
                else -> "unknown"
            }
        val userName = if (isLocalOwner) ownerUser?.username?.takeIf { it.isNotBlank() } else null

        val sourcePlayId = normalizePlexHistoryKey(row.historyKey)
        val ratingKey =
            row.ratingKey?.trim()?.takeIf { it.isNotEmpty() }
                ?: extractMetadataRatingKey(row.key)
                ?: "plex-deleted:${sourcePlayId ?: viewedAtMs ?: 0L}"
        val durationMs = row.duration?.takeIf { it > 0L }
        val device = row.deviceID?.trim()?.takeIf { it.isNotEmpty() }?.let { devicesById[it] }
        val player = device?.let(::mapHistoryPlayer)
        val year = row.year ?: parsePlexYear(row.originallyAvailableAt)

        val missingTimestamp = viewedAtMs == null
        val startedAtMs =
            when {
                viewedAtMs == null -> null
                durationMs != null -> (viewedAtMs - durationMs).coerceAtLeast(1L)
                else -> viewedAtMs
            }
        val watchedDurationSec =
            if (viewedAtMs != null && durationMs != null) {
                (durationMs / MILLIS_PER_SECOND).toInt()
            } else {
                null
            }

        return MediaServerHistoryEntry(
            sourcePlayId = sourcePlayId,
            userExternalId = userExternalId,
            userName = userName,
            media =
                StreamMedia(
                    ratingKey = ratingKey,
                    mediaType = mediaType,
                    title = row.title?.trim()?.takeIf { it.isNotEmpty() } ?: "Unknown",
                    parentTitle = row.parentTitle?.trim()?.takeIf { it.isNotEmpty() },
                    grandparentTitle = row.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() },
                    parentIndex = row.parentIndex,
                    index = row.index,
                    year = year,
                    durationMs = durationMs,
                    thumbPath =
                        row.thumb?.trim()?.takeIf { it.isNotEmpty() }
                            ?: row.parentThumb?.trim()?.takeIf { it.isNotEmpty() }
                            ?: row.grandparentThumb?.trim()?.takeIf { it.isNotEmpty() },
                    grandparentThumbPath = row.grandparentThumb?.trim()?.takeIf { it.isNotEmpty() },
                    librarySectionId = sectionId,
                ),
            player = player,
            startedAtMs = startedAtMs,
            stoppedAtMs = viewedAtMs,
            viewOffsetMs = durationMs ?: 0L,
            watchedDurationSec = watchedDurationSec,
            reportedWatched = true,
            missingTimestamp = missingTimestamp,
        )
    }

    private fun mapHistoryPlayer(device: PlexDeviceDto): MediaServerHistoryPlayer {
        val rawName = device.name?.trim()?.takeIf { it.isNotEmpty() }
        val rawProduct = device.product?.trim()?.takeIf { it.isNotEmpty() }
        val rawPlatform = device.platform?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = rawPlatform,
                product = rawProduct,
                title = rawName,
            )
        return MediaServerHistoryPlayer(
            name = rawName ?: rawProduct,
            product = rawProduct ?: rawName,
            platform = resolvedPlatform ?: rawPlatform,
            machineIdentifier =
                device.clientIdentifier?.trim()?.takeIf { it.isNotEmpty() }
                    ?: device.id?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    internal fun selectedMediaId(metadata: PlexMetadataDto): String? =
        selectPrimaryMedia(metadata.media)?.id?.trim()?.takeIf { it.isNotEmpty() }

    internal fun mapTechnicalSpecsByMediaId(metadata: PlexMetadataDto): List<Pair<String?, MediaTechnicalSpecs>> =
        metadata.media
            .orEmpty()
            .mapNotNull { media ->
                val specs = mapTechnicalSpecs(media, selectPrimaryPart(media.part)) ?: return@mapNotNull null
                media.id?.trim()?.takeIf { it.isNotEmpty() } to specs
            }

    fun mapMediaItemDetails(
        metadata: PlexMetadataDto,
        parentSeason: PlexMetadataDto? = null,
        grandparentSeries: PlexMetadataDto? = null,
    ): MediaItemDetails {
        val primaryMedia = selectPrimaryMedia(metadata.media)
        val mediaType = mapPlexMediaType(metadata, primaryMedia)
        val primaryPart = selectPrimaryPart(primaryMedia?.part)

        val series =
            when (mediaType) {
                MediaType.SHOW -> mapSeriesOverview(metadata)
                MediaType.SEASON ->
                    grandparentSeries?.let { mapSeriesOverview(it) }
                        ?: metadata.parentTitle?.takeIf { it.isNotBlank() }?.let { title ->
                            SeriesOverviewInfo(
                                ratingKey = metadata.parentRatingKey?.takeIf { it.isNotBlank() }.orEmpty(),
                                title = title,
                                hasThumb = !metadata.parentThumb.isNullOrBlank(),
                            )
                        }
                MediaType.EPISODE ->
                    grandparentSeries?.let { mapSeriesOverview(it) }
                        ?: metadata.grandparentTitle?.takeIf { it.isNotBlank() }?.let { title ->
                            SeriesOverviewInfo(
                                ratingKey = metadata.grandparentRatingKey?.takeIf { it.isNotBlank() }.orEmpty(),
                                title = title,
                                hasThumb = !metadata.grandparentThumb.isNullOrBlank(),
                                externalGuids =
                                    listOfNotNull(
                                        MediaProviderGuid.extractShowGuid(metadata.grandparentGuid, metadata.guid),
                                    ),
                            )
                        }
                else -> null
            }

        val season =
            when (mediaType) {
                MediaType.SEASON -> mapSeasonDetails(metadata, currentEpisodeIndex = null)
                MediaType.EPISODE ->
                    parentSeason?.let { mapSeasonDetails(it, currentEpisodeIndex = metadata.index) }
                        ?: fallbackSeasonDetails(metadata)
                else -> null
            }

        return MediaItemDetails(
            ratingKey = metadata.ratingKey.orEmpty(),
            mediaType = mediaType,
            title = metadata.title?.takeIf { it.isNotBlank() } ?: "Unknown",
            year = metadata.year,
            originallyAvailableAt = metadata.originallyAvailableAt?.takeIf { it.isNotBlank() },
            durationMs = metadata.duration ?: primaryMedia?.duration ?: primaryPart?.duration,
            contentRating = metadata.contentRating?.takeIf { it.isNotBlank() },
            studio = metadata.studio?.takeIf { it.isNotBlank() },
            summary = metadata.summary?.takeIf { it.isNotBlank() },
            genres = extractTags(metadata.genre),
            directors = extractTags(metadata.director),
            librarySectionId = metadata.librarySectionID?.takeIf { it.isNotBlank() },
            librarySectionTitle = metadata.librarySectionTitle?.takeIf { it.isNotBlank() },
            addedAtEpochSeconds = metadata.addedAt,
            parentRatingKey = metadata.parentRatingKey?.takeIf { it.isNotBlank() },
            grandparentRatingKey = metadata.grandparentRatingKey?.takeIf { it.isNotBlank() },
            parentTitle = metadata.parentTitle?.takeIf { it.isNotBlank() },
            grandparentTitle = metadata.grandparentTitle?.takeIf { it.isNotBlank() },
            parentIndex = metadata.parentIndex,
            index = metadata.index,
            childCount = metadata.childCount,
            leafCount = metadata.leafCount,
            viewedLeafCount = metadata.viewedLeafCount,
            thumbPath = metadata.thumb?.takeIf { it.isNotBlank() },
            artPath = metadata.art?.takeIf { it.isNotBlank() },
            technical = mapTechnicalSpecs(primaryMedia, primaryPart),
            series = series,
            season = season,
            externalGuids = MediaProviderGuid.fromPlexGuids(metadata.guid, metadata.guids?.map { it.id }),
        )
    }
}

private fun mapSeriesOverview(series: PlexMetadataDto): SeriesOverviewInfo =
    SeriesOverviewInfo(
        ratingKey = series.ratingKey.orEmpty(),
        title = series.title?.takeIf { it.isNotBlank() } ?: "Unknown",
        year = series.year,
        studio = series.studio?.takeIf { it.isNotBlank() },
        contentRating = series.contentRating?.takeIf { it.isNotBlank() },
        summary = series.summary?.takeIf { it.isNotBlank() },
        genres = extractTags(series.genre),
        seasonCount = series.childCount,
        episodeCount = series.leafCount,
        hasThumb = !series.thumb.isNullOrBlank(),
        externalGuids = MediaProviderGuid.fromPlexGuids(series.guid, series.guids?.map { it.id }),
    )

private fun mapSeasonDetails(
    season: PlexMetadataDto,
    currentEpisodeIndex: Int?,
): SeasonDetailsInfo =
    SeasonDetailsInfo(
        ratingKey = season.ratingKey.orEmpty(),
        title = season.title?.takeIf { it.isNotBlank() } ?: season.index?.let { "Season $it" } ?: "Season",
        seasonIndex = season.index,
        year = season.year,
        summary = season.summary?.takeIf { it.isNotBlank() },
        episodeCount = season.leafCount,
        currentEpisodeIndex = currentEpisodeIndex,
        hasThumb = !season.thumb.isNullOrBlank(),
    )

private fun fallbackSeasonDetails(episode: PlexMetadataDto): SeasonDetailsInfo? {
    val fallbackTitle =
        episode.parentTitle?.takeIf { it.isNotBlank() }
            ?: episode.parentIndex?.let { "Season $it" }
            ?: return null
    return SeasonDetailsInfo(
        ratingKey = episode.parentRatingKey?.takeIf { it.isNotBlank() }.orEmpty(),
        title = fallbackTitle,
        seasonIndex = episode.parentIndex,
        currentEpisodeIndex = episode.index,
        hasThumb = !episode.parentThumb.isNullOrBlank(),
    )
}

private fun mapTechnicalSpecs(
    primaryMedia: PlexMediaDto?,
    primaryPart: PlexPartDto?,
): MediaTechnicalSpecs? {
    if (primaryMedia == null) return null
    val streams = primaryPart?.stream.orEmpty()
    val videoStream = selectPrimaryStream(streams, STREAM_TYPE_VIDEO)
    val audioStream = selectPrimaryStream(streams, STREAM_TYPE_AUDIO)
    val subtitleLanguages =
        streams
            .filter { it.streamType == STREAM_TYPE_SUBTITLE }
            .mapNotNull { stream ->
                stream.language?.takeIf { it.isNotBlank() }
                    ?: stream.languageTag?.takeIf { it.isNotBlank() }
                    ?: stream.languageCode?.takeIf { it.isNotBlank() }
                    ?: stream.displayTitle?.takeIf { it.isNotBlank() }
            }.distinct()
    val fileSizeBytes =
        primaryMedia.part
            ?.mapNotNull { it.size }
            ?.takeIf { it.isNotEmpty() }
            ?.sum()

    return MediaTechnicalSpecs(
        videoResolution =
            primaryMedia.videoResolution?.takeIf { it.isNotBlank() }
                ?: videoStream?.height?.let { "${it}p" },
        videoCodec = primaryMedia.videoCodec?.takeIf { it.isNotBlank() } ?: videoStream?.codec?.takeIf { it.isNotBlank() },
        videoProfile = primaryMedia.videoProfile?.takeIf { it.isNotBlank() } ?: videoStream?.profile?.takeIf { it.isNotBlank() },
        audioCodec = primaryMedia.audioCodec?.takeIf { it.isNotBlank() } ?: audioStream?.codec?.takeIf { it.isNotBlank() },
        audioChannels = primaryMedia.audioChannels ?: audioStream?.channels,
        container = primaryMedia.container?.takeIf { it.isNotBlank() } ?: primaryPart?.container?.takeIf { it.isNotBlank() },
        bitrateKbps = primaryMedia.bitrate ?: videoStream?.bitrate ?: audioStream?.bitrate,
        fileSizeBytes = fileSizeBytes,
        subtitleLanguages = subtitleLanguages,
        isHdr = isHdrVideoStream(videoStream),
    )
}

private const val MAX_LIBRARY_CAST_MEMBERS = 10

private fun extractTags(tags: List<PlexTagDto>?): List<String> =
    tags
        .orEmpty()
        .mapNotNull { it.tag?.trim()?.takeIf { tag -> tag.isNotEmpty() } }
        .distinct()

private const val PLEX_MILLIS_PER_SECOND = 1_000L

private fun resolvePlexLiveTvWindow(
    metadata: PlexMetadataDto,
    selectedMedia: PlexMediaDto?,
    nowMs: Long,
): Pair<Long?, Long?> {
    val beginsAtSec = metadata.beginsAt ?: selectedMedia?.beginsAt
    val endsAtSec = metadata.endsAt ?: selectedMedia?.endsAt
    val epgDurationMs =
        if (beginsAtSec != null && endsAtSec != null && endsAtSec > beginsAtSec) {
            (endsAtSec - beginsAtSec) * PLEX_MILLIS_PER_SECOND
        } else {
            null
        }
    val epgOffsetMs =
        if (beginsAtSec != null && epgDurationMs != null) {
            (nowMs - beginsAtSec * PLEX_MILLIS_PER_SECOND).coerceIn(0L, epgDurationMs)
        } else {
            null
        }
    return epgDurationMs to epgOffsetMs
}

private fun resolvePlexChannelName(
    metadata: PlexMetadataDto,
    selectedMedia: PlexMediaDto?,
): String? =
    metadata.channelTitle?.trim()?.takeIf { it.isNotEmpty() }
        ?: selectedMedia?.channelTitle?.trim()?.takeIf { it.isNotEmpty() }
        ?: metadata.channelCallSign?.trim()?.takeIf { it.isNotEmpty() }
        ?: selectedMedia?.channelCallSign?.trim()?.takeIf { it.isNotEmpty() }
        ?: metadata.channelIdentifier?.trim()?.takeIf { it.isNotEmpty() }
        ?: selectedMedia?.channelIdentifier?.trim()?.takeIf { it.isNotEmpty() }
        ?: metadata.channelVcn?.trim()?.takeIf { it.isNotEmpty() }?.let { "Channel $it" }
        ?: selectedMedia?.channelVcn?.trim()?.takeIf { it.isNotEmpty() }?.let { "Channel $it" }

private fun mapStreamMedia(
    metadata: PlexMetadataDto,
    mediaType: MediaType,
    selectedMedia: PlexMediaDto?,
    selectedPart: PlexPartDto?,
    liveTvEpgDurationMs: Long? = null,
): StreamMedia {
    if (mediaType == MediaType.LIVE_TV) {
        return mapLiveTvStreamMedia(metadata, selectedMedia, selectedPart, liveTvEpgDurationMs)
    }

    val title =
        metadata.title?.takeIf { it.isNotBlank() }
            ?: metadata.channelTitle?.takeIf { it.isNotBlank() }
            ?: metadata.channelCallSign?.takeIf { it.isNotBlank() }
            ?: "Unknown"

    val grandparentTitle = metadata.grandparentTitle?.takeIf { it.isNotBlank() }

    val externalGuids = MediaProviderGuid.fromPlexGuids(metadata.guid, metadata.guids?.map { it.id })
    val grandparentProviderGuid =
        if (mediaType == MediaType.EPISODE || mediaType == MediaType.TRACK) {
            MediaProviderGuid.extractShowGuid(metadata.grandparentGuid, metadata.guid)
        } else {
            null
        }

    return StreamMedia(
        ratingKey = metadata.ratingKey.orEmpty(),
        mediaType = mediaType,
        title = title,
        parentTitle = metadata.parentTitle?.takeIf { it.isNotBlank() },
        grandparentTitle = grandparentTitle,
        parentIndex = metadata.parentIndex,
        index = metadata.index,
        year = metadata.year,
        durationMs = metadata.duration ?: selectedMedia?.duration ?: selectedPart?.duration,
        thumbPath = metadata.thumb?.takeIf { it.isNotBlank() },
        grandparentThumbPath = metadata.grandparentThumb?.takeIf { it.isNotBlank() },
        artPath = metadata.art?.takeIf { it.isNotBlank() },
        librarySectionId = metadata.librarySectionID?.takeIf { it.isNotBlank() },
        providerGuid = MediaProviderGuid.selectPrimary(externalGuids),
        externalGuids = externalGuids,
        grandparentProviderGuid = grandparentProviderGuid,
    )
}

private fun mapLiveTvStreamMedia(
    metadata: PlexMetadataDto,
    selectedMedia: PlexMediaDto?,
    selectedPart: PlexPartDto?,
    epgDurationMs: Long?,
): StreamMedia {
    val channelName = resolvePlexChannelName(metadata, selectedMedia)
    val rawGrandparent = metadata.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }
    val rawTitle = metadata.title?.trim()?.takeIf { it.isNotEmpty() }
    val rawParent = metadata.parentTitle?.trim()?.takeIf { it.isNotEmpty() }
    val isEpisodeShowWithDistinctTitle =
        metadata.type.equals("episode", ignoreCase = true) &&
            rawGrandparent != null &&
            rawTitle != null &&
            !rawGrandparent.equals(rawTitle, ignoreCase = true) &&
            !rawGrandparent.equals(channelName, ignoreCase = true)
    val title =
        if (isEpisodeShowWithDistinctTitle) {
            rawGrandparent
        } else {
            rawTitle ?: rawGrandparent ?: channelName ?: "Live TV"
        }
    val grandparentTitle = channelName ?: rawGrandparent
    val parentTitle =
        if (isEpisodeShowWithDistinctTitle) {
            rawTitle
        } else {
            rawGrandparent?.takeIf {
                !it.equals(grandparentTitle, ignoreCase = true) && !it.equals(title, ignoreCase = true)
            } ?: rawParent?.takeIf {
                !it.equals(grandparentTitle, ignoreCase = true) && !it.equals(title, ignoreCase = true)
            }
        }
    val durationMs =
        (metadata.duration ?: selectedMedia?.duration ?: selectedPart?.duration)?.takeIf { it > 0L }
            ?: epgDurationMs
    val thumbPath =
        metadata.thumb?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata.channelThumb?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectedMedia?.channelThumb?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata.grandparentThumb?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata.parentThumb?.trim()?.takeIf { it.isNotEmpty() }
    val artPath =
        metadata.art?.trim()?.takeIf { it.isNotEmpty() }
            ?: metadata.channelArt?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectedMedia?.channelArt?.trim()?.takeIf { it.isNotEmpty() }
    val externalGuids = MediaProviderGuid.fromPlexGuids(metadata.guid, metadata.guids?.map { it.id })

    return StreamMedia(
        ratingKey = metadata.ratingKey.orEmpty(),
        mediaType = MediaType.LIVE_TV,
        title = title,
        parentTitle = parentTitle,
        grandparentTitle = grandparentTitle,
        parentIndex = metadata.parentIndex,
        index = metadata.index,
        year = metadata.year,
        durationMs = durationMs,
        thumbPath = thumbPath,
        grandparentThumbPath = metadata.grandparentThumb?.trim()?.takeIf { it.isNotEmpty() },
        artPath = artPath,
        librarySectionId = metadata.librarySectionID?.takeIf { it.isNotBlank() },
        providerGuid = MediaProviderGuid.selectPrimary(externalGuids),
        externalGuids = externalGuids,
        grandparentProviderGuid = null,
    )
}

private fun mapStreamUser(
    user: PlexSessionUserDto?,
    ownerUser: MediaUser?,
): StreamUser {
    if (user == null) {
        return StreamUser(externalId = "unknown", username = "Unknown", thumbUrl = null)
    }

    val rawId = user.id?.takeIf { it.isNotBlank() }
    if (rawId == LOCAL_OWNER_USER_ID && ownerUser != null) {
        val resolvedUsername =
            ownerUser.username.ifBlank {
                user.title?.takeIf { it.isNotBlank() } ?: "admin"
            }
        return StreamUser(
            externalId = ownerUser.externalId,
            username = resolvedUsername,
            thumbUrl = user.thumb?.takeIf { it.isNotBlank() } ?: ownerUser.thumbUrl,
        )
    }

    val fallbackName = if (rawId == LOCAL_OWNER_USER_ID) "admin" else "Unknown"
    return StreamUser(
        externalId = rawId ?: "unknown",
        username = user.title?.takeIf { it.isNotBlank() } ?: fallbackName,
        thumbUrl = user.thumb?.takeIf { it.isNotBlank() },
    )
}

private fun mapStreamPlayer(
    player: PlexPlayerDto?,
    location: StreamLocation,
): StreamPlayer =
    StreamPlayer(
        machineIdentifier = player?.machineIdentifier?.takeIf { it.isNotBlank() } ?: "unknown",
        product = player?.product?.takeIf { it.isNotBlank() } ?: "Unknown",
        platform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = player?.platform,
                platformVersion = player?.platformVersion,
                device = player?.device,
                model = player?.model,
                vendor = player?.vendor,
                product = player?.product,
                title = player?.title,
            ),
        device = player?.device?.takeIf { it.isNotBlank() },
        title = player?.title?.takeIf { it.isNotBlank() },
        address = player?.address?.takeIf { it.isNotBlank() },
        location = location,
        isLocal = location == StreamLocation.LAN,
    )

@Suppress("LongParameterList")
private fun mapStreamTechnicalInfo(
    metadata: PlexMetadataDto,
    selectedMedia: PlexMediaDto?,
    selectedPart: PlexPartDto?,
    videoStream: PlexStreamDto?,
    audioStream: PlexStreamDto?,
    subtitleStream: PlexStreamDto?,
): StreamTechnicalInfo {
    val ts = metadata.transcodeSession
    val videoDecision = parseStreamDecision(ts?.videoDecision ?: videoStream?.decision)
    val audioDecision = parseStreamDecision(ts?.audioDecision ?: audioStream?.decision)
    val overallDecision = resolveOverallDecision(ts, selectedPart, videoDecision, audioDecision)

    val isVideoTranscode =
        videoDecision == StreamDecision.TRANSCODE ||
            (videoDecision == null && audioDecision != StreamDecision.TRANSCODE && overallDecision == StreamDecision.TRANSCODE)
    val isHwTranscode =
        ts != null &&
            isVideoTranscode &&
            (
                !ts.transcodeHwEncoding.isNullOrBlank() ||
                    ts.transcodeHwFullPipeline == true ||
                    (
                        ts.transcodeHwRequested == true &&
                            ts.transcodeHwFullPipeline != false &&
                            ts.transcodeHwEncoding == null
                    )
            )

    val sessionResolution =
        selectedMedia?.videoResolution?.takeIf { it.isNotBlank() }
            ?: videoStream?.height?.let { "${it}p" }

    // While Plex converts a stream, the session's Media/Part/Stream elements describe what it sends to the
    // player, not the file. Their codec/resolution/channels still match the file for a copied stream,
    // but not for a transcoded one; the adapter fills in the file's specs from /library/metadata/{key}.
    val isConverting = ts != null
    val sessionVideoCodec = selectedMedia?.videoCodec?.takeIf { it.isNotBlank() } ?: videoStream?.codec?.takeIf { it.isNotBlank() }
    val sessionAudioCodec = selectedMedia?.audioCodec?.takeIf { it.isNotBlank() } ?: audioStream?.codec?.takeIf { it.isNotBlank() }
    val sessionAudioChannels = (selectedMedia?.audioChannels ?: audioStream?.channels)?.takeIf { it > 0 }
    val sessionContainer =
        selectedMedia?.container?.takeIf { it.isNotBlank() } ?: selectedPart?.container?.takeIf { it.isNotBlank() }
    val subtitleDecision =
        ts?.subtitleDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: subtitleStream?.decision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    return StreamTechnicalInfo(
        decision = overallDecision,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        isHwTranscode = isHwTranscode,
        videoCodec = sourceCodec(ts?.sourceVideoCodec, sessionVideoCodec, isConverting, videoDecision),
        transcodeVideoCodec = knownCodec(ts?.videoCodec)?.takeIf { videoDecision == StreamDecision.TRANSCODE },
        audioCodec = sourceCodec(ts?.sourceAudioCodec, sessionAudioCodec, isConverting, audioDecision),
        transcodeAudioCodec = knownCodec(ts?.audioCodec)?.takeIf { audioDecision == StreamDecision.TRANSCODE },
        // A converting session's Media describes the output; the adapter fills in the file's container.
        container = sessionContainer.takeIf { !isConverting },
        transcodeContainer = ts?.container?.takeIf { it.isNotBlank() },
        subtitleDecision = subtitleDecision,
        subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(subtitleStream?.codec),
        videoResolution = sessionResolution.takeIf { !isConverting || videoDecision != StreamDecision.TRANSCODE },
        transcodeVideoResolution = sessionResolution.takeIf { isConverting && videoDecision == StreamDecision.TRANSCODE },
        audioChannels = sessionAudioChannels.takeIf { !isConverting || audioDecision != StreamDecision.TRANSCODE },
        transcodeAudioChannels =
            (ts?.audioChannels?.takeIf { it > 0 } ?: sessionAudioChannels)
                .takeIf { isConverting && audioDecision == StreamDecision.TRANSCODE },
        hdrToneMapped = false,
        bitrateKbps = metadata.session?.bandwidth ?: selectedMedia?.bitrate ?: videoStream?.bitrate ?: audioStream?.bitrate,
        transcodeProgress = ts?.progress,
        transcodeSpeed = ts?.speed,
    )
}

private val HDR_COLOR_TRC_VALUES = setOf("smpte2084", "arib-std-b67", "pq", "hlg")

private fun isHdrVideoStream(stream: PlexStreamDto?): Boolean {
    if (stream == null) return false
    if (stream.doviPresent == true) return true
    val trc = stream.colorTrc?.trim()?.lowercase()
    if (trc != null && trc in HDR_COLOR_TRC_VALUES) return true
    val range = (stream.videoDynamicRange ?: stream.dynamicRange)?.trim()?.lowercase()
    return range != null && (range.contains("hdr") || range.contains("dolby") || range == "dv" || range.contains("hlg"))
}

private fun selectSelectedSubtitleStream(streams: List<PlexStreamDto>?): PlexStreamDto? =
    streams?.firstOrNull { it.streamType == STREAM_TYPE_SUBTITLE && it.selected == true }

/** Plex sometimes reports `*` for a codec it has not settled yet; treat it, like a blank, as unknown. */
private fun knownCodec(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && it != "*" }

/**
 * The file's codec for one stream: the transcode session's source codec when Plex reports it, otherwise the
 * session's own codec, except for a stream Plex is transcoding, whose session codec is the output's.
 */
private fun sourceCodec(
    transcodeSessionSource: String?,
    sessionCodec: String?,
    isConverting: Boolean,
    decision: StreamDecision?,
): String? =
    knownCodec(transcodeSessionSource)
        ?: knownCodec(sessionCodec)?.takeIf { !isConverting || decision != StreamDecision.TRANSCODE }

private fun resolveOverallDecision(
    transcodeSession: PlexTranscodeSessionDto?,
    selectedPart: PlexPartDto?,
    videoDecision: StreamDecision?,
    audioDecision: StreamDecision?,
): StreamDecision {
    val partDecision = parseStreamDecision(selectedPart?.decision)
    return when {
        videoDecision == StreamDecision.TRANSCODE || audioDecision == StreamDecision.TRANSCODE -> StreamDecision.TRANSCODE
        transcodeSession != null && videoDecision == null && audioDecision == null && partDecision == StreamDecision.TRANSCODE ->
            StreamDecision.TRANSCODE
        transcodeSession != null -> StreamDecision.DIRECT_STREAM
        videoDecision == StreamDecision.DIRECT_STREAM || audioDecision == StreamDecision.DIRECT_STREAM -> StreamDecision.DIRECT_STREAM
        partDecision != null -> partDecision
        else -> StreamDecision.DIRECT_PLAY
    }
}

private fun mergeOwnerAccount(
    account: PlexAccountDto?,
    plexTvUser: PlexTvUserDto?,
): MediaUser {
    val externalId = plexTvUser?.id?.toString() ?: account?.id?.toString() ?: LOCAL_OWNER_USER_ID
    val username =
        plexTvUser?.username?.takeIf { it.isNotBlank() }
            ?: account?.name?.takeIf { it.isNotBlank() }
            ?: plexTvUser?.title?.takeIf { it.isNotBlank() }
            ?: "admin"
    val displayName =
        plexTvUser?.title?.takeIf { it.isNotBlank() }
            ?: account?.name?.takeIf { it.isNotBlank() }
            ?: username
    val thumbUrl =
        plexTvUser?.thumb?.trim()?.takeIf { it.isNotEmpty() }
            ?: account?.thumb?.trim()?.takeIf { it.isNotEmpty() }
    return MediaUser(
        externalId = externalId,
        username = username,
        displayName = displayName,
        email = plexTvUser?.email?.trim()?.takeIf { it.isNotEmpty() },
        thumbUrl = thumbUrl,
        isAdmin = true,
    )
}

private fun mergeFriendAccount(
    account: PlexAccountDto?,
    friend: PlexTvFriendDto?,
): MediaUser {
    val externalId = account?.id?.toString() ?: friend?.id?.toString() ?: "unknown"
    val username =
        friend?.username?.takeIf { it.isNotBlank() }
            ?: account?.name?.takeIf { it.isNotBlank() }
            ?: friend?.title?.takeIf { it.isNotBlank() }
            ?: externalId
    val displayName =
        friend?.title?.takeIf { it.isNotBlank() }
            ?: account?.name?.takeIf { it.isNotBlank() }
            ?: username
    val thumbUrl =
        friend?.thumb?.trim()?.takeIf { it.isNotEmpty() }
            ?: account?.thumb?.trim()?.takeIf { it.isNotEmpty() }
    return MediaUser(
        externalId = externalId,
        username = username,
        displayName = displayName,
        email = friend?.email?.trim()?.takeIf { it.isNotEmpty() },
        thumbUrl = thumbUrl,
        isAdmin = false,
    )
}

private fun mapPlexMediaType(
    metadata: PlexMetadataDto,
    selectedMedia: PlexMediaDto? = selectPrimaryMedia(metadata.media),
): MediaType {
    val rawType = metadata.type?.trim()?.lowercase()
    val isLiveType = rawType == "live" || rawType == "channel"
    if (metadata.live == true || selectedMedia?.protocol.equals("livetv", ignoreCase = true) || isLiveType) {
        return MediaType.LIVE_TV
    }

    val hasChannelMetadata =
        !metadata.channelIdentifier.isNullOrBlank() ||
            !metadata.channelCallSign.isNullOrBlank() ||
            !metadata.channelTitle.isNullOrBlank() ||
            !metadata.channelVcn.isNullOrBlank() ||
            !selectedMedia?.channelIdentifier.isNullOrBlank() ||
            !selectedMedia?.channelCallSign.isNullOrBlank() ||
            !selectedMedia?.channelTitle.isNullOrBlank() ||
            !selectedMedia?.channelVcn.isNullOrBlank()
    if (metadata.live != false && metadata.librarySectionID.isNullOrBlank() && hasChannelMetadata) {
        return MediaType.LIVE_TV
    }

    return when (rawType) {
        "movie" -> MediaType.MOVIE
        "episode" -> MediaType.EPISODE
        "season" -> MediaType.SEASON
        "show" -> MediaType.SHOW
        "artist" -> MediaType.ARTIST
        "album" -> MediaType.ALBUM
        "track" -> MediaType.TRACK
        "clip" -> MediaType.CLIP
        else -> MediaType.UNKNOWN
    }
}

private fun mapSectionType(raw: String?): LibrarySectionType =
    when (raw?.trim()?.lowercase()) {
        "movie" -> LibrarySectionType.MOVIE
        "show" -> LibrarySectionType.SHOW
        "artist" -> LibrarySectionType.ARTIST
        "photo" -> LibrarySectionType.PHOTO
        else -> LibrarySectionType.OTHER
    }

private fun mapPlaybackState(raw: String?): PlaybackState =
    when (raw?.trim()?.lowercase()) {
        "playing" -> PlaybackState.PLAYING
        "paused" -> PlaybackState.PAUSED
        "buffering" -> PlaybackState.BUFFERING
        "stopped" -> PlaybackState.STOPPED
        else -> PlaybackState.PLAYING
    }

/**
 * Prefers Plex's `<Player local="1|0" />` over `<Session location="lan|wan" />`:
 * Plex updates `Player.local` (and `Player.address`) when a client roams between LAN and WAN
 * mid-session, whereas `Session.location` stays sticky at the session's initial network.
 */
private fun mapStreamLocation(
    playerLocal: Boolean?,
    rawLocation: String?,
): StreamLocation =
    when (playerLocal) {
        true -> StreamLocation.LAN
        false -> StreamLocation.WAN
        null ->
            when (rawLocation?.trim()?.lowercase()) {
                "lan" -> StreamLocation.LAN
                "wan" -> StreamLocation.WAN
                else -> StreamLocation.WAN
            }
    }

private fun parseStreamDecision(raw: String?): StreamDecision? =
    when (raw?.trim()?.lowercase()) {
        "directplay", "direct play", "direct_play" -> StreamDecision.DIRECT_PLAY
        "copy", "directstream", "direct stream", "direct_stream" -> StreamDecision.DIRECT_STREAM
        "transcode" -> StreamDecision.TRANSCODE
        else -> null
    }

private fun selectPrimaryMedia(media: List<PlexMediaDto>?): PlexMediaDto? =
    media?.firstOrNull { it.selected == true } ?: media?.firstOrNull()

private fun selectPrimaryPart(parts: List<PlexPartDto>?): PlexPartDto? =
    parts?.firstOrNull { it.selected == true } ?: parts?.firstOrNull()

private fun selectPrimaryStream(
    streams: List<PlexStreamDto>?,
    streamType: Int,
): PlexStreamDto? =
    streams?.firstOrNull { it.streamType == streamType && it.selected == true }
        ?: streams?.firstOrNull { it.streamType == streamType }

private const val MILLIS_PER_SECOND = 1_000L
private const val PLEX_HISTORY_KEY_PREFIX = "/status/sessions/history/"
private const val PLEX_METADATA_KEY_PREFIX = "/library/metadata/"
private val SUPPORTED_HISTORY_MEDIA_TYPES = setOf(MediaType.MOVIE, MediaType.EPISODE, MediaType.TRACK)

private fun mapPlexHistoryMediaType(raw: String?): MediaType =
    when (raw?.trim()?.lowercase()) {
        "movie" -> MediaType.MOVIE
        "episode" -> MediaType.EPISODE
        "track" -> MediaType.TRACK
        "clip" -> MediaType.CLIP
        else -> MediaType.UNKNOWN
    }

private fun normalizePlexHistoryKey(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (trimmed.startsWith(PLEX_HISTORY_KEY_PREFIX)) {
        trimmed.removePrefix(PLEX_HISTORY_KEY_PREFIX).trim().takeIf { it.isNotEmpty() } ?: trimmed
    } else {
        trimmed
    }
}

private fun extractMetadataRatingKey(key: String?): String? {
    val trimmed = key?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val idx = trimmed.indexOf(PLEX_METADATA_KEY_PREFIX)
    if (idx < 0) return null
    return trimmed
        .substring(idx + PLEX_METADATA_KEY_PREFIX.length)
        .substringBefore('/')
        .substringBefore('?')
        .trim()
        .takeIf { it.isNotEmpty() }
}

private fun parsePlexYear(raw: String?): Int? {
    val trimmed = raw?.trim()?.takeIf { it.length >= 4 } ?: return null
    return trimmed.substring(0, 4).toIntOrNull()
}
