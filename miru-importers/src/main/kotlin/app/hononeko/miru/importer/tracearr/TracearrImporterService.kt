package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalExistingUserHint
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.CanonicalImportTargetServer
import app.hononeko.miru.importer.core.CanonicalPlaceholderServerRequest
import app.hononeko.miru.importer.core.ImportPlayNormalizer
import app.hononeko.miru.importer.port.DEFAULT_TRACEARR_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.importer.port.InspectTracearrResponse
import app.hononeko.miru.importer.port.MiruImportTargetServer
import app.hononeko.miru.importer.port.TracearrDiscoveredServer
import app.hononeko.miru.importer.port.TracearrImportPhase
import app.hononeko.miru.importer.port.TracearrImportProgress
import app.hononeko.miru.importer.port.TracearrImportReport
import app.hononeko.miru.importer.port.TracearrServerImportReport
import app.hononeko.miru.importer.port.TracearrServerTargetMode
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Instant

private const val TRACEARR_SOURCE_NAME = "tracearr"
private const val MILLIS_PER_SECOND = 1_000L
private const val PLEX_LOCAL_OWNER_ID = "1"
private const val UNSUPPORTED_SERVER_REASON = "Miru currently supports Plex and Jellyfin servers only."
private const val PROGRESS_ROW_INTERVAL = 250
private val ACTIVE_SESSION_STATES = setOf("playing", "paused", "buffering")

/**
 * Anti-Corruption Layer importer translating Tracearr Public API v2 snapshots and history streams
 * strictly into persistence-free [CanonicalImportRecord] DTOs and delegating ingestion to
 * [CanonicalHistoryImportPort].
 */
