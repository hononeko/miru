package app.hononeko.miru.importer.server

import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalHistoryImportPort
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportOptions
import app.hononeko.miru.importer.core.CanonicalImportPlayer
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.CanonicalImportResult
import app.hononeko.miru.importer.core.CanonicalImportStreamTech
import app.hononeko.miru.importer.core.ImportPlayNormalizer
import app.hononeko.miru.persistence.model.MediaItemHistoryHydrationRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.repository.meetsMinPlayDuration
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

private const val MAX_HISTORY_PAGES = 10_000
private const val MILLIS_PER_SECOND = 1_000L
internal const val MAX_VALID_HISTORY_EPOCH_MS = 253_402_300_799_999L

/**
 * Provider-agnostic orchestration service for native media server watch-history imports (ADR-004).
 *
 * Handles pre-flight readiness inspection, bulk `media_items_cache` metadata hydration,
 * `server_excluded_libraries` filtering, active-session skip protection, and streaming translation
 * from [MediaServerAdapter.fetchPlaybackHistory] into [CanonicalHistoryImportPort].
 */
@Suppress("LongParameterList")
class MediaServerHistoryImporterService(
    private val mediaServerRepository: MediaServerRepository,
    private val adapterResolver: ServerAdapterResolver,
    private val importPort: CanonicalHistoryImportPort,
    private val userRepository: UserRepository,
    private val libraryRepository: LibraryRepository,
    private val libraryExclusionRepository: LibraryExclusionRepository,
    private val activeSessionRepository: ActiveSessionRepository,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val defaultWatchedThresholdPercent: Int = DEFAULT_SERVER_HISTORY_WATCHED_THRESHOLD_PERCENT,
    private val defaultMinPlayDurationSeconds: Int = DEFAULT_SERVER_HISTORY_MIN_PLAY_DURATION_SECONDS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
    internal data class ResolvedImportServer(
        val record: MediaServerRecord,
        val adapter: MediaServerAdapter,
        val historyExportMode: HistoryExportMode,
    )

    internal suspend fun resolveImportableServer(serverRef: String): Either<MiruError, ResolvedImportServer> =
        either {
            val trimmed = serverRef.trim()
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "serverRef must not be blank",
                    fieldErrors = mapOf("serverRef" to "must not be blank"),
                )
            }
            val server =
                mediaServerRepository.findByIdOrSlug(trimmed).bind()
                    ?: raise(MiruError.NotFound("MediaServer", trimmed))
            val adapter =
                adapterResolver.adapterForServer(server.id)
                    ?: raise(
                        MiruError.Conflict(
                            "Media server '${server.name}' is currently disconnected; reconnect it before importing watch history.",
                        ),
                    )
            val mode = adapter.capabilities.historyExportMode
            ensure(mode != HistoryExportMode.NONE) {
                MiruError.Conflict(
                    "Media server '${server.name}' (${server.serverType}) does not support native watch-history export.",
                )
            }
            ResolvedImportServer(record = server, adapter = adapter, historyExportMode = mode)
        }

    suspend fun countSparseNativePlays(serverRef: String): Either<MiruError, SparseNativePlayCountResponse> =
        either {
            val trimmed = serverRef.trim()
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "serverRef must not be blank",
                    fieldErrors = mapOf("serverRef" to "must not be blank"),
                )
            }
            val server =
                mediaServerRepository.findByIdOrSlug(trimmed).bind()
                    ?: raise(MiruError.NotFound("MediaServer", trimmed))
            val count = importPort.countSparseNativePlays(server.id).bind()
            SparseNativePlayCountResponse(serverId = server.id, sparseNativePlayCount = count)
        }

    suspend fun inspectPreflight(serverRef: String): Either<MiruError, ServerHistoryPreflightResponse> =
        either {
            val resolved = resolveImportableServer(serverRef).bind()
            val server = resolved.record

            resolved.adapter.probePlaybackHistoryAvailability().bind()

            val allServers = mediaServerRepository.findAll().bind()
            val cachedItemCount = libraryRepository.countCachedItemsByServer(server.id).bind()
            val excludedSections = libraryExclusionRepository.findByServer(server.id).bind()
            val activeUsers =
                userRepository
                    .findByServer(server.id)
                    .bind()
                    .filter { it.deactivatedAtMs == null }
                    .sortedBy { it.username.lowercase(Locale.ROOT) }
            val linksByMediaUserId = authAccountRepository?.findAllMediaUserLinks()?.bind().orEmpty()

            val preflightUsers =
                activeUsers.map { user ->
                    ServerHistoryPreflightUserDto(
                        userId = user.id,
                        externalUserId = user.externalUserId,
                        username = user.username,
                        displayName = user.displayName?.takeIf { it.isNotBlank() } ?: user.username,
                        linkedAccountId = linksByMediaUserId[user.id],
                    )
                }
            val unlinkedUsers =
                activeUsers
                    .filter { it.id !in linksByMediaUserId }
                    .map { user ->
                        ServerHistoryPreflightUnlinkedUserDto(
                            userId = user.id,
                            externalUserId = user.externalUserId,
                            username = user.username,
                            displayName = user.displayName?.takeIf { it.isNotBlank() } ?: user.username,
                            serverType = server.serverType,
                        )
                    }

            val multiServerContext = allServers.size > 1
            ServerHistoryPreflightResponse(
                serverId = server.id,
                serverSlug = server.slug,
                serverName = server.name,
                serverType = server.serverType,
                historyExportMode = resolved.historyExportMode.name,
                fidelityNotice = fidelityNoticeFor(server.serverType, resolved.historyExportMode),
                deepSynced = cachedItemCount > 0L,
                cachedItemCount = cachedItemCount,
                excludedSectionCount = excludedSections.size,
                multiServerContext = multiServerContext,
                configuredServerCount = allServers.size,
                unlinkedUsers = unlinkedUsers,
                users = preflightUsers,
                orderingHints = buildOrderingHints(server, multiServerContext, unlinkedUsers.isNotEmpty()),
                defaultMinPlayDurationSeconds = defaultMinPlayDurationSeconds.coerceAtLeast(0),
            )
        }

    suspend fun importServerHistory(
        serverRef: String,
        options: ServerHistoryImportOptions = ServerHistoryImportOptions(),
        onProgress: (ServerHistoryImportProgress) -> Unit = {},
    ): Either<MiruError, ServerHistoryImportReport> =
        either {
            currentCoroutineContext().ensureActive()
            options.sinceMs?.let { sinceMs ->
                ensure(sinceMs in 1L..MAX_VALID_HISTORY_EPOCH_MS) {
                    MiruError.ValidationError(
                        message = "sinceMs must be a valid positive epoch millisecond timestamp",
                        fieldErrors = mapOf("sinceMs" to "must be a valid positive epoch millisecond timestamp"),
                    )
                }
            }
            onProgress(ServerHistoryImportProgress(phase = ServerHistoryImportPhase.PREFLIGHT))

            val resolved = resolveImportableServer(serverRef).bind()
            val server = resolved.record
            val adapter = resolved.adapter
            val existingUsers = userRepository.findByServer(server.id).bind()
            val allowedExternalUserIds = resolveAllowedExternalUserIds(options.userIds, existingUsers)

            onProgress(ServerHistoryImportProgress(phase = ServerHistoryImportPhase.HYDRATING_MEDIA))
            val excludedSectionKeys = libraryExclusionRepository.findByServer(server.id).bind()
            val hydrationByRatingKey = libraryRepository.findHistoryHydrationByServer(server.id).bind()
            val activeSessionPairs =
                loadActiveSessionPairs(
                    serverId = server.id,
                    isJellyfin = server.serverType.trim().equals("jellyfin", ignoreCase = true),
                    existingUsers = existingUsers,
                ).bind()

            onProgress(ServerHistoryImportProgress(phase = ServerHistoryImportPhase.BUILDING_DEDUP_INDEX))

            val streamStats = MutableStreamStats()
            val manifest =
                CanonicalImportRecord.Manifest(
                    source = "${server.serverType.trim().lowercase(Locale.ROOT)}-native",
                    exportedAtMs = clock(),
                )
            options.minPlayDurationSeconds?.let { requestedMin ->
                ensure(requestedMin >= 0) {
                    MiruError.ValidationError(
                        message = "minPlayDurationSeconds must be greater than or equal to 0",
                        fieldErrors = mapOf("minPlayDurationSeconds" to "must be greater than or equal to 0"),
                    )
                }
            }
            val effectiveThreshold = (options.watchedThresholdPercent ?: defaultWatchedThresholdPercent).coerceIn(1, 100)
            val effectiveMinPlayDurationSec =
                (options.minPlayDurationSeconds ?: defaultMinPlayDurationSeconds).coerceAtLeast(0)
            val canonicalOptions =
                CanonicalImportOptions(
                    serverId = server.id,
                    dryRun = options.dryRun,
                    watchedThresholdPercent = effectiveThreshold,
                    minPlayDurationSeconds = effectiveMinPlayDurationSec,
                    batchSize = options.batchSize.coerceAtLeast(1),
                    deduplicateCrossServer = options.deduplicateCrossServer,
                    semanticDedupSinceMs = options.sinceMs,
                    excludedSectionKeys = excludedSectionKeys,
                    onBatchFlushed = { delta ->
                        streamStats.playsImported += delta.imported
                        streamStats.playsSkippedExactDuplicate += delta.skippedExactDuplicate
                        streamStats.playsSkippedSemanticDuplicate += delta.skippedSemanticDuplicate
                        onProgress(streamStats.toProgress(ServerHistoryImportPhase.IMPORTING_HISTORY))
                    },
                )

            val canonicalResult =
                importPort
                    .importStream(manifest = manifest, options = canonicalOptions) { writer ->
                        streamAdapterHistoryPages(
                            serverType = server.serverType,
                            adapter = adapter,
                            sinceMs = options.sinceMs,
                            excludedSectionKeys = excludedSectionKeys,
                            allowedExternalUserIds = allowedExternalUserIds,
                            activeSessionPairs = activeSessionPairs,
                            hydrationByRatingKey = hydrationByRatingKey,
                            minPlayDurationSeconds = effectiveMinPlayDurationSec,
                            watchedThresholdPercent = effectiveThreshold,
                            stats = streamStats,
                            writer = writer,
                            onProgress = onProgress,
                        )
                    }.bind()

            val report =
                buildFinalReport(
                    resolved = resolved,
                    options = options,
                    canonicalResult = canonicalResult,
                    stats = streamStats,
                )
            onProgress(report.toDoneProgress(pagesFetched = streamStats.pagesFetched, totalEstimated = streamStats.totalEstimated))
            report
        }

    @Suppress("LongParameterList", "CyclomaticComplexMethod")
    private suspend fun streamAdapterHistoryPages(
        serverType: String,
        adapter: MediaServerAdapter,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
        allowedExternalUserIds: Set<String>?,
        activeSessionPairs: Set<Pair<String, String>>,
        hydrationByRatingKey: Map<String, MediaItemHistoryHydrationRecord>,
        minPlayDurationSeconds: Int,
        watchedThresholdPercent: Int,
        stats: MutableStreamStats,
        writer: app.hononeko.miru.importer.core.CanonicalImportWriter,
        onProgress: (ServerHistoryImportProgress) -> Unit,
    ): Either<MiruError, Unit> =
        either {
            val isJellyfin = serverType.trim().equals("jellyfin", ignoreCase = true)
            val normalizedAllowedUsers =
                allowedExternalUserIds?.let { allowed ->
                    if (isJellyfin) {
                        allowed.mapTo(HashSet(allowed.size)) { normalizeJellyfinUserId(it) }
                    } else {
                        allowed
                    }
                }
            var cursor: String? = null
            val seenCursors = HashSet<String>()
            var pages = 0
            while (pages < MAX_HISTORY_PAGES) {
                currentCoroutineContext().ensureActive()
                pages++
                val page =
                    adapter
                        .fetchPlaybackHistory(
                            cursor = cursor,
                            pageSize = MediaServerAdapter.DEFAULT_HISTORY_PAGE_SIZE,
                            sinceMs = sinceMs,
                            excludedSectionKeys = excludedSectionKeys,
                            allowedExternalUserIds = allowedExternalUserIds,
                        ).bind()

                stats.pagesFetched = pages
                if (page.totalEstimated != null) {
                    stats.totalEstimated = page.totalEstimated
                }
                stats.adapterSkippedExcluded += page.skippedExcludedLibrary
                stats.adapterSkippedUnsupported += page.skippedUnsupportedMedia

                for (entry in page.items) {
                    currentCoroutineContext().ensureActive()
                    if (!featurePolicy.isSessionMediaTypeAllowed(entry.media.mediaType)) {
                        stats.adapterSkippedUnsupported++
                        continue
                    }
                    val extUserId = entry.userExternalId.trim()
                    val userMatchKey = if (isJellyfin) normalizeJellyfinUserId(extUserId) else extUserId
                    if (normalizedAllowedUsers != null && userMatchKey !in normalizedAllowedUsers) {
                        continue
                    }
                    val ratingKey = entry.media.ratingKey.trim()
                    if ((ratingKey to userMatchKey) in activeSessionPairs) {
                        stats.skippedActiveSession++
                        continue
                    }
                    val cached = hydrationByRatingKey[ratingKey]
                    val play = entry.toCanonicalPlay(cached)
                    stats.playsRead++
                    val sectionKey = play.media.librarySectionKey?.trim()
                    when {
                        excludedSectionKeys.isNotEmpty() && sectionKey in excludedSectionKeys ->
                            stats.canonicalSkippedExcluded++
                        play.missingTimestamp ->
                            stats.playsSkippedMissingTimestamp++
                        isBelowImportMinDuration(play, minPlayDurationSeconds, watchedThresholdPercent) ->
                            stats.playsSkippedShort++
                    }
                    writer.emitPlay(play).bind()
                }

                onProgress(stats.toProgress(ServerHistoryImportPhase.IMPORTING_HISTORY))
                val nextCursor = page.nextCursor?.trim()?.takeIf { it.isNotEmpty() }
                if (nextCursor == null || nextCursor == cursor || !seenCursors.add(nextCursor)) {
                    break
                }
                cursor = nextCursor
            }
        }

    private suspend fun loadActiveSessionPairs(
        serverId: String,
        isJellyfin: Boolean,
        existingUsers: List<UserRecord>,
    ): Either<MiruError.PersistenceError, Set<Pair<String, String>>> =
        activeSessionRepository.findByServer(serverId).map { sessions ->
            if (sessions.isEmpty()) return@map emptySet()
            val externalByUserId = existingUsers.associate { it.id to it.externalUserId.trim() }
            buildSet {
                for (session in sessions) {
                    val key = session.media.ratingKey.trim()
                    if (key.isEmpty()) continue
                    val rawExtUserId = externalByUserId[session.userId] ?: session.userId.trim()
                    val matchKey = if (isJellyfin) normalizeJellyfinUserId(rawExtUserId) else rawExtUserId
                    add(key to matchKey)
                }
            }
        }

    private fun resolveAllowedExternalUserIds(
        requestedUserIds: Set<String>?,
        existingUsers: List<UserRecord>,
    ): Set<String>? {
        val cleaned = requestedUserIds?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }?.toSet()
        if (cleaned.isNullOrEmpty()) return null
        val externalByMiruId = existingUsers.associate { it.id to it.externalUserId.trim() }
        return cleaned.map { id -> externalByMiruId[id] ?: id }.toSet()
    }

    private fun buildFinalReport(
        resolved: ResolvedImportServer,
        options: ServerHistoryImportOptions,
        canonicalResult: CanonicalImportResult,
        stats: MutableStreamStats,
    ): ServerHistoryImportReport {
        val server = resolved.record
        val totalExcluded = stats.adapterSkippedExcluded + canonicalResult.playsSkippedExcludedLibrary
        val totalSkippedDuplicate = canonicalResult.playsSkippedExactDuplicate + canonicalResult.playsSkippedSemanticDuplicate
        return ServerHistoryImportReport(
            serverId = server.id,
            serverSlug = server.slug,
            serverName = server.name,
            serverType = server.serverType,
            historyExportMode = resolved.historyExportMode.name,
            dryRun = canonicalResult.dryRun,
            deduplicateCrossServer = options.deduplicateCrossServer,
            usersDiscovered = canonicalResult.usersDiscovered,
            usersUpserted = canonicalResult.usersUpserted,
            playsRead = canonicalResult.playsRead,
            playsImported = canonicalResult.playsImported,
            playsSkippedDuplicate = totalSkippedDuplicate,
            playsSkippedExactDuplicate = canonicalResult.playsSkippedExactDuplicate,
            playsSkippedSemanticDuplicate = canonicalResult.playsSkippedSemanticDuplicate,
            playsSkippedMissingTimestamp = canonicalResult.playsSkippedMissingTimestamp,
            playsSkippedExcludedLibrary = totalExcluded,
            playsSkippedActiveSession = stats.skippedActiveSession,
            playsSkippedUnsupportedMedia = stats.adapterSkippedUnsupported + canonicalResult.playsSkippedUnsupportedMedia,
            playsSkippedShort = canonicalResult.playsSkippedShort,
            malformedPlays = canonicalResult.malformedPlays,
            users =
                canonicalResult.userSummaries.map { summary ->
                    ServerHistoryImportUserReport(
                        userId = summary.userId,
                        externalUserId = summary.externalUserId,
                        username = summary.username,
                        linkedAccountId = summary.linkedAccountId,
                        playsRead = summary.playsRead,
                        playsImported = summary.playsImported,
                        playsSkippedExactDuplicate = summary.playsSkippedExactDuplicate,
                        playsSkippedSemanticDuplicate = summary.playsSkippedSemanticDuplicate,
                        playsSkippedMissingTimestamp = summary.playsSkippedMissingTimestamp,
                        playsSkippedExcludedLibrary = summary.playsSkippedExcludedLibrary,
                        playsSkippedShort = summary.playsSkippedShort,
                        malformedPlays = summary.malformedPlays,
                    )
                },
            warnings = canonicalResult.warnings.take(MAX_SERVER_HISTORY_IMPORT_WARNINGS),
        )
    }

    private fun fidelityNoticeFor(
        serverType: String,
        mode: HistoryExportMode,
    ): String =
        when (serverType.trim().lowercase(Locale.ROOT)) {
            "plex" ->
                "Imports dated plays from Plex history; codecs and transcode causes are not recorded by Plex."

            "silo" ->
                "Imports plays streamed on Silo with full codec and transcode telemetry. History imported into Silo " +
                    "from Plex or Jellyfin stays in Silo's profile store and should be imported directly from the original server."

            "jellyfin" ->
                "Stock Jellyfin only keeps each item's most recent play date. Earlier rewatches and items marked " +
                    "watched without a date are skipped."

            else ->
                if (mode == HistoryExportMode.LAST_PLAYED_ONLY) {
                    "This server only exposes each item's most recent play date; earlier rewatches are not included."
                } else {
                    "Imports dated play logs reported by this media server."
                }
        }

    private fun buildOrderingHints(
        server: MediaServerRecord,
        multiServerContext: Boolean,
        hasUnlinkedUsers: Boolean,
    ): List<String> =
        buildList {
            val type = server.serverType.trim().lowercase(Locale.ROOT)
            if (type == "plex") {
                add(
                    "If you already use Tautulli or Tracearr for this Plex server, import their history first to preserve " +
                        "full codec and transcode telemetry.",
                )
            }
            if (multiServerContext) {
                add(
                    "Migrating from an older server? Import your older server first and link matching users in People " +
                        "before importing '${server.name}'.",
                )
            }
            if (multiServerContext && type == "silo" && hasUnlinkedUsers) {
                add(
                    "Silo sub-profiles do not carry an email address for automatic linking — link them manually in People " +
                        "before importing.",
                )
            }
        }

    private class MutableStreamStats {
        var pagesFetched: Int = 0
        var totalEstimated: Int? = null
        var playsRead: Int = 0
        var playsImported: Int = 0
        var playsSkippedExactDuplicate: Int = 0
        var playsSkippedSemanticDuplicate: Int = 0
        var playsSkippedMissingTimestamp: Int = 0
        var adapterSkippedExcluded: Int = 0
        var canonicalSkippedExcluded: Int = 0
        var skippedActiveSession: Int = 0
        var adapterSkippedUnsupported: Int = 0
        var playsSkippedShort: Int = 0

        fun toProgress(phase: ServerHistoryImportPhase): ServerHistoryImportProgress =
            ServerHistoryImportProgress(
                phase = phase,
                pagesFetched = pagesFetched,
                totalEstimated = totalEstimated,
                playsRead = playsRead,
                playsImported = playsImported,
                playsSkippedExactDuplicate = playsSkippedExactDuplicate,
                playsSkippedSemanticDuplicate = playsSkippedSemanticDuplicate,
                playsSkippedMissingTimestamp = playsSkippedMissingTimestamp,
                playsSkippedExcludedLibrary = adapterSkippedExcluded + canonicalSkippedExcluded,
                playsSkippedActiveSession = skippedActiveSession,
                playsSkippedUnsupportedMedia = adapterSkippedUnsupported,
                playsSkippedShort = playsSkippedShort,
            )
    }
}

