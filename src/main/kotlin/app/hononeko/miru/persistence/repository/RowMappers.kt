package app.hononeko.miru.persistence.repository

import app.hononeko.miru.MiruJson
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.OverviewStatsRow
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.LibrarySectionsTable
import app.hononeko.miru.persistence.table.LibrarySnapshotsTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.MediaServersTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.UserLibraryAccessTable
import app.hononeko.miru.persistence.table.UsersTable
import kotlinx.serialization.SerializationException
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnSet
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.slf4j.LoggerFactory

private val rowMapperLogger = LoggerFactory.getLogger("app.hononeko.miru.persistence.repository.RowMappers")

private fun <T> ResultRow.pick(
    useDim: Boolean,
    dimCol: Column<T>,
    legacyCol: Column<T>,
): T = if (useDim) this[dimCol] else this[legacyCol]

internal fun playbackHistoryWithDimensions(): ColumnSet =
    PlaybackHistoryTable
        .join(HistoryDeviceDimTable, JoinType.LEFT, PlaybackHistoryTable.deviceDimId, HistoryDeviceDimTable.id)
        .join(HistoryStreamProfileDimTable, JoinType.LEFT, PlaybackHistoryTable.streamProfileDimId, HistoryStreamProfileDimTable.id)
        .join(HistoryMediaDimTable, JoinType.LEFT, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)

internal fun ResultRow.toMediaServerRecord(): MediaServerRecord =
    MediaServerRecord(
        id = this[MediaServersTable.id],
        name = this[MediaServersTable.name],
        serverType = this[MediaServersTable.serverType],
        machineId = this[MediaServersTable.machineId],
        baseUrl = this[MediaServersTable.baseUrl],
        encryptedToken = this[MediaServersTable.encryptedToken],
        clientIdentifier = this[MediaServersTable.clientIdentifier],
        createdAtMs = this[MediaServersTable.createdAtMs],
        updatedAtMs = this[MediaServersTable.updatedAtMs],
        externalUrl = this[MediaServersTable.externalUrl],
        slug = this[MediaServersTable.slug],
        pollIntervalSeconds = this[MediaServersTable.pollIntervalSeconds],
        websocketEnabled = this[MediaServersTable.websocketEnabled],
    )

internal fun ResultRow.toUserRecord(): UserRecord =
    UserRecord(
        id = this[UsersTable.id],
        serverId = this[UsersTable.serverId],
        externalUserId = this[UsersTable.externalUserId],
        username = this[UsersTable.username],
        displayName = this[UsersTable.displayName],
        email = this[UsersTable.email],
        thumbUrl = this[UsersTable.thumbUrl],
        isAdmin = this[UsersTable.isAdmin],
        lastSeenAtMs = this[UsersTable.lastSeenAtMs],
        createdAtMs = this[UsersTable.createdAtMs],
        updatedAtMs = this[UsersTable.updatedAtMs],
        deactivatedAtMs = this[UsersTable.deactivatedAtMs],
        alias = this[UsersTable.alias],
    )

