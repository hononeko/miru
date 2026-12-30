package app.hononeko.miru.importer.streamystats

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalExistingUserHint
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportResult
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.CanonicalImportTargetServer
import app.hononeko.miru.importer.core.CanonicalImportWriter
import app.hononeko.miru.importer.core.CanonicalPlaceholderServerRequest
import app.hononeko.miru.importer.core.ImportPlayNormalizer
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.MiruImportTargetServer
import app.hononeko.miru.importer.port.StreamystatsDirectImporter
import app.hononeko.miru.importer.port.StreamystatsExportInfoDto
import app.hononeko.miru.importer.port.StreamystatsImportOptions
import app.hononeko.miru.importer.port.StreamystatsImportPhase
import app.hononeko.miru.importer.port.StreamystatsImportProgress
import app.hononeko.miru.importer.port.StreamystatsImportReport
import app.hononeko.miru.importer.port.StreamystatsImportUserSummary
import app.hononeko.miru.importer.port.StreamystatsInspectResponse
import app.hononeko.miru.importer.port.StreamystatsSourceServerDto
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Locale

private const val MILLIS_PER_SECOND = 1_000L
private const val TICKS_PER_MILLISECOND = 10_000L
private const val BITS_PER_KILOBIT = 1_000L
private const val MAX_PERCENT = 100.0
private const val PROGRESS_ROW_INTERVAL = 250
private const val DRY_RUN_SERVER_ID = "dry-run-server"
private const val DEFAULT_JELLYFIN_PORT = 8096

/**
 * Anti-Corruption Layer importer translating Streamystats `/api/export/[serverId]` JSON backups
 * strictly into persistence-free [CanonicalImportRecord] DTOs and delegating ingestion to
 * [CanonicalHistoryImportPort].
 *
 * - Real measured sessions emit `external_import_key = "streamystats:<serverId>:<sessionId>"`
 *   (`PlayProvenanceTier.RICH_IMPORT`).
 * - Synthesized `isInferred = true` sessions are skipped by default (`includeInferred = false`).
 *   When explicitly enabled, they emit `isSynthesizedSparse = true` (`streamystats-inferred:...`),
 *   `hasMeasuredDuration = false`, and `watchedDurationSec = 0` so they stay `SPARSE_NATIVE` and
 *   never upgrade or outrank measured plays under ADR-005.
 * - `userMerges` is strictly read-only: already-remapped `userId` values feed non-destructive
 *   `ImportedUserWriter.upsertNonDestructive`, and `retiredUsers.size` is surfaced as a notice only.
 */