private fun normalizeJellyfinUserId(raw: String): String = raw.trim().replace("-", "").lowercase(Locale.ROOT)

internal fun isBelowImportMinDuration(
    play: CanonicalImportRecord.Play,
    minPlayDurationSeconds: Int,
    watchedThresholdPercent: Int,
): Boolean {
    if (minPlayDurationSeconds <= 0 || !play.hasMeasuredDuration) return false
    val mediaType = play.media.mediaType.trim().lowercase(Locale.ROOT).ifEmpty { "unknown" }
    val isTrack = MediaPlaybackSemantics.isTrack(mediaType)
    val durationMs = play.media.durationMs.coerceAtLeast(0L)
    val viewOffsetMs = play.viewOffsetMs.coerceAtLeast(0L)
    val watchedSec = play.watchedDurationSec.coerceAtLeast(0)
    val effectiveViewOffsetMs =
        ImportPlayNormalizer.effectiveViewOffsetMs(
            isTrack = isTrack,
            durationMs = durationMs,
            viewOffsetMs = viewOffsetMs,
            watchedDurationSec = watchedSec,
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
            watchedSec >= minPlayDurationSeconds
        } else {
            (play.reportedWatched == true) ||
                completionPercent >= watchedThresholdPercent.toDouble() ||
                (isTrack && play.trackWatchedHint)
        }
    return !meetsMinPlayDuration(
        mediaType = mediaType,
        watchedDurationSec = watchedSec,
        isWatched = isWatched,
        minPlayDurationSeconds = minPlayDurationSeconds,
    )
}