internal fun ResultRow.toActiveSessionRecord(): ActiveSessionRecord =
    ActiveSessionRecord(
        serverId = this[ActiveSessionsTable.serverId],
        sessionKey = this[ActiveSessionsTable.sessionKey],
        sessionId = this[ActiveSessionsTable.sessionId],
        userId = this[ActiveSessionsTable.userId],
        media =
            MediaMetadataRecord(
                ratingKey = this[ActiveSessionsTable.ratingKey],
                mediaType = this[ActiveSessionsTable.mediaType],
                title = this[ActiveSessionsTable.title],
                parentTitle = this[ActiveSessionsTable.parentTitle],
                grandparentTitle = this[ActiveSessionsTable.grandparentTitle],
                parentIndex = this[ActiveSessionsTable.parentIndex],
                mediaIndex = this[ActiveSessionsTable.mediaIndex],
                year = this[ActiveSessionsTable.year],
                thumbPath = this[ActiveSessionsTable.thumbPath],
                librarySectionKey = this[ActiveSessionsTable.librarySectionKey],
                durationMs = this[ActiveSessionsTable.durationMs],
            ),
        viewOffsetMs = this[ActiveSessionsTable.viewOffsetMs],
        state = this[ActiveSessionsTable.state],
        streamTech =
            StreamTechRecord(
                streamDecision = this[ActiveSessionsTable.streamDecision],
                videoDecision = this[ActiveSessionsTable.videoDecision],
                audioDecision = this[ActiveSessionsTable.audioDecision],
                hwTranscode = this[ActiveSessionsTable.hwTranscode],
                videoCodec = this[ActiveSessionsTable.videoCodec],
                audioCodec = this[ActiveSessionsTable.audioCodec],
                videoResolution = this[ActiveSessionsTable.videoResolution],
                bandwidthKbps = this[ActiveSessionsTable.bandwidthKbps],
                transcodeVideoCodec = this[ActiveSessionsTable.transcodeVideoCodec],
                transcodeAudioCodec = this[ActiveSessionsTable.transcodeAudioCodec],
                container = this[ActiveSessionsTable.container],
                transcodeContainer = this[ActiveSessionsTable.transcodeContainer],
                subtitleDecision = this[ActiveSessionsTable.subtitleDecision],
                subtitleCodec = this[ActiveSessionsTable.subtitleCodec],
                transcodeVideoResolution = this[ActiveSessionsTable.transcodeVideoResolution],
                audioChannels = this[ActiveSessionsTable.audioChannels],
                transcodeAudioChannels = this[ActiveSessionsTable.transcodeAudioChannels],
                hdrToneMapped = this[ActiveSessionsTable.hdrToneMapped],
                serverTranscodeReasons = this[ActiveSessionsTable.serverTranscodeReasons],
            ),
        player =
            PlayerRecord(
                playerName = this[ActiveSessionsTable.playerName],
                playerPlatform = this[ActiveSessionsTable.playerPlatform],
                playerProduct = this[ActiveSessionsTable.playerProduct],
                playerMachineId = this[ActiveSessionsTable.playerMachineId],
                ipAddress = this[ActiveSessionsTable.ipAddress],
                location = this[ActiveSessionsTable.location],
            ),
        startedAtMs = this[ActiveSessionsTable.startedAtMs],
        lastSeenAtMs = this[ActiveSessionsTable.lastSeenAtMs],
        pausedDurationSec = this[ActiveSessionsTable.pausedDurationSec],
        missedPolls = this[ActiveSessionsTable.missedPolls],
    )