class TracearrImporterService(
    private val dataSourceFactory: TracearrDataSourceFactory,
    private val importPort: CanonicalHistoryImportPort,
    private val defaultWatchedThresholdPercent: Int = DEFAULT_TRACEARR_WATCHED_THRESHOLD_PERCENT,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(TracearrImporterService::class.java)

    suspend fun inspect(
        baseUrl: String,
        apiToken: String,
    ): Either<MiruError, InspectTracearrResponse> =
        either {
            dataSourceFactory.create(baseUrl, apiToken).bind().use { source ->
                inspect(source).bind()
            }
        }

    suspend fun inspect(dataSource: TracearrDataSource): Either<MiruError, InspectTracearrResponse> =
        either {
            currentCoroutineContext().ensureActive()
            val snapshot = dataSource.inspect().bind()
            val miruServers = importPort.listTargetServers().bind()
            val supportedMiruServers =
                miruServers.filter { it.serverType.lowercase() in SUPPORTED_TRACEARR_SERVER_TYPES }

            val discovered =
                snapshot.servers.map { server ->
                    val supported = server.serverType in SUPPORTED_TRACEARR_SERVER_TYPES
                    TracearrDiscoveredServer(
                        tracearrServerId = server.id,
                        name = server.name,
                        serverType = server.serverType,
                        historical = server.historical,
                        version = server.version,
                        supported = supported,
                        unsupportedReason = if (supported) null else UNSUPPORTED_SERVER_REASON,
                        suggestedMiruServerId =
                            if (supported) suggestTargetServerId(server, supportedMiruServers) else null,
                    )
                }

            InspectTracearrResponse(
                tracearrVersion = snapshot.tracearrVersion,
                servers = discovered,
                miruServers =
                    supportedMiruServers.map {
                        MiruImportTargetServer(
                            id = it.id,
                            name = it.name,
                            serverType = it.serverType.lowercase(),
                            sparseNativePlayCount = importPort.countSparseNativePlays(it.id).bind(),
                        )
                    },
            )
        }

    suspend fun import(
        baseUrl: String,
        apiToken: String,
        options: TracearrImportOptions,
        onProgress: (TracearrImportProgress) -> Unit = {},
    ): Either<MiruError, TracearrImportReport> =
        either {
            dataSourceFactory.create(baseUrl, apiToken).bind().use { source ->
                import(source, options, onProgress).bind()
            }
        }

    @Suppress("LongMethod")
    suspend fun import(
        dataSource: TracearrDataSource,
        options: TracearrImportOptions,
        onProgress: (TracearrImportProgress) -> Unit = {},
    ): Either<MiruError, TracearrImportReport> =
        either {
            currentCoroutineContext().ensureActive()
            validateOptions(options).bind()

            val totalServers = options.serverMappings.size
            val tracker = ProgressTracker(serversTotal = totalServers, onProgress = onProgress)
            tracker.emit(TracearrImportPhase.CONNECTING)

            val snapshot = dataSource.inspect().bind()
            val nowMs = clock()
            val thresholdPercent = (options.watchedThresholdPercent ?: defaultWatchedThresholdPercent).coerceIn(1, 100)
            val batchSize = options.batchSize.coerceAtLeast(1)
            val resolvedPlans = resolveServerPlans(options, snapshot).bind()

            currentCoroutineContext().ensureActive()
            tracker.emit(TracearrImportPhase.READING_USERS)
            val userIdentities =
                dataSource
                    .fetchUsers(
                        onRateLimitWait = { waitMs ->
                            tracker.rateLimitWaitMs += waitMs
                            tracker.emit(TracearrImportPhase.READING_USERS)
                        },
                    ).bind()
            val accountLookup = buildAccountLookup(userIdentities)

            val warnings = mutableListOf<String>()
            val serverReports = mutableListOf<TracearrServerImportReport>()

            var notifiedImport = false
            try {
                for ((index, plan) in resolvedPlans.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    tracker.serversCompleted = index
                    tracker.currentServerName = plan.tracearrServer.name
                    tracker.emit(TracearrImportPhase.IMPORTING_HISTORY)

                    val report =
                        importServerHistory(
                            dataSource = dataSource,
                            plan = plan,
                            tracearrVersion = snapshot.tracearrVersion,
                            accountLookup = accountLookup,
                            dryRun = options.dryRun,
                            sinceMs = options.sinceMs,
                            upgradeSparsePlays = options.upgradeSparsePlays,
                            deduplicateExistingPlays = options.deduplicateExistingPlays,
                            watchedThresholdPercent = thresholdPercent,
                            batchSize = batchSize,
                            nowMs = nowMs,
                            warnings = warnings,
                            tracker = tracker,
                        ).bind()
                    serverReports += report
                    tracker.serversCompleted = index + 1
                    tracker.emit(TracearrImportPhase.IMPORTING_HISTORY)
                }

                val totalImported = serverReports.sumOf { it.historyImported }
                val totalUpgraded = serverReports.sumOf { it.historyUpgraded }
                if (!options.dryRun && (totalImported > 0 || totalUpgraded > 0)) {
                    importPort.notifyHistoryImported()
                    notifiedImport = true
                }
            } finally {
                val hasCommittedWrites = tracker.historyImported > 0 || tracker.historyUpgraded > 0
                if (!notifiedImport && !options.dryRun && hasCommittedWrites) {
                    withContext(NonCancellable) {
                        importPort.notifyHistoryImported()
                    }
                }
            }

            val totalImported = serverReports.sumOf { it.historyImported }
            val totalUpgraded = serverReports.sumOf { it.historyUpgraded }

            val report =
                TracearrImportReport(
                    dryRun = options.dryRun,
                    tracearrVersion = snapshot.tracearrVersion,
                    usersDiscovered = serverReports.sumOf { it.usersDiscovered },
                    usersUpserted = serverReports.sumOf { it.usersUpserted },
                    historyRowsRead = serverReports.sumOf { it.historyRowsRead },
                    historyImported = totalImported,
                    historySkippedDuplicate = serverReports.sumOf { it.historySkippedDuplicate },
                    historySkippedUnsupportedMedia = serverReports.sumOf { it.historySkippedUnsupportedMedia },
                    historySkippedActive = serverReports.sumOf { it.historySkippedActive },
                    malformedRows = serverReports.sumOf { it.malformedRows },
                    servers = serverReports,
                    warnings = warnings.take(MAX_TRACEARR_IMPORT_WARNINGS),
                    historyUpgraded = totalUpgraded,
                    historySkippedSemanticDuplicate = serverReports.sumOf { it.historySkippedSemanticDuplicate },
                )

            logger.info(
                "Tracearr import completed (dryRun={}, servers={}, users={}, rowsRead={}, imported={}, upgraded={}, " +
                    "skippedDup={}, skippedSemantic={}, skippedUnsupported={}, skippedActive={}, malformed={})",
                report.dryRun,
                report.servers.size,
                report.usersDiscovered,
                report.historyRowsRead,
                report.historyImported,
                report.historyUpgraded,
                report.historySkippedDuplicate,
                report.historySkippedSemanticDuplicate,
                report.historySkippedUnsupportedMedia,
                report.historySkippedActive,
                report.malformedRows,
            )

            tracker.currentServerName = null
            tracker.emit(TracearrImportPhase.DONE)
            report
        }

    private fun validateOptions(options: TracearrImportOptions): Either<MiruError.ValidationError, Unit> =
        either {
            ensure(options.serverMappings.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "At least one server mapping is required",
                    fieldErrors = mapOf("serverMappings" to "must contain at least one server mapping"),
                )
            }
            val seenIds = hashSetOf<String>()
            for (mapping in options.serverMappings) {
                val id = mapping.tracearrServerId.trim()
                ensure(id.isNotEmpty()) {
                    MiruError.ValidationError(
                        message = "tracearrServerId must not be blank",
                        fieldErrors = mapOf("serverMappings" to "tracearrServerId must not be blank"),
                    )
                }
                ensure(seenIds.add(id)) {
                    MiruError.ValidationError(
                        message = "Duplicate mapping for Tracearr server '$id'",
                        fieldErrors = mapOf("serverMappings" to "duplicate tracearrServerId '$id'"),
                    )
                }
                if (mapping.targetMode == TracearrServerTargetMode.EXISTING_SERVER) {
                    ensure(!mapping.miruServerId.isNullOrBlank()) {
                        MiruError.ValidationError(
                            message = "miruServerId is required when targetMode is EXISTING_SERVER",
                            fieldErrors = mapOf("serverMappings" to "miruServerId is required for EXISTING_SERVER"),
                        )
                    }
                }
            }
            val sinceMs = options.sinceMs
            if (sinceMs != null) {
                ensure(sinceMs > 0L) {
                    MiruError.ValidationError(
                        message = "sinceMs must be a positive epoch millisecond timestamp",
                        fieldErrors = mapOf("sinceMs" to "must be > 0"),
                    )
                }
            }
        }

    private suspend fun resolveServerPlans(
        options: TracearrImportOptions,
        snapshot: TracearrInspectSnapshot,
    ): Either<MiruError, List<ResolvedServerPlan>> =
        either {
            val tracearrById = snapshot.servers.associateBy { it.id }
            val plans = mutableListOf<ResolvedServerPlan>()

            for (mapping in options.serverMappings) {
                val tracearrId = mapping.tracearrServerId.trim()
                val tracearrServer =
                    tracearrById[tracearrId]
                        ?: raise(MiruError.NotFound("TracearrServer", tracearrId))

                ensure(tracearrServer.serverType in SUPPORTED_TRACEARR_SERVER_TYPES) {
                    MiruError.ValidationError(
                        message =
                            "Tracearr server '${tracearrServer.name}' has unsupported type '${tracearrServer.serverType}'. " +
                                UNSUPPORTED_SERVER_REASON,
                        fieldErrors = mapOf("serverMappings" to "unsupported server type '${tracearrServer.serverType}'"),
                    )
                }

                when (mapping.targetMode) {
                    TracearrServerTargetMode.EXISTING_SERVER -> {
                        val targetId =
                            mapping.miruServerId?.trim()?.takeIf { it.isNotEmpty() }
                                ?: raise(
                                    MiruError.ValidationError(
                                        message = "miruServerId is required when targetMode is EXISTING_SERVER",
                                        fieldErrors = mapOf("serverMappings" to "miruServerId is required for EXISTING_SERVER"),
                                    ),
                                )
                        val miruServer =
                            importPort.findTargetServerById(targetId).bind()
                                ?: raise(MiruError.NotFound("MediaServer", targetId))
                        ensure(miruServer.serverType.equals(tracearrServer.serverType, ignoreCase = true)) {
                            MiruError.ValidationError(
                                message =
                                    "Cannot map Tracearr ${tracearrServer.serverType} server '${tracearrServer.name}' " +
                                        "to Miru ${miruServer.serverType} server '${miruServer.name}'",
                                fieldErrors = mapOf("serverMappings" to "server types must match"),
                            )
                        }
                        plans +=
                            ResolvedServerPlan(
                                tracearrServer = tracearrServer,
                                miruServerId = miruServer.id,
                                createdPlaceholder = false,
                            )
                    }

                    TracearrServerTargetMode.CREATE_PLACEHOLDER -> {
                        val machineId = "tracearr-import:${tracearrServer.id}"
                        val existing = importPort.findTargetServerByMachineId(machineId).bind()
                        if (existing != null) {
                            plans +=
                                ResolvedServerPlan(
                                    tracearrServer = tracearrServer,
                                    miruServerId = existing.id,
                                    createdPlaceholder = false,
                                )
                        } else if (options.dryRun) {
                            plans +=
                                ResolvedServerPlan(
                                    tracearrServer = tracearrServer,
                                    miruServerId = "dry-run-server:${tracearrServer.id}",
                                    createdPlaceholder = true,
                                )
                        } else {
                            val defaultPort = if (tracearrServer.serverType == "plex") 32400 else 8096
                            val created =
                                importPort
                                    .createPlaceholderServer(
                                        CanonicalPlaceholderServerRequest(
                                            name = tracearrServer.name.ifBlank { "Tracearr Import" },
                                            serverType = tracearrServer.serverType,
                                            machineId = machineId,
                                            baseUrl = "http://localhost:$defaultPort",
                                        ),
                                    ).bind()
                            plans +=
                                ResolvedServerPlan(
                                    tracearrServer = tracearrServer,
                                    miruServerId = created.id,
                                    createdPlaceholder = true,
                                )
                        }
                    }
                }
            }
            plans
        }

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun importServerHistory(
        dataSource: TracearrDataSource,
        plan: ResolvedServerPlan,
        tracearrVersion: String?,
        accountLookup: Map<Pair<String, String>, ResolvedTracearrAccount>,
        dryRun: Boolean,
        sinceMs: Long?,
        upgradeSparsePlays: Boolean,
        deduplicateExistingPlays: Boolean,
        watchedThresholdPercent: Int,
        batchSize: Int,
        nowMs: Long,
        warnings: MutableList<String>,
        tracker: ProgressTracker,
    ): Either<MiruError, TracearrServerImportReport> =
        either {
            val existingUsers =
                if (dryRun && plan.createdPlaceholder) {
                    emptyList()
                } else {
                    importPort.listExistingUsers(plan.miruServerId).bind()
                }
            val userCache =
                ServerUserTranslationCache(
                    serverType = plan.tracearrServer.serverType,
                    existingUsers = existingUsers,
                    warnings = warnings,
                )

            val state = ServerImportCounters()
            var lastReportedRows = 0

            val manifest =
                CanonicalImportRecord.Manifest(
                    source = TRACEARR_SOURCE_NAME,
                    exportedAtMs = nowMs,
                    sourceVersion = tracearrVersion,
                    sourceServerId = plan.tracearrServer.id,
                    sourceServerName = plan.tracearrServer.name,
                    sourceServerType = plan.tracearrServer.serverType,
                )

            val portResult =
                importPort
                    .importStream(
                        manifest = manifest,
                        options =
                            CanonicalImportOptions(
                                serverId = plan.miruServerId,
                                dryRun = dryRun,
                                watchedThresholdPercent = watchedThresholdPercent,
                                batchSize = batchSize,
                                upgradeSparsePlays = upgradeSparsePlays,
                                deduplicateCrossServer = deduplicateExistingPlays,
                                deduplicateWithinImport = false,
                                semanticDedupSinceMs = sinceMs,
                                invalidateAfterImport = false,
                                onBatchFlushed = { delta ->
                                    tracker.historyImported += delta.imported
                                    tracker.historyUpgraded += delta.upgraded
                                    tracker.historySkippedDuplicate += delta.skippedDuplicate
                                    tracker.historySkippedSemanticDuplicate += delta.skippedSemanticDuplicate
                                    lastReportedRows = state.rowsRead
                                    tracker.emit(TracearrImportPhase.IMPORTING_HISTORY)
                                },
                            ),
                    ) { writer ->
                        dataSource.streamHistory(
                            tracearrServerId = plan.tracearrServer.id,
                            sinceMs = sinceMs,
                            onRateLimitWait = { waitMs ->
                                tracker.rateLimitWaitMs += waitMs
                                tracker.emit(TracearrImportPhase.IMPORTING_HISTORY)
                            },
                        ) { rawRow ->
                            either {
                                state.rowsRead++
                                tracker.rowsRead++

                                if (isActiveSession(rawRow)) {
                                    state.skippedActive++
                                    tracker.historySkippedActive++
                                } else {
                                    val normalizedMediaType = rawRow.mediaType?.trim()?.lowercase()
                                    if (normalizedMediaType == null || normalizedMediaType !in SUPPORTED_TRACEARR_MEDIA_TYPES) {
                                        state.skippedUnsupportedMedia++
                                        tracker.historySkippedUnsupportedMedia++
                                    } else {
                                        val validated = validateTracearrRow(rawRow, normalizedMediaType, plan.tracearrServer.name, warnings)
                                        if (validated == null) {
                                            state.malformedRows++
                                            tracker.malformedRows++
                                        } else {
                                            val canonicalUser =
                                                resolveCanonicalUser(
                                                    cache = userCache,
                                                    tracearrServerId = plan.tracearrServer.id,
                                                    userRef = rawRow.user,
                                                    accountLookup = accountLookup,
                                                    playTimestampMs = validated.stoppedAtMs,
                                                )
                                            if (userCache.emittedExternalIds.add(canonicalUser.externalUserId)) {
                                                writer.emitUser(canonicalUser).bind()
                                            }
                                            val canonicalPlay =
                                                buildCanonicalPlay(
                                                    validated = validated,
                                                    userExternalId = canonicalUser.externalUserId,
                                                    userName = canonicalUser.username,
                                                )
                                            writer.emitPlay(canonicalPlay).bind()
                                        }
                                    }
                                }

                                if (state.rowsRead - lastReportedRows >= PROGRESS_ROW_INTERVAL) {
                                    lastReportedRows = state.rowsRead
                                    tracker.emit(TracearrImportPhase.IMPORTING_HISTORY)
                                }
                            }
                        }
                    }.bind()

            for (portWarning in portResult.warnings) {
                warnings.addTracearrWarning(portWarning)
            }
            val totalSkippedUnsupportedMedia = state.skippedUnsupportedMedia + portResult.playsSkippedUnsupportedMedia
            tracker.historySkippedUnsupportedMedia += portResult.playsSkippedUnsupportedMedia
            if (totalSkippedUnsupportedMedia > 0) {
                warnings.addTracearrWarning(
                    "Skipped $totalSkippedUnsupportedMedia unsupported or disabled media play(s) " +
                        "(live TV, music, photos, trailers, etc.) on '${plan.tracearrServer.name}'.",
                )
            }

            TracearrServerImportReport(
                tracearrServerId = plan.tracearrServer.id,
                tracearrServerName = plan.tracearrServer.name,
                serverType = plan.tracearrServer.serverType,
                miruServerId = plan.miruServerId,
                createdPlaceholder = plan.createdPlaceholder,
                usersDiscovered = portResult.usersDiscovered,
                usersUpserted = portResult.usersUpserted,
                historyRowsRead = state.rowsRead,
                historyImported = portResult.playsImported,
                historySkippedDuplicate = portResult.playsSkippedDuplicate,
                historySkippedUnsupportedMedia = totalSkippedUnsupportedMedia,
                historySkippedActive = state.skippedActive,
                malformedRows = state.malformedRows + portResult.malformedPlays,
                historyUpgraded = portResult.playsUpgraded,
                historySkippedSemanticDuplicate = portResult.playsSkippedSemanticDuplicate,
            )
        }

    private fun suggestTargetServerId(
        tracearrServer: TracearrSourceServer,
        miruServers: List<CanonicalImportTargetServer>,
    ): String? {
        val sameType = miruServers.filter { it.serverType.equals(tracearrServer.serverType, ignoreCase = true) }
        if (sameType.size == 1) return sameType.first().id
        val sameName = sameType.filter { it.name.equals(tracearrServer.name, ignoreCase = true) }
        return if (sameName.size == 1) sameName.first().id else null
    }

    private data class ResolvedServerPlan(
        val tracearrServer: TracearrSourceServer,
        val miruServerId: String,
        val createdPlaceholder: Boolean,
    )

    private class ServerImportCounters {
        var rowsRead: Int = 0
        var skippedUnsupportedMedia: Int = 0
        var skippedActive: Int = 0
        var malformedRows: Int = 0
    }

    private class ProgressTracker(
        val serversTotal: Int,
        private val onProgress: (TracearrImportProgress) -> Unit,
    ) {
        var serversCompleted: Int = 0
        var currentServerName: String? = null
        var rowsRead: Int = 0
        var historyImported: Int = 0
        var historyUpgraded: Int = 0
        var historySkippedDuplicate: Int = 0
        var historySkippedSemanticDuplicate: Int = 0
        var historySkippedUnsupportedMedia: Int = 0
        var historySkippedActive: Int = 0
        var malformedRows: Int = 0
        var rateLimitWaitMs: Long = 0L

        fun emit(phase: TracearrImportPhase) {
            onProgress(
                TracearrImportProgress(
                    phase = phase,
                    serversCompleted = serversCompleted,
                    serversTotal = serversTotal,
                    currentServerName = currentServerName,
                    rowsRead = rowsRead,
                    historyImported = historyImported,
                    historyUpgraded = historyUpgraded,
                    historySkippedDuplicate = historySkippedDuplicate,
                    historySkippedSemanticDuplicate = historySkippedSemanticDuplicate,
                    historySkippedUnsupportedMedia = historySkippedUnsupportedMedia,
                    historySkippedActive = historySkippedActive,
                    malformedRows = malformedRows,
                    rateLimitWaitMs = rateLimitWaitMs,
                ),
            )
        }
    }

    companion object {
        /**
         * Translates a single Tracearr server's users + history stream strictly into canonical
         * [CanonicalImportRecord] DTOs without touching Miru persistence. Shared with golden-file
         * contract tests.
         */
        suspend fun translateServerToCanonical(
            dataSource: TracearrDataSource,
            tracearrServerId: String,
            exportedAtMs: Long,
            existingUsers: List<CanonicalExistingUserHint> = emptyList(),
            sinceMs: Long? = null,
            warnings: MutableList<String> = mutableListOf(),
        ): Either<MiruError, List<CanonicalImportRecord>> =
            either {
                val snapshot = dataSource.inspect().bind()
                val server =
                    snapshot.servers.firstOrNull { it.id == tracearrServerId }
                        ?: raise(MiruError.NotFound("TracearrServer", tracearrServerId))
                val identities = dataSource.fetchUsers().bind()
                val accountLookup = buildAccountLookup(identities)
                val userCache =
                    ServerUserTranslationCache(
                        serverType = server.serverType,
                        existingUsers = existingUsers,
                        warnings = warnings,
                    )

                val users = linkedMapOf<String, CanonicalImportRecord.User>()
                val plays = mutableListOf<CanonicalImportRecord.Play>()

                dataSource
                    .streamHistory(
                        tracearrServerId = server.id,
                        sinceMs = sinceMs,
                    ) { rawRow ->
                        either {
                            if (isActiveSession(rawRow)) return@either
                            val mediaType = rawRow.mediaType?.trim()?.lowercase()
                            if (mediaType == null || mediaType !in SUPPORTED_TRACEARR_MEDIA_TYPES) return@either
                            val validated = validateTracearrRow(rawRow, mediaType, server.name, warnings) ?: return@either
                            val user =
                                resolveCanonicalUser(
                                    cache = userCache,
                                    tracearrServerId = server.id,
                                    userRef = rawRow.user,
                                    accountLookup = accountLookup,
                                    playTimestampMs = validated.stoppedAtMs,
                                )
                            val existing = users[user.externalUserId]
                            users[user.externalUserId] =
                                if (existing == null) {
                                    user
                                } else {
                                    existing.copy(
                                        lastSeenAtMs = listOfNotNull(existing.lastSeenAtMs, validated.stoppedAtMs).maxOrNull(),
                                    )
                                }
                            plays +=
                                buildCanonicalPlay(
                                    validated = validated,
                                    userExternalId = user.externalUserId,
                                    userName = user.username,
                                )
                        }
                    }.bind()

                buildList {
                    add(
                        CanonicalImportRecord.Manifest(
                            source = TRACEARR_SOURCE_NAME,
                            exportedAtMs = exportedAtMs,
                            sourceVersion = snapshot.tracearrVersion,
                            sourceServerId = server.id,
                            sourceServerName = server.name,
                            sourceServerType = server.serverType,
                        ),
                    )
                    addAll(users.values)
                    addAll(plays)
                }
            }
    }
}