private fun ServerHistoryImportReport.toDoneProgress(
    pagesFetched: Int,
    totalEstimated: Int?,
): ServerHistoryImportProgress =
    ServerHistoryImportProgress(
        phase = ServerHistoryImportPhase.DONE,
        pagesFetched = pagesFetched,
        totalEstimated = totalEstimated,
        playsRead = playsRead,
        playsImported = playsImported,
        playsSkippedExactDuplicate = playsSkippedExactDuplicate,
        playsSkippedSemanticDuplicate = playsSkippedSemanticDuplicate,
        playsSkippedMissingTimestamp = playsSkippedMissingTimestamp,
        playsSkippedExcludedLibrary = playsSkippedExcludedLibrary,
        playsSkippedActiveSession = playsSkippedActiveSession,
        playsSkippedUnsupportedMedia = playsSkippedUnsupportedMedia,
        playsSkippedShort = playsSkippedShort,
        malformedPlays = malformedPlays,
    )

internal fun MediaServerHistoryEntry.toCanonicalPlay(
    cached: MediaItemHistoryHydrationRecord?,
): CanonicalImportRecord.Play {
    val effectiveDurationMs = media.durationMs ?: cached?.durationMs ?: 0L
    val rawStart = startedAtMs
    val rawStop = stoppedAtMs
    val rawWatchedSec = watchedDurationSec
    val isPointInTimeNeedsHydration =
        !missingTimestamp &&
            reportedWatched != false &&
            rawStart != null &&
            rawStop != null &&
            rawStart == rawStop &&
            rawWatchedSec == null &&
            effectiveDurationMs > 0L

    val resolvedStartMs =
        when {
            missingTimestamp -> 0L
            isPointInTimeNeedsHydration -> (rawStop - effectiveDurationMs).coerceAtLeast(1L)
            else -> rawStart ?: 0L
        }
    val resolvedStopMs = if (missingTimestamp) 0L else (rawStop ?: 0L)
    val resolvedWatchedSec =
        when {
            missingTimestamp -> 0
            rawWatchedSec != null -> rawWatchedSec.coerceAtLeast(0)
            isPointInTimeNeedsHydration -> (effectiveDurationMs / MILLIS_PER_SECOND).toInt().coerceAtLeast(0)
            else -> 0
        }
    val resolvedViewOffsetMs =
        when {
            viewOffsetMs > 0L -> viewOffsetMs
            isPointInTimeNeedsHydration -> effectiveDurationMs
            else -> 0L
        }

    return CanonicalImportRecord.Play(
        sourcePlayId = sourcePlayId,
        userExternalId = userExternalId,
        userName = userName,
        media = toCanonicalMedia(cached = cached, effectiveDurationMs = effectiveDurationMs),
        startedAtMs = resolvedStartMs,
        stoppedAtMs = resolvedStopMs,
        viewOffsetMs = resolvedViewOffsetMs,
        watchedDurationSec = resolvedWatchedSec,
        pausedDurationSec = pausedDurationSec,
        reportedCompletionPercent = reportedCompletionPercent,
        reportedWatched = reportedWatched,
        missingTimestamp = missingTimestamp,
        hasMeasuredDuration = hasMeasuredDuration,
        streamTech = toCanonicalStreamTech(),
        player = toCanonicalPlayer(),
    )
}