internal fun ResultRow.toPlaybackHistoryRecord(): PlaybackHistoryRecord {
    val hasMedia = this.getOrNull(HistoryMediaDimTable.id) != null
    val hasProfile = this.getOrNull(HistoryStreamProfileDimTable.id) != null
    val hasDevice = this.getOrNull(HistoryDeviceDimTable.id) != null
    return PlaybackHistoryRecord(
        id = this[PlaybackHistoryTable.id],
        serverId = this[PlaybackHistoryTable.serverId],
        userId = this[PlaybackHistoryTable.userId],
        externalImportKey = this[PlaybackHistoryTable.externalImportKey],
        media =
            MediaMetadataRecord(
                ratingKey = pick(hasMedia, HistoryMediaDimTable.ratingKey, PlaybackHistoryTable.ratingKey),
                mediaType = pick(hasMedia, HistoryMediaDimTable.mediaType, PlaybackHistoryTable.mediaType),
                title = pick(hasMedia, HistoryMediaDimTable.title, PlaybackHistoryTable.title),
                parentTitle = pick(hasMedia, HistoryMediaDimTable.parentTitle, PlaybackHistoryTable.parentTitle),
                grandparentTitle = pick(hasMedia, HistoryMediaDimTable.grandparentTitle, PlaybackHistoryTable.grandparentTitle),
                parentIndex = pick(hasMedia, HistoryMediaDimTable.parentIndex, PlaybackHistoryTable.parentIndex),
                mediaIndex = pick(hasMedia, HistoryMediaDimTable.mediaIndex, PlaybackHistoryTable.mediaIndex),
                year = pick(hasMedia, HistoryMediaDimTable.year, PlaybackHistoryTable.year),
                thumbPath = pick(hasMedia, HistoryMediaDimTable.thumbPath, PlaybackHistoryTable.thumbPath),
                librarySectionKey = pick(hasMedia, HistoryMediaDimTable.librarySectionKey, PlaybackHistoryTable.librarySectionKey),
                durationMs = pick(hasMedia, HistoryMediaDimTable.durationMs, PlaybackHistoryTable.durationMs),
            ),
        viewOffsetMs = this[PlaybackHistoryTable.viewOffsetMs],
        watchedDurationSec = this[PlaybackHistoryTable.watchedDurationSec],
        pausedDurationSec = this[PlaybackHistoryTable.pausedDurationSec],
        completionPercent = this[PlaybackHistoryTable.completionPercent],
        isWatched = this[PlaybackHistoryTable.isWatched],
        streamTech =
            StreamTechRecord(
                streamDecision = pick(hasProfile, HistoryStreamProfileDimTable.streamDecision, PlaybackHistoryTable.streamDecision),
                videoDecision = pick(hasProfile, HistoryStreamProfileDimTable.videoDecision, PlaybackHistoryTable.videoDecision),
                audioDecision = pick(hasProfile, HistoryStreamProfileDimTable.audioDecision, PlaybackHistoryTable.audioDecision),
                hwTranscode = pick(hasProfile, HistoryStreamProfileDimTable.hwTranscode, PlaybackHistoryTable.hwTranscode),
                videoCodec = pick(hasProfile, HistoryStreamProfileDimTable.videoCodec, PlaybackHistoryTable.videoCodec),
                audioCodec = pick(hasProfile, HistoryStreamProfileDimTable.audioCodec, PlaybackHistoryTable.audioCodec),
                videoResolution = pick(hasProfile, HistoryStreamProfileDimTable.videoResolution, PlaybackHistoryTable.videoResolution),
                bandwidthKbps = this[PlaybackHistoryTable.bandwidthKbps],
                transcodeVideoCodec =
                    pick(hasProfile, HistoryStreamProfileDimTable.transcodeVideoCodec, PlaybackHistoryTable.transcodeVideoCodec),
                transcodeAudioCodec =
                    pick(hasProfile, HistoryStreamProfileDimTable.transcodeAudioCodec, PlaybackHistoryTable.transcodeAudioCodec),
                container = pick(hasProfile, HistoryStreamProfileDimTable.container, PlaybackHistoryTable.container),
                transcodeContainer =
                    pick(hasProfile, HistoryStreamProfileDimTable.transcodeContainer, PlaybackHistoryTable.transcodeContainer),
                subtitleDecision = pick(hasProfile, HistoryStreamProfileDimTable.subtitleDecision, PlaybackHistoryTable.subtitleDecision),
                subtitleCodec = pick(hasProfile, HistoryStreamProfileDimTable.subtitleCodec, PlaybackHistoryTable.subtitleCodec),
                transcodeVideoResolution =
                    pick(hasProfile, HistoryStreamProfileDimTable.transcodeVideoResolution, PlaybackHistoryTable.transcodeVideoResolution),
                audioChannels = pick(hasProfile, HistoryStreamProfileDimTable.audioChannels, PlaybackHistoryTable.audioChannels),
                transcodeAudioChannels =
                    pick(hasProfile, HistoryStreamProfileDimTable.transcodeAudioChannels, PlaybackHistoryTable.transcodeAudioChannels),
                hdrToneMapped = pick(hasProfile, HistoryStreamProfileDimTable.hdrToneMapped, PlaybackHistoryTable.hdrToneMapped),
                serverTranscodeReasons =
                    pick(hasProfile, HistoryStreamProfileDimTable.serverTranscodeReasons, PlaybackHistoryTable.serverTranscodeReasons),
            ),
        player =
            PlayerRecord(
                playerName = pick(hasDevice, HistoryDeviceDimTable.playerName, PlaybackHistoryTable.playerName),
                playerPlatform = pick(hasDevice, HistoryDeviceDimTable.playerPlatform, PlaybackHistoryTable.playerPlatform),
                playerProduct = pick(hasDevice, HistoryDeviceDimTable.playerProduct, PlaybackHistoryTable.playerProduct),
                playerMachineId = pick(hasDevice, HistoryDeviceDimTable.playerMachineId, PlaybackHistoryTable.playerMachineId),
                ipAddress = this[PlaybackHistoryTable.ipAddress],
                location = this[PlaybackHistoryTable.location],
            ),
        startedAtMs = this[PlaybackHistoryTable.startedAtMs],
        stoppedAtMs = this[PlaybackHistoryTable.stoppedAtMs],
        liveSessionKey = this[PlaybackHistoryTable.liveSessionKey],
        primaryTranscodeCause =
            pick(hasProfile, HistoryStreamProfileDimTable.primaryTranscodeCause, PlaybackHistoryTable.primaryTranscodeCause),
        transcodeCauses = pick(hasProfile, HistoryStreamProfileDimTable.transcodeCauses, PlaybackHistoryTable.transcodeCauses),
    )
}

