package app.hononeko.miru.importer.jellystat

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportTargetServer
import app.hononeko.miru.importer.core.CanonicalPlaceholderServerRequest
import app.hononeko.miru.importer.port.DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES
import app.hononeko.miru.importer.port.DEFAULT_JELLYSTAT_MIN_PLAY_DURATION_SECONDS
import app.hononeko.miru.importer.port.DEFAULT_JELLYSTAT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.JellystatDirectImporter
import app.hononeko.miru.importer.port.JellystatImportOptions
import app.hononeko.miru.importer.port.JellystatImportPhase
import app.hononeko.miru.importer.port.JellystatImportProgress
import app.hononeko.miru.importer.port.JellystatImportReport
import app.hononeko.miru.importer.port.JellystatImportUserReport
import app.hononeko.miru.importer.port.MAX_JELLYSTAT_IMPORT_WARNINGS
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.nio.file.Path

private const val JELLYSTAT_SOURCE_NAME = "jellystat"
private const val DEFAULT_IMPORT_SERVER_MACHINE_ID = "jellystat-import"
private const val DRY_RUN_SERVER_ID = "dry-run-server"
private const val PROGRESS_ROW_INTERVAL = 250

/**
 * Two-pass streaming importer translating Jellystat built-in backups (`.jsonl`, legacy `.json`,
 * optionally `.gz`) strictly into persistence-free [CanonicalImportRecord] DTOs and delegating
 * ingestion to [CanonicalHistoryImportPort].
 */
