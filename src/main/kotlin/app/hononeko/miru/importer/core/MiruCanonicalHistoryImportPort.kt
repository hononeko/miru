package app.hononeko.miru.importer.core

import app.hononeko.miru.analytics.persistence.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.ExposedWrappedSnapshotRepository
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.model.classify
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.Logger
import java.util.UUID

/**
 * Default Miru persistence-backed implementation of [CanonicalHistoryImportPort].
 *
 * Centralizes manifest/play validation, non-destructive user upserts, play normalization,
 * transcode-cause classification, bounded-memory batched idempotent writes, user `lastSeenAtMs`
 * updates, and post-import snapshot invalidation behind a single inbound boundary.
 */
class MiruCanonicalHistoryImportPort(
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    authAccountRepository: AuthAccountRepository? = null,
    onAccountProfileChanged: (accountId: String) -> Unit = {},
    private val onHistoryImported: suspend () -> Unit = {},
) : CanonicalHistoryImportPort {
    private val userWriter =
        ImportedUserWriter(
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            idGenerator = idGenerator,
            onAccountProfileChanged = onAccountProfileChanged,
        )

    override suspend fun listTargetServers(): Either<MiruError, List<CanonicalImportTargetServer>> =
        mediaServerRepository.findAll().map { servers -> servers.map { it.toTargetServer() } }

    override suspend fun findTargetServerById(id: String): Either<MiruError, CanonicalImportTargetServer?> =
        mediaServerRepository.findById(id).map { it?.toTargetServer() }

    override suspend fun findTargetServerByMachineId(machineId: String): Either<MiruError, CanonicalImportTargetServer?> =
        mediaServerRepository.findByMachineId(machineId).map { it?.toTargetServer() }

    override suspend fun createPlaceholderServer(
        request: CanonicalPlaceholderServerRequest,
    ): Either<MiruError, CanonicalImportTargetServer> {
        val nowMs = clock()
        return mediaServerRepository
            .upsert(
                MediaServerRecord(
                    id = idGenerator(),
                    name = request.name,
                    serverType = request.serverType,
                    machineId = request.machineId,
                    baseUrl = request.baseUrl,
                    encryptedToken = null,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                ),
            ).map { it.toTargetServer() }
    }

    override suspend fun listExistingUsers(serverId: String): Either<MiruError, List<CanonicalExistingUserHint>> =
        userRepository.findByServer(serverId).map { users ->
            users.map { user ->
                CanonicalExistingUserHint(
                    externalUserId = user.externalUserId,
                    username = user.username,
                    isAdmin = user.isAdmin,
                )
            }
        }

    @Suppress("LongMethod")
    override suspend fun importStream(
        manifest: CanonicalImportRecord.Manifest,
        options: CanonicalImportOptions,
        produce: suspend (CanonicalImportWriter) -> Either<MiruError, Unit>,
    ): Either<MiruError, CanonicalImportResult> =
        either {
            currentCoroutineContext().ensureActive()
            CanonicalImportNdjson.validateManifest(manifest).bind()
            val serverId = options.serverId.trim()
            ensure(serverId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Canonical import target serverId must not be blank",
                    fieldErrors = mapOf("serverId" to "must not be blank"),
                )
            }

            val normalizedSource = manifest.source.trim().lowercase()
            val nowMs = clock()
            val thresholdPercent = options.watchedThresholdPercent.coerceIn(1, 100)
            val batchSize = options.batchSize.coerceAtLeast(1)

            val existingByExternalId: Map<String, UserRecord> =
                if (options.dryRun) {
                    emptyMap()
                } else {
                    userRepository.findByServer(serverId).bind().associateBy { it.externalUserId }
                }
            val userState =
                ImportSessionUserState(
                    serverId = serverId,
                    dryRun = options.dryRun,
                    nowMs = nowMs,
                    existingByExternalId = existingByExternalId,
                )

            val historySink =
                HistoryBatchImportSink(
                    playbackHistoryRepository = playbackHistoryRepository,
                    dryRun = options.dryRun,
                    batchSize = batchSize,
                    legacyKeyResolver = options.legacyKeyResolver,
                    onBatchFlushed = options.onBatchFlushed,
                )

            val warnings = mutableListOf<String>()
            var playsRead = 0
            var malformedPlays = 0

            val writer =
                object : CanonicalImportWriter {
                    override suspend fun emitUser(user: CanonicalImportRecord.User): Either<MiruError, Unit> =
                        either {
                            currentCoroutineContext().ensureActive()
                            ensureUserResolved(userState, user).bind()
                        }

                    override suspend fun emitPlay(play: CanonicalImportRecord.Play): Either<MiruError, Unit> =
                        either {
                            currentCoroutineContext().ensureActive()
                            playsRead++
                            val validationError = validatePlay(play)
                            if (validationError != null) {
                                malformedPlays++
                                warnings.addCanonicalWarning(validationError)
                                return@either
                            }

                            val extUserId = play.userExternalId.trim().ifEmpty { "unknown" }
                            val miruUserId =
                                userState.miruUserIdByExternalId[extUserId]
                                    ?: ensureUserResolved(
                                        userState,
                                        CanonicalImportRecord.User(
                                            externalUserId = extUserId,
                                            username = play.userName?.trim()?.takeIf { it.isNotEmpty() } ?: "user-$extUserId",
                                            lastSeenAtMs = play.stoppedAtMs,
                                        ),
                                    ).bind()
                            userState.recordLastSeen(miruUserId, play.stoppedAtMs)

                            val record =
                                buildPlaybackHistoryRecord(
                                    source = normalizedSource,
                                    serverId = serverId,
                                    miruUserId = miruUserId,
                                    play = play,
                                    watchedThresholdPercent = thresholdPercent,
                                )
                            historySink.add(record).bind()
                        }
                }

            produce(writer).bind()
            historySink.flush().bind()

            if (!options.dryRun) {
                flushUserLastSeenUpdates(userState, nowMs).bind()
            }
            if (!options.dryRun && options.invalidateAfterImport && historySink.importedCount > 0) {
                onHistoryImported()
            }

            CanonicalImportResult(
                serverId = serverId,
                dryRun = options.dryRun,
                source = normalizedSource,
                usersDiscovered = userState.discoveredCount,
                usersUpserted = userState.upsertedCount,
                playsRead = playsRead,
                playsImported = historySink.importedCount,
                playsSkippedDuplicate = historySink.skippedDuplicateCount,
                malformedPlays = malformedPlays,
                warnings = warnings.take(MAX_CANONICAL_IMPORT_WARNINGS),
            )
        }

    override suspend fun importRecords(
        records: Sequence<CanonicalImportRecord>,
        options: CanonicalImportOptions,
    ): Either<MiruError, CanonicalImportResult> =
        either {
            val iterator = records.iterator()
            ensure(iterator.hasNext()) {
                MiruError.ValidationError("Canonical import stream is empty (missing manifest record)")
            }
            val first = iterator.next()
            ensure(first is CanonicalImportRecord.Manifest) {
                MiruError.ValidationError("Canonical import stream must begin with a 'manifest' record")
            }
            importStream(manifest = first, options = options) { writer ->
                either {
                    while (iterator.hasNext()) {
                        currentCoroutineContext().ensureActive()
                        when (val record = iterator.next()) {
                            is CanonicalImportRecord.Manifest ->
                                raise(MiruError.ValidationError("Unexpected duplicate 'manifest' record in canonical import stream"))
                            is CanonicalImportRecord.User -> writer.emitUser(record).bind()
                            is CanonicalImportRecord.Play -> writer.emitPlay(record).bind()
                        }
                    }
                }
            }.bind()
        }

    override suspend fun notifyHistoryImported() {
        onHistoryImported()
    }

    private suspend fun ensureUserResolved(
        state: ImportSessionUserState,
        user: CanonicalImportRecord.User,
    ): Either<MiruError, String> =
        either {
            val extId = user.externalUserId.trim().ifEmpty { "unknown" }
            state.miruUserIdByExternalId[extId]?.let { existingId ->
                user.lastSeenAtMs?.let { state.recordLastSeen(existingId, it) }
                return@either existingId
            }

            val profile =
                ImportedUserProfile(
                    externalUserId = extId,
                    username = user.username.trim().ifEmpty { "user-$extId" },
                    friendlyName = user.friendlyName?.trim()?.takeIf { it.isNotEmpty() },
                    email = user.email?.trim()?.takeIf { it.isNotEmpty() },
                    thumbUrl = user.thumbUrl?.trim()?.takeIf { it.isNotEmpty() },
                    isAdmin = user.isAdmin,
                    lastSeenAtMs = user.lastSeenAtMs,
                )

            val miruUserId =
                if (state.dryRun) {
                    "dry-run-user-${state.serverId}-$extId"
                } else {
                    val saved =
                        userWriter
                            .upsertNonDestructive(
                                serverId = state.serverId,
                                profile = profile,
                                nowMs = state.nowMs,
                                existingHint = state.existingByExternalId[extId],
                            ).bind()
                    state.writtenLastSeenByMiruUserId[saved.id] = saved.lastSeenAtMs
                    state.upsertedCount++
                    saved.id
                }

            state.miruUserIdByExternalId[extId] = miruUserId
            state.discoveredCount++
            user.lastSeenAtMs?.let { state.recordLastSeen(miruUserId, it) }
            miruUserId
        }

    private suspend fun flushUserLastSeenUpdates(
        state: ImportSessionUserState,
        nowMs: Long,
    ): Either<MiruError, Unit> =
        either {
            for ((miruUserId, maxSeenMs) in state.maxLastSeenByMiruUserId) {
                val written = state.writtenLastSeenByMiruUserId[miruUserId]
                if (written == null || maxSeenMs > written) {
                    userRepository.updateLastSeen(id = miruUserId, lastSeenAtMs = maxSeenMs, updatedAtMs = nowMs).bind()
                }
            }
        }

    private fun validatePlay(play: CanonicalImportRecord.Play): String? {
        if (play.media.ratingKey.trim().isEmpty()) {
            return "Skipped canonical play '${play.sourcePlayId ?: "<no-id>"}': missing media.ratingKey"
        }
        if (play.media.title.trim().isEmpty()) {
            return "Skipped canonical play '${play.sourcePlayId ?: "<no-id>"}': missing media.title"
        }
        if (play.startedAtMs <= 0L) {
            return "Skipped canonical play '${play.sourcePlayId ?: "<no-id>"}': invalid startedAtMs"
        }
        if (play.stoppedAtMs < play.startedAtMs) {
            return "Skipped canonical play '${play.sourcePlayId ?: "<no-id>"}': stoppedAtMs precedes startedAtMs"
        }
        return null
    }

    private fun buildPlaybackHistoryRecord(
        source: String,
        serverId: String,
        miruUserId: String,
        play: CanonicalImportRecord.Play,
        watchedThresholdPercent: Int,
    ): PlaybackHistoryRecord {
        val mediaType = play.media.mediaType.trim().lowercase().ifEmpty { "unknown" }
        val isTrack = mediaType == "track"
        val durationMs = play.media.durationMs.coerceAtLeast(0L)
        val viewOffsetMs = play.viewOffsetMs.coerceAtLeast(0L)
        val watchedDurationSec = play.watchedDurationSec.coerceAtLeast(0)
        val pausedDurationSec = play.pausedDurationSec.coerceAtLeast(0)

        val effectiveViewOffsetMs =
            ImportPlayNormalizer.effectiveViewOffsetMs(
                isTrack = isTrack,
                durationMs = durationMs,
                viewOffsetMs = viewOffsetMs,
                watchedDurationSec = watchedDurationSec,
                hasWatchedFlag = play.trackWatchedHint || (play.reportedWatched == true),
            )
        val completionPercent =
            ImportPlayNormalizer.completionPercent(
                reportedPercent = play.reportedCompletionPercent,
                effectiveViewOffsetMs = effectiveViewOffsetMs,
                durationMs = durationMs,
            )
        val isWatched =
            (play.reportedWatched == true) ||
                completionPercent >= watchedThresholdPercent.toDouble() ||
                (isTrack && play.trackWatchedHint)

        val streamTech = play.streamTech.toPersistenceStreamTech()
        val classification = TranscodeCauseClassifier.classify(streamTech, mediaType)
        val importKey = CanonicalImportKeyBuilder.resolveImportKey(source, serverId, play)

        val resolvedPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = play.player.playerPlatform,
                platformVersion = play.player.playerPlatformVersion,
                product = play.player.playerProduct,
                title = play.player.playerName,
            )

        return PlaybackHistoryRecord(
            id = idGenerator(),
            serverId = serverId,
            userId = miruUserId,
            externalImportKey = importKey,
            media =
                MediaMetadataRecord(
                    ratingKey = play.media.ratingKey.trim(),
                    mediaType = mediaType,
                    title = play.media.title.trim(),
                    parentTitle = play.media.parentTitle?.trim()?.takeIf { it.isNotEmpty() },
                    grandparentTitle = play.media.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() },
                    parentIndex = play.media.parentIndex,
                    mediaIndex = play.media.mediaIndex,
                    year = play.media.year,
                    thumbPath = play.media.thumbPath?.trim()?.takeIf { it.isNotEmpty() },
                    librarySectionKey = play.media.librarySectionKey?.trim()?.takeIf { it.isNotEmpty() },
                    durationMs = durationMs,
                    providerGuid =
                        play.media.providerGuid?.trim()?.takeIf { it.isNotEmpty() }
                            ?: MediaProviderGuid.selectPrimary(MediaProviderGuid.normalizeAll(play.media.externalGuids)),
                    grandparentProviderGuid = play.media.grandparentProviderGuid?.trim()?.takeIf { it.isNotEmpty() },
                ),
            viewOffsetMs = viewOffsetMs,
            watchedDurationSec = watchedDurationSec,
            pausedDurationSec = pausedDurationSec,
            completionPercent = completionPercent,
            isWatched = isWatched,
            streamTech = streamTech,
            player =
                PlayerRecord(
                    playerName = play.player.playerName?.trim()?.takeIf { it.isNotEmpty() },
                    playerPlatform = resolvedPlatform,
                    playerProduct = play.player.playerProduct?.trim()?.takeIf { it.isNotEmpty() },
                    playerMachineId = play.player.playerMachineId?.trim()?.takeIf { it.isNotEmpty() },
                    ipAddress = play.player.ipAddress?.trim()?.takeIf { it.isNotEmpty() },
                    location = play.player.location?.trim()?.lowercase()?.takeIf { it.isNotEmpty() },
                ),
            startedAtMs = play.startedAtMs,
            stoppedAtMs = play.stoppedAtMs,
            primaryTranscodeCause = classification.primaryCode,
            transcodeCauses = classification.serializedCauses,
        )
    }

    private class ImportSessionUserState(
        val serverId: String,
        val dryRun: Boolean,
        val nowMs: Long,
        val existingByExternalId: Map<String, UserRecord>,
    ) {
        val miruUserIdByExternalId = LinkedHashMap<String, String>()
        val maxLastSeenByMiruUserId = LinkedHashMap<String, Long>()
        val writtenLastSeenByMiruUserId = LinkedHashMap<String, Long?>()
        var discoveredCount: Int = 0
        var upsertedCount: Int = 0

        fun recordLastSeen(
            miruUserId: String,
            timestampMs: Long,
        ) {
            val current = maxLastSeenByMiruUserId[miruUserId]
            if (current == null || timestampMs > current) {
                maxLastSeenByMiruUserId[miruUserId] = timestampMs
            }
        }
    }
}