private data class ResolvedTracearrAccount(
    val identity: TracearrSourceUserIdentity,
    val account: TracearrSourceServerAccount,
)

private data class ValidatedTracearrRow(
    val row: TracearrSourceHistoryRow,
    val chainId: String,
    val mediaType: String,
    val title: String,
    val ratingKey: String,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
)

private class ServerUserTranslationCache(
    val serverType: String,
    val existingUsers: List<CanonicalExistingUserHint>,
    val warnings: MutableList<String>,
) {
    val existingByExternalId = existingUsers.associateByTo(LinkedHashMap()) { it.externalUserId }
    val existingByCompactJellyfinId =
        existingUsers.associateByTo(LinkedHashMap()) { it.externalUserId.replace("-", "").lowercase() }
    val resolvedUserByTracearrKey = LinkedHashMap<String, CanonicalImportRecord.User>()
    val emittedExternalIds = linkedSetOf<String>()
}

private fun buildAccountLookup(
    identities: List<TracearrSourceUserIdentity>,
): Map<Pair<String, String>, ResolvedTracearrAccount> {
    val lookup = LinkedHashMap<Pair<String, String>, ResolvedTracearrAccount>()
    for (identity in identities) {
        for (account in identity.accounts) {
            lookup[account.serverId to account.serverUserId] = ResolvedTracearrAccount(identity, account)
        }
    }
    return lookup
}