internal fun ResultRow.toPlaybackHistoryStatsRow(): PlaybackHistoryStatsRow {
    val hasMedia = this.getOrNull(HistoryMediaDimTable.id) != null
    val hasProfile = this.getOrNull(HistoryStreamProfileDimTable.id) != null
    val hasDevice = this.getOrNull(HistoryDeviceDimTable.id) != null
    return PlaybackHistoryStatsRow(
        userId = this[PlaybackHistoryTable.userId],
        mediaType = pick(hasMedia, HistoryMediaDimTable.mediaType, PlaybackHistoryTable.mediaType),
        ratingKey = pick(hasMedia, HistoryMediaDimTable.ratingKey, PlaybackHistoryTable.ratingKey),
        title = pick(hasMedia, HistoryMediaDimTable.title, PlaybackHistoryTable.title),
        parentTitle = pick(hasMedia, HistoryMediaDimTable.parentTitle, PlaybackHistoryTable.parentTitle),
        grandparentTitle = pick(hasMedia, HistoryMediaDimTable.grandparentTitle, PlaybackHistoryTable.grandparentTitle),
        thumbPath = pick(hasMedia, HistoryMediaDimTable.thumbPath, PlaybackHistoryTable.thumbPath),
        librarySectionKey = pick(hasMedia, HistoryMediaDimTable.librarySectionKey, PlaybackHistoryTable.librarySectionKey),
        watchedDurationSec = this[PlaybackHistoryTable.watchedDurationSec],
        streamDecision = pick(hasProfile, HistoryStreamProfileDimTable.streamDecision, PlaybackHistoryTable.streamDecision),
        hwTranscode = pick(hasProfile, HistoryStreamProfileDimTable.hwTranscode, PlaybackHistoryTable.hwTranscode),
        playerPlatform = pick(hasDevice, HistoryDeviceDimTable.playerPlatform, PlaybackHistoryTable.playerPlatform),
        playerProduct = pick(hasDevice, HistoryDeviceDimTable.playerProduct, PlaybackHistoryTable.playerProduct),
        stoppedAtMs = this[PlaybackHistoryTable.stoppedAtMs],
        completionPercent = this[PlaybackHistoryTable.completionPercent],
        isWatched = this[PlaybackHistoryTable.isWatched],
        videoDecision = pick(hasProfile, HistoryStreamProfileDimTable.videoDecision, PlaybackHistoryTable.videoDecision),
        audioDecision = pick(hasProfile, HistoryStreamProfileDimTable.audioDecision, PlaybackHistoryTable.audioDecision),
        videoCodec = pick(hasProfile, HistoryStreamProfileDimTable.videoCodec, PlaybackHistoryTable.videoCodec),
        audioCodec = pick(hasProfile, HistoryStreamProfileDimTable.audioCodec, PlaybackHistoryTable.audioCodec),
        videoResolution = pick(hasProfile, HistoryStreamProfileDimTable.videoResolution, PlaybackHistoryTable.videoResolution),
        playerName = pick(hasDevice, HistoryDeviceDimTable.playerName, PlaybackHistoryTable.playerName),
        startedAtMs = this[PlaybackHistoryTable.startedAtMs],
        transcodeVideoCodec =
            pick(hasProfile, HistoryStreamProfileDimTable.transcodeVideoCodec, PlaybackHistoryTable.transcodeVideoCodec),
        transcodeAudioCodec =
            pick(hasProfile, HistoryStreamProfileDimTable.transcodeAudioCodec, PlaybackHistoryTable.transcodeAudioCodec),
        container = pick(hasProfile, HistoryStreamProfileDimTable.container, PlaybackHistoryTable.container),
        transcodeContainer = pick(hasProfile, HistoryStreamProfileDimTable.transcodeContainer, PlaybackHistoryTable.transcodeContainer),
        subtitleDecision = pick(hasProfile, HistoryStreamProfileDimTable.subtitleDecision, PlaybackHistoryTable.subtitleDecision),
        subtitleCodec = pick(hasProfile, HistoryStreamProfileDimTable.subtitleCodec, PlaybackHistoryTable.subtitleCodec),
        transcodeVideoResolution =
            pick(hasProfile, HistoryStreamProfileDimTable.transcodeVideoResolution, PlaybackHistoryTable.transcodeVideoResolution),
        audioChannels = pick(hasProfile, HistoryStreamProfileDimTable.audioChannels, PlaybackHistoryTable.audioChannels),
        transcodeAudioChannels =
            pick(hasProfile, HistoryStreamProfileDimTable.transcodeAudioChannels, PlaybackHistoryTable.transcodeAudioChannels),
        hdrToneMapped = pick(hasProfile, HistoryStreamProfileDimTable.hdrToneMapped, PlaybackHistoryTable.hdrToneMapped),
        serverTranscodeReasons =
            pick(hasProfile, HistoryStreamProfileDimTable.serverTranscodeReasons, PlaybackHistoryTable.serverTranscodeReasons),
        primaryTranscodeCause =
            pick(hasProfile, HistoryStreamProfileDimTable.primaryTranscodeCause, PlaybackHistoryTable.primaryTranscodeCause),
        transcodeCauses = pick(hasProfile, HistoryStreamProfileDimTable.transcodeCauses, PlaybackHistoryTable.transcodeCauses),
        serverId = this[PlaybackHistoryTable.serverId],
        durationMs = pick(hasMedia, HistoryMediaDimTable.durationMs, PlaybackHistoryTable.durationMs),
        year = pick(hasMedia, HistoryMediaDimTable.year, PlaybackHistoryTable.year),
    )
}