/**
 * Convenience factory wiring a [MiruCanonicalHistoryImportPort] directly from a [DatabaseHandle]
 * for standalone CLI subcommands so source-specific CLIs never touch repositories or analytics directly.
 */
fun createCanonicalHistoryImportPort(
    handle: DatabaseHandle,
    includeAuthAccounts: Boolean = false,
    logger: Logger? = null,
): CanonicalHistoryImportPort {
    val wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(handle)
    val personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(handle)
    return MiruCanonicalHistoryImportPort(
        mediaServerRepository = ExposedMediaServerRepository(handle),
        userRepository = ExposedUserRepository(handle),
        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handle),
        authAccountRepository = if (includeAuthAccounts) ExposedAuthAccountRepository(handle) else null,
        onHistoryImported =
            createPostImportInvalidator(
                wrappedSnapshotRepository = wrappedSnapshotRepository,
                personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
                onHistoryOptimized = { handle.optimizeQueryPlanner() },
                logger = logger,
            ),
    )
}

private fun MediaServerRecord.toTargetServer(): CanonicalImportTargetServer =
    CanonicalImportTargetServer(
        id = id,
        name = name,
        serverType = serverType,
        machineId = machineId,
    )

private fun CanonicalImportStreamTech.toPersistenceStreamTech(): StreamTechRecord =
    StreamTechRecord(
        streamDecision = streamDecision,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        hwTranscode = hwTranscode,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        videoResolution = videoResolution,
        bandwidthKbps = bandwidthKbps,
        transcodeVideoCodec = transcodeVideoCodec,
        transcodeAudioCodec = transcodeAudioCodec,
        container = container,
        transcodeContainer = transcodeContainer,
        subtitleDecision = subtitleDecision,
        subtitleCodec = subtitleCodec,
        transcodeVideoResolution = transcodeVideoResolution,
        audioChannels = audioChannels,
        transcodeAudioChannels = transcodeAudioChannels,
        hdrToneMapped = hdrToneMapped,
        serverTranscodeReasons = TranscodeCauseClassifier.serializeServerTranscodeReasons(serverTranscodeReasons),
    )

private fun MutableList<String>.addCanonicalWarning(message: String) {
    if (size < MAX_CANONICAL_IMPORT_WARNINGS) {
        add(message)
    }
}