private fun resolveCanonicalUser(
    cache: ServerUserTranslationCache,
    tracearrServerId: String,
    userRef: TracearrHistoryUserRef?,
    accountLookup: Map<Pair<String, String>, ResolvedTracearrAccount>,
    playTimestampMs: Long,
): CanonicalImportRecord.User {
    val serverUserKey =
        userRef?.serverUserId?.trim()?.takeIf { it.isNotEmpty() }
            ?: userRef?.id?.trim()?.takeIf { it.isNotEmpty() }
            ?: "unknown"

    cache.resolvedUserByTracearrKey[serverUserKey]?.let { return it }

    val resolvedAccount = accountLookup[tracearrServerId to serverUserKey]
    val canonicalUser = buildCanonicalUser(cache, serverUserKey, userRef, resolvedAccount, playTimestampMs)
    cache.resolvedUserByTracearrKey[serverUserKey] = canonicalUser
    return canonicalUser
}

private fun buildCanonicalUser(
    cache: ServerUserTranslationCache,
    serverUserKey: String,
    userRef: TracearrHistoryUserRef?,
    resolvedAccount: ResolvedTracearrAccount?,
    playTimestampMs: Long,
): CanonicalImportRecord.User {
    if (resolvedAccount == null) {
        val fallbackUsername =
            userRef?.username?.trim()?.takeIf { it.isNotEmpty() } ?: "user-$serverUserKey"
        val externalId = "tracearr-user:$serverUserKey"
        cache.warnings.addTracearrWarning(
            "Tracearr history referenced unknown user '$fallbackUsername' ($serverUserKey); " +
                "imported with fallback external ID '$externalId'.",
        )
        return CanonicalImportRecord.User(
            externalUserId = externalId,
            username = fallbackUsername,
            friendlyName = null,
            email = null,
            thumbUrl = userRef?.thumbUrl?.trim()?.takeIf { it.isNotEmpty() },
            lastSeenAtMs = playTimestampMs,
        )
    }

    val account = resolvedAccount.account
    val identity = resolvedAccount.identity
    val reconciledExternalId = reconcileExternalUserId(cache, account, identity)
    val username =
        account.username.trim().takeIf { it.isNotEmpty() }
            ?: identity.username.trim().takeIf { it.isNotEmpty() }
            ?: "user-$reconciledExternalId"

    return CanonicalImportRecord.User(
        externalUserId = reconciledExternalId,
        username = username,
        friendlyName = identity.identityName,
        email = identity.email,
        thumbUrl = userRef?.thumbUrl?.trim()?.takeIf { it.isNotEmpty() },
        lastSeenAtMs = playTimestampMs,
    )
}

