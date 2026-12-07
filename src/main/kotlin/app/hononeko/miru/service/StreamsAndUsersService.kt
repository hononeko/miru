package app.hononeko.miru.service

import app.hononeko.miru.adapter.PlayerPlatformNormalizer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.analytics.http.DecisionBreakdownDto
import app.hononeko.miru.analytics.http.LibraryBreakdownDto
import app.hononeko.miru.analytics.rollup.normalizePlatformKey
import app.hononeko.miru.analytics.service.CountDuration
import app.hononeko.miru.analytics.service.computeStatsPercent
import app.hononeko.miru.auth.AuthService
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ActiveStreamDto
import app.hononeko.miru.http.ActiveStreamsResponse
import app.hononeko.miru.http.StreamMediaDto
import app.hononeko.miru.http.StreamPlayerDto
import app.hononeko.miru.http.StreamTechnicalDto
import app.hononeko.miru.http.StreamUserDto
import app.hononeko.miru.http.UserDetailResponse
import app.hononeko.miru.http.UserRecentPlayDto
import app.hononeko.miru.http.UserSummaryDto
import app.hononeko.miru.http.UserUsageStatDto
import app.hononeko.miru.http.UsersListResponse
import app.hononeko.miru.http.buildThumbUrl
import app.hononeko.miru.http.normalizedDisplayName
import app.hononeko.miru.persistence.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.classifyStreamDecision
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure

private const val PERCENT_SCALE = 100.0
private const val RECENT_PLAYS_LIMIT = 10
private const val TOP_STATS_LIMIT = 10
private const val UNKNOWN_LABEL = "Unknown"

/**
 * Application service backing the live streams and media users REST + SSE endpoints.
 */