internal fun ResultRow.toOverviewStatsRow(): OverviewStatsRow {
    val hasMedia = this.getOrNull(HistoryMediaDimTable.id) != null
    val hasProfile = this.getOrNull(HistoryStreamProfileDimTable.id) != null
    return OverviewStatsRow(
        userId = this[PlaybackHistoryTable.userId],
        mediaType = if (hasMedia) this[HistoryMediaDimTable.mediaType] else this[PlaybackHistoryTable.mediaType],
        ratingKey = if (hasMedia) this[HistoryMediaDimTable.ratingKey] else this[PlaybackHistoryTable.ratingKey],
        title = if (hasMedia) this[HistoryMediaDimTable.title] else this[PlaybackHistoryTable.title],
        grandparentTitle =
            if (hasMedia) this[HistoryMediaDimTable.grandparentTitle] else this[PlaybackHistoryTable.grandparentTitle],
        thumbPath = if (hasMedia) this[HistoryMediaDimTable.thumbPath] else this[PlaybackHistoryTable.thumbPath],
        watchedDurationSec = this[PlaybackHistoryTable.watchedDurationSec],
        streamDecision =
            if (hasProfile) this[HistoryStreamProfileDimTable.streamDecision] else this[PlaybackHistoryTable.streamDecision],
        hwTranscode = if (hasProfile) this[HistoryStreamProfileDimTable.hwTranscode] else this[PlaybackHistoryTable.hwTranscode],
        stoppedAtMs = this[PlaybackHistoryTable.stoppedAtMs],
    )
}