private fun reconcileExternalUserId(
    cache: ServerUserTranslationCache,
    account: TracearrSourceServerAccount,
    identity: TracearrSourceUserIdentity,
): String {
    val rawExternalId = account.externalUserId.trim()
    if (cache.serverType == "plex") {
        val plexAccountId = identity.plexAccountId?.trim()?.takeIf { it.isNotEmpty() }
        if (rawExternalId == PLEX_LOCAL_OWNER_ID && plexAccountId != null) {
            return plexAccountId
        }
        if (
            plexAccountId != null &&
            plexAccountId in cache.existingByExternalId &&
            rawExternalId !in cache.existingByExternalId
        ) {
            return plexAccountId
        }
        if (rawExternalId == PLEX_LOCAL_OWNER_ID) {
            val matchingAdmins =
                cache.existingUsers.filter { existing ->
                    existing.isAdmin && existing.username.equals(account.username.trim(), ignoreCase = true)
                }
            if (matchingAdmins.size == 1) {
                return matchingAdmins.first().externalUserId
            }
            cache.warnings.addTracearrWarning(
                "Plex owner '${account.username}' had local external_user_id '1' with no plex_account_id; " +
                    "re-run after Plex user sync if a duplicate owner appears.",
            )
        }
        return rawExternalId
    }

    if (cache.serverType == "jellyfin") {
        if (rawExternalId in cache.existingByExternalId) return rawExternalId
        val compact = rawExternalId.replace("-", "").lowercase()
        cache.existingByCompactJellyfinId[compact]?.let { return it.externalUserId }
        return compact
    }

    return rawExternalId
}

