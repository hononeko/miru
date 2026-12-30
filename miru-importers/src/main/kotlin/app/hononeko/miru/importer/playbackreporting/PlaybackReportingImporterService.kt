package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalExistingUserHint
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalMediaCacheHint
import app.hononeko.miru.importer.core.CanonicalPlaceholderServerRequest
import app.hononeko.miru.importer.core.MAX_CANONICAL_IMPORT_WARNINGS
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.DEFAULT_PLAYBACK_REPORTING_MIN_PLAY_DURATION_SECONDS
import app.hononeko.miru.importer.port.PlaybackReportingDirectImporter
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import app.hononeko.miru.importer.port.PlaybackReportingImportOptions
import app.hononeko.miru.importer.port.PlaybackReportingImportPhase
import app.hononeko.miru.importer.port.PlaybackReportingImportProgress
import app.hononeko.miru.importer.port.PlaybackReportingImportReport
import app.hononeko.miru.importer.port.PlaybackReportingUserSummaryDto
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId

private const val DRY_RUN_SERVER_ID = "dry-run-server"
private const val DEFAULT_IMPORT_SERVER_MACHINE_ID = "jellyfin-playback-reporting-import"
private const val MILLIS_PER_SECOND = 1_000L
private const val ENRICHMENT_BATCH_SIZE = 500
private const val PROGRESS_EMIT_INTERVAL = 500

/**
 * Anti-Corruption Layer importer translating Jellyfin Playback Reporting Plugin SQLite databases
 * (`playback_reporting.db`) and TSV backups (`PlaybackReportingBackup-*.tsv`, optionally `.gz`)
 * into canonical Miru history records with `media_items_cache` enrichment and user resolution.
 */
