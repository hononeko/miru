package app.hononeko.miru.importer

import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.CanonicalPlaceholderServerRequest
import app.hononeko.miru.importer.core.ImportPlayNormalizer
import app.hononeko.miru.importer.core.LegacyImportKeyResolver
import app.hononeko.miru.importer.core.moreConvertedCanonicalStreamTech
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import java.nio.file.Path

private const val TAUTULLI_SOURCE_NAME = "tautulli"
private const val SECONDS_TIMESTAMP_THRESHOLD = 10_000_000_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val DEFAULT_IMPORT_SERVER_MACHINE_ID = "tautulli-import"
private const val DRY_RUN_SERVER_ID = "dry-run-server"
internal const val MAX_TAUTULLI_GROUP_SIZE = 1_000

/**
 * Legacy Miru 1.x imports wrote `"tautulli:<refId>"` without `serverId`; resolve only for the
 * matching server so upgrades stay idempotent while a second Plex server never collides.
 */
internal val TAUTULLI_LEGACY_KEY_RESOLVER =
    LegacyImportKeyResolver { serverId, scopedKey ->
        val prefix = "tautulli:$serverId:"
        if (scopedKey.startsWith(prefix)) "tautulli:${scopedKey.removePrefix(prefix)}" else null
    }

/**
 * Anti-Corruption Layer importer translating Tautulli / PlexPy SQLite rows strictly into
 * persistence-free [CanonicalImportRecord] DTOs and delegating ingestion to
 * [CanonicalHistoryImportPort].
 */
