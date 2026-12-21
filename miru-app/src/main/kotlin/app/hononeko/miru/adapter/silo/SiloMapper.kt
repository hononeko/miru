package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaServerHistoryPlayer
import app.hononeko.miru.adapter.MediaTechnicalSpecs
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.SeasonDetailsInfo
import app.hononeko.miru.adapter.SeriesOverviewInfo
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier
import arrow.core.Either
import java.time.Instant
import java.util.Locale
import kotlin.math.roundToInt

private const val MILLIS_PER_SECOND = 1_000L
private val SUPPORTED_HISTORY_MEDIA_TYPES = setOf(MediaType.MOVIE, MediaType.EPISODE, MediaType.TRACK)
private const val HEIGHT_8K_THRESHOLD = 4_320
private const val HEIGHT_4K_THRESHOLD = 2_160
private const val HEIGHT_1080P_THRESHOLD = 1_080
private const val HEIGHT_720P_THRESHOLD = 720
private const val DATE_PREFIX_LENGTH = 10
private const val YEAR_PREFIX_LENGTH = 4

private val SOFTWARE_HW_ACCEL_VALUES = setOf("none", "software", "cpu", "off", "false")
private val DISABLED_TONE_MAP_VALUES = setOf("none", "off", "disabled", "false")

private val ADAPTATION_REASON_MAP =
    mapOf(
        "video_codec_unsupported" to "VideoCodecNotSupported",
        "video_capability_unconfirmed" to "VideoCodecNotSupported",
        "dynamic_range_unsupported" to "VideoRangeNotSupported",
        "resolution_limit" to "VideoResolutionNotSupported",
        "bandwidth_limit" to "VideoBitrateNotSupported",
        "buffering" to "VideoBitrateNotSupported",
        "audio_codec_unsupported" to "AudioCodecNotSupported",
        "audio_channels_unsupported" to "AudioChannelsNotSupported",
        "container_unsupported" to "ContainerNotSupported",
        "subtitle_burn_in" to "SubtitleCodecNotSupported",
        "subtitle_conversion" to "SubtitleCodecNotSupported",
    )

@Suppress("TooManyFunctions")
object SiloMapper {
    fun mapServerIdentity(
        identity: SiloServerIdentityDto,
        info: SiloSystemInfoDto,
        branding: SiloBrandingDto?,
    ): ServerIdentity {
        val machineId = identity.serverId.trim().takeIf { it.isNotEmpty() } ?: "unknown"
        val friendlyName =
            branding?.serverName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Silo"
        val version = info.serverVersion.trim().takeIf { it.isNotEmpty() } ?: "unknown"
        return ServerIdentity(
            machineIdentifier = machineId,
            friendlyName = friendlyName,
            version = version,
            platform = null,
        )
    }

    fun mapSessions(sessions: List<SiloAdminSessionDto>): List<ActiveStreamSnapshot> =
        sessions.mapNotNull(::mapSession)

    fun mapSession(dto: SiloAdminSessionDto): ActiveStreamSnapshot? {
        val sessionId = dto.sessionId.trim().takeIf { it.isNotEmpty() } ?: return null
        val ratingKey =
            dto.mediaItemId?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.mediaFileId.trim().takeIf { it.isNotEmpty() }
                ?: return null
        val mediaType = mapMediaType(dto.mediaType)
        val location = mapStreamLocation(dto.streamLocation)
        val isLocal = location == StreamLocation.LAN

        val safePositionSeconds = dto.positionSeconds.takeIf { it.isFinite() } ?: 0.0

        return ActiveStreamSnapshot(
            sessionId = sessionId,
            sessionKey = sessionId,
            state = if (dto.isPaused) PlaybackState.PAUSED else PlaybackState.PLAYING,
            viewOffsetMs = (safePositionSeconds * MILLIS_PER_SECOND).toLong().coerceAtLeast(0L),
            media = mapStreamMedia(dto, ratingKey, mediaType),
            user = mapStreamUser(dto),
            player = mapStreamPlayer(dto, sessionId, location, isLocal),
            technical = mapStreamTechnicalInfo(dto),
        )
    }

    fun mapUsersAndProfiles(
        users: List<SiloAdminUserDto>,
        profilesByUserId: Map<String, List<SiloAccountProfileDto>>,
        skippedAccountIds: Set<String> = emptySet(),
    ): List<MediaUser> =
        buildList {
            for (user in users) {
                if (!user.enabled) continue
                val accountId = user.id.trim().takeIf { it.isNotEmpty() } ?: continue
                if (accountId in skippedAccountIds) continue
                val accountUsername = user.username.trim().ifEmpty { accountId }
                val isAdminAccount = user.role.equals("admin", ignoreCase = true)
                val email = user.email?.trim()?.takeIf { it.isNotEmpty() }
                val profiles = profilesByUserId[accountId].orEmpty().filter { it.id.isNotBlank() }

                if (profiles.isEmpty()) {
                    add(
                        MediaUser(
                            externalId = accountId,
                            username = accountUsername,
                            displayName = accountUsername,
                            email = email,
                            thumbUrl = null,
                            isAdmin = isAdminAccount,
                        ),
                    )
                } else {
                    val primaryId =
                        profiles.firstOrNull { it.isPrimary }?.id
                            ?: profiles.first().id
                    for (profile in profiles) {
                        val profileId = profile.id.trim()
                        val isPrimary = profileId == primaryId
                        val profileName = profile.name.trim().ifEmpty { accountUsername }
                        val resolvedUsername =
                            if (profiles.size == 1 || isPrimary) {
                                accountUsername
                            } else {
                                "$accountUsername:$profileName"
                            }
                        add(
                            MediaUser(
                                externalId = profileId,
                                username = resolvedUsername,
                                displayName = profileName,
                                email = if (isPrimary) email else null,
                                thumbUrl = sanitizeRelativePath(profile.avatarUrl),
                                isAdmin = isAdminAccount && isPrimary,
                            ),
                        )
                    }
                }
            }
        }

