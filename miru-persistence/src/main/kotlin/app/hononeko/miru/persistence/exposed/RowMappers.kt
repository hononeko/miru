package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.ExcludedLibraryRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.LibraryBundleMembersTable
import app.hononeko.miru.persistence.table.LibrarySectionsTable
import app.hononeko.miru.persistence.table.LibrarySnapshotsTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.MediaServersTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.ServerExcludedLibrariesTable
import app.hononeko.miru.persistence.table.UserLibraryAccessTable
import app.hononeko.miru.persistence.table.UsersTable
import kotlinx.serialization.SerializationException
import org.jetbrains.exposed.v1.core.ColumnSet
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.ResultRow
import org.slf4j.LoggerFactory

private val rowMapperLogger = LoggerFactory.getLogger("app.hononeko.miru.persistence.repository.RowMappers")

fun playbackHistoryWithDimensions(): ColumnSet =
    PlaybackHistoryTable
        .join(HistoryDeviceDimTable, JoinType.INNER, PlaybackHistoryTable.deviceDimId, HistoryDeviceDimTable.id)
        .join(HistoryStreamProfileDimTable, JoinType.INNER, PlaybackHistoryTable.streamProfileDimId, HistoryStreamProfileDimTable.id)
        .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)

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
        allowSelfLinking = this[MediaServersTable.allowSelfLinking],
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
        trackingIgnored = this[UsersTable.trackingIgnored],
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
                providerGuid = this[ActiveSessionsTable.providerGuid],
                grandparentProviderGuid = this[ActiveSessionsTable.grandparentProviderGuid],
            ),
        initialViewOffsetMs = this[ActiveSessionsTable.initialViewOffsetMs],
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
        pausedAtMs = this[ActiveSessionsTable.pausedAtMs],
        missedPolls = this[ActiveSessionsTable.missedPolls],
    )

fun ResultRow.toPlaybackHistoryRecord(): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = this[PlaybackHistoryTable.id],
        serverId = this[PlaybackHistoryTable.serverId],
        userId = this[PlaybackHistoryTable.userId],
        externalImportKey = this[PlaybackHistoryTable.externalImportKey],
        media =
            MediaMetadataRecord(
                ratingKey = this[HistoryMediaDimTable.ratingKey],
                mediaType = this[HistoryMediaDimTable.mediaType],
                title = this[HistoryMediaDimTable.title],
                parentTitle = this[HistoryMediaDimTable.parentTitle],
                grandparentTitle = this[HistoryMediaDimTable.grandparentTitle],
                parentIndex = this[HistoryMediaDimTable.parentIndex],
                mediaIndex = this[HistoryMediaDimTable.mediaIndex],
                year = this[HistoryMediaDimTable.year],
                thumbPath = this[HistoryMediaDimTable.thumbPath],
                librarySectionKey = this[HistoryMediaDimTable.librarySectionKey],
                durationMs = this[HistoryMediaDimTable.durationMs],
            ),
        viewOffsetMs = this[PlaybackHistoryTable.viewOffsetMs],
        watchedDurationSec = this[PlaybackHistoryTable.watchedDurationSec],
        pausedDurationSec = this[PlaybackHistoryTable.pausedDurationSec],
        completionPercent = this[PlaybackHistoryTable.completionPercent],
        isWatched = this[PlaybackHistoryTable.isWatched],
        streamTech =
            StreamTechRecord(
                streamDecision = this[HistoryStreamProfileDimTable.streamDecision],
                videoDecision = this[HistoryStreamProfileDimTable.videoDecision],
                audioDecision = this[HistoryStreamProfileDimTable.audioDecision],
                hwTranscode = this[HistoryStreamProfileDimTable.hwTranscode],
                videoCodec = this[HistoryStreamProfileDimTable.videoCodec],
                audioCodec = this[HistoryStreamProfileDimTable.audioCodec],
                videoResolution = this[HistoryStreamProfileDimTable.videoResolution],
                bandwidthKbps = this[PlaybackHistoryTable.bandwidthKbps],
                transcodeVideoCodec = this[HistoryStreamProfileDimTable.transcodeVideoCodec],
                transcodeAudioCodec = this[HistoryStreamProfileDimTable.transcodeAudioCodec],
                container = this[HistoryStreamProfileDimTable.container],
                transcodeContainer = this[HistoryStreamProfileDimTable.transcodeContainer],
                subtitleDecision = this[HistoryStreamProfileDimTable.subtitleDecision],
                subtitleCodec = this[HistoryStreamProfileDimTable.subtitleCodec],
                transcodeVideoResolution = this[HistoryStreamProfileDimTable.transcodeVideoResolution],
                audioChannels = this[HistoryStreamProfileDimTable.audioChannels],
                transcodeAudioChannels = this[HistoryStreamProfileDimTable.transcodeAudioChannels],
                hdrToneMapped = this[HistoryStreamProfileDimTable.hdrToneMapped],
                serverTranscodeReasons = this[HistoryStreamProfileDimTable.serverTranscodeReasons],
            ),
        player =
            PlayerRecord(
                playerName = this[HistoryDeviceDimTable.playerName],
                playerPlatform = this[HistoryDeviceDimTable.playerPlatform],
                playerProduct = this[HistoryDeviceDimTable.playerProduct],
                playerMachineId = this[HistoryDeviceDimTable.playerMachineId],
                ipAddress = this[PlaybackHistoryTable.ipAddress],
                location = this[PlaybackHistoryTable.location],
            ),
        startedAtMs = this[PlaybackHistoryTable.startedAtMs],
        stoppedAtMs = this[PlaybackHistoryTable.stoppedAtMs],
        liveSessionKey = this[PlaybackHistoryTable.liveSessionKey],
        primaryTranscodeCause = this[HistoryStreamProfileDimTable.primaryTranscodeCause],
        transcodeCauses = this[HistoryStreamProfileDimTable.transcodeCauses],
    )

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

