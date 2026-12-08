package app.hononeko.miru.importer

import app.hononeko.miru.persistence.model.classify
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.HistoryBatchImportSink
import app.hononeko.miru.importer.core.ImportPlayNormalizer
import app.hononeko.miru.importer.core.ImportedUserProfile
import app.hononeko.miru.importer.core.ImportedUserWriter
import app.hononeko.miru.importer.core.LegacyImportKeyResolver
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.session.moreConverted
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.UUID

private const val SECONDS_TIMESTAMP_THRESHOLD = 10_000_000_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val DEFAULT_IMPORT_SERVER_MACHINE_ID = "tautulli-import"
private const val DRY_RUN_SERVER_ID = "dry-run-server"

/**
 * Legacy Miru 1.x imports wrote `"tautulli:<refId>"` without `serverId`; resolve only for the
 * matching server so upgrades stay idempotent while a second Plex server never collides.
 */
private val TAUTULLI_LEGACY_KEY_RESOLVER =
    LegacyImportKeyResolver { serverId, scopedKey ->
        val prefix = "tautulli:$serverId:"
        if (scopedKey.startsWith(prefix)) "tautulli:${scopedKey.removePrefix(prefix)}" else null
    }

/**
 * Imports historical users and playback sessions from a Tautulli SQLite database into Miru using
 * bounded-memory streaming batches.
 */