private fun validateTracearrRow(
    row: TracearrSourceHistoryRow,
    mediaType: String,
    serverName: String,
    warnings: MutableList<String>,
): ValidatedTracearrRow? {
    val chainId =
        row.referenceId?.trim()?.takeIf { it.isNotEmpty() }
            ?: row.id?.trim()?.takeIf { it.isNotEmpty() }
    val title = row.mediaTitle?.trim()?.takeIf { it.isNotEmpty() }
    if (chainId == null || title == null) {
        warnings.addTracearrWarning(
            "Skipped Tracearr row on '$serverName': missing chain ID or media title",
        )
        return null
    }

    val startedAtMs = parseIsoEpochMs(row.startedAt)
    val stoppedAtMs = parseIsoEpochMs(row.stoppedAt)
    if (startedAtMs <= 0L || stoppedAtMs <= 0L) {
        warnings.addTracearrWarning(
            "Skipped Tracearr play '$chainId' on '$serverName': invalid started_at or stopped_at timestamp",
        )
        return null
    }
    if (stoppedAtMs < startedAtMs) {
        warnings.addTracearrWarning(
            "Skipped Tracearr play '$chainId' on '$serverName': stopped_at precedes started_at",
        )
        return null
    }

    val ratingKey =
        row.ratingKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: run {
                val fallbackKey = "tracearr-media:${row.mediaId?.trim()?.takeIf { it.isNotEmpty() } ?: chainId}"
                warnings.addTracearrWarning(
                    "Tracearr play '$chainId' ('$title') had no rating_key; imported with fallback '$fallbackKey'",
                )
                fallbackKey
            }

    return ValidatedTracearrRow(
        row = row,
        chainId = chainId,
        mediaType = mediaType,
        title = title,
        ratingKey = ratingKey,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )
}