    fun mapUserLibraryAccess(
        users: List<SiloAdminUserDto>,
        profilesByUserId: Map<String, List<SiloAccountProfileDto>>,
        skippedAccountIds: Set<String> = emptySet(),
    ): List<MediaUserLibraryAccess> =
        buildList {
            for (user in users) {
                if (!user.enabled) continue
                val accountId = user.id.trim().takeIf { it.isNotEmpty() } ?: continue
                if (accountId in skippedAccountIds) continue
                val isAdminAccount = user.role.equals("admin", ignoreCase = true)
                val explicitLibs = user.libraryIds?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
                val allLibraries = isAdminAccount || explicitLibs == null
                val sectionKeys = if (allLibraries) emptySet() else explicitLibs

                val profiles = profilesByUserId[accountId].orEmpty().filter { it.id.isNotBlank() }
                if (profiles.isEmpty()) {
                    add(
                        MediaUserLibraryAccess(
                            externalUserId = accountId,
                            allLibraries = allLibraries,
                            sectionKeys = sectionKeys,
                        ),
                    )
                } else {
                    for (profile in profiles) {
                        add(
                            MediaUserLibraryAccess(
                                externalUserId = profile.id.trim(),
                                allLibraries = allLibraries,
                                sectionKeys = sectionKeys,
                            ),
                        )
                    }
                }
            }
        }

    fun mapLibrarySections(libraries: List<SiloLibraryDto>): List<LibrarySectionInfo> =
        libraries.mapNotNull { lib ->
            if (!lib.enabled) return@mapNotNull null
            val key = lib.id.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val title = lib.name.trim().ifEmpty { key }
            LibrarySectionInfo(
                sectionKey = key,
                title = title,
                type = mapLibrarySectionType(lib.type),
                count = null,
            )
        }

    fun mapLibrarySectionsFromInsights(insights: SiloLibraryInsightsDto): List<LibrarySectionInfo> =
        insights.libraries.mapNotNull { lib ->
            val key = lib.libraryId.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val title = lib.name.trim().ifEmpty { key }
            LibrarySectionInfo(
                sectionKey = key,
                title = title,
                type = inferSectionTypeFromName(title),
                count = lib.titles.coerceAtLeast(0),
            )
        }