class TautulliImporterService(
    private val mediaServerRepository: MediaServerRepository,
    userRepository: UserRepository,
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val fallbackBaseUrl: String = "http://localhost:32400",
    private val defaultWatchedThresholdPercent: Int = DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    /** Where the name of a person with a Miru account goes; without it, names go on media users only. */
    authAccountRepository: AuthAccountRepository? = null,
    /** Called after the import named an account, which signed-in sessions of that account cache. */
    onAccountProfileChanged: (accountId: String) -> Unit = {},
    /** Called after a non-dry-run import commits new plays (e.g. to invalidate persisted Wrapped snapshots). */
    private val onHistoryImported: suspend () -> Unit = {},
    private val dataSource: TautulliDataSource = TautulliSqliteReader,
) {
    private val logger = LoggerFactory.getLogger(TautulliImporterService::class.java)
    private val userWriter =
        ImportedUserWriter(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            idGenerator = idGenerator,
            onAccountProfileChanged = onAccountProfileChanged,
        )

    @Suppress("LongMethod")
    suspend fun import(
        file: Path,
        options: TautulliImportOptions = TautulliImportOptions(watchedThresholdPercent = defaultWatchedThresholdPercent),
        onProgress: (TautulliImportProgress) -> Unit = {},
    ): Either<MiruError, TautulliImportReport> =
        either {
            currentCoroutineContext().ensureActive()
            onProgress(TautulliImportProgress(phase = TautulliImportPhase.OPENING))

            dataSource.open(file).bind().use { session ->
                val warnings = mutableListOf<String>()
                val nowMs = clock()
                val thresholdPercent = options.watchedThresholdPercent.coerceIn(1, 100)
                val batchSize = options.batchSize.coerceAtLeast(1)

                currentCoroutineContext().ensureActive()
                onProgress(TautulliImportProgress(phase = TautulliImportPhase.READING_USERS))

                val (rawUsers, userMalformed) = session.readUsers(warnings).bind()
                var malformedRows = userMalformed

                val serverId = resolveServerId(options, nowMs).bind()

                val historyUsers = collectHistoryUserHints(session).bind()
                val discoveredUsers = collectUsers(rawUsers, historyUsers, warnings)
                val (userIdByExternalId, usersUpserted) =
                    upsertOrMapUsers(
                        dryRun = options.dryRun,
                        serverId = serverId,
                        users = discoveredUsers.values.toList(),
                        nowMs = nowMs,
                    ).bind()

                val historySink =
                    HistoryBatchImportSink(
                        playbackHistoryRepository = playbackHistoryRepository,
                        dryRun = options.dryRun,
                        batchSize = batchSize,
                        legacyKeyResolver = TAUTULLI_LEGACY_KEY_RESOLVER,
                        onBatchFlushed = { delta ->
                            if (!options.dryRun) {
                                logger.info(
                                    "Imported Tautulli history batch {} (batchSize={}, inserted={}, skipped={})",
                                    delta.batchIndex,
                                    delta.batchSize,
                                    delta.imported,
                                    delta.skippedDuplicate,
                                )
                            }
                        },
                    )
                val currentGroup = mutableListOf<ValidatedHistoryRow>()
                var currentGroupKey: String? = null
                var rowsReadSoFar = 0
                var parseMalformedSoFar = 0
                var lastProgressRowsRead = 0

                fun emitImportingProgress() {
                    onProgress(
                        TautulliImportProgress(
                            phase = TautulliImportPhase.IMPORTING_HISTORY,
                            rowsRead = rowsReadSoFar,
                            historyImported = historySink.importedCount,
                            historySkippedDuplicate = historySink.skippedDuplicateCount,
                            malformedRows = malformedRows + parseMalformedSoFar,
                        ),
                    )
                }

                emitImportingProgress()

                val streamSummary =
                    session
                        .streamHistoryGrouped(
                            warnings = warnings,
                            onRowProgress = { totalRead, parseMalformed ->
                                rowsReadSoFar = totalRead
                                parseMalformedSoFar = parseMalformed
                                if (totalRead - lastProgressRowsRead >= DEFAULT_TAUTULLI_BATCH_SIZE) {
                                    lastProgressRowsRead = totalRead
                                    emitImportingProgress()
                                }
                            },
                        ) { rawRow ->
                            either {
                                val validated = validateHistoryRow(rawRow, serverId, warnings)
                                if (validated == null) {
                                    malformedRows++
                                } else {
                                    if (currentGroupKey != null && validated.importKey != currentGroupKey) {
                                        val record =
                                            mergeGroup(
                                                group = currentGroup,
                                                serverId = serverId,
                                                userIdByExternalId = userIdByExternalId,
                                                watchedThresholdPercent = thresholdPercent,
                                            )
                                        currentGroup.clear()
                                        if (historySink.add(record).bind()) {
                                            lastProgressRowsRead = rowsReadSoFar
                                            emitImportingProgress()
                                        }
                                    }
                                    currentGroupKey = validated.importKey
                                    currentGroup += validated
                                }
                            }
                        }.bind()

                rowsReadSoFar = streamSummary.historyRowsRead
                malformedRows += streamSummary.malformedRows
                parseMalformedSoFar = 0

                var finalFlushed = false
                if (currentGroup.isNotEmpty()) {
                    finalFlushed =
                        historySink
                            .add(
                                mergeGroup(
                                    group = currentGroup,
                                    serverId = serverId,
                                    userIdByExternalId = userIdByExternalId,
                                    watchedThresholdPercent = thresholdPercent,
                                ),
                            ).bind()
                    currentGroup.clear()
                }
                if (historySink.flush().bind() != null || finalFlushed) {
                    emitImportingProgress()
                }

                if (!options.dryRun && historySink.importedCount > 0) {
                    onHistoryImported()
                }

                logger.info(
                    "Tautulli import completed (dryRun={}, serverId={}, users={}, rowsRead={}, imported={}, skipped={}, malformed={})",
                    options.dryRun,
                    serverId,
                    discoveredUsers.size,
                    streamSummary.historyRowsRead,
                    historySink.importedCount,
                    historySink.skippedDuplicateCount,
                    malformedRows,
                )

                val report =
                    TautulliImportReport(
                        dryRun = options.dryRun,
                        serverId = serverId,
                        usersDiscovered = discoveredUsers.size,
                        usersUpserted = usersUpserted,
                        historyRowsRead = streamSummary.historyRowsRead,
                        historyImported = historySink.importedCount,
                        historySkippedDuplicate = historySink.skippedDuplicateCount,
                        malformedRows = malformedRows,
                        warnings = warnings.take(MAX_TAUTULLI_IMPORT_WARNINGS),
                    )
                onProgress(
                    TautulliImportProgress(
                        phase = TautulliImportPhase.DONE,
                        rowsRead = report.historyRowsRead,
                        historyImported = report.historyImported,
                        historySkippedDuplicate = report.historySkippedDuplicate,
                        malformedRows = report.malformedRows,
                    ),
                )
                report
            }
        }

    private suspend fun collectHistoryUserHints(
        session: TautulliDataSession,
    ): Either<MiruError.ValidationError, HistoryUserHints> =
        session.aggregateHistoryUsers().map { summaries ->
            val lastSeenByExternalId = linkedMapOf<String, Long>()
            val fallbackNameByExternalId = linkedMapOf<String, String?>()
            for (summary in summaries) {
                lastSeenByExternalId[summary.externalUserId] = summary.lastSeenAtMs
                fallbackNameByExternalId[summary.externalUserId] = summary.fallbackUsername
            }
            HistoryUserHints(
                lastSeenByExternalId = lastSeenByExternalId,
                fallbackNameByExternalId = fallbackNameByExternalId,
            )
        }

    private suspend fun resolveServerId(
        options: TautulliImportOptions,
        nowMs: Long,
    ): Either<MiruError, String> =
        either {
            val requestedServerId = options.serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedServerId != null) {
                val server =
                    mediaServerRepository.findById(requestedServerId).bind()
                        ?: raise(MiruError.NotFound("MediaServer", requestedServerId))
                return@either server.id
            }

            val servers = mediaServerRepository.findAll().bind()
            val plexServers = servers.filter { it.serverType.equals("plex", ignoreCase = true) }
            if (plexServers.size > 1) {
                raise(
                    MiruError.ValidationError(
                        message =
                            "Multiple Plex servers exist (${plexServers.size}); specify serverId to select the import target",
                        fieldErrors = mapOf("serverId" to "required when multiple Plex servers are configured"),
                    ),
                )
            }
            val preferred =
                plexServers.firstOrNull()
                    ?: when (servers.size) {
                        0 -> null
                        1 -> servers.first()
                        else ->
                            raise(
                                MiruError.ValidationError(
                                    message =
                                        "Multiple media servers exist (${servers.size}); specify serverId to select the import target",
                                    fieldErrors = mapOf("serverId" to "required when multiple media servers are configured"),
                                ),
                            )
                    }
            if (preferred != null) {
                return@either preferred.id
            }

            if (options.dryRun) {
                return@either DRY_RUN_SERVER_ID
            }

            val created =
                mediaServerRepository
                    .upsert(
                        MediaServerRecord(
                            id = idGenerator(),
                            name = "Tautulli Import",
                            serverType = "plex",
                            machineId = DEFAULT_IMPORT_SERVER_MACHINE_ID,
                            baseUrl = fallbackBaseUrl.ifBlank { "http://localhost:32400" },
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()
            created.id
        }

    private data class HistoryUserHints(
        val lastSeenByExternalId: Map<String, Long>,
        val fallbackNameByExternalId: Map<String, String?>,
    )

    private data class ValidatedHistoryRow(
        val row: TautulliHistoryRow,
        val importKey: String,
        val externalUserId: String,
        val ratingKey: String,
        val title: String,
        val startedAtMs: Long,
        val stoppedAtMs: Long,
        val pausedDurationSec: Int,
        val viewOffsetMs: Long,
        val durationMs: Long,
    )

    private fun validateHistoryRow(
        row: TautulliHistoryRow,
        serverId: String,
        warnings: MutableList<String>,
    ): ValidatedHistoryRow? {
        val ratingKey = row.ratingKey?.trim()?.takeIf { it.isNotEmpty() }
        val title = row.title?.trim()?.takeIf { it.isNotEmpty() } ?: row.fullTitle?.trim()?.takeIf { it.isNotEmpty() }
        if (ratingKey == null || title == null) {
            warnings.addBoundedWarning("Skipped Tautulli row id=${row.id}: missing rating_key or title")
            return null
        }

        val startedAtMs = normalizeEpochMs(row.started)
        if (startedAtMs <= 0L) {
            warnings.addBoundedWarning("Skipped Tautulli row id=${row.id}: invalid or missing started timestamp")
            return null
        }

        val rawStopped = row.stopped
        val stoppedAtMs =
            if (rawStopped == null || rawStopped <= 0L) {
                startedAtMs
            } else {
                normalizeEpochMs(rawStopped)
            }
        if (stoppedAtMs < startedAtMs) {
            warnings.addBoundedWarning("Skipped Tautulli row id=${row.id}: stopped timestamp precedes started timestamp")
            return null
        }

        val refId = row.referenceId?.takeIf { it > 0L } ?: row.id
        val externalUserId =
            row.userId?.trim()?.takeIf { it.isNotEmpty() }
                ?: row.user?.trim()?.takeIf { it.isNotEmpty() }
                ?: "unknown"

        val pausedSec = (row.pausedCounter ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val viewOffsetMs = (row.viewOffset ?: 0L).coerceAtLeast(0L)
        val durationMs = (row.duration ?: 0L).coerceAtLeast(0L)

        return ValidatedHistoryRow(
            row = row,
            importKey = "tautulli:$serverId:$refId",
            externalUserId = externalUserId,
            ratingKey = ratingKey,
            title = title,
            startedAtMs = startedAtMs,
            stoppedAtMs = stoppedAtMs,
            pausedDurationSec = pausedSec,
            viewOffsetMs = viewOffsetMs,
            durationMs = durationMs,
        )
    }

    private fun collectUsers(
        rawUsers: List<TautulliUserRow>,
        historyUsers: HistoryUserHints,
        warnings: MutableList<String>,
    ): Map<String, ImportedUserProfile> {
        val lastSeenByExternalId = historyUsers.lastSeenByExternalId
        val discovered = linkedMapOf<String, ImportedUserProfile>()
        var skippedWithoutHistory = 0
        for (user in rawUsers) {
            val externalId =
                user.userId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: user.username?.trim()?.takeIf { it.isNotEmpty() }
            if (externalId == null) {
                warnings.addBoundedWarning("Skipped Tautulli user without user_id or username")
                continue
            }
            val username =
                user.username?.trim()?.takeIf { it.isNotEmpty() }
                    ?: user.friendlyName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "user-$externalId"
            // Tautulli keeps users who no longer have access to the server (and its dummy "Local" account), and an offline
            // database cannot say who has access today. Import users only when their history needs them; the media
            // server's user sync adds everyone who currently has access.
            if (externalId !in lastSeenByExternalId) {
                skippedWithoutHistory++
                continue
            }
            discovered[externalId] =
                ImportedUserProfile(
                    externalUserId = externalId,
                    username = username,
                    friendlyName = user.friendlyName?.trim()?.takeIf { it.isNotEmpty() },
                    email = user.email?.trim()?.takeIf { it.isNotEmpty() },
                    thumbUrl = user.thumb?.trim()?.takeIf { it.isNotEmpty() },
                    isAdmin = user.isAdmin,
                    lastSeenAtMs = lastSeenByExternalId[externalId],
                )
        }

        for ((externalUserId, fallbackUser) in historyUsers.fallbackNameByExternalId) {
            if (externalUserId !in discovered) {
                val fallbackName = fallbackUser ?: "user-$externalUserId"
                discovered[externalUserId] =
                    ImportedUserProfile(
                        externalUserId = externalUserId,
                        username = fallbackName,
                        friendlyName = null,
                        email = null,
                        thumbUrl = null,
                        isAdmin = false,
                        lastSeenAtMs = lastSeenByExternalId[externalUserId],
                    )
            }
        }
        if (skippedWithoutHistory > 0) {
            warnings.addBoundedWarning(
                "Skipped $skippedWithoutHistory Tautulli user(s) with no playback history; " +
                    "the media server's user sync adds the ones who still have access",
            )
        }
        return discovered
    }

    private suspend fun upsertOrMapUsers(
        dryRun: Boolean,
        serverId: String,
        users: List<ImportedUserProfile>,
        nowMs: Long,
    ): Either<MiruError, Pair<Map<String, String>, Int>> =
        either {
            val idMap = linkedMapOf<String, String>()
            if (dryRun) {
                for (user in users) {
                    idMap[user.externalUserId] = "dry-run-user-${user.externalUserId}"
                }
                return@either idMap to 0
            }

            var upserted = 0
            for (user in users) {
                currentCoroutineContext().ensureActive()
                val saved = userWriter.upsertNonDestructive(serverId = serverId, profile = user, nowMs = nowMs).bind()
                idMap[user.externalUserId] = saved.id
                upserted++
            }
            idMap to upserted
        }

    private fun mergeGroup(
        group: List<ValidatedHistoryRow>,
        serverId: String,
        userIdByExternalId: Map<String, String>,
        watchedThresholdPercent: Int,
    ): PlaybackHistoryRecord {
        val latest = group.last()
        val startedAtMs = group.minOf { it.startedAtMs }
        val stoppedAtMs = group.maxOf { it.stoppedAtMs }
        val pausedDurationSec = group.sumOf { it.pausedDurationSec.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val viewOffsetMs = group.maxOf { it.viewOffsetMs }
        val durationMs = latest.durationMs.takeIf { it > 0L } ?: group.lastOrNull { it.durationMs > 0L }?.durationMs ?: 0L

        val watchedDurationSec =
            group
                .sumOf { item ->
                    (((item.stoppedAtMs - item.startedAtMs) / MILLIS_PER_SECOND) - item.pausedDurationSec.toLong())
                        .coerceAtLeast(0L)
                }.coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        val raw = latest.row
        val mediaType = raw.mediaType?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "unknown"
        val isTrack = mediaType == "track"
        val hasWatchedStatusFlag = group.any { (it.row.watchedStatus ?: 0) >= 1 }
        val effectiveViewOffsetMs =
            ImportPlayNormalizer.effectiveViewOffsetMs(
                isTrack = isTrack,
                durationMs = durationMs,
                viewOffsetMs = viewOffsetMs,
                watchedDurationSec = watchedDurationSec,
                hasWatchedFlag = hasWatchedStatusFlag,
            )
        val completionPercent =
            ImportPlayNormalizer.completionPercent(
                effectiveViewOffsetMs = effectiveViewOffsetMs,
                durationMs = durationMs,
            )
        val isWatched =
            completionPercent >= watchedThresholdPercent.toDouble() ||
                (isTrack && hasWatchedStatusFlag)

        var streamTech = mapStreamTech(group.first().row)
        for (idx in 1 until group.size) {
            streamTech = moreConverted(streamTech, mapStreamTech(group[idx].row))
        }
        val classification = TranscodeCauseClassifier.classify(streamTech, mediaType)
        val miruUserId = userIdByExternalId.getValue(latest.externalUserId)

        return PlaybackHistoryRecord(
            id = idGenerator(),
            serverId = serverId,
            userId = miruUserId,
            externalImportKey = latest.importKey,
            media =
                MediaMetadataRecord(
                    ratingKey = latest.ratingKey,
                    mediaType = mediaType,
                    title = latest.title,
                    parentTitle = raw.parentTitle,
                    grandparentTitle = raw.grandparentTitle,
                    parentIndex = raw.parentMediaIndex,
                    mediaIndex = raw.mediaIndex,
                    year = raw.year,
                    thumbPath = raw.thumb,
                    librarySectionKey = raw.sectionId,
                    durationMs = durationMs,
                ),
            viewOffsetMs = viewOffsetMs,
            watchedDurationSec = watchedDurationSec,
            pausedDurationSec = pausedDurationSec,
            completionPercent = completionPercent,
            isWatched = isWatched,
            streamTech = streamTech,
            player =
                PlayerRecord(
                    playerName = raw.player,
                    playerPlatform =
                        PlayerPlatformNormalizer.resolvePlatform(
                            platform = raw.platform,
                            platformVersion = raw.platformVersion,
                            product = raw.product,
                            title = raw.player,
                        ),
                    playerProduct = raw.product,
                    playerMachineId = raw.machineId,
                    ipAddress = raw.ipAddress,
                    location = raw.location?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
                ),
            startedAtMs = startedAtMs,
            stoppedAtMs = stoppedAtMs,
            primaryTranscodeCause = classification.primaryCode,
            transcodeCauses = classification.serializedCauses,
        )
    }

    private fun mapStreamTech(raw: TautulliHistoryRow): StreamTechRecord {
        val isTrack = raw.mediaType?.trim()?.equals("track", ignoreCase = true) == true
        val videoDecision = ImportPlayNormalizer.normalizeDecisionOrNull(raw.videoDecision)
        val audioDecision = ImportPlayNormalizer.normalizeDecisionOrNull(raw.audioDecision)
        val streamDecision =
            ImportPlayNormalizer.resolveStreamDecision(
                primaryDecision = raw.transcodeDecision,
                videoDecision = videoDecision,
                audioDecision = audioDecision,
            )
        val isVideoTranscode =
            ImportPlayNormalizer.isVideoTranscode(
                isTrack = isTrack,
                streamDecision = streamDecision,
                videoDecision = videoDecision,
                audioDecision = audioDecision,
            )
        val hwTranscode = isVideoTranscode && (raw.transcodeHwDecoding == 1 || raw.transcodeHwEncoding == 1)
        val hdrToneMapped =
            ImportPlayNormalizer.isHdrToneMapped(
                isVideoTranscode = isVideoTranscode,
                sourceDynamicRange = raw.videoDynamicRange,
                streamDynamicRange = raw.streamVideoDynamicRange,
            )
        return StreamTechRecord(
            streamDecision = streamDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            hwTranscode = hwTranscode,
            // Do not fall back to the output stream codec for a stream that was transcoded.
            videoCodec =
                ImportPlayNormalizer.knownCodec(raw.videoCodec)
                    ?: ImportPlayNormalizer.knownCodec(raw.streamVideoCodec)?.takeIf { videoDecision != "transcode" },
            audioCodec =
                ImportPlayNormalizer.knownCodec(raw.audioCodec)
                    ?: ImportPlayNormalizer.knownCodec(raw.streamAudioCodec)?.takeIf { audioDecision != "transcode" },
            videoResolution = raw.videoResolution ?: raw.streamVideoResolution?.takeIf { videoDecision != "transcode" },
            transcodeVideoResolution = raw.streamVideoResolution?.takeIf { videoDecision == "transcode" },
            bandwidthKbps = raw.bandwidth ?: raw.bitrate,
            // Tautulli's transcode_* columns mirror Plex's transcode session; stream_* describe what
            // reached the player and fill in for databases without them.
            transcodeVideoCodec =
                (ImportPlayNormalizer.knownCodec(raw.transcodeVideoCodec) ?: ImportPlayNormalizer.knownCodec(raw.streamVideoCodec))
                    ?.takeIf { videoDecision == "transcode" },
            transcodeAudioCodec =
                (ImportPlayNormalizer.knownCodec(raw.transcodeAudioCodec) ?: ImportPlayNormalizer.knownCodec(raw.streamAudioCodec))
                    ?.takeIf { audioDecision == "transcode" },
            container = ImportPlayNormalizer.knownCodec(raw.container),
            transcodeContainer =
                (ImportPlayNormalizer.knownCodec(raw.transcodeContainer) ?: ImportPlayNormalizer.knownCodec(raw.streamContainer))
                    ?.takeIf { streamDecision != "direct_play" },
            subtitleDecision = raw.streamSubtitleDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
            subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(raw.streamSubtitleCodec ?: raw.subtitleCodec),
            audioChannels = raw.audioChannels?.takeIf { it > 0 },
            transcodeAudioChannels = raw.streamAudioChannels?.takeIf { it > 0 && audioDecision == "transcode" },
            hdrToneMapped = hdrToneMapped,
        )
    }

    private fun normalizeEpochMs(raw: Long?): Long {
        if (raw == null || raw <= 0L) return 0L
        return if (raw < SECONDS_TIMESTAMP_THRESHOLD) raw * MILLIS_PER_SECOND else raw
    }
}