class PlaybackReportingImporterService(
    private val importPort: CanonicalHistoryImportPort,
    private val fallbackBaseUrl: String = "http://localhost:8096",
    private val defaultMinPlayDurationSeconds: Int = DEFAULT_PLAYBACK_REPORTING_MIN_PLAY_DURATION_SECONDS,
    private val maxUncompressedBytes: Long = DEFAULT_PLAYBACK_REPORTING_MAX_UPLOAD_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sqliteDataSource: PlaybackReportingDataSource = PlaybackReportingSqliteReader,
    private val tsvDataSource: PlaybackReportingDataSource = PlaybackReportingTsvReader,
) : PlaybackReportingDirectImporter {
    private val logger = LoggerFactory.getLogger(PlaybackReportingImporterService::class.java)

    @Suppress("LongMethod")
    override suspend fun import(
        file: Path,
        options: PlaybackReportingImportOptions,
        onProgress: (PlaybackReportingImportProgress) -> Unit,
    ): Either<MiruError, PlaybackReportingImportReport> =
        either {
            currentCoroutineContext().ensureActive()
            val zoneId =
                PlaybackReportingParsers.parseTimeZone(options.sourceTimezone).fold(
                    ifLeft = { message ->
                        raise(
                            MiruError.ValidationError(
                                message = message,
                                fieldErrors = mapOf("sourceTimezone" to message),
                            ),
                        )
                    },
                    ifRight = { it },
                )
            val normalizedTimezone = zoneId.id
            onProgress(PlaybackReportingImportProgress(phase = PlaybackReportingImportPhase.OPENING))

            var tempDecompressed: Path? = null
            try {
                val inputPath =
                    if (PlaybackReportingFormatDetector.isGzipFile(file)) {
                        val target =
                            withContext(Dispatchers.IO) {
                                Either.catch {
                                    Files.createTempFile("miru-playback-reporting-gz-", ".tmp")
                                }
                            }.mapLeft { ex ->
                                MiruError.InternalError(
                                    message = "Failed to create temporary decompression file: ${ex.message ?: "I/O error"}",
                                    cause = ex,
                                )
                            }.bind()
                                .also { tempDecompressed = it }
                        PlaybackReportingFormatDetector
                            .decompressGzipFile(
                                source = file,
                                destination = target,
                                maxUncompressedBytes = maxUncompressedBytes,
                            ).map {}.bind()
                        target
                    } else {
                        file
                    }

                val detectedFormat =
                    withContext(Dispatchers.IO) {
                        PlaybackReportingFormatDetector.detect(inputPath)
                    }.bind()
                val dataSource =
                    when (detectedFormat) {
                        PlaybackReportingFormat.SQLITE -> sqliteDataSource
                        PlaybackReportingFormat.TSV -> tsvDataSource
                    }

                val session = withContext(Dispatchers.IO) { dataSource.open(inputPath) }.bind()
                try {
                    executeSessionImport(
                        session = session,
                        detectedFormat = detectedFormat,
                        zoneId = zoneId,
                        normalizedTimezone = normalizedTimezone,
                        options = options,
                        onProgress = onProgress,
                    ).bind()
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        session.close()
                    }
                }
            } finally {
                tempDecompressed?.let { path ->
                    withContext(NonCancellable + Dispatchers.IO) {
                        Either.catch { Files.deleteIfExists(path) }.fold(ifLeft = {}, ifRight = {})
                    }
                }
            }
        }

    @Suppress("LongMethod")
    private suspend fun executeSessionImport(
        session: PlaybackReportingDataSession,
        detectedFormat: PlaybackReportingFormat,
        zoneId: ZoneId,
        normalizedTimezone: String,
        options: PlaybackReportingImportOptions,
        onProgress: (PlaybackReportingImportProgress) -> Unit,
    ): Either<MiruError, PlaybackReportingImportReport> =
        either {
            val warnings = mutableListOf<String>()
            val nowMs = clock()
            val thresholdPercent = options.watchedThresholdPercent.coerceIn(1, 100)
            val batchSize = options.batchSize.coerceAtLeast(1)

            val serverId = resolveServerId(options).bind()
            onProgress(PlaybackReportingImportProgress(phase = PlaybackReportingImportPhase.READING_USERS))

            val existingUsersByNormalizedId =
                if (serverId == DRY_RUN_SERVER_ID) {
                    emptyMap()
                } else {
                    importPort
                        .listExistingUsers(serverId)
                        .bind()
                        .mapNotNull { hint ->
                            PlaybackReportingParsers.normalizeJellyfinId(hint.externalUserId)?.let { it to hint }
                        }.toMap()
                }
            val resolvedServerExternalIds = existingUsersByNormalizedId.values.map { it.externalUserId }.toSet()

            var rowsReadSoFar = 0
            var parseMalformedSoFar = 0
            var rowValidationMalformed = 0
            var importedSoFar = 0
            var upgradedSoFar = 0
            var skippedDuplicateSoFar = 0
            var skippedSemanticDuplicateSoFar = 0
            var lastProgressRowsRead = 0

            fun emitProgress() {
                onProgress(
                    PlaybackReportingImportProgress(
                        phase = PlaybackReportingImportPhase.IMPORTING_HISTORY,
                        rowsRead = rowsReadSoFar,
                        historyImported = importedSoFar,
                        historyUpgraded = upgradedSoFar,
                        historySkippedDuplicate = skippedDuplicateSoFar,
                        historySkippedSemanticDuplicate = skippedSemanticDuplicateSoFar,
                        malformedRows = rowValidationMalformed + parseMalformedSoFar,
                    ),
                )
            }

            emitProgress()

            val manifest =
                CanonicalImportRecord.Manifest(
                    source = PLAYBACK_REPORTING_SOURCE_NAME,
                    exportedAtMs = nowMs,
                    sourceServerType = "jellyfin",
                )

            val occurrenceByBaseHash = HashMap<String, Int>()
            val emittedUsers = linkedSetOf<String>()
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
                                minPlayDurationSeconds = defaultMinPlayDurationSeconds.coerceAtLeast(0),
                                batchSize = batchSize,
                                upgradeSparsePlays = options.upgradeSparsePlays,
                                deduplicateCrossServer = options.deduplicateExistingPlays,
                                deduplicateWithinImport = false,
                                invalidateAfterImport = true,
                                onBatchFlushed = { delta ->
                                    importedSoFar += delta.imported
                                    upgradedSoFar += delta.upgraded
                                    skippedDuplicateSoFar += delta.skippedDuplicate
                                    skippedSemanticDuplicateSoFar += delta.skippedSemanticDuplicate
                                    lastProgressRowsRead = rowsReadSoFar
                                    emitProgress()
                                },
                            ),
                    ) { writer ->
                        either {
                            val pendingBatch = ArrayList<ValidatedPlaybackRow>(ENRICHMENT_BATCH_SIZE)

                            suspend fun flushPendingBatch(): Either<MiruError, Unit> =
                                either {
                                    if (pendingBatch.isEmpty()) return@either
                                    val hintsByRatingKey =
                                        if (serverId == DRY_RUN_SERVER_ID) {
                                            emptyMap()
                                        } else {
                                            val ratingKeys = pendingBatch.mapTo(LinkedHashSet()) { it.normalizedItemId }
                                            importPort.findCachedMediaHints(serverId, ratingKeys).bind()
                                        }
                                    for (item in pendingBatch) {
                                        if (emittedUsers.add(item.targetExternalUserId)) {
                                            ensure(emittedUsers.size <= MAX_PLAYBACK_REPORTING_USERS) {
                                                MiruError.ValidationError(
                                                    message =
                                                        "Playback Reporting import exceeds maximum supported user count " +
                                                            "($MAX_PLAYBACK_REPORTING_USERS)",
                                                )
                                            }
                                            writer
                                                .emitUser(
                                                    CanonicalImportRecord.User(
                                                        externalUserId = item.targetExternalUserId,
                                                        username = item.targetUsername,
                                                        isAdmin = item.existingUser?.isAdmin ?: false,
                                                        lastSeenAtMs = item.stoppedAtMs,
                                                    ),
                                                ).bind()
                                        }
                                        writer.emitPlay(buildCanonicalPlay(item, hintsByRatingKey[item.normalizedItemId])).bind()
                                    }
                                    pendingBatch.clear()
                                }

                            val summary =
                                session
                                    .streamRows(
                                        warnings = warnings,
                                        onRowProgress = { totalRead, parseMalformed ->
                                            rowsReadSoFar = totalRead
                                            parseMalformedSoFar = parseMalformed
                                            if (totalRead - lastProgressRowsRead >= PROGRESS_EMIT_INTERVAL) {
                                                lastProgressRowsRead = totalRead
                                                emitProgress()
                                            }
                                        },
                                    ) { rawRow ->
                                        either {
                                            val validated =
                                                validateAndParseRow(
                                                    row = rawRow,
                                                    zoneId = zoneId,
                                                    existingUsersByNormalizedId = existingUsersByNormalizedId,
                                                    occurrenceByBaseHash = occurrenceByBaseHash,
                                                    warnings = warnings,
                                                )
                                            if (validated == null) {
                                                rowValidationMalformed++
                                            } else {
                                                pendingBatch += validated
                                                if (pendingBatch.size >= ENRICHMENT_BATCH_SIZE) {
                                                    flushPendingBatch().bind()
                                                }
                                            }
                                        }
                                    }.bind()

                            flushPendingBatch().bind()
                            historyRowsRead = summary.rowsRead
                            rowsReadSoFar = summary.rowsRead
                            rowValidationMalformed += summary.malformedRows
                            parseMalformedSoFar = 0
                        }
                    }.bind()

            for (portWarning in portResult.warnings) {
                warnings.addBoundedPlaybackWarning(portWarning)
            }
            val totalMalformed = rowValidationMalformed + portResult.malformedPlays
            val userSummaries =
                portResult.userSummaries.map { summary ->
                    PlaybackReportingUserSummaryDto(
                        userId = summary.userId,
                        externalUserId = summary.externalUserId,
                        username = summary.username,
                        resolvedFromServer = summary.externalUserId in resolvedServerExternalIds,
                        playsRead = summary.playsRead,
                        playsImported = summary.playsImported,
                        playsUpgraded = summary.playsUpgraded,
                        playsSkippedExactDuplicate = summary.playsSkippedExactDuplicate,
                        playsSkippedSemanticDuplicate = summary.playsSkippedSemanticDuplicate,
                        playsSkippedShort = summary.playsSkippedShort,
                        playsSkippedUnsupportedMedia = summary.playsSkippedUnsupportedMedia,
                        malformedPlays = summary.malformedPlays,
                    )
                }

            logger.info(
                "Playback Reporting import completed (dryRun={}, serverId={}, format={}, tz={}, users={}, " +
                    "rowsRead={}, imported={}, upgraded={}, skipped={}, skippedSemantic={}, skippedShort={}, " +
                    "skippedUnsupported={}, malformed={})",
                options.dryRun,
                serverId,
                detectedFormat,
                normalizedTimezone,
                userSummaries.size,
                historyRowsRead,
                portResult.playsImported,
                portResult.playsUpgraded,
                portResult.playsSkippedDuplicate,
                portResult.playsSkippedSemanticDuplicate,
                portResult.playsSkippedShort,
                portResult.playsSkippedUnsupportedMedia,
                totalMalformed,
            )

            val report =
                PlaybackReportingImportReport(
                    dryRun = options.dryRun,
                    serverId = serverId,
                    format = detectedFormat,
                    sourceTimezone = normalizedTimezone,
                    usersDiscovered = portResult.usersDiscovered,
                    usersUpserted = portResult.usersUpserted,
                    historyRowsRead = historyRowsRead,
                    historyImported = portResult.playsImported,
                    historySkippedDuplicate = portResult.playsSkippedDuplicate,
                    malformedRows = totalMalformed,
                    warnings = warnings.take(MAX_CANONICAL_IMPORT_WARNINGS),
                    historyUpgraded = portResult.playsUpgraded,
                    historySkippedSemanticDuplicate = portResult.playsSkippedSemanticDuplicate,
                    historySkippedShort = portResult.playsSkippedShort,
                    historySkippedUnsupportedMedia = portResult.playsSkippedUnsupportedMedia,
                    userSummaries = userSummaries,
                )
            onProgress(
                PlaybackReportingImportProgress(
                    phase = PlaybackReportingImportPhase.DONE,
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

    private suspend fun resolveServerId(options: PlaybackReportingImportOptions): Either<MiruError, String> =
        either {
            val requestedServerId = options.serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedServerId != null) {
                val server =
                    importPort.findTargetServerById(requestedServerId).bind()
                        ?: raise(MiruError.NotFound("MediaServer", requestedServerId))
                ensure(server.serverType.equals("jellyfin", ignoreCase = true)) {
                    MiruError.ValidationError(
                        message = "Target server '${server.id}' is type '${server.serverType}', expected a Jellyfin server",
                        fieldErrors = mapOf("serverId" to "must reference a Jellyfin server"),
                    )
                }
                return@either server.id
            }

            val servers = importPort.listTargetServers().bind()
            val jellyfinServers = servers.filter { it.serverType.equals("jellyfin", ignoreCase = true) }
            if (jellyfinServers.size > 1) {
                raise(
                    MiruError.ValidationError(
                        message =
                            "Multiple Jellyfin servers exist (${jellyfinServers.size}); " +
                                "specify serverId to select the import target",
                        fieldErrors = mapOf("serverId" to "required when multiple Jellyfin servers are configured"),
                    ),
                )
            }
            jellyfinServers.firstOrNull()?.let { return@either it.id }

            if (options.dryRun) {
                return@either DRY_RUN_SERVER_ID
            }

            importPort
                .createPlaceholderServer(
                    CanonicalPlaceholderServerRequest(
                        name = "Jellyfin Playback Reporting Import",
                        serverType = "jellyfin",
                        machineId = DEFAULT_IMPORT_SERVER_MACHINE_ID,
                        baseUrl = fallbackBaseUrl.ifBlank { "http://localhost:8096" },
                    ),
                ).bind()
                .id
        }
}