@Suppress("LongParameterList")
class StreamsAndUsersService(
    private val activeSessionRepository: ActiveSessionRepository,
    private val userRepository: UserRepository,
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val liveTechnicalProvider: suspend () -> Map<ActiveSessionKey, StreamTechnicalInfo> = { emptyMap() },
    private val serverNameProvider: suspend () -> String? = { null },
    private val mediaServerRepository: MediaServerRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called after a person's name was saved on their account, which signed-in sessions of that account cache. */
    private val onAccountProfileChanged: (accountId: String) -> Unit = {},
    private val libraryRepository: LibraryRepository? = null,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val identityCache: MediaUserIdentityCache? = null,
) {
    private data class ActiveStreamsDbSnapshot(
        val serversById: Map<String, MediaServerRecord>,
        val accessibleServerIds: Set<String>?,
        val sessions: List<ActiveSessionRecord>,
        val identitiesByUserId: Map<String, ResolvedMediaUserIdentity>,
    )

    private data class UserDetailDbSnapshot(
        val resolved: ResolvedViewer,
        val serversById: Map<String, MediaServerRecord>,
        val userSessions: List<ActiveSessionRecord>,
        val breakdown: List<UserPlaybackBreakdownRow>,
        val recentPlays: List<PlaybackHistoryRecord>,
        val recentPlaysAvailability: Map<Pair<String?, String>, Boolean>,
        val sectionTitlesByServerAndKey: Map<Pair<String, String>, String>,
    )

    suspend fun listActiveStreams(
        principal: MiruPrincipal,
        serverId: String? = null,
    ): Either<MiruError, ActiveStreamsResponse> =
        either {
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                return@either ActiveStreamsResponse(streams = emptyList(), totalCount = 0, serverName = null)
            }

            val dbSnapshot =
                transactionRunner
                    .withReadTransaction("streams_list_active") {
                        val serversById = loadServersById()
                        val accessibleServerIds =
                            if (principal.isAdmin()) {
                                null
                            } else {
                                userRepository
                                    .findByIds(principal.linkedMediaUserIds)
                                    .bind()
                                    .map { it.serverId }
                                    .toSet()
                            }
                        // The application wires a LiveActiveSessionRepository here, so this reads the session engines' memory.
                        val sessions =
                            activeSessionRepository
                                .findAll()
                                .bind()
                                .filter { session ->
                                    principal.canAccessMediaUser(session.userId) &&
                                        (normalizedServerId == null || session.serverId == normalizedServerId)
                                }
                        // Only the streaming users (and their linked siblings, which the resolver loads), never the whole table.
                        val identitiesByUserId =
                            if (sessions.isEmpty()) {
                                emptyMap()
                            } else {
                                ViewerIdentityResolver
                                    .resolveMediaUserIdentities(
                                        userRepository = userRepository,
                                        authAccountRepository = authAccountRepository,
                                        mediaUserIds = sessions.map { it.userId },
                                        identityCache = identityCache,
                                    ).bind()
                            }
                        ActiveStreamsDbSnapshot(
                            serversById = serversById,
                            accessibleServerIds = accessibleServerIds,
                            sessions = sessions,
                            identitiesByUserId = identitiesByUserId,
                        )
                    }.bind()

            val serversById = dbSnapshot.serversById
            val serverName =
                if (principal.isAdmin()) {
                    val selectedServer = normalizedServerId?.let { serversById[it] }
                    if (normalizedServerId != null) {
                        selectedServer?.name?.normalizedDisplayName()
                            ?: serverNameProvider()?.trim()?.takeIf { it.isNotEmpty() }
                    } else {
                        val allServerNames =
                            serversById.values
                                .mapNotNull { it.name.normalizedDisplayName() }
                                .distinct()
                        when {
                            allServerNames.size > 1 -> allServerNames.joinToString(" · ")
                            else ->
                                serverNameProvider()?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: allServerNames.firstOrNull()
                        }
                    }
                } else {
                    val accessibleServerIds = dbSnapshot.accessibleServerIds.orEmpty()
                    if (normalizedServerId != null) {
                        if (normalizedServerId in accessibleServerIds) {
                            serversById[normalizedServerId]?.name?.normalizedDisplayName()
                        } else {
                            null
                        }
                    } else {
                        val accessibleNames =
                            accessibleServerIds
                                .mapNotNull { serversById[it]?.name?.normalizedDisplayName() }
                                .distinct()
                        when {
                            accessibleNames.isEmpty() -> null
                            accessibleNames.size == 1 -> accessibleNames.first()
                            else -> accessibleNames.joinToString(" · ")
                        }
                    }
                }

            if (dbSnapshot.sessions.isEmpty()) {
                return@either ActiveStreamsResponse(streams = emptyList(), totalCount = 0, serverName = serverName)
            }

            val liveTechByKey = liveTechnicalProvider()
            val streams =
                dbSnapshot.sessions.map { session ->
                    toActiveStreamDto(
                        session = session,
                        identity = dbSnapshot.identitiesByUserId[session.userId],
                        liveTech = liveTechByKey[session.key],
                        server = serversById[session.serverId],
                    )
                }
            ActiveStreamsResponse(streams = streams, totalCount = streams.size, serverName = serverName)
        }

    suspend fun toActiveStreamDto(
        session: ActiveSessionRecord,
        liveTechOverride: StreamTechnicalInfo? = null,
    ): Either<MiruError, ActiveStreamDto> =
        either {
            val identity =
                identityCache?.get(session.userId)
                    ?: ViewerIdentityResolver
                        .resolveMediaUserIdentities(
                            userRepository = userRepository,
                            authAccountRepository = authAccountRepository,
                            mediaUserIds = listOf(session.userId),
                            identityCache = identityCache,
                        ).bind()[session.userId]
            val liveTech = liveTechOverride ?: liveTechnicalProvider()[session.key]
            val server = mediaServerRepository?.findById(session.serverId)?.getOrNull()
            toActiveStreamDto(session = session, identity = identity, liveTech = liveTech, server = server)
        }

    private fun toActiveStreamDto(
        session: ActiveSessionRecord,
        identity: ResolvedMediaUserIdentity?,
        liveTech: StreamTechnicalInfo?,
        server: MediaServerRecord? = null,
    ): ActiveStreamDto {
        val user = identity?.user
        val durationMs = session.media.durationMs
        val progressPercent =
            if (durationMs > 0L) {
                ((session.viewOffsetMs.toDouble() / durationMs.toDouble()) * PERCENT_SCALE).coerceIn(0.0, PERCENT_SCALE)
            } else {
                0.0
            }

        return ActiveStreamDto(
            serverId = session.serverId,
            serverName = server?.name?.normalizedDisplayName(),
            serverType = server?.serverType?.lowercase(),
            sessionKey = session.sessionKey,
            sessionId = session.sessionId,
            user =
                StreamUserDto(
                    id = session.userId,
                    username = user?.username,
                    displayName = identity?.displayName ?: user?.shownName,
                    avatarUrl = identity?.avatarUrl,
                ),
            media =
                StreamMediaDto(
                    ratingKey = session.media.ratingKey,
                    mediaType = session.media.mediaType,
                    title = session.media.title,
                    parentTitle = session.media.parentTitle,
                    grandparentTitle = session.media.grandparentTitle,
                    parentIndex = session.media.parentIndex,
                    mediaIndex = session.media.mediaIndex,
                    year = session.media.year,
                    thumbUrl = buildThumbUrl(session.media.ratingKey, session.media.thumbPath, session.serverId),
                    librarySectionKey = session.media.librarySectionKey,
                    durationMs = durationMs,
                ),
            player =
                StreamPlayerDto(
                    name = session.player.playerName,
                    platform =
                        PlayerPlatformNormalizer.resolvePlatform(
                            platform = session.player.playerPlatform,
                            product = session.player.playerProduct,
                            title = session.player.playerName,
                        ),
                    product = session.player.playerProduct,
                    machineId = session.player.playerMachineId,
                    ipAddress = session.player.ipAddress,
                    location = session.player.location,
                ),
            technical =
                StreamTechnicalDto(
                    streamDecision = session.streamTech.streamDecision,
                    videoDecision = session.streamTech.videoDecision,
                    audioDecision = session.streamTech.audioDecision,
                    hwTranscode = session.streamTech.hwTranscode,
                    videoCodec = session.streamTech.videoCodec,
                    audioCodec = session.streamTech.audioCodec,
                    videoResolution = session.streamTech.videoResolution,
                    bandwidthKbps = session.streamTech.bandwidthKbps,
                    container = liveTech?.container ?: session.streamTech.container,
                    transcodeVideoCodec = liveTech?.transcodeVideoCodec ?: session.streamTech.transcodeVideoCodec,
                    transcodeAudioCodec = liveTech?.transcodeAudioCodec ?: session.streamTech.transcodeAudioCodec,
                    transcodeContainer = liveTech?.transcodeContainer ?: session.streamTech.transcodeContainer,
                    transcodeProgress = liveTech?.transcodeProgress,
                    transcodeSpeed = liveTech?.transcodeSpeed,
                    throttled = liveTech?.transcodeSpeed?.let { it < 1.0 } ?: false,
                ),
            state = session.state,
            viewOffsetMs = session.viewOffsetMs,
            progressPercent = progressPercent,
            startedAtMs = session.startedAtMs,
            lastSeenAtMs = session.lastSeenAtMs,
            pausedDurationSec = session.pausedDurationSec,
        )
    }

    suspend fun listUsers(
        principal: MiruPrincipal,
        serverId: String? = null,
        merged: Boolean = true,
        includeStats: Boolean = true,
    ): Either<MiruError, UsersListResponse> =
        either {
            principal.requireAdmin().bind()

            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            transactionRunner
                .withReadTransaction("users_list") {
                    val linksByMediaUser = authAccountRepository?.findAllMediaUserLinks()?.bind().orEmpty()
                    // Users who lost access to their server are hidden, unless they belong to a Miru account.
                    val users =
                        if (normalizedServerId != null) {
                            userRepository.findByServer(normalizedServerId).bind()
                        } else {
                            userRepository.findAll().bind()
                        }.filter { user -> !user.isDeactivated || user.id in linksByMediaUser }

                    if (users.isEmpty()) {
                        return@withReadTransaction UsersListResponse(users = emptyList())
                    }

                    val serversById = loadServersById()
                    val accountProfilesById =
                        if (merged && authAccountRepository != null) {
                            authAccountRepository.findAllAccountProfiles().bind()
                        } else {
                            emptyMap()
                        }
                    val activeCountByUser =
                        if (includeStats) {
                            activeSessionRepository
                                .findAll()
                                .bind()
                                .filter { normalizedServerId == null || it.serverId == normalizedServerId }
                                .groupingBy { it.userId }
                                .eachCount()
                        } else {
                            emptyMap()
                        }

                    val summariesByUser =
                        if (includeStats) {
                            val userIds = users.mapTo(HashSet(users.size)) { it.id }
                            playbackHistoryRepository.summarizeByUser(userIds, serverId = normalizedServerId).bind()
                        } else {
                            emptyMap()
                        }

                    val items =
                        if (normalizedServerId == null && merged) {
                            users
                                .groupBy { user -> linksByMediaUser[user.id] ?: "unlinked:${user.id}" }
                                .values
                                .map { group ->
                                    val ordered = group.sortedWith(ViewerIdentityResolver.stableProfileComparator)
                                    val accountId = linksByMediaUser[ordered.first().id]
                                    ViewerIdentityResolver.buildUserSummaryDto(
                                        id = accountId ?: ordered.first().id,
                                        accountId = accountId,
                                        orderedProfiles = ordered,
                                        serversById = serversById,
                                        activeStreamCount = ordered.sumOf { activeCountByUser[it.id] ?: 0 },
                                        totalPlays = ordered.sumOf { summariesByUser[it.id]?.totalPlays ?: 0L },
                                        totalWatchDurationSec = ordered.sumOf { summariesByUser[it.id]?.totalWatchDurationSec ?: 0L },
                                        accountProfile = accountId?.let { accountProfilesById[it] },
                                    )
                                }.sortedWith(
                                    compareBy<UserSummaryDto> { (it.displayName ?: it.username).lowercase() }
                                        .thenBy { it.id },
                                )
                        } else {
                            users.map { user ->
                                val summary = summariesByUser[user.id]
                                val accountId = linksByMediaUser[user.id]
                                val profileForSummary = if (merged) user else user.copy(alias = null)
                                ViewerIdentityResolver.buildUserSummaryDto(
                                    id = user.id,
                                    accountId = accountId,
                                    orderedProfiles = listOf(profileForSummary),
                                    serversById = serversById,
                                    activeStreamCount = activeCountByUser[user.id] ?: 0,
                                    totalPlays = summary?.totalPlays ?: 0L,
                                    totalWatchDurationSec = summary?.totalWatchDurationSec ?: 0L,
                                    accountProfile = if (merged) accountId?.let { accountProfilesById[it] } else null,
                                )
                            }
                        }
                    UsersListResponse(users = items)
                }.bind()
        }

    suspend fun getUserDetail(
        principal: MiruPrincipal,
        userId: String,
        serverId: String? = null,
    ): Either<MiruError, UserDetailResponse> =
        either {
            val trimmedUserId = userId.trim()
            ensure(trimmedUserId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid user id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()

            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val dbSnapshot =
                transactionRunner
                    .withReadTransaction("user_detail") {
                        val resolved =
                            ViewerIdentityResolver
                                .resolveViewer(
                                    userRepository = userRepository,
                                    authAccountRepository = authAccountRepository,
                                    targetId = trimmedUserId,
                                    serverId = normalizedServerId,
                                ).bind()
                        val serversById = loadServersById()
                        val userSessions =
                            activeSessionRepository
                                .findAll()
                                .bind()
                                .filter { session ->
                                    session.userId in resolved.targetMediaUserIds &&
                                        (normalizedServerId == null || session.serverId == normalizedServerId)
                                }
                        val breakdown =
                            playbackHistoryRepository
                                .summarizeUserPlaybackBreakdown(resolved.targetMediaUserIds, serverId = normalizedServerId)
                                .bind()
                        val recentPlays =
                            playbackHistoryRepository
                                .listRecentByUsers(
                                    resolved.targetMediaUserIds,
                                    serverId = normalizedServerId,
                                    limit = RECENT_PLAYS_LIMIT,
                                ).bind()
                        val recentPlaysAvailability =
                            if (recentPlays.isEmpty()) {
                                emptyMap()
                            } else {
                                libraryRepository
                                    ?.findMediaAvailability(
                                        recentPlays.mapTo(HashSet(recentPlays.size)) { it.serverId to it.media.ratingKey },
                                    )?.getOrNull()
                                    .orEmpty()
                            }
                        val scopedServerIds =
                            if (normalizedServerId != null) {
                                setOf(normalizedServerId)
                            } else {
                                (resolved.scopedProfiles.ifEmpty { resolved.allProfiles }).map { it.serverId }.toSet()
                            }
                        val sectionTitlesByServerAndKey = loadLibrarySectionTitlesByServerAndKey(scopedServerIds)
                        UserDetailDbSnapshot(
                            resolved = resolved,
                            serversById = serversById,
                            userSessions = userSessions,
                            breakdown = breakdown,
                            recentPlays = recentPlays,
                            recentPlaysAvailability = recentPlaysAvailability,
                            sectionTitlesByServerAndKey = sectionTitlesByServerAndKey,
                        )
                    }.bind()

            val resolved = dbSnapshot.resolved
            val serversById = dbSnapshot.serversById
            val profilesById = resolved.allProfiles.associateBy { it.id }
            val liveTechByKey = if (dbSnapshot.userSessions.isEmpty()) emptyMap() else liveTechnicalProvider()
            val activeStreams =
                dbSnapshot.userSessions.map { session ->
                    val streamUser = profilesById[session.userId] ?: resolved.primaryProfile
                    toActiveStreamDto(
                        session = session,
                        identity =
                            ResolvedMediaUserIdentity(
                                user = streamUser,
                                displayName = resolved.primaryDisplayName,
                                avatarUrl = resolved.avatarUrl,
                                accountId = resolved.accountId,
                            ),
                        liveTech = liveTechByKey[session.key],
                        server = serversById[session.serverId],
                    )
                }

            val totalPlays = dbSnapshot.breakdown.sumOf { it.playCount }
            val totalWatchDurationSec = dbSnapshot.breakdown.sumOf { it.watchDurationSec }

            UserDetailResponse(
                user =
                    ViewerIdentityResolver.buildUserSummaryDto(
                        id = resolved.canonicalId,
                        accountId = resolved.accountId,
                        orderedProfiles = resolved.scopedProfiles.ifEmpty { resolved.allProfiles },
                        serversById = serversById,
                        activeStreamCount = activeStreams.size,
                        totalPlays = totalPlays,
                        totalWatchDurationSec = totalWatchDurationSec,
                        linkedProfileRecords = resolved.scopedProfiles,
                        accountProfile = resolved.accountProfile,
                    ),
                activeStreams = activeStreams,
                totalPlays = totalPlays,
                totalWatchDurationSec = totalWatchDurationSec,
                recentPlays =
                    dbSnapshot.recentPlays.map { play ->
                        play.toRecentPlayDto(
                            server = serversById[play.serverId],
                            mediaAvailable = dbSnapshot.recentPlaysAvailability[play.serverId to play.media.ratingKey],
                        )
                    },
                topClients = aggregateUsage(dbSnapshot.breakdown) { it.clientName ?: UNKNOWN_LABEL },
                topPlatforms = aggregateUsage(dbSnapshot.breakdown, ::platformKeyForBreakdown),
                decisionBreakdown = computeDecisionBreakdown(dbSnapshot.breakdown, totalPlays),
                libraryBreakdown = computeLibraryBreakdown(dbSnapshot.breakdown, totalPlays, dbSnapshot.sectionTitlesByServerAndKey),
            )
        }

    /**
     * Sets the name Miru shows for the person [userId] (an account id or any of their media user ids, as in
     * [getUserDetail]), or clears it when [displayName] is null or blank, so their names on the media servers show
     * again. A person with a Miru account keeps the name on the account, anyone else on their media user. Returns
     * the person as [getUserDetail] does.
     */
    suspend fun updateUserDisplayName(
        principal: MiruPrincipal,
        userId: String,
        displayName: String?,
    ): Either<MiruError, UserDetailResponse> =
        either {
            principal.requireAdmin().bind()
            val trimmedId = userId.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError("Invalid user id", fieldErrors = mapOf("id" to "must not be blank"))
            }
            val validated = validateDisplayName(displayName).bind()
            val updatedAccountId =
                transactionRunner
                    .withTransaction("user_update_display_name") {
                        val resolved = ViewerIdentityResolver.resolveViewer(userRepository, authAccountRepository, trimmedId).bind()
                        val accountId = resolved.accountId
                        if (accountId != null && authAccountRepository != null) {
                            authAccountRepository
                                .updateProfile(accountId, displayName = DisplayNameMutation.Set(validated), updatedAtMs = clock())
                                .bind()
                                ?: raise(MiruError.NotFound(resource = "User", id = trimmedId))
                            accountId
                        } else {
                            userRepository
                                .updateAlias(resolved.primaryProfile.id, validated, updatedAtMs = clock())
                                .bind()
                                ?: raise(MiruError.NotFound(resource = "User", id = trimmedId))
                            null
                        }
                    }.bind()
            if (updatedAccountId != null) {
                onAccountProfileChanged(updatedAccountId)
            }
            getUserDetail(principal, trimmedId).bind()
        }

    private fun validateDisplayName(raw: String?): Either<MiruError.ValidationError, String?> =
        either {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
            val maxLength = AuthService.MAX_DISPLAY_NAME_LENGTH
            val error =
                when {
                    trimmed.length > maxLength -> "must be at most $maxLength characters"
                    trimmed.any { it.isISOControl() } -> "must not contain control characters"
                    else -> null
                }
            ensure(error == null) { MiruError.ValidationError("Invalid display name", fieldErrors = mapOf("displayName" to error)) }
            trimmed
        }

    private suspend fun loadServersById(): Map<String, MediaServerRecord> =
        mediaServerRepository
            ?.findAll()
            ?.getOrNull()
            .orEmpty()
            .associateBy { it.id }

    private fun PlaybackHistoryRecord.toRecentPlayDto(
        server: MediaServerRecord? = null,
        mediaAvailable: Boolean? = null,
    ): UserRecentPlayDto =
        UserRecentPlayDto(
            id = id,
            serverId = serverId,
            serverName = server?.name?.normalizedDisplayName(),
            serverType = server?.serverType?.lowercase(),
            ratingKey = media.ratingKey,
            mediaType = media.mediaType,
            title = media.title,
            parentTitle = media.parentTitle,
            grandparentTitle = media.grandparentTitle,
            parentIndex = media.parentIndex,
            mediaIndex = media.mediaIndex,
            year = media.year,
            thumbUrl = buildThumbUrl(media.ratingKey, media.thumbPath, serverId),
            librarySectionKey = media.librarySectionKey,
            durationMs = media.durationMs,
            viewOffsetMs = viewOffsetMs,
            watchedDurationSec = watchedDurationSec,
            pausedDurationSec = pausedDurationSec,
            completionPercent = completionPercent,
            isWatched = isWatched,
            streamDecision = streamTech.streamDecision,
            videoDecision = streamTech.videoDecision,
            audioDecision = streamTech.audioDecision,
            hwTranscode = streamTech.hwTranscode,
            videoResolution = streamTech.videoResolution,
            playerName = player.playerName,
            playerPlatform =
                PlayerPlatformNormalizer.resolvePlatform(
                    platform = player.playerPlatform,
                    product = player.playerProduct,
                    title = player.playerName,
                ),
            playerProduct = player.playerProduct,
            location = player.location,
            startedAtMs = startedAtMs,
            stoppedAtMs = stoppedAtMs,
            mediaAvailable = mediaAvailable,
        )

    private fun platformKeyForBreakdown(row: UserPlaybackBreakdownRow): String =
        normalizePlatformKey(row.playerPlatform, row.playerProduct, row.playerName)

    private fun aggregateUsage(
        breakdown: List<UserPlaybackBreakdownRow>,
        keySelector: (UserPlaybackBreakdownRow) -> String,
    ): List<UserUsageStatDto> =
        breakdown
            .groupBy { keySelector(it).ifBlank { UNKNOWN_LABEL } }
            .map { (name, rows) ->
                UserUsageStatDto(
                    name = name,
                    playCount = rows.sumOf { it.playCount },
                    watchDurationSec = rows.sumOf { it.watchDurationSec },
                )
            }.sortedWith(
                compareByDescending<UserUsageStatDto> { it.playCount }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { it.name },
            ).take(TOP_STATS_LIMIT)

    private fun computeDecisionBreakdown(
        breakdown: List<UserPlaybackBreakdownRow>,
        total: Long,
    ): DecisionBreakdownDto {
        var directPlay = 0L
        var directStream = 0L
        var transcode = 0L
        var hwTranscode = 0L
        var audioTranscode = 0L
        for (row in breakdown) {
            when (
                classifyStreamDecision(
                    streamDecision = row.streamDecision,
                    videoDecision = row.videoDecision,
                    audioDecision = row.audioDecision,
                    hwTranscode = row.hwTranscode,
                    mediaType = row.mediaType,
                )
            ) {
                EffectiveStreamDecision.DIRECT_PLAY -> directPlay += row.playCount
                EffectiveStreamDecision.DIRECT_STREAM -> directStream += row.playCount
                EffectiveStreamDecision.AUDIO_TRANSCODE -> {
                    transcode += row.playCount
                    audioTranscode += row.playCount
                }
                EffectiveStreamDecision.HW_TRANSCODE -> {
                    transcode += row.playCount
                    hwTranscode += row.playCount
                }
                EffectiveStreamDecision.SW_TRANSCODE -> transcode += row.playCount
                EffectiveStreamDecision.UNKNOWN -> Unit
            }
        }
        return DecisionBreakdownDto(
            directPlay = directPlay,
            directStream = directStream,
            transcode = transcode,
            hwTranscode = hwTranscode,
            total = total,
            directPlayPercent = computeStatsPercent(directPlay, total),
            directStreamPercent = computeStatsPercent(directStream, total),
            transcodePercent = computeStatsPercent(transcode, total),
            hwTranscodePercent = computeStatsPercent(hwTranscode, total),
            audioTranscode = audioTranscode,
            audioTranscodePercent = computeStatsPercent(audioTranscode, total),
        )
    }

    private suspend fun loadLibrarySectionTitlesByServerAndKey(serverIds: Set<String>): Map<Pair<String, String>, String> {
        val repo = libraryRepository ?: return emptyMap()
        if (serverIds.isEmpty()) return emptyMap()
        val sections =
            if (serverIds.size == 1) {
                repo.findSectionsByServer(serverIds.first()).getOrNull().orEmpty()
            } else {
                repo.findAllSections().getOrNull().orEmpty().filter { it.serverId in serverIds }
            }
        return sections.associate { (it.serverId to it.sectionKey) to it.title }
    }

    private fun computeLibraryBreakdown(
        breakdown: List<UserPlaybackBreakdownRow>,
        total: Long,
        sectionTitlesByServerAndKey: Map<Pair<String, String>, String> = emptyMap(),
    ): List<LibraryBreakdownDto> =
        breakdown
            .groupBy { row -> row.serverId to row.librarySectionKey?.takeIf { it.isNotBlank() } }
            .map { (serverAndSectionKey, rows) ->
                val (serverId, sectionKey) = serverAndSectionKey
                val playCount = rows.sumOf { it.playCount }
                val resolvedTitle =
                    if (sectionKey != null && serverId != null) {
                        sectionTitlesByServerAndKey[serverId to sectionKey]
                    } else if (sectionKey != null) {
                        sectionTitlesByServerAndKey.entries
                            .filter { it.key.second == sectionKey }
                            .map { it.value }
                            .distinct()
                            .singleOrNull()
                    } else {
                        null
                    }
                LibraryBreakdownDto(
                    librarySectionKey = sectionKey,
                    librarySectionTitle = resolvedTitle,
                    playCount = playCount,
                    watchDurationSec = rows.sumOf { it.watchDurationSec },
                    percent = computeStatsPercent(playCount, total),
                )
            }.sortedWith(
                compareByDescending<LibraryBreakdownDto> { it.playCount }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { (it.librarySectionTitle ?: it.librarySectionKey).orEmpty() },
            )
}