private fun buildCanonicalPlay(
    validated: ValidatedTracearrRow,
    userExternalId: String,
    userName: String?,
): CanonicalImportRecord.Play {
    val raw = validated.row
    val isEpisode = validated.mediaType == "episode"
    val isTrack = validated.mediaType == "track"

    val durationMs = (raw.totalDurationMs ?: 0L).coerceAtLeast(0L)
    val viewOffsetMs = (raw.progressMs ?: 0L).coerceAtLeast(0L)
    val rawDurationMs = raw.durationMs
    val watchedDurationSec =
        if (rawDurationMs != null) {
            (rawDurationMs.coerceAtLeast(0L) / MILLIS_PER_SECOND)
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        } else {
            (((validated.stoppedAtMs - validated.startedAtMs) / MILLIS_PER_SECOND).coerceAtLeast(0L))
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }

    val grandparentTitle =
        when {
            isEpisode -> raw.showTitle?.trim()?.takeIf { it.isNotEmpty() }
            isTrack -> raw.artistName?.trim()?.takeIf { it.isNotEmpty() }
            else -> null
        }
    val parentTitle =
        when {
            isTrack -> raw.albumName?.trim()?.takeIf { it.isNotEmpty() }
            isEpisode -> raw.seasonNumber?.let { "Season $it" }
            else -> null
        }
    val parentIndex = if (isEpisode) raw.seasonNumber else if (isTrack) raw.discNumber else null
    val mediaIndex = if (isEpisode) raw.episodeNumber else if (isTrack) raw.trackNumber else null

    val playerName =
        raw.player?.trim()?.takeIf { it.isNotEmpty() }
            ?: raw.device?.trim()?.takeIf { it.isNotEmpty() }
    val playerProduct = raw.product?.trim()?.takeIf { it.isNotEmpty() }

    return CanonicalImportRecord.Play(
        sourcePlayId = validated.chainId,
        userExternalId = userExternalId,
        userName = userName,
        media =
            CanonicalImportMedia(
                ratingKey = validated.ratingKey,
                mediaType = validated.mediaType,
                title = validated.title,
                parentTitle = parentTitle,
                grandparentTitle = grandparentTitle,
                parentIndex = parentIndex,
                mediaIndex = mediaIndex,
                year = raw.year,
                thumbPath = raw.thumbPath?.trim()?.takeIf { it.isNotEmpty() },
                librarySectionKey = raw.libraryId?.trim()?.takeIf { it.isNotEmpty() },
                durationMs = durationMs,
            ),
        player =
            CanonicalImportPlayer(
                playerName = playerName,
                playerPlatform =
                    PlayerPlatformNormalizer.resolvePlatform(
                        platform = raw.platform,
                        product = playerProduct,
                        title = playerName,
                    ),
                playerProduct = playerProduct,
            ),
        streamTech = mapTracearrStreamTech(raw, validated.mediaType),
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = 0,
        reportedCompletionPercent = raw.percentComplete,
        reportedWatched = if (raw.watched) true else null,
        trackWatchedHint = raw.watched,
        startedAtMs = validated.startedAtMs,
        stoppedAtMs = validated.stoppedAtMs,
    )
}