@Suppress("LongParameterList")
class JellystatImporterService(
    private val importPort: CanonicalHistoryImportPort,
    private val fallbackBaseUrl: String = "http://localhost:8096",
    private val defaultWatchedThresholdPercent: Int = DEFAULT_JELLYSTAT_WATCHED_THRESHOLD_PERCENT,
    private val defaultMinPlayDurationSeconds: Int = DEFAULT_JELLYSTAT_MIN_PLAY_DURATION_SECONDS,
    private val maxUncompressedBytes: Long = DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
) : JellystatDirectImporter {
    private val logger = LoggerFactory.getLogger(JellystatImporterService::class.java)

    /** Imports a Jellystat backup using this service's default threshold and minimum play duration. */
    suspend fun import(file: Path): Either<MiruError, JellystatImportReport> =
        import(
            file = file,
            options =
                JellystatImportOptions(
                    watchedThresholdPercent = defaultWatchedThresholdPercent,
                    minPlayDurationSeconds = defaultMinPlayDurationSeconds,
                ),
        )

    /** Resolves an auto-suggested Jellyfin server ID matching [sourceServerId] or the sole Jellyfin server. */
    suspend fun suggestTargetServerId(sourceServerId: String?): String? {
        val servers = importPort.listTargetServers().getOrNull().orEmpty()
        return matchSuggestedServerId(
            servers = servers,
            sourceServerIds = if (sourceServerId != null) setOf(sourceServerId) else emptySet(),
        )
    }

    @Suppress("LongMethod")
    override suspend fun import(
        file: Path,
        options: JellystatImportOptions,
        onProgress: (JellystatImportProgress) -> Unit,
    ): Either<MiruError, JellystatImportReport> =
        either {
            currentCoroutineContext().ensureActive()
            onProgress(JellystatImportProgress(phase = JellystatImportPhase.OPENING))

            val warnings = mutableListOf<String>()
            val nowMs = clock()
            val thresholdPercent = (options.watchedThresholdPercent ?: defaultWatchedThresholdPercent).coerceIn(1, 100)
            val minPlayDurationSec = (options.minPlayDurationSeconds ?: defaultMinPlayDurationSeconds).coerceAtLeast(0)
            val batchSize = options.batchSize.coerceAtLeast(1)

            // Pass 1: index compact metadata maps (users, items, seasons, episodes) + discover ServerIds.
            val (metadata, pass1Stats) = indexMetadataPass(file, warnings, maxUncompressedBytes, onProgress).bind()
            var malformedRows = pass1Stats.malformedRecords

            val allServers = importPort.listTargetServers().bind()
            val suggestedServerId = matchSuggestedServerId(allServers, metadata.seenSourceServerIds)
            val serverId = resolveServerId(options, allServers, suggestedServerId).bind()

            val existingUsersByCompactId =
                if (options.dryRun && serverId == DRY_RUN_SERVER_ID) {
                    emptyMap()
                } else {
                    importPort
                        .listExistingUsers(serverId)
                        .bind()
                        .mapNotNull { hint ->
                            normalizeJellyfinId(hint.externalUserId)?.let { compact -> compact to hint.externalUserId }
                        }.toMap()
                }

            var rowsRead = 0
            var importedSoFar = 0
            var upgradedSoFar = 0
            var skippedDupSoFar = 0
            var skippedSemanticSoFar = 0
            var skippedShortSoFar = 0
            var skippedUnsupportedSoFar = 0
            var lastReportedRows = 0
            val usersIndexed = metadata.usersById.size
            val metadataIndexed =
                metadata.itemsById.size + metadata.seasonsById.size + metadata.episodesByEpisodeId.size

            fun emitImportingProgress() {
                onProgress(
                    JellystatImportProgress(
                        phase = JellystatImportPhase.IMPORTING_HISTORY,
                        usersIndexed = usersIndexed,
                        metadataIndexed = metadataIndexed,
                        rowsRead = rowsRead,
                        historyImported = importedSoFar,
                        historyUpgraded = upgradedSoFar,
                        historySkippedDuplicate = skippedDupSoFar,
                        historySkippedSemanticDuplicate = skippedSemanticSoFar,
                        historySkippedShort = skippedShortSoFar,
                        historySkippedUnsupportedMedia = skippedUnsupportedSoFar,
                        malformedRows = malformedRows,
                    ),
                )
            }

            emitImportingProgress()

            val manifest =
                CanonicalImportRecord.Manifest(
                    source = JELLYSTAT_SOURCE_NAME,
                    exportedAtMs = nowMs,
                    sourceServerId = metadata.seenSourceServerIds.firstOrNull(),
                    sourceServerType = "jellyfin",
                )

            val portResult =
                importPort
                    .importStream(
                        manifest = manifest,
                        options =
                            CanonicalImportOptions(
                                serverId = serverId,
                                dryRun = options.dryRun,
                                watchedThresholdPercent = thresholdPercent,
                                minPlayDurationSeconds = minPlayDurationSec,
                                batchSize = batchSize,
                                upgradeSparsePlays = options.upgradeSparsePlays,
                                deduplicateCrossServer = options.deduplicateExistingPlays,
                                deduplicateWithinImport = false,
                                invalidateAfterImport = true,
                                onBatchFlushed = { delta ->
                                    importedSoFar += delta.imported
                                    upgradedSoFar += delta.upgraded
                                    skippedDupSoFar += delta.skippedDuplicate
                                    skippedSemanticSoFar += delta.skippedSemanticDuplicate
                                    lastReportedRows = rowsRead
                                    emitImportingProgress()
                                },
                            ),
                    ) { writer ->
                        either {
                            val emittedUsers = linkedSetOf<String>()
                            for (user in metadata.usersById.values) {
                                val reconciledId = existingUsersByCompactId[user.id] ?: user.id
                                emittedUsers += reconciledId
                                writer
                                    .emitUser(
                                        CanonicalImportRecord.User(
                                            externalUserId = reconciledId,
                                            username = user.name,
                                            isAdmin = user.isAdmin,
                                        ),
                                    ).bind()
                            }

                            val pass2Warnings = mutableListOf<String>()
                            val pass2Stats =
                                JellystatBackupReader
                                    .streamRows(
                                        path = file,
                                        warnings = pass2Warnings,
                                        maxUncompressedBytes = maxUncompressedBytes,
                                    ) { table, row ->
                                        either {
                                            if (table != "jf_playback_activity") return@either true
                                            rowsRead++
                                            val mapped =
                                                JellystatPlayMapper.mapActivityRow(
                                                    row = row,
                                                    index = metadata,
                                                    existingUsersByCompactId = existingUsersByCompactId,
                                                    warnings = warnings,
                                                )
                                            if (mapped == null) {
                                                malformedRows++
                                            } else {
                                                if (emittedUsers.add(mapped.userExternalId)) {
                                                    ensure(emittedUsers.size <= MAX_JELLYSTAT_USERS) {
                                                        MiruError.ValidationError(
                                                            message =
                                                                "Jellystat history exceeds maximum supported " +
                                                                    "user count ($MAX_JELLYSTAT_USERS)",
                                                        )
                                                    }
                                                    writer
                                                        .emitUser(
                                                            CanonicalImportRecord.User(
                                                                externalUserId = mapped.userExternalId,
                                                                username = mapped.userName ?: "user-${mapped.userExternalId}",
                                                                lastSeenAtMs = mapped.play.stoppedAtMs,
                                                            ),
                                                        ).bind()
                                                }
                                                writer.emitPlay(mapped.play).bind()
                                            }
                                            if (rowsRead - lastReportedRows >= PROGRESS_ROW_INTERVAL) {
                                                lastReportedRows = rowsRead
                                                emitImportingProgress()
                                            }
                                            true
                                        }
                                    }.bind()

                            // Avoid double-counting pass1 JSON syntax errors in malformedRows.
                            if (pass2Stats.malformedRecords > pass1Stats.malformedRecords) {
                                malformedRows += pass2Stats.malformedRecords - pass1Stats.malformedRecords
                            }
                        }
                    }.bind()

            skippedShortSoFar = portResult.playsSkippedShort
            skippedUnsupportedSoFar = portResult.playsSkippedUnsupportedMedia
            for (portWarning in portResult.warnings) {
                warnings.addJellystatWarning(portWarning)
            }
            val totalMalformed = malformedRows + portResult.malformedPlays

            logger.info(
                "Jellystat import completed (dryRun={}, format={}, serverId={}, users={}, rowsRead={}, imported={}, " +
                    "upgraded={}, skipped={}, skippedSemantic={}, skippedShort={}, skippedUnsupported={}, malformed={})",
                options.dryRun,
                pass1Stats.format,
                serverId,
                portResult.usersDiscovered,
                rowsRead,
                portResult.playsImported,
                portResult.playsUpgraded,
                portResult.playsSkippedDuplicate,
                portResult.playsSkippedSemanticDuplicate,
                portResult.playsSkippedShort,
                portResult.playsSkippedUnsupportedMedia,
                totalMalformed,
            )

            val report =
                JellystatImportReport(
                    dryRun = options.dryRun,
                    serverId = serverId,
                    suggestedServerId = suggestedServerId,
                    detectedFormat = pass1Stats.format,
                    usersDiscovered = portResult.usersDiscovered,
                    usersUpserted = portResult.usersUpserted,
                    historyRowsRead = rowsRead,
                    historyImported = portResult.playsImported,
                    historyUpgraded = portResult.playsUpgraded,
                    historySkippedDuplicate = portResult.playsSkippedDuplicate,
                    historySkippedSemanticDuplicate = portResult.playsSkippedSemanticDuplicate,
                    historySkippedShort = portResult.playsSkippedShort,
                    historySkippedUnsupportedMedia = portResult.playsSkippedUnsupportedMedia,
                    malformedRows = totalMalformed,
                    users =
                        portResult.userSummaries.map { summary ->
                            JellystatImportUserReport(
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
                    warnings = warnings.take(MAX_JELLYSTAT_IMPORT_WARNINGS),
                )
            onProgress(
                JellystatImportProgress(
                    phase = JellystatImportPhase.DONE,
                    usersIndexed = usersIndexed,
                    metadataIndexed = metadataIndexed,
                    rowsRead = report.historyRowsRead,
                    historyImported = report.historyImported,
                    historyUpgraded = report.historyUpgraded,
                    historySkippedDuplicate = report.historySkippedDuplicate,
                    historySkippedSemanticDuplicate = report.historySkippedSemanticDuplicate,
                    historySkippedShort = report.historySkippedShort,
                    historySkippedUnsupportedMedia = report.historySkippedUnsupportedMedia,
                    malformedRows = report.malformedRows,
                ),
            )
            report
        }

    private suspend fun resolveServerId(
        options: JellystatImportOptions,
        allServers: List<CanonicalImportTargetServer>,
        suggestedServerId: String?,
    ): Either<MiruError, String> =
        either {
            val requestedServerId = options.serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (requestedServerId != null) {
                val server =
                    importPort.findTargetServerById(requestedServerId).bind()
                        ?: raise(MiruError.NotFound("MediaServer", requestedServerId))
                ensure(server.serverType.equals("jellyfin", ignoreCase = true)) {
                    MiruError.ValidationError(
                        message =
                            "Target server '${server.name}' is type '${server.serverType}'; " +
                                "Jellystat imports require a Jellyfin server",
                        fieldErrors = mapOf("serverId" to "must reference a Jellyfin server"),
                    )
                }
                return@either server.id
            }
            if (suggestedServerId != null) {
                return@either suggestedServerId
            }

            val jellyfinServers = allServers.filter { it.serverType.equals("jellyfin", ignoreCase = true) }
            if (jellyfinServers.size > 1) {
                raise(
                    MiruError.ValidationError(
                        message =
                            "Multiple Jellyfin servers exist (${jellyfinServers.size}); specify serverId to select the import target",
                        fieldErrors = mapOf("serverId" to "required when multiple Jellyfin servers are configured"),
                    ),
                )
            }
            if (options.dryRun) {
                return@either DRY_RUN_SERVER_ID
            }

            importPort
                .createPlaceholderServer(
                    CanonicalPlaceholderServerRequest(
                        name = "Jellystat Import",
                        serverType = "jellyfin",
                        machineId = DEFAULT_IMPORT_SERVER_MACHINE_ID,
                        baseUrl = fallbackBaseUrl.ifBlank { "http://localhost:8096" },
                    ),
                ).bind()
                .id
        }

    companion object {
        /**
         * Translates a Jellystat backup strictly into [CanonicalImportRecord] DTOs without touching
         * Miru persistence. Shared with unit and contract tests.
         */
        suspend fun translateToCanonical(
            file: Path,
            exportedAtMs: Long,
            existingUsersByCompactId: Map<String, String> = emptyMap(),
            maxUncompressedBytes: Long = DEFAULT_JELLYSTAT_MAX_UPLOAD_BYTES,
            warnings: MutableList<String> = mutableListOf(),
        ): Either<MiruError, List<CanonicalImportRecord>> =
            either {
                val (metadata, _) = indexMetadataPass(file, warnings, maxUncompressedBytes, onProgress = {}).bind()
                val records = mutableListOf<CanonicalImportRecord>()
                records +=
                    CanonicalImportRecord.Manifest(
                        source = JELLYSTAT_SOURCE_NAME,
                        exportedAtMs = exportedAtMs,
                        sourceServerId = metadata.seenSourceServerIds.firstOrNull(),
                        sourceServerType = "jellyfin",
                    )

                val emittedUsers = linkedSetOf<String>()
                for (user in metadata.usersById.values) {
                    val reconciledId = existingUsersByCompactId[user.id] ?: user.id
                    emittedUsers += reconciledId
                    records +=
                        CanonicalImportRecord.User(
                            externalUserId = reconciledId,
                            username = user.name,
                            isAdmin = user.isAdmin,
                        )
                }

                val pass2Warnings = mutableListOf<String>()
                JellystatBackupReader
                    .streamRows(
                        path = file,
                        warnings = pass2Warnings,
                        maxUncompressedBytes = maxUncompressedBytes,
                    ) { table, row ->
                        either {
                            if (table != "jf_playback_activity") return@either true
                            val mapped =
                                JellystatPlayMapper.mapActivityRow(
                                    row = row,
                                    index = metadata,
                                    existingUsersByCompactId = existingUsersByCompactId,
                                    warnings = warnings,
                                )
                            if (mapped != null) {
                                if (emittedUsers.add(mapped.userExternalId)) {
                                    records +=
                                        CanonicalImportRecord.User(
                                            externalUserId = mapped.userExternalId,
                                            username = mapped.userName ?: "user-${mapped.userExternalId}",
                                            lastSeenAtMs = mapped.play.stoppedAtMs,
                                        )
                                }
                                records += mapped.play
                            }
                            true
                        }
                    }.map {}
                    .bind()
                records
            }
    }
}

private suspend fun indexMetadataPass(
    file: Path,
    warnings: MutableList<String>,
    maxUncompressedBytes: Long,
    onProgress: (JellystatImportProgress) -> Unit,
): Either<MiruError, Pair<JellystatMetadataIndex, JellystatStreamStats>> =
    either {
        val usersById = LinkedHashMap<String, JellystatUserMeta>()
        val itemsById = HashMap<String, JellystatItemMeta>()
        val seasonsById = HashMap<String, JellystatSeasonMeta>()
        val episodesByEpisodeId = HashMap<String, JellystatEpisodeMeta>()
        val episodesByCompositeId = HashMap<String, JellystatEpisodeMeta>()
        val seenServerIds = LinkedHashSet<String>()
        var lastReportedMeta = 0

        fun totalMeta(): Int = itemsById.size + seasonsById.size + episodesByEpisodeId.size

        onProgress(JellystatImportProgress(phase = JellystatImportPhase.INDEXING_METADATA))

        val stats =
            JellystatBackupReader
                .streamRows(
                    path = file,
                    warnings = warnings,
                    maxUncompressedBytes = maxUncompressedBytes,
                ) { table, row ->
                    either {
                        when (table) {
                            "jf_users" -> indexUser(row, usersById).bind()
                            "jf_library_items" -> {
                                ensure(totalMeta() < MAX_JELLYSTAT_METADATA_ENTRIES) { metadataLimitError() }
                                indexItem(row, itemsById)
                            }
                            "jf_library_seasons" -> {
                                ensure(totalMeta() < MAX_JELLYSTAT_METADATA_ENTRIES) { metadataLimitError() }
                                indexSeason(row, seasonsById)
                            }
                            "jf_library_episodes" -> {
                                ensure(totalMeta() < MAX_JELLYSTAT_METADATA_ENTRIES) { metadataLimitError() }
                                indexEpisode(row, episodesByEpisodeId, episodesByCompositeId)
                            }
                            "jf_playback_activity" -> {
                                normalizeJellyfinId(row.stringOrNull("ServerId"))?.let { seenServerIds += it }
                            }
                        }
                        val metaCount = totalMeta()
                        if (metaCount - lastReportedMeta >= PROGRESS_ROW_INTERVAL) {
                            lastReportedMeta = metaCount
                            onProgress(
                                JellystatImportProgress(
                                    phase = JellystatImportPhase.INDEXING_METADATA,
                                    usersIndexed = usersById.size,
                                    metadataIndexed = metaCount,
                                ),
                            )
                        }
                        true
                    }
                }.bind()

        JellystatMetadataIndex(
            usersById = usersById,
            itemsById = itemsById,
            seasonsById = seasonsById,
            episodesByEpisodeId = episodesByEpisodeId,
            episodesByCompositeId = episodesByCompositeId,
            seenSourceServerIds = seenServerIds,
        ) to stats
    }

private fun indexUser(
    row: JsonObject,
    usersById: MutableMap<String, JellystatUserMeta>,
): Either<MiruError, Unit> =
    either {
        val id = normalizeJellyfinId(row.stringOrNull("Id")) ?: return@either
        if (id !in usersById) {
            ensure(usersById.size < MAX_JELLYSTAT_USERS) {
                MiruError.ValidationError(
                    message = "Jellystat backup exceeds maximum supported user count ($MAX_JELLYSTAT_USERS)",
                )
            }
        }
        val name = row.stringOrNull("Name") ?: "user-$id"
        val isAdmin = row.booleanOrNull("IsAdministrator") == true
        usersById[id] = JellystatUserMeta(id = id, name = name, isAdmin = isAdmin)
    }

private fun indexItem(
    row: JsonObject,
    itemsById: MutableMap<String, JellystatItemMeta>,
) {
    val id = normalizeJellyfinId(row.stringOrNull("Id")) ?: return
    val name = row.stringOrNull("Name") ?: return
    itemsById[id] =
        JellystatItemMeta(
            id = id,
            name = name,
            type = row.stringOrNull("Type"),
            productionYear = row.intOrNull("ProductionYear"),
            runTimeTicks = row.longOrNull("RunTimeTicks"),
            parentId = normalizeJellyfinId(row.stringOrNull("ParentId")),
        )
}

private fun indexSeason(
    row: JsonObject,
    seasonsById: MutableMap<String, JellystatSeasonMeta>,
) {
    val id = normalizeJellyfinId(row.stringOrNull("Id")) ?: return
    seasonsById[id] =
        JellystatSeasonMeta(
            id = id,
            seriesId = normalizeJellyfinId(row.stringOrNull("SeriesId")),
            name = row.stringOrNull("Name"),
            indexNumber = row.intOrNull("IndexNumber"),
        )
}

private fun indexEpisode(
    row: JsonObject,
    episodesByEpisodeId: MutableMap<String, JellystatEpisodeMeta>,
    episodesByCompositeId: MutableMap<String, JellystatEpisodeMeta>,
) {
    val compositeId = normalizeJellyfinId(row.stringOrNull("Id"))
    val episodeId = normalizeJellyfinId(row.stringOrNull("EpisodeId")) ?: compositeId ?: return
    val meta =
        JellystatEpisodeMeta(
            compositeId = compositeId ?: episodeId,
            episodeId = episodeId,
            seriesId = normalizeJellyfinId(row.stringOrNull("SeriesId")),
            seasonId = normalizeJellyfinId(row.stringOrNull("SeasonId")),
            name = row.stringOrNull("Name"),
            indexNumber = row.intOrNull("IndexNumber"),
            parentIndexNumber = row.intOrNull("ParentIndexNumber"),
            runTimeTicks = row.longOrNull("RunTimeTicks"),
        )
    episodesByEpisodeId[episodeId] = meta
    if (compositeId != null) {
        episodesByCompositeId[compositeId] = meta
    }
}

private fun metadataLimitError(): MiruError.ValidationError =
    MiruError.ValidationError(
        message = "Jellystat backup exceeds maximum supported metadata entry count ($MAX_JELLYSTAT_METADATA_ENTRIES)",
    )

private fun matchSuggestedServerId(
    servers: List<CanonicalImportTargetServer>,
    sourceServerIds: Set<String>,
): String? {
    val jellyfinServers = servers.filter { it.serverType.equals("jellyfin", ignoreCase = true) }
    if (sourceServerIds.isNotEmpty()) {
        val byMachineId =
            jellyfinServers.firstOrNull { server ->
                normalizeJellyfinId(server.machineId) in sourceServerIds
            }
        if (byMachineId != null) return byMachineId.id
    }
    return jellyfinServers.singleOrNull()?.id
}