private data class ValidatedPlaybackRow(
    val sourcePlayId: String,
    val targetExternalUserId: String,
    val targetUsername: String,
    val existingUser: CanonicalExistingUserHint?,
    val normalizedItemId: String,
    val media: ParsedPlaybackReportingMedia,
    val row: PlaybackReportingRow,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val playDurationSec: Int,
)

private fun validateAndParseRow(
    row: PlaybackReportingRow,
    zoneId: ZoneId,
    existingUsersByNormalizedId: Map<String, CanonicalExistingUserHint>,
    occurrenceByBaseHash: MutableMap<String, Int>,
    warnings: MutableList<String>,
): ValidatedPlaybackRow? {
    val rawDateCreated = row.dateCreated?.trim()?.takeIf { it.isNotEmpty() }
    val startedAtMs = PlaybackReportingParsers.parseDateCreatedToEpochMs(rawDateCreated, zoneId)
    if (rawDateCreated == null || startedAtMs == null) {
        warnings.addBoundedPlaybackWarning("Skipped row #${row.rowNumber}: invalid or missing DateCreated")
        return null
    }

    val normalizedUserId = PlaybackReportingParsers.normalizeJellyfinId(row.userId)
    if (normalizedUserId == null) {
        warnings.addBoundedPlaybackWarning("Skipped row #${row.rowNumber}: missing UserId")
        return null
    }

    val normalizedItemId = PlaybackReportingParsers.normalizeJellyfinId(row.itemId)
    if (normalizedItemId == null) {
        warnings.addBoundedPlaybackWarning("Skipped row #${row.rowNumber}: missing ItemId")
        return null
    }

    val media = PlaybackReportingParsers.parseMediaMetadata(row.itemType, row.itemName)
    if (media.title.isBlank()) {
        warnings.addBoundedPlaybackWarning("Skipped row #${row.rowNumber}: missing ItemName")
        return null
    }

    val durationLong = (row.playDurationSec ?: 0L).coerceIn(0L, Int.MAX_VALUE.toLong())
    val stoppedAtMs = startedAtMs + durationLong * MILLIS_PER_SECOND
    val baseHash =
        PlaybackReportingParsers.computeBaseSourcePlayId(
            rawDateCreated = rawDateCreated,
            normalizedUserId = normalizedUserId,
            normalizedItemId = normalizedItemId,
            playDurationSec = durationLong,
        )
    val occurrence = occurrenceByBaseHash[baseHash] ?: 0
    if (occurrence > 0 || occurrenceByBaseHash.size < MAX_PLAYBACK_REPORTING_DUPLICATE_KEYS) {
        occurrenceByBaseHash[baseHash] = occurrence + 1
    } else {
        warnings.addBoundedPlaybackWarning(
            "Duplicate-key tracking reached $MAX_PLAYBACK_REPORTING_DUPLICATE_KEYS unique entries; " +
                "subsequent exact duplicates inside this file will reuse their base hash",
        )
    }
    val sourcePlayId = PlaybackReportingParsers.withOccurrenceSuffix(baseHash, occurrence)

    val existingUser = existingUsersByNormalizedId[normalizedUserId]
    val targetExternalUserId = existingUser?.externalUserId ?: normalizedUserId
    val targetUsername = existingUser?.username ?: PlaybackReportingParsers.fallbackUsername(normalizedUserId)

    return ValidatedPlaybackRow(
        sourcePlayId = sourcePlayId,
        targetExternalUserId = targetExternalUserId,
        targetUsername = targetUsername,
        existingUser = existingUser,
        normalizedItemId = normalizedItemId,
        media = media,
        row = row,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        playDurationSec = durationLong.toInt(),
    )
}