/** Requires a row of the history with the library cache (and optionally media dim) joined to it. */
internal fun ResultRow.toMediaPlayRow(): MediaPlayRow {
    val hasMedia = this.getOrNull(HistoryMediaDimTable.id) != null
    val sectionKey =
        if (hasMedia) {
            this[HistoryMediaDimTable.librarySectionKey]
        } else {
            this[PlaybackHistoryTable.librarySectionKey]
        }
    return MediaPlayRow(
        userId = this[PlaybackHistoryTable.userId],
        mediaType = if (hasMedia) this[HistoryMediaDimTable.mediaType] else this[PlaybackHistoryTable.mediaType],
        ratingKey = if (hasMedia) this[HistoryMediaDimTable.ratingKey] else this[PlaybackHistoryTable.ratingKey],
        title = if (hasMedia) this[HistoryMediaDimTable.title] else this[PlaybackHistoryTable.title],
        grandparentTitle =
            if (hasMedia) this[HistoryMediaDimTable.grandparentTitle] else this[PlaybackHistoryTable.grandparentTitle],
        year = if (hasMedia) this[HistoryMediaDimTable.year] else this[PlaybackHistoryTable.year],
        thumbPath = if (hasMedia) this[HistoryMediaDimTable.thumbPath] else this[PlaybackHistoryTable.thumbPath],
        sectionKey =
            sectionKey?.takeIf { it.isNotBlank() }
                ?: this.getOrNull(MediaItemsCacheTable.sectionKey),
        grandparentRatingKey = this.getOrNull(MediaItemsCacheTable.grandparentRatingKey),
        watchedDurationSec = this[PlaybackHistoryTable.watchedDurationSec],
        startedAtMs = this[PlaybackHistoryTable.startedAtMs],
        stoppedAtMs = this[PlaybackHistoryTable.stoppedAtMs],
    )
}