internal fun ResultRow.toExcludedLibraryRecord(): ExcludedLibraryRecord =
    ExcludedLibraryRecord(
        serverId = this[ServerExcludedLibrariesTable.serverId],
        sectionKey = this[ServerExcludedLibrariesTable.sectionKey],
        excludedAtMs = this[ServerExcludedLibrariesTable.excludedAtMs],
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
        providerGuid = this[MediaItemsCacheTable.providerGuid]?.trim()?.takeIf { it.isNotEmpty() },
        externalGuids = decodeStringListJson(this[MediaItemsCacheTable.externalGuidsJson]),
        grandparentProviderGuid = this[MediaItemsCacheTable.grandparentProviderGuid]?.trim()?.takeIf { it.isNotEmpty() },
        grandparentExternalGuids = decodeStringListJson(this[MediaItemsCacheTable.grandparentExternalGuidsJson]),
        parentIndex = this[MediaItemsCacheTable.parentIndex],
        mediaIndex = this[MediaItemsCacheTable.mediaIndex],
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

internal fun ResultRow.toUserLibraryAccessRecord(normalizedSectionKeys: Set<String>): UserLibraryAccessRecord {
    val serverId = this[UserLibraryAccessTable.serverId]
    val externalUserId = this[UserLibraryAccessTable.externalUserId]
    val allLibraries = this[UserLibraryAccessTable.allLibraries]
    val sectionKeys =
        when {
            allLibraries -> emptySet()
            normalizedSectionKeys.isNotEmpty() -> normalizedSectionKeys
            else -> decodeLegacySectionKeysJson(serverId, externalUserId, this[UserLibraryAccessTable.sectionKeysJson])
        }
    return UserLibraryAccessRecord(
        serverId = serverId,
        externalUserId = externalUserId,
        allLibraries = allLibraries,
        sectionKeys = sectionKeys,
        updatedAtMs = this[UserLibraryAccessTable.updatedAtMs],
    )
}

private fun decodeLegacySectionKeysJson(
    serverId: String,
    externalUserId: String,
    rawJson: String,
): Set<String> {
    val trimmed = rawJson.trim()
    if (trimmed.isEmpty() || trimmed == "[]") return emptySet()
    return try {
        MiruJson
            .decodeFromString<List<String>>(trimmed)
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    } catch (e: SerializationException) {
        rowMapperLogger.warn(
            "Malformed legacy section_keys_json for server '{}' user '{}': {}",
            serverId,
            externalUserId,
            e.message,
        )
        emptySet()
    } catch (e: IllegalArgumentException) {
        rowMapperLogger.warn(
            "Invalid legacy section_keys_json for server '{}' user '{}': {}",
            serverId,
            externalUserId,
            e.message,
        )
        emptySet()
    }
}

internal fun ResultRow.toLibraryBundleMemberRecord(): LibraryBundleMemberRecord =
    LibraryBundleMemberRecord(
        bundleId = this[LibraryBundleMembersTable.bundleId],
        serverId = this[LibraryBundleMembersTable.serverId],
        sectionKey = this[LibraryBundleMembersTable.sectionKey],
        createdAtMs = this[LibraryBundleMembersTable.createdAtMs],
    )
