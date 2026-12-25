package app.hononeko.miru.importer.core

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.persistence.exposed.ExposedPersonalHighlightsSnapshotRepository
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackWriteEnricher
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.meetsMinPlayDuration
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.Logger
import java.util.Locale
import java.util.UUID
import app.hononeko.miru.domain.PlayRichness

/**
 * Default Miru persistence-backed implementation of [CanonicalHistoryImportPort].
 *
 * Centralizes manifest/play validation, non-destructive user upserts, play normalization,
 * transcode-cause classification, bounded-memory batched idempotent writes, user `lastSeenAtMs`
 * updates, and post-import snapshot invalidation behind a single inbound boundary.
 */
@Suppress("LongParameterList")
class MiruCanonicalHistoryImportPort(
    private val mediaServerRepository: MediaServerRepository,
    private val userRepository: UserRepository,
    private val playbackHistoryRepository: PlaybackWriteRepository,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val authAccountRepository: AuthAccountRepository? = null,
    onAccountProfileChanged: (accountId: String) -> Unit = {},
    private val onHistoryImported: suspend () -> Unit = {},
    private val historyReadRepository: ImportHistoryQueryRepository? = null,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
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

    override suspend fun countSparseNativePlays(serverId: String): Either<MiruError, Long> =
        historyReadRepository?.countSparseNativePlaysByServer(serverId) ?: Either.Right(0L)

    @Suppress("LongMethod", "CyclomaticComplexMethod")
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
            val minPlayDurationSec = options.minPlayDurationSeconds.coerceAtLeast(0)
            val batchSize = options.batchSize.coerceAtLeast(1)
            val normalizedExcludedSections =
                options.excludedSectionKeys
                    .mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
                    .toSet()

            val existingByExternalId: Map<String, UserRecord> =
                userRepository.findByServer(serverId).bind().associateBy { it.externalUserId }
            val mediaUserToAccount: Map<String, String> =
                if (options.deduplicateCrossServer || authAccountRepository != null) {
                    authAccountRepository?.findAllMediaUserLinks()?.bind().orEmpty()
                } else {
                    emptyMap()
                }
            val userState =
                ImportSessionUserState(
                    serverId = serverId,
                    dryRun = options.dryRun,
                    nowMs = nowMs,
                    existingByExternalId = existingByExternalId,
                )

            val pendingExternalGuids = HashMap<String, List<String>>()
            val pendingGrandparentExternalGuids = HashMap<String, List<String>>()
            val semanticDeduplicator: BatchSemanticDeduplicator? =
                if (options.deduplicateCrossServer && historyReadRepository != null) {
                    SessionSemanticDeduplicator(
                        historyReadRepository = historyReadRepository,
                        mediaUserToAccount = mediaUserToAccount,
                        pendingExternalGuids = pendingExternalGuids,
                        toleranceMs = options.semanticDedupToleranceMs,
                        sinceMs = options.semanticDedupSinceMs,
                        pendingGrandparentExternalGuids = pendingGrandparentExternalGuids,
                        deduplicateWithinImport = options.deduplicateWithinImport,
                    )
                } else {
                    null
                }
            val incomingSourceIsSparse = PlayRichness.isSparseNativeImportKey("$normalizedSource:$serverId:probe")
            val sparsePlayUpgrader: BatchSparsePlayUpgrader? =
                if (options.upgradeSparsePlays && !incomingSourceIsSparse && historyReadRepository != null) {
                    SessionSparsePlayUpgrader(
                        serverId = serverId,
                        historyReadRepository = historyReadRepository,
                        pendingExternalGuids = pendingExternalGuids,
                        toleranceMs = options.semanticDedupToleranceMs,
                        sinceMs = options.semanticDedupSinceMs,
                        pendingGrandparentExternalGuids = pendingGrandparentExternalGuids,
                    )
                } else {
                    null
                }

            val warnings = mutableListOf<String>()
            val historySink =
                HistoryBatchImportSink(
                    playbackHistoryRepository = playbackHistoryRepository,
                    dryRun = options.dryRun,
                    batchSize = batchSize,
                    legacyKeyResolver = options.legacyKeyResolver,
                    semanticDeduplicator = semanticDeduplicator,
                    sparsePlayUpgrader = sparsePlayUpgrader,
                    onWarning = { warnings.addCanonicalWarning(it) },
                    onBatchFlushed = { delta ->
                        pendingExternalGuids.clear()
                        pendingGrandparentExternalGuids.clear()
                        options.onBatchFlushed(delta)
                    },
                )

            var playsRead = 0
            var playsSkippedMissingTimestamp = 0
            var playsSkippedExcludedLibrary = 0
            var playsSkippedShort = 0
            var playsSkippedUnsupportedMedia = 0
            var malformedPlays = 0

            val writer =
                object : CanonicalImportWriter {
                    override suspend fun emitUser(user: CanonicalImportRecord.User): Either<MiruError, Unit> =
                        either {
                            currentCoroutineContext().ensureActive()
                            ensureUserResolved(userState, user).map {}.bind()
                        }

                    override suspend fun emitPlay(play: CanonicalImportRecord.Play): Either<MiruError, Unit> =
                        either {
                            currentCoroutineContext().ensureActive()
                            playsRead++
                            val extUserId = play.userExternalId.trim().ifEmpty { "unknown" }
                            val fallbackUsername = play.userName?.trim()?.takeIf { it.isNotEmpty() } ?: "user-$extUserId"
                            val summary = userState.summaryFor(extUserId, fallbackUsername)
                            summary.playsRead++

                            val sectionKey = play.media.librarySectionKey?.trim()
                            if (normalizedExcludedSections.isNotEmpty() && sectionKey in normalizedExcludedSections) {
                                playsSkippedExcludedLibrary++
                                summary.playsSkippedExcludedLibrary++
                                return@either
                            }

                            if (!featurePolicy.isSessionMediaTypeAllowed(play.media.mediaType)) {
                                playsSkippedUnsupportedMedia++
                                summary.playsSkippedUnsupportedMedia++
                                return@either
                            }

                            if (play.missingTimestamp) {
                                playsSkippedMissingTimestamp++
                                summary.playsSkippedMissingTimestamp++
                                return@either
                            }

                            val validationError = validatePlay(play)
                            if (validationError != null) {
                                malformedPlays++
                                summary.malformedPlays++
                                warnings.addCanonicalWarning(validationError)
                                return@either
                            }

                            val playCompletion = evaluatePlayCompletion(play, thresholdPercent, minPlayDurationSec)
                            if (minPlayDurationSec > 0 &&
                                play.hasMeasuredDuration &&
                                !meetsMinPlayDuration(
                                    mediaType = playCompletion.mediaType,
                                    watchedDurationSec = playCompletion.watchedDurationSec,
                                    isWatched = playCompletion.isWatched,
                                    minPlayDurationSeconds = minPlayDurationSec,
                                )
                            ) {
                                playsSkippedShort++
                                summary.playsSkippedShort++
                                return@either
                            }

                            val miruUserId =
                                userState.miruUserIdByExternalId[extUserId]
                                    ?: ensureUserResolved(
                                        userState,
                                        CanonicalImportRecord.User(
                                            externalUserId = extUserId,
                                            username = fallbackUsername,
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
                                    completion = playCompletion,
                                )
                            if (semanticDeduplicator != null || sparsePlayUpgrader != null) {
                                if (play.media.externalGuids.isNotEmpty()) {
                                    pendingExternalGuids[record.id] = play.media.externalGuids
                                }
                                if (play.media.grandparentExternalGuids.isNotEmpty()) {
                                    pendingGrandparentExternalGuids[record.id] = play.media.grandparentExternalGuids
                                }
                            }
                            historySink.add(record).map {}.bind()
                        }
                }

            var finalized = false
            try {
                produce(writer).bind()
                historySink.flush().map {}.bind()

                if (!options.dryRun) {
                    flushUserLastSeenUpdates(userState, nowMs).bind()
                }
                val anyCommitted = historySink.importedCount > 0 || historySink.upgradedCount > 0
                if (!options.dryRun && options.invalidateAfterImport && anyCommitted) {
                    onHistoryImported()
                }
                finalized = true
            } finally {
                if (!finalized && !options.dryRun) {
                    val anyCommitted = historySink.importedCount > 0 || historySink.upgradedCount > 0
                    if (anyCommitted) {
                        withContext(NonCancellable) {
                            flushUserLastSeenUpdates(userState, nowMs).fold(ifLeft = {}, ifRight = {})
                            if (options.invalidateAfterImport) {
                                onHistoryImported()
                            }
                        }
                    }
                }
            }

            val userSummaries =
                userState.buildUserSummaries(
                    sinkTallies = historySink.userTalliesSnapshot(),
                    mediaUserToAccount = mediaUserToAccount,
                )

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
                playsUpgraded = historySink.upgradedCount,
                playsSkippedExactDuplicate = historySink.skippedExactDuplicateCount,
                playsSkippedSemanticDuplicate = historySink.skippedSemanticDuplicateCount,
                playsSkippedMissingTimestamp = playsSkippedMissingTimestamp,
                playsSkippedExcludedLibrary = playsSkippedExcludedLibrary,
                playsSkippedShort = playsSkippedShort,
                playsSkippedUnsupportedMedia = playsSkippedUnsupportedMedia,
                userSummaries = userSummaries,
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
                    state.existingByExternalId[extId]?.id ?: "dry-run-user-${state.serverId}-$extId"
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
            state.registerUserSummary(
                externalUserId = extId,
                miruUserId = miruUserId,
                username = state.existingByExternalId[extId]?.username ?: profile.username,
            )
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
                    userRepository.updateLastSeen(id = miruUserId, lastSeenAtMs = maxSeenMs, updatedAtMs = nowMs).map {}.bind()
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

    private data class EvaluatedPlayCompletion(
        val mediaType: String,
        val durationMs: Long,
        val viewOffsetMs: Long,
        val watchedDurationSec: Int,
        val pausedDurationSec: Int,
        val completionPercent: Double,
        val isWatched: Boolean,
    )

    private fun evaluatePlayCompletion(
        play: CanonicalImportRecord.Play,
        watchedThresholdPercent: Int,
        minPlayDurationSeconds: Int,
    ): EvaluatedPlayCompletion {
        val mediaType = play.media.mediaType.trim().lowercase(Locale.ROOT).ifEmpty { "unknown" }
        val isTrack = MediaPlaybackSemantics.isTrack(mediaType)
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
            if (MediaPlaybackSemantics.supportsCompletionPercent(mediaType)) {
                ImportPlayNormalizer.completionPercent(
                    reportedPercent = play.reportedCompletionPercent,
                    effectiveViewOffsetMs = effectiveViewOffsetMs,
                    durationMs = durationMs,
                )
            } else {
                0.0
            }
        val isWatched =
            if (MediaPlaybackSemantics.usesDurationThresholdForWatched(mediaType)) {
                watchedDurationSec >= minPlayDurationSeconds.coerceAtLeast(0)
            } else {
                (play.reportedWatched == true) ||
                    completionPercent >= watchedThresholdPercent.toDouble() ||
                    (isTrack && play.trackWatchedHint)
            }

        return EvaluatedPlayCompletion(
            mediaType = mediaType,
            durationMs = durationMs,
            viewOffsetMs = viewOffsetMs,
            watchedDurationSec = watchedDurationSec,
            pausedDurationSec = pausedDurationSec,
            completionPercent = completionPercent,
            isWatched = isWatched,
        )
    }

    private fun buildPlaybackHistoryRecord(
        source: String,
        serverId: String,
        miruUserId: String,
        play: CanonicalImportRecord.Play,
        completion: EvaluatedPlayCompletion,
    ): PlaybackHistoryRecord {
        val streamTech = play.streamTech.toPersistenceStreamTech()
        val importKey = CanonicalImportKeyBuilder.resolveImportKey(source, serverId, play)

        return PlaybackWriteEnricher.enrich(
            record =
                PlaybackHistoryRecord(
                    id = idGenerator(),
                    serverId = serverId,
                    userId = miruUserId,
                    externalImportKey = importKey,
                    media =
                        MediaMetadataRecord(
                            ratingKey = play.media.ratingKey,
                            mediaType = completion.mediaType,
                            title = play.media.title,
                            parentTitle = play.media.parentTitle,
                            grandparentTitle = play.media.grandparentTitle,
                            parentIndex = play.media.parentIndex,
                            mediaIndex = play.media.mediaIndex,
                            year = play.media.year,
                            thumbPath = play.media.thumbPath,
                            librarySectionKey = play.media.librarySectionKey,
                            durationMs = completion.durationMs,
                            providerGuid =
                                play.media.providerGuid?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: MediaProviderGuid.selectPrimary(MediaProviderGuid.normalizeAll(play.media.externalGuids)),
                            grandparentProviderGuid =
                                play.media.grandparentProviderGuid?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: MediaProviderGuid.selectPrimary(
                                        MediaProviderGuid.normalizeAll(play.media.grandparentExternalGuids),
                                    ),
                        ),
                    viewOffsetMs = completion.viewOffsetMs,
                    watchedDurationSec = completion.watchedDurationSec,
                    pausedDurationSec = completion.pausedDurationSec,
                    completionPercent = completion.completionPercent,
                    isWatched = completion.isWatched,
                    streamTech = streamTech,
                    player =
                        PlayerRecord(
                            playerName = play.player.playerName,
                            playerPlatform = play.player.playerPlatform,
                            playerProduct = play.player.playerProduct,
                            playerMachineId = play.player.playerMachineId,
                            ipAddress = play.player.ipAddress,
                            location = play.player.location,
                        ),
                    startedAtMs = play.startedAtMs,
                    stoppedAtMs = play.stoppedAtMs,
                ),
            playerPlatformVersion = play.player.playerPlatformVersion,
        )
    }

    private class MutableUserSummary(
        val externalUserId: String,
        var miruUserId: String?,
        var username: String,
    ) {
        var playsRead: Int = 0
        var playsSkippedMissingTimestamp: Int = 0
        var playsSkippedExcludedLibrary: Int = 0
        var playsSkippedShort: Int = 0
        var playsSkippedUnsupportedMedia: Int = 0
        var malformedPlays: Int = 0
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
        private val summariesByExternalId = LinkedHashMap<String, MutableUserSummary>()
        var discoveredCount: Int = 0
        var upsertedCount: Int = 0

        fun summaryFor(
            externalUserId: String,
            fallbackUsername: String,
        ): MutableUserSummary =
            summariesByExternalId.getOrPut(externalUserId) {
                val existing = existingByExternalId[externalUserId]
                MutableUserSummary(
                    externalUserId = externalUserId,
                    miruUserId = miruUserIdByExternalId[externalUserId] ?: existing?.id,
                    username = existing?.username ?: fallbackUsername,
                )
            }

        fun registerUserSummary(
            externalUserId: String,
            miruUserId: String,
            username: String,
        ) {
            val summary = summaryFor(externalUserId, username)
            summary.miruUserId = miruUserId
            if (username.isNotBlank()) {
                summary.username = username
            }
        }

        fun recordLastSeen(
            miruUserId: String,
            timestampMs: Long,
        ) {
            val current = maxLastSeenByMiruUserId[miruUserId]
            if (current == null || timestampMs > current) {
                maxLastSeenByMiruUserId[miruUserId] = timestampMs
            }
        }

        fun buildUserSummaries(
            sinkTallies: Map<String, SinkUserTallies>,
            mediaUserToAccount: Map<String, String>,
        ): List<CanonicalImportUserSummary> =
            summariesByExternalId.values.map { entry ->
                val resolvedId = entry.miruUserId ?: "dry-run-user-$serverId-${entry.externalUserId}"
                val tallies = sinkTallies[resolvedId] ?: SinkUserTallies()
                CanonicalImportUserSummary(
                    userId = resolvedId,
                    externalUserId = entry.externalUserId,
                    username = entry.username,
                    linkedAccountId = mediaUserToAccount[resolvedId],
                    playsRead = entry.playsRead,
                    playsImported = tallies.imported,
                    playsUpgraded = tallies.upgraded,
                    playsSkippedExactDuplicate = tallies.skippedExactDuplicate,
                    playsSkippedSemanticDuplicate = tallies.skippedSemanticDuplicate,
                    playsSkippedMissingTimestamp = entry.playsSkippedMissingTimestamp,
                    playsSkippedExcludedLibrary = entry.playsSkippedExcludedLibrary,
                    playsSkippedShort = entry.playsSkippedShort,
                    playsSkippedUnsupportedMedia = entry.playsSkippedUnsupportedMedia,
                    malformedPlays = entry.malformedPlays,
                )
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
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
): CanonicalHistoryImportPort {
    val wrappedSnapshotRepository = ExposedWrappedSnapshotRepository(handle)
    val personalHighlightsSnapshotRepository = ExposedPersonalHighlightsSnapshotRepository(handle)
    return MiruCanonicalHistoryImportPort(
        mediaServerRepository = ExposedMediaServerRepository(handle),
        userRepository = ExposedUserRepository(handle),
        playbackHistoryRepository = ExposedPlaybackWriteRepository(handle),
        authAccountRepository = if (includeAuthAccounts) ExposedAuthAccountRepository(handle) else null,
        onHistoryImported =
            createPostImportInvalidator(
                wrappedSnapshotRepository = wrappedSnapshotRepository,
                personalHighlightsSnapshotRepository = personalHighlightsSnapshotRepository,
                onHistoryOptimized = { handle.optimizeQueryPlanner() },
                logger = logger,
            ),
        historyReadRepository = ExposedHistoryReadRepository(handle),
        featurePolicy = featurePolicy,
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