internal fun ResultRow.toClientStatsRow(): ClientStatsRow {
    val hasProfile = this.getOrNull(HistoryStreamProfileDimTable.id) != null
    val hasDevice = this.getOrNull(HistoryDeviceDimTable.id) != null
    return ClientStatsRow(
        watchedDurationSec = this[PlaybackHistoryTable.watchedDurationSec],
        streamDecision =
            if (hasProfile) this[HistoryStreamProfileDimTable.streamDecision] else this[PlaybackHistoryTable.streamDecision],
        videoDecision = if (hasProfile) this[HistoryStreamProfileDimTable.videoDecision] else this[PlaybackHistoryTable.videoDecision],
        audioDecision = if (hasProfile) this[HistoryStreamProfileDimTable.audioDecision] else this[PlaybackHistoryTable.audioDecision],
        subtitleDecision =
            if (hasProfile) this[HistoryStreamProfileDimTable.subtitleDecision] else this[PlaybackHistoryTable.subtitleDecision],
        videoCodec = if (hasProfile) this[HistoryStreamProfileDimTable.videoCodec] else this[PlaybackHistoryTable.videoCodec],
        audioCodec = if (hasProfile) this[HistoryStreamProfileDimTable.audioCodec] else this[PlaybackHistoryTable.audioCodec],
        transcodeVideoCodec =
            if (hasProfile) this[HistoryStreamProfileDimTable.transcodeVideoCodec] else this[PlaybackHistoryTable.transcodeVideoCodec],
        transcodeAudioCodec =
            if (hasProfile) this[HistoryStreamProfileDimTable.transcodeAudioCodec] else this[PlaybackHistoryTable.transcodeAudioCodec],
        container = if (hasProfile) this[HistoryStreamProfileDimTable.container] else this[PlaybackHistoryTable.container],
        transcodeContainer =
            if (hasProfile) this[HistoryStreamProfileDimTable.transcodeContainer] else this[PlaybackHistoryTable.transcodeContainer],
        playerProduct = if (hasDevice) this[HistoryDeviceDimTable.playerProduct] else this[PlaybackHistoryTable.playerProduct],
        playerName = if (hasDevice) this[HistoryDeviceDimTable.playerName] else this[PlaybackHistoryTable.playerName],
        playerPlatform = if (hasDevice) this[HistoryDeviceDimTable.playerPlatform] else this[PlaybackHistoryTable.playerPlatform],
        mediaType = if (hasProfile) this[HistoryStreamProfileDimTable.mediaType] else this[PlaybackHistoryTable.mediaType],
    )
}

internal fun ResultRow.toLibrarySectionRecord(): LibrarySectionRecord =
    LibrarySectionRecord(
        serverId = this[LibrarySectionsTable.serverId],
        sectionKey = this[LibrarySectionsTable.sectionKey],
        title = this[LibrarySectionsTable.title],
        sectionType = this[LibrarySectionsTable.sectionType],
        itemCount = this[LibrarySectionsTable.itemCount],
        childCount = this[LibrarySectionsTable.childCount],
        leafCount = this[LibrarySectionsTable.leafCount],
        totalSizeBytes = this[LibrarySectionsTable.totalSizeBytes],
        totalDurationMs = this[LibrarySectionsTable.totalDurationMs],
        lastSyncedAtMs = this[LibrarySectionsTable.lastSyncedAtMs],
        updatedAtMs = this[LibrarySectionsTable.updatedAtMs],
    )

internal fun ResultRow.toLibrarySnapshotRecord(): LibrarySnapshotRecord =
    LibrarySnapshotRecord(
        id = this[LibrarySnapshotsTable.id],
        serverId = this[LibrarySnapshotsTable.serverId],
        sectionKey = this[LibrarySnapshotsTable.sectionKey],
        capturedAtMs = this[LibrarySnapshotsTable.capturedAtMs],
        itemCount = this[LibrarySnapshotsTable.itemCount],
        childCount = this[LibrarySnapshotsTable.childCount],
        leafCount = this[LibrarySnapshotsTable.leafCount],
        totalSizeBytes = this[LibrarySnapshotsTable.totalSizeBytes],
        totalDurationMs = this[LibrarySnapshotsTable.totalDurationMs],
        aggregatesJson = this[LibrarySnapshotsTable.aggregatesJson],
    )

