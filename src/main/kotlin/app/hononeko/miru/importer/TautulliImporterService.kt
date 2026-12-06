package app.hononeko.miru.importer

import app.hononeko.miru.adapter.PlayerPlatformNormalizer
import app.hononeko.miru.analytics.service.TranscodeCauseClassifier
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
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
private const val PERCENT_SCALE = 100.0
private const val DEFAULT_IMPORT_SERVER_MACHINE_ID = "tautulli-import"
private const val DRY_RUN_SERVER_ID = "dry-run-server"

/**
 * Imports historical users and playback sessions from a Tautulli SQLite database into Miru using
 * bounded-memory streaming batches.
 */
class TautulliImporterService(
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val fallbackBaseUrl: String = "http://localhost:32400",
    private val defaultWatchedThresholdPercent: Int = DEFAULT_TAUTULLI_WATCHED_THRESHOLD_PERCENT,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    /** Where the name of a person with a Miru account goes; without it, names go on media users only. */
    private val authAccountRepository: AuthAccountRepository? = null,
    /** Called after the import named an account, which signed-in sessions of that account cache. */
    private val onAccountProfileChanged: (accountId: String) -> Unit = {},
    /** Called after a non-dry-run import commits new plays (e.g. to invalidate persisted Wrapped snapshots). */
    private val onHistoryImported: suspend () -> Unit = {},
) {
    private val logger = LoggerFactory.getLogger(TautulliImporterService::class.java)

    @Suppress("LongMethod")
    suspend fun import(
        file: Path,
        options: TautulliImportOptions = TautulliImportOptions(watchedThresholdPercent = defaultWatchedThresholdPercent),
        onProgress: (TautulliImportProgress) -> Unit = {},
    ): Either<MiruError, TautulliImportReport> =
        either {
            currentCoroutineContext().ensureActive()
            onProgress(TautulliImportProgress(phase = TautulliImportPhase.OPENING))

            TautulliSqliteReader.open(file).bind().use { session ->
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

                val batchState = BatchImportState(batchSize = batchSize)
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
                            historyImported = batchState.importedCount,
                            historySkippedDuplicate = batchState.skippedDuplicateCount,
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
                                        batchState.buffer += record
                                        if (batchState.buffer.size >= batchSize) {
                                            flushBatch(options.dryRun, batchState).bind()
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

                if (currentGroup.isNotEmpty()) {
                    batchState.buffer +=
                        mergeGroup(
                            group = currentGroup,
                            serverId = serverId,
                            userIdByExternalId = userIdByExternalId,
                            watchedThresholdPercent = thresholdPercent,
                        )
                    currentGroup.clear()
                }
                if (batchState.buffer.isNotEmpty()) {
                    flushBatch(options.dryRun, batchState).bind()
                    emitImportingProgress()
                }

                if (!options.dryRun && batchState.importedCount > 0) {
                    onHistoryImported()
                }

                logger.info(
                    "Tautulli import completed (dryRun={}, serverId={}, users={}, rowsRead={}, imported={}, skipped={}, malformed={})",
                    options.dryRun,
                    serverId,
                    discoveredUsers.size,
                    streamSummary.historyRowsRead,
                    batchState.importedCount,
                    batchState.skippedDuplicateCount,
                    malformedRows,
                )

                val report =
                    TautulliImportReport(
                        dryRun = options.dryRun,
                        serverId = serverId,
                        usersDiscovered = discoveredUsers.size,
                        usersUpserted = usersUpserted,
                        historyRowsRead = streamSummary.historyRowsRead,
                        historyImported = batchState.importedCount,
                        historySkippedDuplicate = batchState.skippedDuplicateCount,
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
        session: TautulliSqliteSession,
    ): Either<MiruError.ValidationError, HistoryUserHints> {
        val lastSeenByExternalId = linkedMapOf<String, Long>()
        val fallbackNameByExternalId = linkedMapOf<String, String?>()

        return session.scanHistoryUsers { hint ->
            val ratingKey = hint.ratingKey?.trim()?.takeIf { it.isNotEmpty() }
            val title = hint.title?.trim()?.takeIf { it.isNotEmpty() } ?: hint.fullTitle?.trim()?.takeIf { it.isNotEmpty() }
            if (ratingKey == null || title == null) return@scanHistoryUsers

            val startedAtMs = normalizeEpochMs(hint.started)
            if (startedAtMs <= 0L) return@scanHistoryUsers

            val rawStopped = hint.stopped
            val stoppedAtMs =
                if (rawStopped == null || rawStopped <= 0L) {
                    startedAtMs
                } else {
                    normalizeEpochMs(rawStopped)
                }
            if (stoppedAtMs < startedAtMs) return@scanHistoryUsers

            val externalUserId =
                hint.userId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: hint.user?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "unknown"

            val prev = lastSeenByExternalId[externalUserId]
            if (prev == null || stoppedAtMs > prev) {
                lastSeenByExternalId[externalUserId] = stoppedAtMs
            }
            if (externalUserId !in fallbackNameByExternalId) {
                fallbackNameByExternalId[externalUserId] = hint.user?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.map {
            HistoryUserHints(
                lastSeenByExternalId = lastSeenByExternalId,
                fallbackNameByExternalId = fallbackNameByExternalId,
            )
        }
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

    private class BatchImportState(
        batchSize: Int,
    ) {
        val buffer = ArrayList<PlaybackHistoryRecord>(batchSize)
        var batchIndex: Int = 0
        var importedCount: Int = 0
        var skippedDuplicateCount: Int = 0
    }

    private data class DiscoveredUser(
        val externalUserId: String,
        val username: String,
        /** Tautulli's own name for the user, which its admin sets; null when it has none. */
        val friendlyName: String?,
        val email: String?,
        val thumbUrl: String?,
        val isAdmin: Boolean,
        val lastSeenAtMs: Long?,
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
    ): Map<String, DiscoveredUser> {
        val lastSeenByExternalId = historyUsers.lastSeenByExternalId
        val discovered = linkedMapOf<String, DiscoveredUser>()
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
                DiscoveredUser(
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
                    DiscoveredUser(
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
        users: List<DiscoveredUser>,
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
                val existing = userRepository.findByExternalId(serverId, user.externalUserId).bind()
                val effectiveLastSeen =
                    listOfNotNull(existing?.lastSeenAtMs, user.lastSeenAtMs).maxOrNull()
                // A user the media server already synced keeps its data; Tautulli only fills what is missing. Tautulli
                // has no name of the server's own, so a new user's synced name stays empty until the user sync runs.
                val saved =
                    userRepository
                        .upsert(
                            UserRecord(
                                id = existing?.id ?: idGenerator(),
                                serverId = serverId,
                                externalUserId = user.externalUserId,
                                username = existing?.username ?: user.username,
                                displayName = existing?.displayName,
                                email = existing?.email ?: user.email,
                                thumbUrl = existing?.thumbUrl ?: user.thumbUrl,
                                isAdmin = existing?.isAdmin ?: user.isAdmin,
                                lastSeenAtMs = effectiveLastSeen,
                                createdAtMs = existing?.createdAtMs ?: nowMs,
                                updatedAtMs = nowMs,
                                // Only the media server's user sync knows who has access; the import leaves that alone.
                                deactivatedAtMs = existing?.deactivatedAtMs,
                            ),
                        ).bind()
                importName(saved, user, nowMs).bind()
                idMap[user.externalUserId] = saved.id
                upserted++
            }
            idMap to upserted
        }

    /**
     * Makes Tautulli's friendly_name the person's name when they have none: Tautulli's admin chose it, the way a Miru
     * admin names a person. Tautulli falls back to the username, so a friendly_name that repeats the username or the
     * synced name is no name of its own. It goes on the person's account when the media user is linked to one, else
     * on the media user, and never replaces a name already set.
     */
    private suspend fun importName(
        saved: UserRecord,
        user: DiscoveredUser,
        nowMs: Long,
    ): Either<MiruError, Unit> =
        either {
            val name =
                user.friendlyName
                    ?.filterNot { it.isISOControl() }
                    ?.trim()
                    ?.take(AuthService.MAX_DISPLAY_NAME_LENGTH)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@either
            val repeatsAnotherName =
                name == user.username.trim() ||
                    name == saved.username.trim() ||
                    name == saved.displayName?.trim()
            if (repeatsAnotherName) return@either
            val accounts = authAccountRepository
            val accountId = accounts?.findAccountIdByMediaUserId(saved.id)?.bind()
            if (accounts != null && accountId != null) {
                if (accounts.setDisplayNameIfUnset(accountId, name, updatedAtMs = nowMs).bind()) {
                    onAccountProfileChanged(accountId)
                }
            } else if (saved.alias == null) {
                userRepository.setAliasIfUnset(saved.id, name, updatedAtMs = nowMs).bind()
            }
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
        val hasTrackPlaybackSignal = hasWatchedStatusFlag || watchedDurationSec > 0
        val useTrackFallbackOffset = isTrack && durationMs > 0L && viewOffsetMs == 0L
        val effectiveViewOffsetMs =
            if (useTrackFallbackOffset && hasTrackPlaybackSignal) {
                val fromDuration = watchedDurationSec.toLong() * MILLIS_PER_SECOND
                (if (hasWatchedStatusFlag) maxOf(fromDuration, durationMs) else fromDuration).coerceAtMost(durationMs)
            } else {
                viewOffsetMs
            }
        val completionPercent =
            if (durationMs > 0L) {
                ((effectiveViewOffsetMs.toDouble() / durationMs.toDouble()) * PERCENT_SCALE).coerceIn(0.0, PERCENT_SCALE)
            } else {
                0.0
            }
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

    private suspend fun flushBatch(
        dryRun: Boolean,
        state: BatchImportState,
    ): Either<MiruError, Unit> =
        either {
            currentCoroutineContext().ensureActive()
            val chunk = state.buffer.toList()
            state.buffer.clear()
            state.batchIndex++

            val serverId = chunk.firstOrNull()?.serverId
            val scopedKeys = chunk.mapNotNull { it.externalImportKey }.toSet()
            // Legacy Miru 1.x imports wrote "tautulli:<refId>" without serverId; check those only for the SAME server
            // so re-importing into an upgraded server remains idempotent while a second Plex server never collides.
            val legacyKeyByScopedKey =
                if (serverId != null) {
                    val prefix = "tautulli:$serverId:"
                    scopedKeys.mapNotNull { key ->
                        if (key.startsWith(prefix)) key to "tautulli:${key.removePrefix(prefix)}" else null
                    }.toMap()
                } else {
                    emptyMap()
                }
            val existingLegacyOnServer =
                if (serverId != null && legacyKeyByScopedKey.isNotEmpty()) {
                    playbackHistoryRepository
                        .findExistingImportKeysForServer(serverId, legacyKeyByScopedKey.values.toSet())
                        .bind()
                } else {
                    emptySet()
                }

            if (dryRun) {
                val existingScoped = playbackHistoryRepository.findExistingImportKeys(scopedKeys).bind()
                val existingCount =
                    chunk.count { record ->
                        val key = record.externalImportKey
                        key != null && (key in existingScoped || legacyKeyByScopedKey[key] in existingLegacyOnServer)
                    }
                state.skippedDuplicateCount += existingCount
                state.importedCount += (chunk.size - existingCount)
            } else {
                val filteredChunk =
                    if (existingLegacyOnServer.isEmpty()) {
                        chunk
                    } else {
                        chunk.filter { record ->
                            val key = record.externalImportKey
                            key == null || legacyKeyByScopedKey[key] !in existingLegacyOnServer
                        }
                    }
                val skippedByLegacy = chunk.size - filteredChunk.size
                val inserted =
                    if (filteredChunk.isEmpty()) {
                        0
                    } else {
                        playbackHistoryRepository.insertBatchIfAbsentByImportKey(filteredChunk).bind()
                    }
                state.importedCount += inserted
                state.skippedDuplicateCount += skippedByLegacy + (filteredChunk.size - inserted)
                logger.info(
                    "Imported Tautulli history batch {} (batchSize={}, inserted={}, skipped={})",
                    state.batchIndex,
                    chunk.size,
                    inserted,
                    chunk.size - inserted,
                )
            }
        }

    private fun mapStreamTech(raw: TautulliHistoryRow): StreamTechRecord {
        val isTrack = raw.mediaType?.trim()?.equals("track", ignoreCase = true) == true
        val videoDecision = normalizeDecisionOrNull(raw.videoDecision)
        val audioDecision = normalizeDecisionOrNull(raw.audioDecision)
        val streamDecision = resolveStreamDecision(raw.transcodeDecision, videoDecision, audioDecision)
        val isVideoTranscode =
            !isTrack &&
                (
                    videoDecision == "transcode" ||
                        (videoDecision == null && audioDecision != "transcode" && streamDecision == "transcode")
                )
        val hwTranscode = isVideoTranscode && (raw.transcodeHwDecoding == 1 || raw.transcodeHwEncoding == 1)
        val srcDynamicRange = raw.videoDynamicRange?.trim()?.lowercase()
        val dstDynamicRange = raw.streamVideoDynamicRange?.trim()?.lowercase()
        val sourceIsHdr =
            srcDynamicRange != null &&
                (
                    srcDynamicRange.contains("hdr") ||
                        srcDynamicRange.contains("dolby") ||
                        srcDynamicRange == "dv" ||
                        srcDynamicRange.contains("hlg")
                )
        val outputIsSdr = dstDynamicRange == null || dstDynamicRange == "sdr"
        val hdrToneMapped = isVideoTranscode && sourceIsHdr && outputIsSdr
        return StreamTechRecord(
            streamDecision = streamDecision,
            videoDecision = videoDecision,
            audioDecision = audioDecision,
            hwTranscode = hwTranscode,
            // Do not fall back to the output stream codec for a stream that was transcoded.
            videoCodec = knownCodec(raw.videoCodec) ?: knownCodec(raw.streamVideoCodec)?.takeIf { videoDecision != "transcode" },
            audioCodec = knownCodec(raw.audioCodec) ?: knownCodec(raw.streamAudioCodec)?.takeIf { audioDecision != "transcode" },
            videoResolution = raw.videoResolution ?: raw.streamVideoResolution?.takeIf { videoDecision != "transcode" },
            transcodeVideoResolution = raw.streamVideoResolution?.takeIf { videoDecision == "transcode" },
            bandwidthKbps = raw.bandwidth ?: raw.bitrate,
            // Tautulli's transcode_* columns mirror Plex's transcode session; stream_* describe what
            // reached the player and fill in for databases without them.
            transcodeVideoCodec =
                (knownCodec(raw.transcodeVideoCodec) ?: knownCodec(raw.streamVideoCodec))?.takeIf { videoDecision == "transcode" },
            transcodeAudioCodec =
                (knownCodec(raw.transcodeAudioCodec) ?: knownCodec(raw.streamAudioCodec))?.takeIf { audioDecision == "transcode" },
            container = knownCodec(raw.container),
            transcodeContainer =
                (knownCodec(raw.transcodeContainer) ?: knownCodec(raw.streamContainer))?.takeIf { streamDecision != "direct_play" },
            subtitleDecision = raw.streamSubtitleDecision?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
            subtitleCodec = TranscodeCauseClassifier.normalizeSubtitleCodec(raw.streamSubtitleCodec ?: raw.subtitleCodec),
            audioChannels = raw.audioChannels?.takeIf { it > 0 },
            transcodeAudioChannels = raw.streamAudioChannels?.takeIf { it > 0 && audioDecision == "transcode" },
            hdrToneMapped = hdrToneMapped,
        )
    }

    private fun knownCodec(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && it != "*" }

    private fun normalizeEpochMs(raw: Long?): Long {
        if (raw == null || raw <= 0L) return 0L
        return if (raw < SECONDS_TIMESTAMP_THRESHOLD) raw * MILLIS_PER_SECOND else raw
    }

    private fun normalizeDecisionOrNull(raw: String?): String? {
        val norm = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when (norm) {
            "direct play", "directplay", "direct_play" -> "direct_play"
            "copy", "direct stream", "directstream", "direct_stream" -> "direct_stream"
            "transcode" -> "transcode"
            else -> norm
        }
    }

    private fun resolveStreamDecision(
        transcodeDecision: String?,
        videoDecision: String?,
        audioDecision: String?,
    ): String {
        val primary = normalizeDecisionOrNull(transcodeDecision)
        if (primary != null) return primary
        return when {
            videoDecision == "transcode" || audioDecision == "transcode" -> "transcode"
            videoDecision == "direct_stream" || audioDecision == "direct_stream" -> "direct_stream"
            else -> "direct_play"
        }
    }
}