class StreamystatsImporterService(
    private val importPort: CanonicalHistoryImportPort,
    private val defaultWatchedThresholdPercent: Int = DEFAULT_STREAMYSTATS_WATCHED_THRESHOLD_PERCENT,
    private val defaultMinPlayDurationSeconds: Int = 0,
    private val maxUncompressedBytes: Long = DEFAULT_STREAMYSTATS_MAX_UPLOAD_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) : StreamystatsDirectImporter {
    private val logger = LoggerFactory.getLogger(StreamystatsImporterService::class.java)

    suspend fun import(file: Path): Either<MiruError, StreamystatsImportReport> =
        import(
            file = file,
            options = StreamystatsImportOptions(watchedThresholdPercent = defaultWatchedThresholdPercent),
        )

    override suspend fun inspect(file: Path): Either<MiruError, StreamystatsInspectResponse> =
        either {
            currentCoroutineContext().ensureActive()
            val stats = InspectScanStats()
            val envelope =
                StreamystatsBackupReader
                    .streamBackup(file = file, maxUncompressedBytes = maxUncompressedBytes) { row, _ ->
                        stats.record(row)
                        Either.Right(Unit)
                    }.bind()
            stats.recordMergedAccounts(envelope.userMerges.accounts.keys)

            val warnings = buildInspectWarnings(stats.inferredPlayCount, envelope.userMerges.retiredUsersCount)
            val jellyfinServers = listJellyfinTargetServers().bind()
            val suggestedServerId = suggestTargetJellyfinServerId(envelope.server.jellyfinSystemId, jellyfinServers)
            val miruTargetServers =
                jellyfinServers.map { server ->
                    MiruImportTargetServer(
                        id = server.id,
                        name = server.name,
                        serverType = server.serverType.lowercase(Locale.ROOT),
                        sparseNativePlayCount = importPort.countSparseNativePlays(server.id).bind(),
                    )
                }

            buildInspectResponse(envelope, stats, suggestedServerId, miruTargetServers, warnings)
        }

    override suspend fun import(
        file: Path,
        options: StreamystatsImportOptions,
        onProgress: (StreamystatsImportProgress) -> Unit,
    ): Either<MiruError, StreamystatsImportReport> =
        either {
            currentCoroutineContext().ensureActive()
            onProgress(StreamystatsImportProgress(phase = StreamystatsImportPhase.OPENING))

            val targetResolution = resolveInitialTargetServer(file, options).bind()
            val existingByCompactId = loadExistingUsersByCompactId(options, targetResolution).bind()
            val state =
                SessionImportState(
                    includeInferred = options.includeInferred,
                    existingByCompactId = existingByCompactId,
                    onProgress = onProgress,
                )
            state.emitProgress(StreamystatsImportPhase.IMPORTING_HISTORY)

            val portResult =
                importPort
                    .importStream(
                        manifest = buildManifest(targetResolution),
                        options = buildCanonicalOptions(targetResolution.serverId, options, state),
                    ) { writer ->
                        streamSessionsIntoWriter(file, state, writer)
                    }.bind()

            recordImportWarnings(options, state, portResult.warnings)
            val jellyfinServers = listJellyfinTargetServers().bind()
            val suggestedServerId = suggestTargetJellyfinServerId(state.capturedEnvelope.server.jellyfinSystemId, jellyfinServers)
            val report = buildImportReport(options, targetResolution.serverId, state, portResult, suggestedServerId)

            logImportCompletion(options, report, state.counters)
            state.emitDoneProgress(report)
            report
        }

    private suspend fun listJellyfinTargetServers(): Either<MiruError, List<CanonicalImportTargetServer>> =
        importPort
            .listTargetServers()
            .map { servers -> servers.filter { it.serverType.equals("jellyfin", ignoreCase = true) } }

    private suspend fun loadExistingUsersByCompactId(
        options: StreamystatsImportOptions,
        targetResolution: TargetServerResolution,
    ): Either<MiruError, Map<String, CanonicalExistingUserHint>> =
        either {
            val existingUsers =
                if (options.dryRun && targetResolution.isDryRunPlaceholder) {
                    emptyList()
                } else {
                    importPort.listExistingUsers(targetResolution.serverId).bind()
                }
            existingUsers.associateByTo(LinkedHashMap()) { normalizeJellyfinId(it.externalUserId) }
        }

    private fun buildManifest(targetResolution: TargetServerResolution): CanonicalImportRecord.Manifest =
        CanonicalImportRecord.Manifest(
            source = STREAMYSTATS_SOURCE_NAME,
            exportedAtMs = clock(),
            sourceVersion = targetResolution.exportVersion,
            sourceServerId = targetResolution.sourceServerId,
            sourceServerName = targetResolution.sourceServerName,
            sourceServerType = "jellyfin",
        )

    private fun buildCanonicalOptions(
        targetServerId: String,
        options: StreamystatsImportOptions,
        state: SessionImportState,
    ): CanonicalImportOptions =
        CanonicalImportOptions(
            serverId = targetServerId,
            dryRun = options.dryRun,
            watchedThresholdPercent = options.watchedThresholdPercent.coerceIn(1, 100),
            minPlayDurationSeconds = defaultMinPlayDurationSeconds.coerceAtLeast(0),
            batchSize = options.batchSize.coerceAtLeast(1),
            upgradeSparsePlays = options.upgradeSparsePlays,
            deduplicateCrossServer = options.deduplicateExistingPlays,
            deduplicateWithinImport = false,
            invalidateAfterImport = true,
            onBatchFlushed = { delta ->
                state.counters.recordFlushedBatch(delta.imported, delta.upgraded, delta.skippedDuplicate, delta.skippedSemanticDuplicate)
                state.lastReportedRows = state.counters.rowsRead
                state.emitProgress()
            },
        )

    private suspend fun streamSessionsIntoWriter(
        file: Path,
        state: SessionImportState,
        writer: CanonicalImportWriter,
    ): Either<MiruError, Unit> =
        either {
            state.capturedEnvelope =
                StreamystatsBackupReader
                    .streamBackup(file = file, maxUncompressedBytes = maxUncompressedBytes) { rawRow, envelope ->
                        either {
                            if (state.reportedTotal == null) {
                                state.reportedTotal = envelope.counts.sessions?.takeIf { it > 0L }?.toInt()
                            }
                            state.counters.rowsRead++
                            val mapped = processSessionRow(rawRow, envelope, state)
                            if (mapped != null) {
                                emitMappedSession(mapped, state, writer).bind()
                            }
                            if (state.counters.rowsRead - state.lastReportedRows >= PROGRESS_ROW_INTERVAL) {
                                state.lastReportedRows = state.counters.rowsRead
                                state.emitProgress()
                            }
                        }
                    }.bind()
        }

    private suspend fun emitMappedSession(
        mapped: MappedSession,
        state: SessionImportState,
        writer: CanonicalImportWriter,
    ): Either<MiruError, Unit> =
        either {
            if (state.emittedUserIds.add(mapped.user.externalUserId)) {
                ensure(state.emittedUserIds.size <= MAX_STREAMYSTATS_USERS) {
                    MiruError.ValidationError(
                        message = "Streamystats backup exceeds maximum supported user count ($MAX_STREAMYSTATS_USERS)",
                    )
                }
                writer.emitUser(mapped.user).bind()
            }
            writer.emitPlay(mapped.play).bind()
        }

    private fun recordImportWarnings(
        options: StreamystatsImportOptions,
        state: SessionImportState,
        portWarnings: List<String>,
    ) {
        if (state.capturedEnvelope.userMerges.retiredUsersCount > 0) {
            state.warnings.addStreamystatsWarning(
                "Streamystats backup includes ${state.capturedEnvelope.userMerges.retiredUsersCount} retired merged user(s). " +
                    "Miru preserved existing accounts and linked logins without merging them.",
            )
        }
        if (!options.includeInferred && state.counters.inferredSkipped > 0) {
            state.warnings.addStreamystatsWarning(
                "Skipped ${state.counters.inferredSkipped} inferred play(s) synthesized from Jellyfin played flags " +
                    "(enable 'Include inferred plays' only if you want them imported as sparse plays).",
            )
        }
        portWarnings.forEach { state.warnings.addStreamystatsWarning(it) }
    }

    private fun buildImportReport(
        options: StreamystatsImportOptions,
        targetServerId: String,
        state: SessionImportState,
        portResult: CanonicalImportResult,
        suggestedServerId: String?,
    ): StreamystatsImportReport {
        val envelope = state.capturedEnvelope
        val counters = state.counters
        return StreamystatsImportReport(
            dryRun = options.dryRun,
            serverId = targetServerId,
            sourceServerId = envelope.server.id ?: envelope.exportInfo.serverId,
            sourceServerName = envelope.server.name ?: envelope.exportInfo.serverName,
            jellyfinSystemId = envelope.server.jellyfinSystemId,
            suggestedMiruServerId = suggestedServerId,
            exportVersion = envelope.exportInfo.version,
            usersDiscovered = portResult.usersDiscovered,
            usersUpserted = portResult.usersUpserted,
            retiredMergedUsersCount = envelope.userMerges.retiredUsersCount,
            historyRowsRead = counters.rowsRead,
            historyImported = portResult.playsImported,
            historyUpgraded = portResult.playsUpgraded,
            historySkippedDuplicate = portResult.playsSkippedDuplicate,
            historySkippedSemanticDuplicate = portResult.playsSkippedSemanticDuplicate,
            historySkippedShort = portResult.playsSkippedShort,
            historySkippedUnsupportedMedia = portResult.playsSkippedUnsupportedMedia,
            inferredPlaysCount = counters.inferredCount,
            inferredPlaysSkipped = counters.inferredSkipped,
            inferredPlaysEmitted = counters.inferredEmitted,
            activeZeroDurationSkipped = counters.activeZeroDurationSkipped,
            malformedRows = counters.malformedRows + portResult.malformedPlays,
            userSummaries =
                portResult.userSummaries.map { summary ->
                    StreamystatsImportUserSummary(
                        userId = summary.userId,
                        externalUserId = summary.externalUserId,
                        username = summary.username,
                        linkedAccountId = summary.linkedAccountId,
                        playsRead = summary.playsRead,
                        playsImported = summary.playsImported,
                        playsUpgraded = summary.playsUpgraded,
                        playsSkippedExactDuplicate = summary.playsSkippedExactDuplicate,
                        playsSkippedSemanticDuplicate = summary.playsSkippedSemanticDuplicate,
                        playsSkippedShort = summary.playsSkippedShort,
                        playsSkippedUnsupportedMedia = summary.playsSkippedUnsupportedMedia,
                        malformedPlays = summary.malformedPlays,
                    )
                },
            warnings = state.warnings.take(MAX_STREAMYSTATS_IMPORT_WARNINGS),
        )
    }

    private fun logImportCompletion(
        options: StreamystatsImportOptions,
        report: StreamystatsImportReport,
        counters: ImportRunCounters,
    ) {
        logger.info(
            "Streamystats import completed (dryRun={}, serverId={}, users={}, rowsRead={}, imported={}, upgraded={}, " +
                "skippedDup={}, skippedSemantic={}, inferredCount={}, inferredSkipped={}, inferredEmitted={}, " +
                "activeZeroSkipped={}, malformed={})",
            options.dryRun,
            report.serverId,
            report.usersDiscovered,
            report.historyRowsRead,
            report.historyImported,
            report.historyUpgraded,
            report.historySkippedDuplicate,
            report.historySkippedSemanticDuplicate,
            counters.inferredCount,
            counters.inferredSkipped,
            counters.inferredEmitted,
            counters.activeZeroDurationSkipped,
            report.malformedRows,
        )
    }

    private data class TargetServerResolution(
        val serverId: String,
        val isDryRunPlaceholder: Boolean,
        val sourceServerId: String? = null,
        val sourceServerName: String? = null,
        val exportVersion: String? = null,
    )

    private suspend fun resolveInitialTargetServer(
        file: Path,
        options: StreamystatsImportOptions,
    ): Either<MiruError, TargetServerResolution> =
        either {
            val requestedId = options.serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedId != null) {
                val target =
                    importPort.findTargetServerById(requestedId).bind()
                        ?: raise(MiruError.NotFound("MediaServer", requestedId))
                ensure(target.serverType.equals("jellyfin", ignoreCase = true)) {
                    MiruError.ValidationError(
                        message =
                            "Streamystats backups can only be imported into Jellyfin servers " +
                                "(target '${target.name}' is '${target.serverType}')",
                        fieldErrors = mapOf("serverId" to "must reference a Jellyfin server"),
                    )
                }
                return@either TargetServerResolution(serverId = target.id, isDryRunPlaceholder = false)
            }

            // No explicit serverId: inspect metadata in a fast streaming pass so jellyfinSystemId matching works.
            val meta = inspect(file).bind()
            val jellyfinServers = listJellyfinTargetServers().bind()
            val suggested = suggestTargetJellyfinServerId(meta.server.jellyfinSystemId, jellyfinServers)
            if (suggested != null) {
                return@either TargetServerResolution(
                    serverId = suggested,
                    isDryRunPlaceholder = false,
                    sourceServerId = meta.server.id ?: meta.exportInfo.serverId,
                    sourceServerName = meta.server.name ?: meta.exportInfo.serverName,
                    exportVersion = meta.exportInfo.version,
                )
            }

            if (jellyfinServers.size > 1) {
                raise(
                    MiruError.ValidationError(
                        message =
                            "Multiple Jellyfin servers exist (${jellyfinServers.size}) and none matched " +
                                "jellyfinSystemId; specify serverId to select the import target",
                        fieldErrors = mapOf("serverId" to "required when target Jellyfin server is ambiguous"),
                    ),
                )
            }

            if (options.dryRun) {
                return@either TargetServerResolution(
                    serverId = DRY_RUN_SERVER_ID,
                    isDryRunPlaceholder = true,
                    sourceServerId = meta.server.id ?: meta.exportInfo.serverId,
                    sourceServerName = meta.server.name ?: meta.exportInfo.serverName,
                    exportVersion = meta.exportInfo.version,
                )
            }

            val machineId =
                boundStreamystatsField(meta.server.jellyfinSystemId)?.let(::normalizeJellyfinId)
                    ?: "streamystats-import:${boundStreamystatsField(meta.server.id) ?: "default"}"
            val created =
                importPort
                    .createPlaceholderServer(
                        CanonicalPlaceholderServerRequest(
                            name = boundStreamystatsField(meta.server.name) ?: "Streamystats Import",
                            serverType = "jellyfin",
                            machineId = machineId,
                            baseUrl = "http://localhost:$DEFAULT_JELLYFIN_PORT",
                        ),
                    ).bind()
            TargetServerResolution(
                serverId = created.id,
                isDryRunPlaceholder = false,
                sourceServerId = meta.server.id ?: meta.exportInfo.serverId,
                sourceServerName = meta.server.name ?: meta.exportInfo.serverName,
                exportVersion = meta.exportInfo.version,
            )
        }

    private class InspectScanStats {
        var totalSessionsScanned: Long = 0L
        var inferredPlayCount: Long = 0L
        var activeZeroDurationSkipped: Long = 0L
        val discoveredUserIds = LinkedHashSet<String>()

        fun record(row: StreamystatsRawSession) {
            totalSessionsScanned++
            if (row.isInferred) {
                inferredPlayCount++
            } else if (isActiveZeroDurationSession(row)) {
                activeZeroDurationSkipped++
            }
            val rawUserId = boundStreamystatsField(row.userId) ?: boundStreamystatsField(row.userServerId)
            if (rawUserId != null && discoveredUserIds.size < MAX_STREAMYSTATS_USERS) {
                discoveredUserIds += normalizeJellyfinId(rawUserId)
            }
        }

        fun recordMergedAccounts(accountIds: Iterable<String>) {
            for (accountId in accountIds) {
                if (discoveredUserIds.size < MAX_STREAMYSTATS_USERS) {
                    discoveredUserIds += normalizeJellyfinId(accountId)
                }
            }
        }
    }

    private class ImportRunCounters {
        var rowsRead: Int = 0
        var imported: Int = 0
        var upgraded: Int = 0
        var skippedDuplicate: Int = 0
        var skippedSemanticDuplicate: Int = 0
        var inferredCount: Int = 0
        var inferredSkipped: Int = 0
        var inferredEmitted: Int = 0
        var activeZeroDurationSkipped: Int = 0
        var malformedRows: Int = 0

        fun recordFlushedBatch(
            importedDelta: Int,
            upgradedDelta: Int,
            duplicateDelta: Int,
            semanticDelta: Int,
        ) {
            imported += importedDelta
            upgraded += upgradedDelta
            skippedDuplicate += duplicateDelta
            skippedSemanticDuplicate += semanticDelta
        }
    }

    private class SessionImportState(
        val includeInferred: Boolean,
        val existingByCompactId: Map<String, CanonicalExistingUserHint>,
        private val onProgress: (StreamystatsImportProgress) -> Unit,
    ) {
        val counters = ImportRunCounters()
        val emittedUserIds = LinkedHashSet<String>()
        val warnings = mutableListOf<String>()
        var lastReportedRows: Int = 0
        var reportedTotal: Int? = null
        var capturedEnvelope: StreamystatsBackupEnvelope = StreamystatsBackupEnvelope()

        fun emitProgress(phase: StreamystatsImportPhase = StreamystatsImportPhase.IMPORTING_HISTORY) {
            onProgress(
                StreamystatsImportProgress(
                    phase = phase,
                    rowsRead = counters.rowsRead,
                    totalRows = reportedTotal,
                    historyImported = counters.imported,
                    historyUpgraded = counters.upgraded,
                    historySkippedDuplicate = counters.skippedDuplicate,
                    historySkippedSemanticDuplicate = counters.skippedSemanticDuplicate,
                    inferredPlaysSkipped = counters.inferredSkipped,
                    activeZeroDurationSkipped = counters.activeZeroDurationSkipped,
                    malformedRows = counters.malformedRows,
                ),
            )
        }

        fun emitDoneProgress(report: StreamystatsImportReport) {
            onProgress(
                StreamystatsImportProgress(
                    phase = StreamystatsImportPhase.DONE,
                    rowsRead = report.historyRowsRead,
                    totalRows = report.historyRowsRead,
                    historyImported = report.historyImported,
                    historyUpgraded = report.historyUpgraded,
                    historySkippedDuplicate = report.historySkippedDuplicate,
                    historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                    inferredPlaysSkipped = report.inferredPlaysSkipped,
                    activeZeroDurationSkipped = report.activeZeroDurationSkipped,
                    malformedRows = report.malformedRows,
                ),
            )
        }
    }

    private data class MappedSession(
        val user: CanonicalImportRecord.User,
        val play: CanonicalImportRecord.Play,
    )

    private fun processSessionRow(
        rawRow: StreamystatsRawSession,
        envelope: StreamystatsBackupEnvelope,
        state: SessionImportState,
    ): MappedSession? {
        val counters = state.counters
        if (rawRow.isInferred) {
            counters.inferredCount++
            if (!state.includeInferred) {
                counters.inferredSkipped++
                return null
            }
        } else if (isActiveZeroDurationSession(rawRow)) {
            counters.activeZeroDurationSkipped++
            return null
        }

        val mapped =
            mapSessionToCanonical(
                row = rawRow,
                envelope = envelope,
                existingByCompactId = state.existingByCompactId,
                warnings = state.warnings,
            )
        if (mapped == null) {
            if (rawRow.isInferred) {
                counters.inferredSkipped++
            } else {
                counters.malformedRows++
            }
            return null
        }
        if (rawRow.isInferred) {
            counters.inferredEmitted++
        }
        return mapped
    }

    private fun buildInspectWarnings(
        inferredPlayCount: Long,
        retiredMergedUsersCount: Int,
    ): List<String> =
        mutableListOf<String>().apply {
            if (inferredPlayCount > 0L) {
                addStreamystatsWarning(
                    "Detected $inferredPlayCount inferred play(s) synthesized from Jellyfin played flags; " +
                        "they are skipped by default so unmeasured plays do not inflate history.",
                )
            }
            if (retiredMergedUsersCount > 0) {
                addStreamystatsWarning(
                    "Streamystats recorded $retiredMergedUsersCount retired merged user(s). " +
                        "Miru does not merge or mutate accounts automatically; sessions use Streamystats' remapped userId.",
                )
            }
        }

    private fun buildInspectResponse(
        envelope: StreamystatsBackupEnvelope,
        stats: InspectScanStats,
        suggestedServerId: String?,
        miruTargetServers: List<MiruImportTargetServer>,
        warnings: List<String>,
    ): StreamystatsInspectResponse =
        StreamystatsInspectResponse(
            exportInfo =
                StreamystatsExportInfoDto(
                    timestamp = envelope.exportInfo.timestamp,
                    serverName = envelope.exportInfo.serverName,
                    serverId = envelope.exportInfo.serverId,
                    version = envelope.exportInfo.version,
                    exportType = envelope.exportInfo.exportType,
                ),
            server =
                StreamystatsSourceServerDto(
                    id = envelope.server.id,
                    name = envelope.server.name,
                    version = envelope.server.version,
                    jellyfinSystemId = envelope.server.jellyfinSystemId,
                    excludedUserCount = envelope.server.excludedUserCount,
                    excludedLibraryCount = envelope.server.excludedLibraryCount,
                ),
            totalSessionsReported = envelope.counts.sessions,
            totalSessionsScanned = stats.totalSessionsScanned,
            inferredPlayCount = stats.inferredPlayCount,
            activeZeroDurationSkipped = stats.activeZeroDurationSkipped,
            userCount = stats.discoveredUserIds.size,
            retiredMergedUsersCount = envelope.userMerges.retiredUsersCount,
            suggestedMiruServerId = suggestedServerId,
            miruServers = miruTargetServers,
            warnings = warnings.take(MAX_STREAMYSTATS_IMPORT_WARNINGS),
        )

    companion object {
        /**
         * Translates a Streamystats JSON backup strictly into [CanonicalImportRecord] DTOs without
         * touching Miru persistence. Shared with unit and golden-file contract tests.
         */
        suspend fun translateToCanonical(
            file: Path,
            exportedAtMs: Long,
            includeInferred: Boolean = false,
            existingUsers: List<CanonicalExistingUserHint> = emptyList(),
            warnings: MutableList<String> = mutableListOf(),
        ): Either<MiruError, List<CanonicalImportRecord>> =
            either {
                val existingByCompactId =
                    existingUsers.associateByTo(LinkedHashMap()) { normalizeJellyfinId(it.externalUserId) }
                val users = LinkedHashMap<String, CanonicalImportRecord.User>()
                val plays = mutableListOf<CanonicalImportRecord.Play>()

                val envelope =
                    StreamystatsBackupReader.streamBackup(file) { rawRow, env ->
                        if (rawRow.isInferred && !includeInferred) {
                            return@streamBackup Either.Right(Unit)
                        }
                        if (!rawRow.isInferred && isActiveZeroDurationSession(rawRow)) {
                            return@streamBackup Either.Right(Unit)
                        }
                        val mapped =
                            mapSessionToCanonical(
                                row = rawRow,
                                envelope = env,
                                existingByCompactId = existingByCompactId,
                                warnings = warnings,
                            ) ?: return@streamBackup Either.Right(Unit)
                        val existing = users[mapped.user.externalUserId]
                        users[mapped.user.externalUserId] =
                            if (existing == null) {
                                mapped.user
                            } else {
                                existing.copy(
                                    lastSeenAtMs = listOfNotNull(existing.lastSeenAtMs, mapped.play.stoppedAtMs).maxOrNull(),
                                )
                            }
                        plays += mapped.play
                        Either.Right(Unit)
                    }.bind()

                buildList {
                    add(
                        CanonicalImportRecord.Manifest(
                            source = STREAMYSTATS_SOURCE_NAME,
                            exportedAtMs = exportedAtMs,
                            sourceVersion = envelope.exportInfo.version,
                            sourceServerId = envelope.server.id ?: envelope.exportInfo.serverId,
                            sourceServerName = envelope.server.name ?: envelope.exportInfo.serverName,
                            sourceServerType = "jellyfin",
                        ),
                    )
                    addAll(users.values)
                    addAll(plays)
                }
            }

        private fun mapSessionToCanonical(
            row: StreamystatsRawSession,
            envelope: StreamystatsBackupEnvelope,
            existingByCompactId: Map<String, CanonicalExistingUserHint>,
            warnings: MutableList<String>,
        ): MappedSession? {
            val sessionId = boundStreamystatsField(row.id)
            val itemId = boundStreamystatsField(row.itemId)
            val itemName = boundStreamystatsField(row.itemName)
            if (sessionId == null || itemId == null || itemName == null) {
                warnings.addStreamystatsWarning(
                    "Skipped Streamystats session id=${sessionId ?: "<missing>"}: missing id, itemId, or itemName",
                )
                return null
            }

            val timestamps = resolveTimestamps(row, sessionId, warnings) ?: return null
            val (externalUserId, userName) = resolveSessionUser(row, envelope, existingByCompactId)
            val rawItem = row.rawData
            val mediaType = mapJellyfinMediaType(rawItem?.type, row.seriesId, row.seriesName)
            val parentIndex = rawItem?.parentIndexNumber
            val durationMs = (row.runtimeTicks?.takeIf { it > 0L }?.div(TICKS_PER_MILLISECOND)) ?: 0L
            val viewOffsetMs = (row.positionTicks?.takeIf { it > 0L }?.div(TICKS_PER_MILLISECOND)) ?: 0L
            val externalGuids = MediaProviderGuid.fromJellyfinProviderIds(rawItem?.providerIds, mediaType = mediaType)
            val playDurationSec =
                if (row.isInferred) {
                    0
                } else {
                    (row.playDuration?.takeIf { it >= 0L } ?: 0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
            val user =
                CanonicalImportRecord.User(
                    externalUserId = externalUserId,
                    username = userName,
                    lastSeenAtMs = timestamps.stoppedAtMs,
                )
            val play =
                CanonicalImportRecord.Play(
                    sourcePlayId = sessionId,
                    userExternalId = externalUserId,
                    userName = userName,
                    media =
                        CanonicalImportMedia(
                            ratingKey = normalizeJellyfinId(itemId),
                            mediaType = mediaType,
                            title = itemName,
                            parentTitle = boundStreamystatsField(rawItem?.seasonName) ?: parentIndex?.let { "Season $it" },
                            grandparentTitle = boundStreamystatsField(row.seriesName),
                            parentIndex = parentIndex,
                            mediaIndex = rawItem?.indexNumber,
                            year = rawItem?.productionYear,
                            librarySectionKey = boundStreamystatsField(rawItem?.parentId)?.let(::normalizeJellyfinId),
                            durationMs = durationMs,
                            providerGuid = MediaProviderGuid.selectPrimary(externalGuids),
                            externalGuids = externalGuids,
                        ),
                    player = buildCanonicalPlayer(row),
                    streamTech = if (row.isInferred) CanonicalImportStreamTech() else mapStreamTech(row, mediaType),
                    viewOffsetMs = viewOffsetMs,
                    watchedDurationSec = playDurationSec,
                    pausedDurationSec = 0,
                    reportedCompletionPercent = row.percentComplete?.coerceIn(0.0, MAX_PERCENT),
                    reportedWatched = row.completed,
                    trackWatchedHint = row.completed == true,
                    hasMeasuredDuration = !row.isInferred && row.playDuration != null && row.playDuration > 0L,
                    isSynthesizedSparse = row.isInferred,
                    startedAtMs = timestamps.startedAtMs,
                    stoppedAtMs = timestamps.stoppedAtMs,
                )
            return MappedSession(user = user, play = play)
        }

        private fun resolveSessionUser(
            row: StreamystatsRawSession,
            envelope: StreamystatsBackupEnvelope,
            existingByCompactId: Map<String, CanonicalExistingUserHint>,
        ): Pair<String, String> {
            val rawUserId =
                boundStreamystatsField(row.userId)
                    ?: boundStreamystatsField(row.userServerId)
                    ?: "unknown"
            val compactUserId = normalizeJellyfinId(rawUserId)
            val externalUserId = existingByCompactId[compactUserId]?.externalUserId ?: compactUserId
            val userName =
                boundStreamystatsField(row.userName)
                    ?: envelope.userMerges.accounts[rawUserId]
                    ?: envelope.userMerges.accounts[compactUserId]
                    ?: "user-$externalUserId"
            return externalUserId to userName
        }

        private fun buildCanonicalPlayer(row: StreamystatsRawSession): CanonicalImportPlayer {
            val playerName = boundStreamystatsField(row.deviceName) ?: boundStreamystatsField(row.clientName)
            val playerProduct = boundStreamystatsField(row.clientName)
            return CanonicalImportPlayer(
                playerName = playerName,
                playerPlatform =
                    PlayerPlatformNormalizer.resolvePlatform(
                        platform = null,
                        device = boundStreamystatsField(row.deviceName),
                        product = playerProduct,
                        title = playerName,
                    ),
                playerPlatformVersion = boundStreamystatsField(row.applicationVersion),
                playerProduct = playerProduct,
                playerMachineId = boundStreamystatsField(row.deviceId),
                ipAddress = boundStreamystatsField(row.remoteEndPoint),
            )
        }
    }
}

private data class SessionTimestamps(
    val startedAtMs: Long,
    val stoppedAtMs: Long,
)

private fun resolveTimestamps(
    row: StreamystatsRawSession,
    sessionId: String,
    warnings: MutableList<String>,
): SessionTimestamps? {
    val startMs = parseIsoEpochMs(row.startTime)
    val endMs = parseIsoEpochMs(row.endTime)
    val lastActivityMs = parseIsoEpochMs(row.lastActivityDate)
    val playDurationMs = if (row.isInferred) 0L else (row.playDuration?.takeIf { it >= 0L } ?: 0L) * MILLIS_PER_SECOND

    val stoppedAtMs = endMs ?: lastActivityMs ?: startMs?.let { it + playDurationMs } ?: 0L
    val startedAtMs = startMs ?: if (stoppedAtMs > 0L) (stoppedAtMs - playDurationMs).coerceAtLeast(1L) else 0L

    if (startedAtMs <= 0L || stoppedAtMs <= 0L) {
        warnings.addStreamystatsWarning("Skipped Streamystats session id=$sessionId: missing or invalid timestamp")
        return null
    }
    if (stoppedAtMs < startedAtMs) {
        warnings.addStreamystatsWarning("Skipped Streamystats session id=$sessionId: endTime precedes startTime")
        return null
    }
    return SessionTimestamps(startedAtMs = startedAtMs, stoppedAtMs = stoppedAtMs)
}

private fun mapStreamTech(
    row: StreamystatsRawSession,
    mediaType: String,
): CanonicalImportStreamTech {
    val isTrack = mediaType == "track"
    val normalizedPlayMethod = ImportPlayNormalizer.normalizeDecisionOrNull(row.playMethod)
    val videoDecision =
        when (row.transcodingIsVideoDirect) {
            false -> "transcode"
            true -> if (normalizedPlayMethod == "direct_play") "direct_play" else "direct_stream"
            null -> null
        }
    val audioDecision =
        when (row.transcodingIsAudioDirect) {
            false -> "transcode"
            true -> if (normalizedPlayMethod == "direct_play") "direct_play" else "direct_stream"
            null -> null
        }
    val streamDecision =
        ImportPlayNormalizer.resolveStreamDecision(
            primaryDecision = row.playMethod,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            isTranscodeHint = row.isTranscoded,
        )
    val isVideoTranscode =
        ImportPlayNormalizer.isVideoTranscode(
            isTrack = isTrack,
            streamDecision = streamDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
        )
    val hwAccel = row.transcodingHardwareAccelerationType?.trim()?.takeIf { it.isNotEmpty() }
    val hwTranscode = isVideoTranscode && hwAccel != null && !hwAccel.equals("none", ignoreCase = true)
    val hdrToneMapped =
        ImportPlayNormalizer.isHdrToneMapped(
            isVideoTranscode = isVideoTranscode,
            sourceDynamicRange = row.videoRangeType,
            streamDynamicRange = null,
        )
    val bitrateBps = row.transcodingBitrate?.takeIf { it > 0L } ?: row.videoBitRate?.takeIf { it > 0L }
    val bandwidthKbps =
        bitrateBps
            ?.div(BITS_PER_KILOBIT)
            ?.coerceAtMost(Int.MAX_VALUE.toLong())
            ?.toInt()
            ?.takeIf { it > 0 }
    val serverTranscodeReasons =
        row.transcodeReasons.mapNotNull { it.trim().takeIf { token -> token.isNotEmpty() } }

    return CanonicalImportStreamTech(
        streamDecision = streamDecision,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        hwTranscode = hwTranscode,
        videoCodec = ImportPlayNormalizer.knownCodec(row.videoCodec, lowercase = true),
        audioCodec = ImportPlayNormalizer.knownCodec(row.audioCodec, lowercase = true),
        videoResolution = ImportPlayNormalizer.classifyResolution(row.resolutionWidth, row.resolutionHeight),
        transcodeVideoResolution =
            ImportPlayNormalizer
                .classifyResolution(row.transcodingWidth, row.transcodingHeight)
                ?.takeIf { videoDecision == "transcode" },
        bandwidthKbps = bandwidthKbps,
        transcodeVideoCodec =
            ImportPlayNormalizer.knownCodec(row.transcodingVideoCodec, lowercase = true)?.takeIf { videoDecision == "transcode" },
        transcodeAudioCodec =
            ImportPlayNormalizer.knownCodec(row.transcodingAudioCodec, lowercase = true)?.takeIf { audioDecision == "transcode" },
        transcodeContainer =
            ImportPlayNormalizer
                .knownCodec(row.transcodingContainer, lowercase = true)
                ?.takeIf { streamDecision != "direct_play" },
        audioChannels = row.audioChannels?.takeIf { it > 0 },
        transcodeAudioChannels = row.transcodingAudioChannels?.takeIf { it > 0 && audioDecision == "transcode" },
        hdrToneMapped = hdrToneMapped,
        serverTranscodeReasons = serverTranscodeReasons,
    )
}

private fun isActiveZeroDurationSession(row: StreamystatsRawSession): Boolean =
    row.isActive == true && (row.playDuration == null || row.playDuration <= 0L)

private fun mapJellyfinMediaType(
    rawItemType: String?,
    seriesId: String?,
    seriesName: String?,
): String {
    val normalized = rawItemType?.trim()?.lowercase(Locale.ROOT)
    return when (normalized) {
        "movie" -> "movie"
        "episode" -> "episode"
        "audio" -> "track"
        "tvchannel", "livetvchannel", "channel" -> "live_tv"
        null, "" -> if (!seriesId.isNullOrBlank() || !seriesName.isNullOrBlank()) "episode" else "movie"
        else -> normalized
    }
}

private fun suggestTargetJellyfinServerId(
    jellyfinSystemId: String?,
    jellyfinServers: List<CanonicalImportTargetServer>,
): String? {
    val normalizedSystemId = boundStreamystatsField(jellyfinSystemId)?.let(::normalizeJellyfinId)
    if (normalizedSystemId != null) {
        val exactMatches =
            jellyfinServers.filter { server ->
                normalizeJellyfinId(server.machineId) == normalizedSystemId
            }
        if (exactMatches.size == 1) {
            return exactMatches.first().id
        }
    }
    return if (jellyfinServers.size == 1) jellyfinServers.first().id else null
}

internal fun normalizeJellyfinId(raw: String): String =
    raw.trim().replace("-", "").lowercase(Locale.ROOT)

private fun parseIsoEpochMs(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val parsed =
        Either.catch { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
            ?: Either.catch { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()
    return parsed?.takeIf { it > 0L }
}