internal fun ResultRow.toMediaItemCacheRecord(): MediaItemCacheRecord =
    MediaItemCacheRecord(
        serverId = this[MediaItemsCacheTable.serverId],
        ratingKey = this[MediaItemsCacheTable.ratingKey],
        sectionKey = this[MediaItemsCacheTable.sectionKey],
        mediaType = this[MediaItemsCacheTable.mediaType],
        title = this[MediaItemsCacheTable.title],
        parentTitle = this[MediaItemsCacheTable.parentTitle],
        grandparentTitle = this[MediaItemsCacheTable.grandparentTitle],
        year = this[MediaItemsCacheTable.year],
        thumbPath = this[MediaItemsCacheTable.thumbPath],
        durationMs = this[MediaItemsCacheTable.durationMs],
        tech =
            MediaItemTechRecord(
                fileSizeBytes = this[MediaItemsCacheTable.fileSizeBytes],
                videoResolution = this[MediaItemsCacheTable.videoResolution],
                videoCodec = this[MediaItemsCacheTable.videoCodec],
                audioCodec = this[MediaItemsCacheTable.audioCodec],
            ),
        addedAtMs = this[MediaItemsCacheTable.addedAtMs],
        updatedAtMs = this[MediaItemsCacheTable.updatedAtMs],
        grandparentRatingKey = this[MediaItemsCacheTable.grandparentRatingKey],
        genres = decodeStringListJson(this[MediaItemsCacheTable.genresJson]),
        directors = decodeStringListJson(this[MediaItemsCacheTable.directorsJson]),
        cast = decodeStringListJson(this[MediaItemsCacheTable.castJson]),
        studio = this[MediaItemsCacheTable.studio]?.trim()?.takeIf { it.isNotEmpty() },
        metadataSyncedAtMs = this[MediaItemsCacheTable.metadataSyncedAtMs],
    )

internal fun ResultRow.toMediaItemEnrichedMetadataRecord(): MediaItemEnrichedMetadataRecord =
    MediaItemEnrichedMetadataRecord(
        genres = decodeStringListJson(this[MediaItemsCacheTable.genresJson]),
        directors = decodeStringListJson(this[MediaItemsCacheTable.directorsJson]),
        cast = decodeStringListJson(this[MediaItemsCacheTable.castJson]),
        studio = this[MediaItemsCacheTable.studio]?.trim()?.takeIf { it.isNotEmpty() },
        metadataSyncedAtMs = this[MediaItemsCacheTable.metadataSyncedAtMs],
    )

internal fun decodeStringListJson(rawJson: String?): List<String> {
    if (rawJson.isNullOrBlank()) return emptyList()
    return try {
        MiruJson
            .decodeFromString<List<String>>(rawJson)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    } catch (e: SerializationException) {
        rowMapperLogger.warn("Malformed string list JSON in media_items_cache: {}", e.message)
        emptyList()
    } catch (e: IllegalArgumentException) {
        rowMapperLogger.warn("Invalid string list JSON in media_items_cache: {}", e.message)
        emptyList()
    }
}

internal fun ResultRow.toUserLibraryAccessRecord(): UserLibraryAccessRecord {
    val serverId = this[UserLibraryAccessTable.serverId]
    val externalUserId = this[UserLibraryAccessTable.externalUserId]
    val rawJson = this[UserLibraryAccessTable.sectionKeysJson]
    val sectionKeys =
        if (rawJson.isBlank()) {
            emptySet()
        } else {
            try {
                MiruJson
                    .decodeFromString<List<String>>(rawJson)
                    .asSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet()
            } catch (e: SerializationException) {
                rowMapperLogger.warn(
                    "Malformed section_keys_json for server '{}' user '{}': {}",
                    serverId,
                    externalUserId,
                    e.message,
                )
                emptySet()
            } catch (e: IllegalArgumentException) {
                rowMapperLogger.warn(
                    "Invalid section_keys_json for server '{}' user '{}': {}",
                    serverId,
                    externalUserId,
                    e.message,
                )
                emptySet()
            }
        }
    return UserLibraryAccessRecord(
        serverId = serverId,
        externalUserId = externalUserId,
        allLibraries = this[UserLibraryAccessTable.allLibraries],
        sectionKeys = sectionKeys,
        updatedAtMs = this[UserLibraryAccessTable.updatedAtMs],
    )
}