private fun MediaServerHistoryEntry.toCanonicalMedia(
    cached: MediaItemHistoryHydrationRecord?,
    effectiveDurationMs: Long,
): CanonicalImportMedia =
    CanonicalImportMedia(
        ratingKey = media.ratingKey,
        mediaType = media.mediaType.name.lowercase(Locale.ROOT),
        title = media.title,
        parentTitle = media.parentTitle,
        grandparentTitle = media.grandparentTitle,
        parentIndex = media.parentIndex ?: cached?.parentIndex,
        mediaIndex = media.index ?: cached?.mediaIndex,
        year = media.year ?: cached?.year,
        thumbPath = media.thumbPath ?: cached?.thumbPath,
        librarySectionKey = media.librarySectionId ?: cached?.sectionKey,
        durationMs = effectiveDurationMs,
        providerGuid = media.providerGuid ?: cached?.providerGuid,
        externalGuids = media.externalGuids.ifEmpty { cached?.externalGuids.orEmpty() },
        grandparentProviderGuid = media.grandparentProviderGuid ?: cached?.grandparentProviderGuid,
        grandparentExternalGuids = cached?.grandparentExternalGuids.orEmpty(),
    )

private fun MediaServerHistoryEntry.toCanonicalStreamTech(): CanonicalImportStreamTech =
    technical?.let { tech ->
        CanonicalImportStreamTech(
            streamDecision = tech.decision.name.lowercase(Locale.ROOT),
            videoDecision = tech.videoDecision?.name?.lowercase(Locale.ROOT),
            audioDecision = tech.audioDecision?.name?.lowercase(Locale.ROOT),
            hwTranscode = tech.isHwTranscode,
            videoCodec = tech.videoCodec,
            audioCodec = tech.audioCodec,
            videoResolution = tech.videoResolution,
            bandwidthKbps = tech.bitrateKbps,
            transcodeVideoCodec = tech.transcodeVideoCodec,
            transcodeAudioCodec = tech.transcodeAudioCodec,
            container = tech.container,
            transcodeContainer = tech.transcodeContainer,
            subtitleDecision = tech.subtitleDecision,
            subtitleCodec = tech.subtitleCodec,
            transcodeVideoResolution = tech.transcodeVideoResolution,
            audioChannels = tech.audioChannels,
            transcodeAudioChannels = tech.transcodeAudioChannels,
            hdrToneMapped = tech.hdrToneMapped,
            serverTranscodeReasons = tech.serverTranscodeReasons,
        )
    } ?: CanonicalImportStreamTech()

private fun MediaServerHistoryEntry.toCanonicalPlayer(): CanonicalImportPlayer =
    player?.let { p ->
        CanonicalImportPlayer(
            playerName = p.name,
            playerPlatform = p.platform,
            playerPlatformVersion = p.platformVersion,
            playerProduct = p.product,
            playerMachineId = p.machineIdentifier,
            ipAddress = p.ipAddress,
            location = p.location?.name?.lowercase(Locale.ROOT),
        )
    } ?: CanonicalImportPlayer()