    fun mapLibraryItem(
        sectionKey: String,
        dto: SiloAdminCatalogItemDto,
    ): LibraryItemInfo? {
        val ratingKey = dto.contentId.trim().takeIf { it.isNotEmpty() } ?: return null
        val mediaType = mapMediaType(dto.type)
        val primaryVersion = dto.versions?.firstOrNull { it.libraryId == sectionKey } ?: dto.versions?.firstOrNull()
        val totalFileSize =
            dto.versions
                ?.filter { it.libraryId == sectionKey || sectionKey.isBlank() }
                ?.takeIf { it.isNotEmpty() }
                ?.sumOf { it.fileSize.coerceAtLeast(0L) }
                ?: dto.versions?.sumOf { it.fileSize.coerceAtLeast(0L) }
        val externalGuids = extractExternalGuids(dto)
        val directors = extractDirectors(dto.crew)
        val cast =
            dto.cast
                ?.sortedBy { it.order ?: Int.MAX_VALUE }
                ?.mapNotNull { it.name.trim().takeIf(String::isNotEmpty) }
                ?.distinct()
                .orEmpty()
        val studio =
            dto.studios?.firstOrNull { it.isNotBlank() }?.trim()
                ?: dto.networks?.firstOrNull { it.isNotBlank() }?.trim()

        return LibraryItemInfo(
            ratingKey = ratingKey,
            sectionKey = sectionKey,
            mediaType = mediaType,
            title = dto.title.trim().ifEmpty { ratingKey },
            parentTitle = if (mediaType == MediaType.EPISODE) dto.seasonNumber?.let { "Season $it" } else null,
            grandparentTitle = dto.seriesTitle?.trim()?.takeIf { it.isNotEmpty() },
            year = dto.year ?: parseYearPrefix(dto.releaseDate ?: dto.firstAirDate ?: dto.airDate),
            thumbPath = sanitizeRelativePath(dto.posterUrl),
            durationMs = null,
            fileSizeBytes = totalFileSize?.takeIf { it > 0L },
            videoResolution = normalizeResolution(primaryVersion?.resolution, height = null),
            videoCodec = primaryVersion?.codecVideo?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            audioCodec = primaryVersion?.codecAudio?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            addedAtEpochSeconds = parseEpochSeconds(dto.addedAt),
            grandparentRatingKey = dto.seriesId?.trim()?.takeIf { it.isNotEmpty() },
            genres = dto.genres?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }?.distinct().orEmpty(),
            directors = directors,
            cast = cast,
            studio = studio,
            providerGuid = MediaProviderGuid.selectPrimary(externalGuids),
            externalGuids = externalGuids,
            grandparentProviderGuid = null,
            parentIndex = dto.seasonNumber,
            index = dto.episodeNumber,
        )
    }

    fun mapMediaItemDetails(
        item: SiloAdminCatalogItemDto,
        parentSeries: SiloAdminCatalogItemDto? = null,
        librarySectionTitle: String? = null,
    ): MediaItemDetails {
        val ratingKey = item.contentId.trim()
        val mediaType = mapMediaType(item.type)
        val librarySectionId = item.libraryIds?.firstOrNull { it.isNotBlank() }?.trim()
        val effectiveStudio = resolveEffectiveStudio(item, parentSeries)
        val genres = resolveGenres(item, parentSeries)
        val directors = extractDirectors(item.crew).ifEmpty { extractDirectors(parentSeries?.crew) }
        val thumbPath = sanitizeRelativePath(item.posterUrl) ?: sanitizeRelativePath(parentSeries?.posterUrl)
        val seriesInfo = buildSeriesOverview(item, parentSeries, mediaType, effectiveStudio, genres, thumbPath)
        val seasonInfo = buildSeasonDetails(item, mediaType)
        val technical = item.versions?.firstOrNull()?.let(::buildTechnicalSpecs)

        return MediaItemDetails(
            ratingKey = ratingKey,
            mediaType = mediaType,
            title = item.title.trim().ifEmpty { ratingKey },
            year = item.year ?: parseYearPrefix(item.releaseDate ?: item.firstAirDate ?: item.airDate),
            originallyAvailableAt =
                (item.releaseDate ?: item.firstAirDate ?: item.airDate)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.take(DATE_PREFIX_LENGTH),
            durationMs = null,
            contentRating =
                item.contentRating?.trim()?.takeIf { it.isNotEmpty() }
                    ?: parentSeries?.contentRating?.trim()?.takeIf { it.isNotEmpty() },
            studio = effectiveStudio,
            summary = null,
            genres = genres,
            directors = directors,
            librarySectionId = librarySectionId,
            librarySectionTitle = librarySectionTitle,
            addedAtEpochSeconds = parseEpochSeconds(item.addedAt),
            parentRatingKey = null,
            grandparentRatingKey = item.seriesId?.trim()?.takeIf { it.isNotEmpty() },
            parentTitle = seasonInfo?.title,
            grandparentTitle =
                parentSeries?.title?.trim()?.takeIf { it.isNotEmpty() }
                    ?: item.seriesTitle?.trim()?.takeIf { it.isNotEmpty() },
            parentIndex = item.seasonNumber,
            index = item.episodeNumber,
            childCount = null,
            leafCount = null,
            viewedLeafCount = null,
            thumbPath = thumbPath,
            artPath = null,
            technical = technical,
            series = seriesInfo,
            season = seasonInfo,
            externalGuids = extractExternalGuids(item),
        )
    }

    private fun resolveEffectiveStudio(
        item: SiloAdminCatalogItemDto,
        parentSeries: SiloAdminCatalogItemDto?,
    ): String? =
        firstNonBlank(item.studios)
            ?: firstNonBlank(item.networks)
            ?: firstNonBlank(parentSeries?.studios)
            ?: firstNonBlank(parentSeries?.networks)

    private fun resolveGenres(
        item: SiloAdminCatalogItemDto,
        parentSeries: SiloAdminCatalogItemDto?,
    ): List<String> =
        cleanDistinct(item.genres).ifEmpty { cleanDistinct(parentSeries?.genres) }

    @Suppress("LongParameterList")
    private fun buildSeriesOverview(
        item: SiloAdminCatalogItemDto,
        parentSeries: SiloAdminCatalogItemDto?,
        mediaType: MediaType,
        studio: String?,
        genres: List<String>,
        thumbPath: String?,
    ): SeriesOverviewInfo? =
        when (mediaType) {
            MediaType.SHOW ->
                SeriesOverviewInfo(
                    ratingKey = item.contentId.trim(),
                    title = item.title.trim().ifEmpty { item.contentId.trim() },
                    year = item.year ?: parseYearPrefix(item.firstAirDate ?: item.releaseDate),
                    studio = studio,
                    contentRating = item.contentRating?.trim()?.takeIf { it.isNotEmpty() },
                    summary = null,
                    genres = genres,
                    seasonCount = null,
                    episodeCount = null,
                    hasThumb = thumbPath != null,
                    externalGuids = extractExternalGuids(item),
                )

            MediaType.EPISODE -> {
                val seriesId = parentSeries?.contentId?.trim()?.takeIf { it.isNotEmpty() } ?: item.seriesId?.trim()
                val seriesTitle =
                    parentSeries?.title?.trim()?.takeIf { it.isNotEmpty() }
                        ?: item.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
                if (seriesId != null && seriesTitle != null) {
                    SeriesOverviewInfo(
                        ratingKey = seriesId,
                        title = seriesTitle,
                        year = parentSeries?.year ?: parseYearPrefix(parentSeries?.firstAirDate ?: parentSeries?.releaseDate),
                        studio = studio,
                        contentRating = parentSeries?.contentRating?.trim()?.takeIf { it.isNotEmpty() },
                        summary = null,
                        genres = genres,
                        seasonCount = null,
                        episodeCount = null,
                        hasThumb = sanitizeRelativePath(parentSeries?.posterUrl) != null || thumbPath != null,
                        externalGuids = parentSeries?.let(::extractExternalGuids).orEmpty(),
                    )
                } else {
                    null
                }
            }

            else -> null
        }

    private fun buildSeasonDetails(
        item: SiloAdminCatalogItemDto,
        mediaType: MediaType,
    ): SeasonDetailsInfo? {
        val seasonNumber = item.seasonNumber ?: return null
        if (mediaType != MediaType.EPISODE) return null
        // Silo has no standalone season entity or season artwork endpoint; keep ratingKey empty and
        // hasThumb false so UI/API consumers do not attempt /api/v1/media/<seasonKey> lookups.
        return SeasonDetailsInfo(
            ratingKey = "",
            title = "Season $seasonNumber",
            seasonIndex = seasonNumber,
            year = item.year ?: parseYearPrefix(item.airDate),
            summary = null,
            episodeCount = null,
            currentEpisodeIndex = item.episodeNumber,
            hasThumb = false,
        )
    }

    private fun buildTechnicalSpecs(version: SiloCatalogVersionDto): MediaTechnicalSpecs =
        MediaTechnicalSpecs(
            videoResolution = normalizeResolution(version.resolution, height = null),
            videoCodec = version.codecVideo?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            videoProfile = null,
            audioCodec = version.codecAudio?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            audioChannels = version.audioChannels?.takeIf { it > 0 },
            container = version.container?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            bitrateKbps = version.bitrateKbps?.takeIf { it > 0 },
            fileSizeBytes = version.fileSize.takeIf { it > 0L },
            subtitleLanguages = emptyList(),
            isHdr = isHdrDynamicRange(version.dynamicRange),
        )

    private fun firstNonBlank(values: List<String>?): String? =
        values?.firstOrNull { it.isNotBlank() }?.trim()

    private fun cleanDistinct(values: List<String>?): List<String> =
        values?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }?.distinct().orEmpty()

    fun mapMediaType(raw: String?): MediaType =
        when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "movie" -> MediaType.MOVIE
            "episode" -> MediaType.EPISODE
            "season" -> MediaType.SEASON
            "series", "show" -> MediaType.SHOW
            "artist" -> MediaType.ARTIST
            "album" -> MediaType.ALBUM
            "track", "audiobook", "podcast", "audio" -> MediaType.TRACK
            "clip", "extra", "trailer" -> MediaType.CLIP
            "live_tv", "livetv", "channel" -> MediaType.LIVE_TV
            else -> MediaType.UNKNOWN
        }

    fun inferSectionTypeFromItemType(rawItemType: String?): LibrarySectionType =
        when (mapMediaType(rawItemType)) {
            MediaType.MOVIE -> LibrarySectionType.MOVIE
            MediaType.SHOW, MediaType.SEASON, MediaType.EPISODE -> LibrarySectionType.SHOW
            MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK -> LibrarySectionType.ARTIST
            else -> LibrarySectionType.OTHER
        }

    fun mapLibrarySectionType(raw: String?): LibrarySectionType =
        when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "movies", "movie" -> LibrarySectionType.MOVIE
            "series", "shows", "show", "tv", "tvshows" -> LibrarySectionType.SHOW
            "music", "artist", "audiobooks", "podcasts" -> LibrarySectionType.ARTIST
            "photos", "photo" -> LibrarySectionType.PHOTO
            else -> LibrarySectionType.OTHER
        }

    internal fun normalizeResolution(
        rawResolution: String?,
        height: Int?,
    ): String? {
        val cleaned = rawResolution?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (cleaned != null) {
            return when {
                cleaned == "4k" || cleaned == "2160p" || cleaned == "2160" || cleaned == "uhd" -> "4k"
                cleaned == "8k" || cleaned == "4320p" || cleaned == "4320" -> "8k"
                cleaned.endsWith("p") -> cleaned.removeSuffix("p")
                cleaned.endsWith("i") -> cleaned.removeSuffix("i")
                else -> cleaned
            }
        }
        val h = height?.takeIf { it > 0 } ?: return null
        return when {
            h >= HEIGHT_8K_THRESHOLD -> "8k"
            h >= HEIGHT_4K_THRESHOLD -> "4k"
            h >= HEIGHT_1080P_THRESHOLD -> "1080"
            h >= HEIGHT_720P_THRESHOLD -> "720"
            else -> h.toString()
        }
    }

    private fun mapStreamMedia(
        dto: SiloAdminSessionDto,
        ratingKey: String,
        mediaType: MediaType,
    ): StreamMedia =
        StreamMedia(
            ratingKey = ratingKey,
            mediaType = mediaType,
            title = dto.mediaTitle.trim().ifEmpty { ratingKey },
            parentTitle = if (mediaType == MediaType.EPISODE) dto.seasonNumber?.let { "Season $it" } else null,
            grandparentTitle = dto.seriesTitle?.trim()?.takeIf { it.isNotEmpty() },
            parentIndex = dto.seasonNumber,
            index = dto.episodeNumber,
            year = null,
            durationMs =
                dto.fileDuration
                    ?.takeIf { it.isFinite() && it > 0.0 }
                    ?.times(MILLIS_PER_SECOND)
                    ?.toLong()
                    ?.takeIf { it > 0L },
            thumbPath = sanitizeRelativePath(dto.posterUrl),
            grandparentThumbPath = null,
            artPath = null,
            librarySectionId = null,
        )

    private fun mapStreamUser(dto: SiloAdminSessionDto): StreamUser {
        val externalId =
            dto.profileId.trim().takeIf { it.isNotEmpty() }
                ?: dto.userId.trim().takeIf { it.isNotEmpty() }
                ?: "unknown"
        val displayName =
            dto.profileName?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.username.trim().takeIf { it.isNotEmpty() }
                ?: externalId
        return StreamUser(
            externalId = externalId,
            username = displayName,
            thumbUrl = null,
        )
    }

    private fun mapStreamPlayer(
        dto: SiloAdminSessionDto,
        sessionId: String,
        location: StreamLocation,
        isLocal: Boolean,
    ): StreamPlayer {
        val product =
            dto.clientLabel?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.clientName?.trim()?.takeIf { it.isNotEmpty() }
                ?: "Silo"
        val device =
            dto.clientLabelFull?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.clientLabel?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.clientName?.trim()?.takeIf { it.isNotEmpty() }
        val platform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = dto.devicePlatform,
                product = product,
                device = device,
                title = dto.clientLabel ?: dto.clientName,
            ) ?: dto.devicePlatform?.trim()?.takeIf { it.isNotEmpty() }

        return StreamPlayer(
            machineIdentifier = dto.deviceId?.trim()?.takeIf { it.isNotEmpty() } ?: product.ifEmpty { sessionId },
            product = product,
            platform = platform,
            device = device,
            title = dto.clientLabel?.trim()?.takeIf { it.isNotEmpty() } ?: dto.clientName?.trim()?.takeIf { it.isNotEmpty() },
            address = dto.clientIp?.trim()?.takeIf { it.isNotEmpty() },
            location = location,
            isLocal = isLocal,
        )
    }

    fun mapPlaybackHistoryPage(
        collection: SiloPlaybackHistoryCollectionDto,
        excludedSectionKeys: Set<String> = emptySet(),
        sinceMs: Long? = null,
        nextCursor: String? = null,
    ): MediaServerHistoryPage {
        val entries = mutableListOf<MediaServerHistoryEntry>()
        var skippedExcluded = 0
        var skippedUnsupported = 0

        for (dto in collection.items) {
            val sectionKey = dto.libraryId?.trim()?.takeIf { it.isNotEmpty() }
            if (sectionKey != null && sectionKey in excludedSectionKeys) {
                skippedExcluded++
                continue
            }

            val mediaType = mapMediaType(dto.mediaType)
            if (mediaType !in SUPPORTED_HISTORY_MEDIA_TYPES) {
                skippedUnsupported++
                continue
            }

            val entry = mapPlaybackHistoryEntry(dto = dto, mediaType = mediaType, sectionKey = sectionKey) ?: continue
            val entryStoppedAtMs = entry.stoppedAtMs
            if (sinceMs != null && entryStoppedAtMs != null && entryStoppedAtMs < sinceMs) {
                continue
            }
            entries += entry
        }

        return MediaServerHistoryPage(
            items = entries,
            nextCursor = nextCursor,
            totalEstimated = null,
            skippedExcludedLibrary = skippedExcluded,
            skippedUnsupportedMedia = skippedUnsupported,
        )
    }

    internal fun mapPlaybackHistoryEntry(
        dto: SiloAdminPlaybackHistoryEntryDto,
        mediaType: MediaType = mapMediaType(dto.mediaType),
        sectionKey: String? = dto.libraryId?.trim()?.takeIf { it.isNotEmpty() },
    ): MediaServerHistoryEntry? {
        val title = dto.mediaTitle.trim().takeIf { it.isNotEmpty() } ?: return null
        val ratingKey =
            dto.mediaItemId?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.mediaFileId.trim().takeIf { it.isNotEmpty() }
                ?: return null

        val userExternalId =
            dto.profileId.trim().takeIf { it.isNotEmpty() }
                ?: dto.userId.trim().takeIf { it.isNotEmpty() }
                ?: "unknown"
        val userName =
            dto.profileName?.trim()?.takeIf { it.isNotEmpty() }
                ?: dto.username.trim().takeIf { it.isNotEmpty() }

        val durationMs =
            dto.durationSeconds
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?.times(MILLIS_PER_SECOND)
                ?.toLong()
                ?.takeIf { it > 0L }
        val viewOffsetMs =
            dto.endPositionSeconds
                .takeIf { it.isFinite() && it >= 0.0 }
                ?.times(MILLIS_PER_SECOND)
                ?.toLong()
                ?: 0L

        val measuredPlayedSec =
            if (dto.measured) {
                dto.playedSeconds?.takeIf { it.isFinite() && it >= 0.0 }?.roundToInt()
            } else {
                null
            }
        val pausedSec = dto.pausedSeconds?.takeIf { it.isFinite() && it >= 0.0 }?.roundToInt() ?: 0

        val rawStartedAtMs = parseEpochMillis(dto.startedAt)
        val rawEndedAtMs = parseEpochMillis(dto.endedAt)
        val missingTimestamp = rawStartedAtMs == null && rawEndedAtMs == null
        val (startedAtMs, stoppedAtMs) =
            resolveHistoryTimestamps(
                rawStartedAtMs = rawStartedAtMs,
                rawEndedAtMs = rawEndedAtMs,
                measuredPlayedSec = measuredPlayedSec,
            )

        val hasUnmeasuredSpan =
            !dto.measured &&
                rawStartedAtMs != null &&
                rawEndedAtMs != null &&
                rawEndedAtMs > rawStartedAtMs
        val watchedDurationSec =
            when {
                missingTimestamp -> null
                measuredPlayedSec != null -> measuredPlayedSec
                hasUnmeasuredSpan && startedAtMs != null && stoppedAtMs != null ->
                    (((stoppedAtMs - startedAtMs) / MILLIS_PER_SECOND) - pausedSec.toLong())
                        .coerceIn(0L, Int.MAX_VALUE.toLong())
                        .toInt()
                else -> null
            }

        return MediaServerHistoryEntry(
            sourcePlayId = dto.sessionId.trim().takeIf { it.isNotEmpty() },
            userExternalId = userExternalId,
            userName = userName,
            media =
                StreamMedia(
                    ratingKey = ratingKey,
                    mediaType = mediaType,
                    title = title,
                    parentTitle = if (mediaType == MediaType.EPISODE) dto.seasonNumber?.let { "Season $it" } else null,
                    grandparentTitle = dto.seriesTitle?.trim()?.takeIf { it.isNotEmpty() },
                    parentIndex = dto.seasonNumber,
                    index = dto.episodeNumber,
                    durationMs = durationMs,
                    librarySectionId = sectionKey,
                ),
            player = mapHistoryPlayer(dto),
            technical = mapHistoryTechnicalInfo(dto),
            startedAtMs = startedAtMs,
            stoppedAtMs = stoppedAtMs,
            viewOffsetMs = viewOffsetMs,
            watchedDurationSec = watchedDurationSec,
            pausedDurationSec = pausedSec,
            reportedWatched = dto.completed,
            missingTimestamp = missingTimestamp,
            hasMeasuredDuration = !missingTimestamp && dto.measured && measuredPlayedSec != null,
        )
    }

    private fun resolveHistoryTimestamps(
        rawStartedAtMs: Long?,
        rawEndedAtMs: Long?,
        measuredPlayedSec: Int?,
    ): Pair<Long?, Long?> =
        when {
            rawStartedAtMs != null && rawEndedAtMs != null ->
                rawStartedAtMs to maxOf(rawStartedAtMs, rawEndedAtMs)

            rawEndedAtMs != null -> {
                val derivedStart =
                    if (measuredPlayedSec != null && measuredPlayedSec > 0) {
                        (rawEndedAtMs - measuredPlayedSec * MILLIS_PER_SECOND).coerceAtLeast(1L)
                    } else {
                        rawEndedAtMs
                    }
                derivedStart to rawEndedAtMs
            }

            rawStartedAtMs != null -> {
                val derivedEnd =
                    if (measuredPlayedSec != null && measuredPlayedSec > 0) {
                        rawStartedAtMs + measuredPlayedSec * MILLIS_PER_SECOND
                    } else {
                        rawStartedAtMs
                    }
                rawStartedAtMs to derivedEnd
            }

            else -> null to null
        }

    private fun mapHistoryPlayer(dto: SiloAdminPlaybackHistoryEntryDto): MediaServerHistoryPlayer? {
        val clientName = dto.clientName?.trim()?.takeIf { it.isNotEmpty() }
        val platform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = dto.devicePlatform,
                product = clientName,
                device = clientName,
                title = clientName,
            ) ?: dto.devicePlatform?.trim()?.takeIf { it.isNotEmpty() }
        val platformVersion = dto.clientVersion?.trim()?.takeIf { it.isNotEmpty() }
        val deviceId = dto.deviceId?.trim()?.takeIf { it.isNotEmpty() }
        val ipAddress = dto.clientIp?.trim()?.takeIf { it.isNotEmpty() }
        val location = mapStreamLocationOrNull(dto.streamLocation)

        val hasAnyField =
            listOf(clientName, platform, platformVersion, deviceId, ipAddress, location).any { it != null }
        if (!hasAnyField) {
            return null
        }
        return MediaServerHistoryPlayer(
            name = clientName,
            product = clientName,
            platform = platform,
            platformVersion = platformVersion,
            machineIdentifier = deviceId,
            ipAddress = ipAddress,
            location = location,
        )
    }

    private fun hasHistoryTechnicalFields(dto: SiloAdminPlaybackHistoryEntryDto): Boolean {
        val hasCore =
            dto.playMethod.isNotBlank() ||
                !dto.videoDecision.isNullOrBlank() ||
                !dto.audioDecision.isNullOrBlank()
        val hasRouteOrSubtitle = dto.subtitle != null || dto.routeFactsRecorded
        val hasSourceText =
            listOf(dto.sourceVideoCodec, dto.sourceResolution, dto.sourceAudioCodec, dto.sourceContainer)
                .any { !it.isNullOrBlank() }
        val hasSourceNumbers = (dto.sourceBitrateKbps ?: 0) > 0 || (dto.sourceAudioChannels ?: 0) > 0
        return listOf(hasCore, hasRouteOrSubtitle, hasSourceText, hasSourceNumbers).any { it }
    }

    private fun mapHistoryTechnicalInfo(dto: SiloAdminPlaybackHistoryEntryDto): StreamTechnicalInfo? {
        if (!hasHistoryTechnicalFields(dto)) {
            return null
        }

        val overallDecision = mapStreamDecision(dto.playMethod)
        val videoDecision = mapStreamDecisionOrNull(dto.videoDecision)
        val audioDecision = mapStreamDecisionOrNull(dto.audioDecision)
        val routeFacts = dto.routeFactsRecorded
        val isHwTranscode = routeFacts && isHwTranscodeAccel(dto.transcodeHwAccel)
        val hdrToneMapped = routeFacts && isHdrToneMapped(dto.toneMapMode)
        val subtitleDecision = mapSubtitleDelivery(dto.subtitle?.delivery)
        val subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(dto.subtitle?.codec)
        val mappedReasons = if (routeFacts) mapAdaptationReasons(dto.adaptationReasons) else emptyList()

        return StreamTechnicalInfo(
            decision = overallDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            isHwTranscode = isHwTranscode,
            videoCodec = normalizeLower(dto.sourceVideoCodec),
            transcodeVideoCodec = if (routeFacts) normalizeLower(dto.targetVideoCodec) else null,
            audioCodec = normalizeLower(dto.sourceAudioCodec),
            transcodeAudioCodec = if (routeFacts) normalizeLower(dto.targetAudioCodec) else null,
            container = normalizeLower(dto.sourceContainer),
            transcodeContainer = if (routeFacts) normalizeLower(dto.outputContainer) else null,
            subtitleDecision = subtitleDecision,
            subtitleCodec = subtitleCodec,
            videoResolution = normalizeResolution(dto.sourceResolution, height = null),
            transcodeVideoResolution = if (routeFacts) normalizeResolution(dto.targetResolution, height = null) else null,
            audioChannels = dto.sourceAudioChannels?.takeIf { it > 0 },
            transcodeAudioChannels = if (routeFacts) dto.targetAudioChannels?.takeIf { it > 0 } else null,
            hdrToneMapped = hdrToneMapped,
            serverTranscodeReasons = mappedReasons,
            bitrateKbps =
                (if (routeFacts) dto.targetBitrateKbps?.takeIf { it > 0 } else null)
                    ?: dto.sourceBitrateKbps?.takeIf { it > 0 },
            transcodeProgress = null,
            transcodeSpeed = null,
        )
    }

    private fun mapStreamTechnicalInfo(dto: SiloAdminSessionDto): StreamTechnicalInfo {
        val overallDecision = mapStreamDecision(dto.effectivePlayMethod ?: dto.playMethod)
        val videoDecision = mapStreamDecisionOrNull(dto.videoDecision)
        val audioDecision =
            mapStreamDecisionOrNull(dto.audioDecision)
                ?: if (dto.transcodeAudio) StreamDecision.TRANSCODE else null
        val isHwTranscode = isHwTranscodeAccel(dto.transcodeHwAccel)
        val hdrToneMapped = isHdrToneMapped(dto.toneMapMode)
        val subtitleDecision = mapSubtitleDelivery(dto.subtitle?.delivery)
        val subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(dto.subtitle?.codec)
        val mappedReasons = mapAdaptationReasons(dto.adaptationReasons)

        return StreamTechnicalInfo(
            decision = overallDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            isHwTranscode = isHwTranscode,
            videoCodec = normalizeLower(dto.sourceVideoCodec),
            transcodeVideoCodec = normalizeLower(dto.targetVideoCodec),
            audioCodec = normalizeLower(dto.sourceAudioCodec),
            transcodeAudioCodec = normalizeLower(dto.targetAudioCodec),
            container = normalizeLower(dto.sourceContainer),
            transcodeContainer = normalizeLower(dto.outputContainer),
            subtitleDecision = subtitleDecision,
            subtitleCodec = subtitleCodec,
            videoResolution = normalizeResolution(dto.sourceVideoResolution, dto.sourceVideoHeight),
            transcodeVideoResolution = normalizeResolution(dto.targetResolution, height = null),
            audioChannels = dto.sourceAudioChannels?.takeIf { it > 0 },
            transcodeAudioChannels = dto.targetAudioChannels?.takeIf { it > 0 },
            hdrToneMapped = hdrToneMapped,
            serverTranscodeReasons = mappedReasons,
            bitrateKbps =
                dto.streamBitrateKbps?.takeIf { it > 0 }
                    ?: dto.targetBitrateKbps?.takeIf { it > 0 }
                    ?: dto.sourceBitrateKbps?.takeIf { it > 0 },
            transcodeProgress = null,
            transcodeSpeed = null,
        )
    }

    private fun isHwTranscodeAccel(raw: String?): Boolean {
        val hwAccel = raw?.trim()?.lowercase(Locale.ROOT)
        return !hwAccel.isNullOrEmpty() && hwAccel !in SOFTWARE_HW_ACCEL_VALUES
    }

    private fun isHdrToneMapped(raw: String?): Boolean {
        val toneMap = raw?.trim()?.lowercase(Locale.ROOT)
        return !toneMap.isNullOrEmpty() && toneMap !in DISABLED_TONE_MAP_VALUES
    }

    private fun mapSubtitleDelivery(raw: String?): String? =
        when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "burn_in" -> "burn"
            "embedded" -> "copy"
            "hls_rendition", "sidecar" -> "transcode"
            else -> null
        }

    private fun mapAdaptationReasons(reasons: List<String>?): List<String> =
        reasons
            .orEmpty()
            .mapNotNull { raw ->
                val cleaned = raw.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                ADAPTATION_REASON_MAP[cleaned] ?: raw.trim()
            }.distinct()

    private fun normalizeLower(raw: String?): String? =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    private fun mapStreamDecision(raw: String?): StreamDecision =
        mapStreamDecisionOrNull(raw) ?: StreamDecision.DIRECT_PLAY

    private fun mapStreamDecisionOrNull(raw: String?): StreamDecision? =
        when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "direct", "direct_play", "directplay" -> StreamDecision.DIRECT_PLAY
            "remux", "direct_stream", "directstream", "copy" -> StreamDecision.DIRECT_STREAM
            "transcode" -> StreamDecision.TRANSCODE
            else -> null
        }

    private fun mapStreamLocation(raw: String?): StreamLocation =
        when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "lan", "local" -> StreamLocation.LAN
            else -> StreamLocation.WAN
        }

    private fun mapStreamLocationOrNull(raw: String?): StreamLocation? =
        when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "lan", "local" -> StreamLocation.LAN
            "wan", "remote" -> StreamLocation.WAN
            else -> null
        }

    private fun extractExternalGuids(dto: SiloAdminCatalogItemDto): List<String> {
        val raw =
            buildList {
                dto.tmdbId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("tmdb://$it") }
                dto.tvdbId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("tvdb://$it") }
                dto.imdbId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("imdb://$it") }
            }
        return MediaProviderGuid.normalizeAll(raw)
    }

    private fun extractDirectors(crew: List<SiloCatalogCrewCreditDto>?): List<String> =
        crew
            .orEmpty()
            .filter { it.job?.trim().equals("director", ignoreCase = true) }
            .mapNotNull { it.name.trim().takeIf(String::isNotEmpty) }
            .distinct()

    private fun isHdrDynamicRange(raw: String?): Boolean {
        val cleaned = raw?.trim()?.lowercase(Locale.ROOT) ?: return false
        return cleaned.isNotEmpty() && cleaned != "sdr"
    }

    private fun inferSectionTypeFromName(name: String): LibrarySectionType {
        val lower = name.lowercase(Locale.ROOT)
        return when {
            "movie" in lower || "film" in lower -> LibrarySectionType.MOVIE
            "show" in lower || "series" in lower || "tv" in lower || "anime" in lower -> LibrarySectionType.SHOW
            "music" in lower || "audio" in lower || "podcast" in lower -> LibrarySectionType.ARTIST
            "photo" in lower -> LibrarySectionType.PHOTO
            else -> LibrarySectionType.OTHER
        }
    }

    private fun sanitizeRelativePath(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!trimmed.startsWith("/") || trimmed.startsWith("//")) return null
        return trimmed
    }

    private fun parseEpochSeconds(raw: String?): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Either.catch { Instant.parse(trimmed).epochSecond }.getOrNull()
    }

    private fun parseEpochMillis(raw: String?): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Either.catch { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.takeIf { it > 0L }
    }

    private fun parseYearPrefix(raw: String?): Int? =
        raw?.trim()?.take(YEAR_PREFIX_LENGTH)?.toIntOrNull()?.takeIf { it > 0 }
}