class TautulliImporterService(
    private val importPort: CanonicalHistoryImportPort,
    private val fallbackBaseUrl: String = "http://localhost:32400",
    private val defaultWatchedThresholdPercent: Int = DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dataSource: TautulliDataSource = TautulliSqliteReader,
) : TautulliDirectImporter {
    private val logger = LoggerFactory.getLogger(TautulliImporterService::class.java)

    suspend fun import(file: Path): Either<MiruError, TautulliImportReport> =
        import(
            file = file,
            options = TautulliImportOptions(watchedThresholdPercent = defaultWatchedThresholdPercent),
        )

    @Suppress("LongMethod")
    override suspend fun import(
        file: Path,
        options: TautulliImportOptions,
        onProgress: (TautulliImportProgress) -> Unit,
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

                val serverId = resolveServerId(options).bind()
                val historyUsers = collectHistoryUserHints(session).bind()
                val discoveredUsers = collectCanonicalUsers(rawUsers, historyUsers, warnings).bind()

                var rowsReadSoFar = 0
                var parseMalformedSoFar = 0
                var importedSoFar = 0
                var upgradedSoFar = 0
                var skippedDuplicateSoFar = 0
                var skippedSemanticDuplicateSoFar = 0
                var lastProgressRowsRead = 0

                fun emitImportingProgress() {
                    onProgress(
                        TautulliImportProgress(
                            phase = TautulliImportPhase.IMPORTING_HISTORY,
                            rowsRead = rowsReadSoFar,
                            historyImported = importedSoFar,
                            historyUpgraded = upgradedSoFar,
                            historySkippedDuplicate = skippedDuplicateSoFar,
                            historySkippedSemanticDuplicate = skippedSemanticDuplicateSoFar,
                            malformedRows = malformedRows + parseMalformedSoFar,
                        ),
                    )
                }

                emitImportingProgress()

                val manifest =
                    CanonicalImportRecord.Manifest(
                        source = TAUTULLI_SOURCE_NAME,
                        exportedAtMs = nowMs,
                        sourceServerType = "plex",
                    )

                var historyRowsRead = 0
                val portResult =
                    importPort
                        .importStream(
                            manifest = manifest,
                            options =
                                CanonicalImportOptions(
                                    serverId = serverId,
                                    dryRun = options.dryRun,
                                    watchedThresholdPercent = thresholdPercent,
                                    batchSize = batchSize,
                                    legacyKeyResolver = TAUTULLI_LEGACY_KEY_RESOLVER,
                                    upgradeSparsePlays = options.upgradeSparsePlays,
                                    deduplicateCrossServer = options.deduplicateExistingPlays,
                                    deduplicateWithinImport = false,
                                    invalidateAfterImport = true,
                                    onBatchFlushed = { delta ->
                                        importedSoFar += delta.imported
                                        upgradedSoFar += delta.upgraded
                                        skippedDuplicateSoFar += delta.skippedDuplicate
                                        skippedSemanticDuplicateSoFar += delta.skippedSemanticDuplicate
                                        if (!options.dryRun) {
                                            logger.info(
                                                "Imported Tautulli history batch {} (batchSize={}, inserted={}, upgraded={}, skipped={})",
                                                delta.batchIndex,
                                                delta.batchSize,
                                                delta.imported,
                                                delta.upgraded,
                                                delta.skippedDuplicate,
                                            )
                                        }
                                        lastProgressRowsRead = rowsReadSoFar
                                        emitImportingProgress()
                                    },
                                ),
                        ) { writer ->
                            either {
                                for (user in discoveredUsers.values) {
                                    writer.emitUser(user).bind()
                                }

                                val currentGroup = mutableListOf<ValidatedHistoryRow>()
                                var currentGroupKey: String? = null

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
                                                val validated = validateHistoryRow(rawRow, warnings)
                                                if (validated == null) {
                                                    malformedRows++
                                                } else {
                                                    if (currentGroupKey != null && validated.sourcePlayId != currentGroupKey) {
                                                        writer.emitPlay(mergeGroupToCanonicalPlay(currentGroup)).bind()
                                                        currentGroup.clear()
                                                    }
                                                    ensure(currentGroup.size < MAX_TAUTULLI_GROUP_SIZE) {
                                                        MiruError.ValidationError(
                                                            message =
                                                                "Tautulli history group '${validated.sourcePlayId}' exceeds " +
                                                                    "maximum supported row count ($MAX_TAUTULLI_GROUP_SIZE)",
                                                        )
                                                    }
                                                    currentGroupKey = validated.sourcePlayId
                                                    currentGroup += validated
                                                }
                                            }
                                        }.bind()

                                historyRowsRead = streamSummary.historyRowsRead
                                rowsReadSoFar = streamSummary.historyRowsRead
                                malformedRows += streamSummary.malformedRows
                                parseMalformedSoFar = 0

                                if (currentGroup.isNotEmpty()) {
                                    writer.emitPlay(mergeGroupToCanonicalPlay(currentGroup)).bind()
                                    currentGroup.clear()
                                }
                            }
                        }.bind()

                for (portWarning in portResult.warnings) {
                    warnings.addBoundedWarning(portWarning)
                }
                val totalMalformed = malformedRows + portResult.malformedPlays

                logger.info(
                    "Tautulli import completed (dryRun={}, serverId={}, users={}, rowsRead={}, imported={}, upgraded={}, " +
                        "skipped={}, skippedSemantic={}, malformed={})",
                    options.dryRun,
                    serverId,
                    discoveredUsers.size,
                    historyRowsRead,
                    portResult.playsImported,
                    portResult.playsUpgraded,
                    portResult.playsSkippedDuplicate,
                    portResult.playsSkippedSemanticDuplicate,
                    totalMalformed,
                )

                val report =
                    TautulliImportReport(
                        dryRun = options.dryRun,
                        serverId = serverId,
                        usersDiscovered = discoveredUsers.size,
                        usersUpserted = portResult.usersUpserted,
                        historyRowsRead = historyRowsRead,
                        historyImported = portResult.playsImported,
                        historySkippedDuplicate = portResult.playsSkippedDuplicate,
                        malformedRows = totalMalformed,
                        warnings = warnings.take(MAX_TAUTULLI_IMPORT_WARNINGS),
                        historyUpgraded = portResult.playsUpgraded,
                        historySkippedSemanticDuplicate = portResult.playsSkippedSemanticDuplicate,
                    )
                onProgress(
                    TautulliImportProgress(
                        phase = TautulliImportPhase.DONE,
                        rowsRead = report.historyRowsRead,
                        historyImported = report.historyImported,
                        historyUpgraded = report.historyUpgraded,
                        historySkippedDuplicate = report.historySkippedDuplicate,
                        historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                        malformedRows = report.malformedRows,
                    ),
                )
                report
            }
        }

    private suspend fun resolveServerId(options: TautulliImportOptions): Either<MiruError, String> =
        either {
            val requestedServerId = options.serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedServerId != null) {
                val server =
                    importPort.findTargetServerById(requestedServerId).bind()
                        ?: raise(MiruError.NotFound("MediaServer", requestedServerId))
                return@either server.id
            }

            val servers = importPort.listTargetServers().bind()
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

            importPort
                .createPlaceholderServer(
                    CanonicalPlaceholderServerRequest(
                        name = "Tautulli Import",
                        serverType = "plex",
                        machineId = DEFAULT_IMPORT_SERVER_MACHINE_ID,
                        baseUrl = fallbackBaseUrl.ifBlank { "http://localhost:32400" },
                    ),
                ).bind()
                .id
        }

    companion object {
        /**
         * Translates a Tautulli SQLite database strictly into a canonical [CanonicalImportRecord]
         * list (Manifest + Users + Plays) without touching Miru persistence. Shared with golden-file
         * contract tests.
         */
        suspend fun translateToCanonical(
            file: Path,
            exportedAtMs: Long,
            dataSource: TautulliDataSource = TautulliSqliteReader,
            warnings: MutableList<String> = mutableListOf(),
        ): Either<MiruError, List<CanonicalImportRecord>> =
            either {
                dataSource.open(file).bind().use { session ->
                    val (rawUsers, _) = session.readUsers(warnings).bind()
                    val historyUsers = collectHistoryUserHints(session).bind()
                    val discoveredUsers = collectCanonicalUsers(rawUsers, historyUsers, warnings).bind()

                    val records = mutableListOf<CanonicalImportRecord>()
                    records +=
                        CanonicalImportRecord.Manifest(
                            source = TAUTULLI_SOURCE_NAME,
                            exportedAtMs = exportedAtMs,
                            sourceServerType = "plex",
                        )
                    records.addAll(discoveredUsers.values)

                    val currentGroup = mutableListOf<ValidatedHistoryRow>()
                    var currentGroupKey: String? = null

                    session
                        .streamHistoryGrouped(warnings = warnings) { rawRow ->
                            either {
                                val validated = validateHistoryRow(rawRow, warnings)
                                if (validated != null) {
                                    if (currentGroupKey != null && validated.sourcePlayId != currentGroupKey) {
                                        records += mergeGroupToCanonicalPlay(currentGroup)
                                        currentGroup.clear()
                                    }
                                    ensure(currentGroup.size < MAX_TAUTULLI_GROUP_SIZE) {
                                        MiruError.ValidationError(
                                            message =
                                                "Tautulli history group '${validated.sourcePlayId}' exceeds " +
                                                    "maximum supported row count ($MAX_TAUTULLI_GROUP_SIZE)",
                                        )
                                    }
                                    currentGroupKey = validated.sourcePlayId
                                    currentGroup += validated
                                }
                            }
                        }.bind()

                    if (currentGroup.isNotEmpty()) {
                        records += mergeGroupToCanonicalPlay(currentGroup)
                        currentGroup.clear()
                    }
                    records
                }
            }
    }
}