private fun mapTracearrStreamTech(
    raw: TracearrSourceHistoryRow,
    mediaType: String,
): CanonicalImportStreamTech {
    val isTrack = mediaType == "track"
    val videoDecision = ImportPlayNormalizer.normalizeDecisionOrNull(raw.videoDecision)
    val audioDecision = ImportPlayNormalizer.normalizeDecisionOrNull(raw.audioDecision)
    val containerDecision = ImportPlayNormalizer.normalizeDecisionOrNull(raw.transcodeInfo?.containerDecision)
    val streamDecision =
        ImportPlayNormalizer.resolveStreamDecision(
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            containerDecision = containerDecision,
            isTranscodeHint = raw.isTranscode,
        )
    val isVideoTranscode =
        ImportPlayNormalizer.isVideoTranscode(
            isTrack = isTrack,
            streamDecision = streamDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
        )
    val hwTranscode =
        isVideoTranscode &&
            (
                !raw.transcodeInfo?.hwDecoding.isNullOrBlank() ||
                    !raw.transcodeInfo?.hwEncoding.isNullOrBlank()
            )
    val hdrToneMapped =
        ImportPlayNormalizer.isHdrToneMapped(
            isVideoTranscode = isVideoTranscode,
            sourceDynamicRange = raw.sourceVideoDetails?.dynamicRange,
            streamDynamicRange = raw.streamVideoDetails?.dynamicRange,
        )
    val sourceResolution =
        ImportPlayNormalizer.classifyResolution(raw.sourceVideoWidth, raw.sourceVideoHeight)
            ?: ImportPlayNormalizer.normalizeResolutionLabel(raw.resolution)
    val transcodeResolution =
        ImportPlayNormalizer
            .classifyResolution(raw.streamVideoDetails?.width, raw.streamVideoDetails?.height)
            ?.takeIf { videoDecision == "transcode" }
    val serverTranscodeReasons =
        raw.transcodeInfo
            ?.reasons
            ?.mapNotNull { it.trim().takeIf { token -> token.isNotEmpty() } }
            .orEmpty()

    return CanonicalImportStreamTech(
        streamDecision = streamDecision,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        hwTranscode = hwTranscode,
        videoCodec = ImportPlayNormalizer.knownCodec(raw.sourceVideoCodec, lowercase = true),
        audioCodec = ImportPlayNormalizer.knownCodec(raw.sourceAudioCodec, lowercase = true),
        videoResolution = sourceResolution,
        bandwidthKbps = raw.bitrate?.takeIf { it > 0 },
        transcodeVideoCodec =
            ImportPlayNormalizer.knownCodec(raw.streamVideoCodec, lowercase = true)?.takeIf { videoDecision == "transcode" },
        transcodeAudioCodec =
            ImportPlayNormalizer.knownCodec(raw.streamAudioCodec, lowercase = true)?.takeIf { audioDecision == "transcode" },
        container = ImportPlayNormalizer.knownCodec(raw.transcodeInfo?.sourceContainer, lowercase = true),
        transcodeContainer =
            ImportPlayNormalizer
                .knownCodec(raw.transcodeInfo?.streamContainer, lowercase = true)
                ?.takeIf { streamDecision != "direct_play" },
        subtitleDecision = raw.subtitleInfo?.decision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
        subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(raw.subtitleInfo?.codec),
        transcodeVideoResolution = transcodeResolution,
        audioChannels = raw.sourceAudioChannels?.takeIf { it > 0 },
        transcodeAudioChannels =
            raw.streamAudioDetails?.channels?.takeIf { it > 0 && audioDecision == "transcode" },
        hdrToneMapped = hdrToneMapped,
        serverTranscodeReasons = serverTranscodeReasons,
    )
}

private fun isActiveSession(row: TracearrSourceHistoryRow): Boolean {
    if (row.stoppedAt.isNullOrBlank()) return true
    val state = row.state?.trim()?.lowercase()
    return state != null && state in ACTIVE_SESSION_STATES
}

private fun parseIsoEpochMs(raw: String?): Long {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return 0L
    return Either.catch { Instant.parse(trimmed).toEpochMilli() }.getOrNull() ?: 0L
}