private fun buildCanonicalPlay(
    item: ValidatedPlaybackRow,
    cacheHint: CanonicalMediaCacheHint?,
): CanonicalImportRecord.Play {
    val cachedDurationMs = cacheHint?.durationMs?.takeIf { it > 0L } ?: 0L
    val playedMs = item.playDurationSec.toLong() * MILLIS_PER_SECOND
    val viewOffsetMs = if (cachedDurationMs > 0L) playedMs.coerceAtMost(cachedDurationMs) else 0L

    return CanonicalImportRecord.Play(
        sourcePlayId = item.sourcePlayId,
        userExternalId = item.targetExternalUserId,
        userName = item.targetUsername,
        media =
            CanonicalImportMedia(
                ratingKey = item.normalizedItemId,
                mediaType = item.media.mediaType,
                title = item.media.title,
                grandparentTitle = item.media.grandparentTitle,
                parentIndex = cacheHint?.parentIndex ?: item.media.parentIndex,
                mediaIndex = cacheHint?.mediaIndex ?: item.media.mediaIndex,
                year = cacheHint?.year,
                thumbPath = cacheHint?.thumbPath,
                librarySectionKey = cacheHint?.sectionKey,
                durationMs = cachedDurationMs,
                providerGuid = cacheHint?.providerGuid,
                externalGuids = cacheHint?.externalGuids.orEmpty(),
                grandparentProviderGuid = cacheHint?.grandparentProviderGuid,
                grandparentExternalGuids = cacheHint?.grandparentExternalGuids.orEmpty(),
            ),
        player = PlaybackReportingParsers.parsePlayer(item.row.clientName, item.row.deviceName),
        streamTech = PlaybackReportingParsers.parsePlaybackMethod(item.row.playbackMethod),
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = item.playDurationSec,
        hasMeasuredDuration = true,
        startedAtMs = item.startedAtMs,
        stoppedAtMs = item.stoppedAtMs,
    )
}