private data class TautulliHistoryUserHints(
    val lastSeenByExternalId: Map<String, Long>,
    val fallbackNameByExternalId: Map<String, String?>,
)

private data class ValidatedHistoryRow(
    val row: TautulliHistoryRow,
    val sourcePlayId: String,
    val externalUserId: String,
    val ratingKey: String,
    val title: String,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val pausedDurationSec: Int,
    val viewOffsetMs: Long,
    val durationMs: Long,
)

private suspend fun collectHistoryUserHints(
    session: TautulliDataSession,
): Either<MiruError.ValidationError, TautulliHistoryUserHints> =
    session.aggregateHistoryUsers().map { summaries ->
        val lastSeenByExternalId = linkedMapOf<String, Long>()
        val fallbackNameByExternalId = linkedMapOf<String, String?>()
        for (summary in summaries) {
            lastSeenByExternalId[summary.externalUserId] = summary.lastSeenAtMs
            fallbackNameByExternalId[summary.externalUserId] = summary.fallbackUsername
        }
        TautulliHistoryUserHints(
            lastSeenByExternalId = lastSeenByExternalId,
            fallbackNameByExternalId = fallbackNameByExternalId,
        )
    }

private fun validateHistoryRow(
    row: TautulliHistoryRow,
    warnings: MutableList<String>,
): ValidatedHistoryRow? {
    val ratingKey = boundField(row.ratingKey)
    val title = boundField(row.title) ?: boundField(row.fullTitle)
    if (ratingKey == null || title == null) {
        warnings.addBoundedWarning("Skipped Tautulli row id=${row.id}: missing rating_key or title")
        return null
    }

    val startedAtMs = normalizeTautulliEpochMs(row.started)
    if (startedAtMs <= 0L) {
        warnings.addBoundedWarning("Skipped Tautulli row id=${row.id}: invalid or missing started timestamp")
        return null
    }

    val rawStopped = row.stopped
    val stoppedAtMs =
        if (rawStopped == null || rawStopped <= 0L) {
            startedAtMs
        } else {
            normalizeTautulliEpochMs(rawStopped)
        }
    if (stoppedAtMs < startedAtMs) {
        warnings.addBoundedWarning("Skipped Tautulli row id=${row.id}: stopped timestamp precedes started timestamp")
        return null
    }

    val refId = row.referenceId?.takeIf { it > 0L } ?: row.id
    val externalUserId =
        boundField(row.userId)
            ?: boundField(row.user)
            ?: "unknown"

    val pausedSec = (row.pausedCounter ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    val viewOffsetMs = (row.viewOffset ?: 0L).coerceAtLeast(0L)
    val durationMs = (row.duration ?: 0L).coerceAtLeast(0L)

    return ValidatedHistoryRow(
        row = row,
        sourcePlayId = refId.toString(),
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

private fun collectCanonicalUsers(
    rawUsers: List<TautulliUserRow>,
    historyUsers: TautulliHistoryUserHints,
    warnings: MutableList<String>,
): Either<MiruError.ValidationError, Map<String, CanonicalImportRecord.User>> =
    either {
        ensure(rawUsers.size <= MAX_TAUTULLI_USERS) {
            MiruError.ValidationError(
                message = "Tautulli database exceeds maximum supported user count ($MAX_TAUTULLI_USERS)",
            )
        }
        val lastSeenByExternalId = historyUsers.lastSeenByExternalId
        ensure(lastSeenByExternalId.size <= MAX_TAUTULLI_USERS) {
            MiruError.ValidationError(
                message = "Tautulli database exceeds maximum supported history user count ($MAX_TAUTULLI_USERS)",
            )
        }
        val discovered = linkedMapOf<String, CanonicalImportRecord.User>()
        var skippedWithoutHistory = 0
        for (user in rawUsers) {
            val externalId =
                boundField(user.userId)
                    ?: boundField(user.username)
            if (externalId == null) {
                warnings.addBoundedWarning("Skipped Tautulli user without user_id or username")
                continue
            }
            val username =
                boundField(user.username)
                    ?: boundField(user.friendlyName)
                    ?: "user-$externalId"
            // Tautulli keeps users who no longer have access to the server (and its dummy "Local" account), and an offline
            // database cannot say who has access today. Import users only when their history needs them; the media
            // server's user sync adds everyone who currently has access.
            if (externalId !in lastSeenByExternalId) {
                skippedWithoutHistory++
                continue
            }
            discovered[externalId] =
                CanonicalImportRecord.User(
                    externalUserId = externalId,
                    username = username,
                    friendlyName = boundField(user.friendlyName),
                    email = boundField(user.email),
                    thumbUrl = boundField(user.thumb),
                    isAdmin = user.isAdmin,
                    lastSeenAtMs = lastSeenByExternalId[externalId],
                )
        }

        for ((externalUserId, fallbackUser) in historyUsers.fallbackNameByExternalId) {
            val boundedId = boundField(externalUserId) ?: continue
            if (boundedId !in discovered) {
                ensure(discovered.size < MAX_TAUTULLI_USERS) {
                    MiruError.ValidationError(
                        message = "Tautulli database exceeds maximum supported user count ($MAX_TAUTULLI_USERS)",
                    )
                }
                val fallbackName = boundField(fallbackUser) ?: "user-$boundedId"
                discovered[boundedId] =
                    CanonicalImportRecord.User(
                        externalUserId = boundedId,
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
        discovered
    }

private fun boundField(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty()) return null
    return if (trimmed.length > MAX_TAUTULLI_FIELD_LENGTH) {
        trimmed.substring(0, MAX_TAUTULLI_FIELD_LENGTH)
    } else {
        trimmed
    }
}

private fun mergeGroupToCanonicalPlay(group: List<ValidatedHistoryRow>): CanonicalImportRecord.Play {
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
    val hasWatchedStatusFlag = group.any { (it.row.watchedStatus ?: 0) >= 1 }

    var streamTech = mapTautulliStreamTech(group.first().row)
    for (idx in 1 until group.size) {
        streamTech = moreConvertedCanonicalStreamTech(streamTech, mapTautulliStreamTech(group[idx].row))
    }

    return CanonicalImportRecord.Play(
        sourcePlayId = latest.sourcePlayId,
        userExternalId = latest.externalUserId,
        userName = boundField(raw.user),
        media =
            CanonicalImportMedia(
                ratingKey = latest.ratingKey,
                mediaType = mediaType,
                title = latest.title,
                parentTitle = boundField(raw.parentTitle),
                grandparentTitle = boundField(raw.grandparentTitle),
                parentIndex = raw.parentMediaIndex,
                mediaIndex = raw.mediaIndex,
                year = raw.year,
                thumbPath = boundField(raw.thumb),
                librarySectionKey = boundField(raw.sectionId),
                durationMs = durationMs,
            ),
        player =
            CanonicalImportPlayer(
                playerName = boundField(raw.player),
                playerPlatform =
                    PlayerPlatformNormalizer.resolvePlatform(
                        platform = boundField(raw.platform),
                        platformVersion = boundField(raw.platformVersion),
                        product = boundField(raw.product),
                        title = boundField(raw.player),
                    ),
                playerPlatformVersion = boundField(raw.platformVersion),
                playerProduct = boundField(raw.product),
                playerMachineId = boundField(raw.machineId),
                ipAddress = boundField(raw.ipAddress),
                location = boundField(raw.location)?.lowercase(),
            ),
        streamTech = streamTech,
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        trackWatchedHint = hasWatchedStatusFlag,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )
}

private fun mapTautulliStreamTech(raw: TautulliHistoryRow): CanonicalImportStreamTech {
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
    return CanonicalImportStreamTech(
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

private fun normalizeTautulliEpochMs(raw: Long?): Long {
    if (raw == null || raw <= 0L) return 0L
    return if (raw < SECONDS_TIMESTAMP_THRESHOLD) raw * MILLIS_PER_SECOND else raw
}
