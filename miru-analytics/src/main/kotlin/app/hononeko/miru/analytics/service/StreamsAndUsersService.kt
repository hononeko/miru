package app.hononeko.miru.analytics.service

import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.auth.PasswordPolicy
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.buildThumbUrl
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.persistence.port.DatabaseTransactionRunner
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import app.hononeko.miru.identity.MediaUserIdentityCache
import app.hononeko.miru.identity.ResolvedMediaUserIdentity
import app.hononeko.miru.identity.ResolvedViewer
import app.hononeko.miru.identity.UserSummaryItem
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.persistence.repository.resolveOptionalServerId
import org.slf4j.LoggerFactory

private val streamsAndUsersLogger = LoggerFactory.getLogger("app.hononeko.miru.analytics.service.StreamsAndUsersService")

private const val MILLIS_PER_SECOND = 1_000L
private const val PERCENT_SCALE = 100.0
private const val RECENT_PLAYS_LIMIT = 10
private const val TOP_STATS_LIMIT = 10
private const val UNKNOWN_LABEL = "Unknown"
private const val MAX_SERVER_ID_LENGTH = 128
private const val GRANDPARENT_KEY_CACHE_MAX_ENTRIES = 512
private const val GRANDPARENT_KEY_HIT_TTL_MS = 300_000L
private const val GRANDPARENT_KEY_MISS_TTL_MS = 30_000L
private val SHARED_LIBRARY_KEY_ORDER: Comparator<String> =
    compareBy<String>({ it.toLongOrNull() == null }, { it.toLongOrNull() ?: 0L }, { it })

/**
 * Application service backing the live streams and media users REST + SSE endpoints.
 */
@Suppress("LongParameterList")
class StreamsAndUsersService(
    private val activeSessionRepository: ActiveSessionRepository,
    private val userRepository: UserRepository,
    private val playbackHistoryRepository: HistoryReadRepository,
    private val liveTechnicalProvider: suspend () -> Map<ActiveSessionKey, StreamTechnicalInfo> = { emptyMap() },
    private val serverNameProvider: suspend () -> String? = { null },
    private val mediaServerRepository: MediaServerRepository? = null,
    private val authAccountRepository: AuthAccountRepository? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called after a person's name was saved on their account, which signed-in sessions of that account cache. */
    private val onAccountProfileChanged: (accountId: String) -> Unit = {},
    private val mediaGraphReadRepository: MediaGraphReadRepository? = null,
    private val libraryCatalogRepository: LibraryCatalogRepository? = null,
    private val libraryAccessRepository: LibraryAccessRepository? = null,
    private val transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
    private val identityCache: MediaUserIdentityCache? = null,
    private val capabilitiesForServer: suspend (String) -> MediaServerCapabilities = { MediaServerCapabilities.FULL },
    private val onDiscardIgnoredUserSessions: suspend (serverId: String, userId: String) -> Either<MiruError, Int> =
        { _, _ -> Either.Right(0) },
    private val onClearSuppressedIgnoredSessions: (serverId: String) -> Unit = {},
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
    constructor(
        activeSessionRepository: ActiveSessionRepository,
        userRepository: UserRepository,
        playbackHistoryRepository: HistoryReadRepository,
        liveTechnicalProvider: suspend () -> Map<ActiveSessionKey, StreamTechnicalInfo> = { emptyMap() },
        serverNameProvider: suspend () -> String? = { null },
        mediaServerRepository: MediaServerRepository? = null,
        authAccountRepository: AuthAccountRepository? = null,
        clock: () -> Long = System::currentTimeMillis,
        onAccountProfileChanged: (accountId: String) -> Unit = {},
        libraryRepository: LibraryRepository?,
        transactionRunner: DatabaseTransactionRunner = DatabaseTransactionRunner.Noop,
        identityCache: MediaUserIdentityCache? = null,
        capabilitiesForServer: suspend (String) -> MediaServerCapabilities = { MediaServerCapabilities.FULL },
        onDiscardIgnoredUserSessions: suspend (serverId: String, userId: String) -> Either<MiruError, Int> =
            { _, _ -> Either.Right(0) },
        onClearSuppressedIgnoredSessions: (serverId: String) -> Unit = {},
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    ) : this(
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        playbackHistoryRepository = playbackHistoryRepository,
        liveTechnicalProvider = liveTechnicalProvider,
        serverNameProvider = serverNameProvider,
        mediaServerRepository = mediaServerRepository,
        authAccountRepository = authAccountRepository,
        clock = clock,
        onAccountProfileChanged = onAccountProfileChanged,
        mediaGraphReadRepository = libraryRepository,
        libraryCatalogRepository = libraryRepository,
        libraryAccessRepository = libraryRepository,
        transactionRunner = transactionRunner,
        identityCache = identityCache,
        capabilitiesForServer = capabilitiesForServer,
        onDiscardIgnoredUserSessions = onDiscardIgnoredUserSessions,
        onClearSuppressedIgnoredSessions = onClearSuppressedIgnoredSessions,
        featurePolicy = featurePolicy,
    )
    private data class ActiveStreamsDbSnapshot(
        val serversById: Map<String, MediaServerRecord>,
        val accessibleServerIds: Set<String>?,
        val sessions: List<ActiveSessionRecord>,
        val identitiesByUserId: Map<String, ResolvedMediaUserIdentity>,
        val grandparentKeysByItem: Map<Pair<String, String>, String>,
    )

    private data class UserDetailDbSnapshot(
        val resolved: ResolvedViewer,
        val serversById: Map<String, MediaServerRecord>,
        val userSessions: List<ActiveSessionRecord>,
        val breakdown: List<UserPlaybackBreakdownRow>,
        val recentPlays: List<PlaybackHistoryRecord>,
        val recentPlaysAvailability: Map<Pair<String?, String>, Boolean>,
        val grandparentKeysByItem: Map<Pair<String, String>, String>,
        val sectionTitlesByServerAndKey: Map<Pair<String, String>, String>,
        val sharedLibrariesByProfile: Map<Pair<String, String>, List<String>>,
    )

    suspend fun resolveServerId(serverId: String?): Either<MiruError.PersistenceError, String?> =
        mediaServerRepository.resolveOptionalServerId(serverId)

    /**
     * Strictly validates a required `serverId` query parameter (UUID or persistent slug).
     *
     * Returns [MiruError.ValidationError] (400) for blank, overly long, or control-character input,
     * and [MiruError.NotFound] (404) when a repository is configured and no matching server exists.
     */
    suspend fun resolveRequiredServerId(serverId: String): Either<MiruError, String> =
        either {
            val trimmed = serverId.trim()
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid query parameters",
                    fieldErrors = mapOf("serverId" to "must not be blank"),
                )
            }
            ensure(trimmed.length <= MAX_SERVER_ID_LENGTH && trimmed.none { it.isISOControl() }) {
                MiruError.ValidationError(
                    message = "Invalid query parameters",
                    fieldErrors = mapOf("serverId" to "must be at most $MAX_SERVER_ID_LENGTH characters without control characters"),
                )
            }
            val repo = mediaServerRepository ?: return@either trimmed
            val record = repo.findByIdOrSlug(trimmed).bind()
                ?: raise(MiruError.NotFound(resource = "MediaServer", id = trimmed))
            record.id
        }

    suspend fun listActiveStreams(
        principal: MiruPrincipal,
        serverId: String? = null,
        sessionKey: String? = null,
        sessionId: String? = null,
    ): Either<MiruError, ActiveStreamsResult> =
        either {
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val normalizedSessionKey = sessionKey?.trim()?.takeIf { it.isNotEmpty() }
            val normalizedSessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
            if (!principal.isAdmin() && principal.linkedMediaUserIds.isEmpty()) {
                return@either ActiveStreamsResult(
                    streams = emptyList(),
                    totalCount = 0,
                    serverName = null,
                    summary = ActiveStreamsSummary.EMPTY,
                )
            }

            val dbSnapshot =
                loadActiveStreamsDbSnapshot(
                    principal = principal,
                    normalizedServerId = normalizedServerId,
                    normalizedSessionKey = normalizedSessionKey,
                    normalizedSessionId = normalizedSessionId,
                ).bind()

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
                return@either ActiveStreamsResult(
                    streams = emptyList(),
                    totalCount = 0,
                    serverName = serverName,
                    summary = ActiveStreamsSummary.EMPTY,
                )
            }

            val liveTechByKey = liveTechnicalProvider()
            val streams =
                dbSnapshot.sessions.map { session ->
                    toActiveStreamDto(
                        session = session,
                        identity = dbSnapshot.identitiesByUserId[session.userId],
                        liveTech = liveTechByKey[session.key],
                        server = serversById[session.serverId],
                        grandparentRatingKey = dbSnapshot.grandparentKeysByItem[session.serverId to session.media.ratingKey],
                    )
                }
            ActiveStreamsResult(
                streams = streams,
                totalCount = streams.size,
                serverName = serverName,
                summary = summarizeActiveStreams(streams),
            )
        }

    private suspend fun loadActiveStreamsDbSnapshot(
        principal: MiruPrincipal,
        normalizedServerId: String?,
        normalizedSessionKey: String?,
        normalizedSessionId: String?,
    ): Either<MiruError, ActiveStreamsDbSnapshot> =
        transactionRunner.withReadTransaction("streams_list_active") {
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
                            (normalizedServerId == null || session.serverId == normalizedServerId) &&
                            (normalizedSessionKey == null || session.sessionKey == normalizedSessionKey) &&
                            (normalizedSessionId == null || session.sessionId == normalizedSessionId)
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
            val grandparentLookupKeys =
                sessions
                    .asSequence()
                    .filter { MediaPlaybackSemantics.hasGrandparentHierarchy(it.media.mediaType) }
                    .mapTo(HashSet(sessions.size)) { it.serverId to it.media.ratingKey }
            val grandparentKeysByItem = resolveGrandparentKeys(grandparentLookupKeys)
            ActiveStreamsDbSnapshot(
                serversById = serversById,
                accessibleServerIds = accessibleServerIds,
                sessions = sessions,
                identitiesByUserId = identitiesByUserId,
                grandparentKeysByItem = grandparentKeysByItem,
            )
        }

    private fun summarizeActiveStreams(streams: List<ActiveStreamItem>): ActiveStreamsSummary {
        if (streams.isEmpty()) return ActiveStreamsSummary.EMPTY
        var directPlay = 0
        var directStream = 0
        var transcode = 0
        var hwTranscode = 0
        var totalBandwidth = 0L
        var lanBandwidth = 0L
        var wanBandwidth = 0L
        for (stream in streams) {
            when (
                classifyStreamDecision(
                    streamDecision = stream.technical.streamDecision,
                    videoDecision = stream.technical.videoDecision,
                    audioDecision = stream.technical.audioDecision,
                    hwTranscode = stream.technical.hwTranscode,
                    mediaType = stream.media.mediaType,
                )
            ) {
                EffectiveStreamDecision.DIRECT_PLAY -> directPlay++
                EffectiveStreamDecision.DIRECT_STREAM -> directStream++
                EffectiveStreamDecision.HW_TRANSCODE -> {
                    transcode++
                    hwTranscode++
                }
                EffectiveStreamDecision.SW_TRANSCODE,
                EffectiveStreamDecision.AUDIO_TRANSCODE,
                -> transcode++
                EffectiveStreamDecision.UNKNOWN -> Unit
            }
            val bw = (stream.technical.bandwidthKbps ?: 0).coerceAtLeast(0).toLong()
            if (bw > 0L) {
                totalBandwidth += bw
                when (stream.player.location?.trim()?.lowercase()) {
                    "lan" -> lanBandwidth += bw
                    "wan" -> wanBandwidth += bw
                }
            }
        }
        return ActiveStreamsSummary(
            totalStreams = streams.size,
            directPlay = directPlay,
            directStream = directStream,
            transcode = transcode,
            hwTranscode = hwTranscode,
            totalBandwidthKbps = totalBandwidth.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            lanBandwidthKbps = lanBandwidth.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            wanBandwidthKbps = wanBandwidth.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
    }

    suspend fun toActiveStreamDto(
        session: ActiveSessionRecord,
        liveTechOverride: StreamTechnicalInfo? = null,
    ): Either<MiruError, ActiveStreamItem> =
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
            val itemKey = session.serverId to session.media.ratingKey
            val grandparentRatingKey =
                if (MediaPlaybackSemantics.hasGrandparentHierarchy(session.media.mediaType)) {
                    resolveGrandparentKeys(setOf(itemKey))[itemKey]
                } else {
                    null
                }
            toActiveStreamDto(
                session = session,
                identity = identity,
                liveTech = liveTech,
                server = server,
                grandparentRatingKey = grandparentRatingKey,
            )
        }

    private fun toActiveStreamDto(
        session: ActiveSessionRecord,
        identity: ResolvedMediaUserIdentity?,
        liveTech: StreamTechnicalInfo?,
        server: MediaServerRecord? = null,
        grandparentRatingKey: String? = null,
    ): ActiveStreamItem {
        val user = identity?.user
        val durationMs = session.media.durationMs
        val progressPercent =
            if (durationMs > 0L) {
                ((session.viewOffsetMs.toDouble() / durationMs.toDouble()) * PERCENT_SCALE).coerceIn(0.0, PERCENT_SCALE)
            } else {
                0.0
            }

        return ActiveStreamItem(
            serverId = session.serverId,
            serverName = server?.name?.normalizedDisplayName(),
            serverType = server?.serverType?.lowercase(),
            sessionKey = session.sessionKey,
            sessionId = session.sessionId,
            user =
                StreamUserInfo(
                    id = session.userId,
                    username = user?.username,
                    displayName = identity?.displayName ?: user?.shownName,
                    avatarUrl = identity?.avatarUrl,
                    anonymous = user != null && ViewerIdentity.isAnonymousStorageId(user.externalUserId),
                ),
            media =
                StreamMediaInfo(
                    ratingKey = session.media.ratingKey,
                    grandparentRatingKey = grandparentRatingKey,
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
                StreamPlayerInfo(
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
                StreamTechnicalInfoView(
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
            currentPausedDurationSec = computeCurrentPausedDurationSec(session),
        )
    }

    private fun computeCurrentPausedDurationSec(session: ActiveSessionRecord): Int {
        if (!session.state.equals("paused", ignoreCase = true)) return 0
        val pausedAtMs = session.pausedAtMs ?: return session.pausedDurationSec.coerceAtLeast(0)
        return ((session.lastSeenAtMs - pausedAtMs).coerceAtLeast(0L) / MILLIS_PER_SECOND)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
    }

    suspend fun listUsers(
        principal: MiruPrincipal,
        serverId: String? = null,
        merged: Boolean = true,
        includeStats: Boolean = true,
        externalUserId: String? = null,
    ): Either<MiruError, UsersListResult> =
        either {
            principal.requireAdmin().bind()

            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val normalizedExternalUserId = externalUserId?.trim()?.takeIf { it.isNotEmpty() }
            transactionRunner
                .withReadTransaction("users_list") {
                    val linksByMediaUser = authAccountRepository?.findAllMediaUserLinks()?.bind().orEmpty()
                    // Users who lost access to their server are hidden, unless they belong to a Miru account.
                    val rawUsers =
                        if (normalizedServerId != null) {
                            userRepository.findByServer(normalizedServerId).bind()
                        } else {
                            userRepository.findAll().bind()
                        }
                    val identitySupportedByServer = HashMap<String, Boolean>()
                    val users =
                        rawUsers.filter { user ->
                            if (user.id in linksByMediaUser) {
                                true
                            } else if (user.isDeactivated || ViewerIdentity.isAnonymousStorageId(user.externalUserId)) {
                                false
                            } else {
                                identitySupportedByServer.getOrPut(user.serverId) {
                                    capabilitiesForServer(user.serverId).supportsUserIdentity
                                }
                            }
                        }

                    if (users.isEmpty()) {
                        return@withReadTransaction UsersListResult(users = emptyList())
                    }

                    val serversById = loadServersById()
                    val sharedLibrariesByProfile =
                        loadSharedLibrariesByProfile(users.mapTo(LinkedHashSet()) { it.serverId }).bind()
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
                                        sharedLibrariesByProfile = sharedLibrariesByProfile,
                                    )
                                }.sortedWith(
                                    compareBy<UserSummaryItem> { (it.displayName ?: it.username).lowercase() }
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
                                    sharedLibrariesByProfile = sharedLibrariesByProfile,
                                )
                            }
                        }
                    val filteredItems =
                        if (normalizedExternalUserId == null) {
                            items
                        } else {
                            items.filter { item ->
                                item.externalUserId == normalizedExternalUserId ||
                                    item.linkedProfiles.any { it.externalUserId == normalizedExternalUserId }
                            }
                        }
                    UsersListResult(users = filteredItems)
                }.bind()
        }

    suspend fun getUserDetail(
        principal: MiruPrincipal,
        userId: String,
        serverId: String? = null,
    ): Either<MiruError, UserDetailResult> =
        either {
            val trimmedUserId = userId.trim()
            ensure(trimmedUserId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid user id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()

            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val dbSnapshot = loadUserDetailDbSnapshot(trimmedUserId, normalizedServerId).bind()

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
                        grandparentRatingKey = dbSnapshot.grandparentKeysByItem[session.serverId to session.media.ratingKey],
                    )
                }

            val totalPlays = dbSnapshot.breakdown.sumOf { it.playCount }
            val totalWatchDurationSec = dbSnapshot.breakdown.sumOf { it.watchDurationSec }

            UserDetailResult(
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
                        sharedLibrariesByProfile = dbSnapshot.sharedLibrariesByProfile,
                    ),
                activeStreams = activeStreams,
                totalPlays = totalPlays,
                totalWatchDurationSec = totalWatchDurationSec,
                recentPlays =
                    dbSnapshot.recentPlays.map { play ->
                        play.toRecentPlayDto(
                            server = serversById[play.serverId],
                            mediaAvailable = dbSnapshot.recentPlaysAvailability[play.serverId to play.media.ratingKey],
                            grandparentRatingKey = dbSnapshot.grandparentKeysByItem[play.serverId to play.media.ratingKey],
                        )
                    },
                topClients = aggregateUsage(dbSnapshot.breakdown) { it.clientName ?: UNKNOWN_LABEL },
                topPlatforms = aggregateUsage(dbSnapshot.breakdown, ::platformKeyForBreakdown),
                decisionBreakdown = computeDecisionBreakdown(dbSnapshot.breakdown, totalPlays),
                libraryBreakdown = computeLibraryBreakdown(dbSnapshot.breakdown, totalPlays, dbSnapshot.sectionTitlesByServerAndKey),
            )
        }

    private suspend fun loadUserDetailDbSnapshot(
        trimmedUserId: String,
        normalizedServerId: String?,
    ): Either<MiruError, UserDetailDbSnapshot> =
        transactionRunner.withReadTransaction("user_detail") {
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
                    mediaGraphReadRepository
                        ?.findMediaAvailability(
                            recentPlays.mapTo(HashSet(recentPlays.size)) { it.serverId to it.media.ratingKey },
                        )?.getOrNull()
                        .orEmpty()
                }
            val grandparentLookupKeys =
                HashSet<Pair<String, String>>(userSessions.size + recentPlays.size).apply {
                    userSessions
                        .asSequence()
                        .filter { MediaPlaybackSemantics.hasGrandparentHierarchy(it.media.mediaType) }
                        .forEach { add(it.serverId to it.media.ratingKey) }
                    recentPlays
                        .asSequence()
                        .filter { MediaPlaybackSemantics.hasGrandparentHierarchy(it.media.mediaType) }
                        .forEach { add(it.serverId to it.media.ratingKey) }
                }
            val grandparentKeysByItem = resolveGrandparentKeys(grandparentLookupKeys)
            val scopedServerIds =
                if (normalizedServerId != null) {
                    setOf(normalizedServerId)
                } else {
                    (resolved.scopedProfiles.ifEmpty { resolved.allProfiles }).map { it.serverId }.toSet()
                }
            val sectionTitlesByServerAndKey = loadLibrarySectionTitlesByServerAndKey(scopedServerIds)
            val sharedLibrariesByProfile = loadSharedLibrariesByProfile(scopedServerIds).bind()
            UserDetailDbSnapshot(
                resolved = resolved,
                serversById = serversById,
                userSessions = userSessions,
                breakdown = breakdown,
                recentPlays = recentPlays,
                recentPlaysAvailability = recentPlaysAvailability,
                grandparentKeysByItem = grandparentKeysByItem,
                sectionTitlesByServerAndKey = sectionTitlesByServerAndKey,
                sharedLibrariesByProfile = sharedLibrariesByProfile,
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
    ): Either<MiruError, UserDetailResult> =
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
                            if (authAccountRepository
                                    .updateProfile(accountId, displayName = DisplayNameMutation.Set(validated), updatedAtMs = clock())
                                    .bind() == null
                            ) {
                                raise(MiruError.NotFound(resource = "User", id = trimmedId))
                            }
                            accountId
                        } else {
                            val targetMediaUserId = resolved.primaryProfile.id
                            val updatedUser =
                                userRepository
                                    .updateAlias(targetMediaUserId, validated, updatedAtMs = clock())
                                    .bind()
                                    ?: raise(MiruError.NotFound(resource = "User", id = trimmedId))
                            // If a concurrent link routed the write onto auth_accounts.display_name, notify local auth caches.
                            if (authAccountRepository != null && updatedUser.alias == null) {
                                authAccountRepository.findAccountIdByMediaUserId(targetMediaUserId).bind()
                            } else {
                                null
                            }
                        }
                    }.bind()
            if (updatedAccountId != null) {
                onAccountProfileChanged(updatedAccountId)
            }
            getUserDetail(principal, trimmedId).bind()
        }

    /**
     * Toggles [trackingIgnored] for a single media-server user (`users.id`), strictly rejecting
     * unknown/account IDs, anonymous client profiles, and unlinked upstream-deactivated profiles.
     */
    suspend fun updateUserTrackingIgnored(
        principal: MiruPrincipal,
        userId: String,
        trackingIgnored: Boolean,
    ): Either<MiruError, UpdateUserTrackingResult> =
        either {
            principal.requireAdmin().bind()
            val trimmedId = userId.trim()
            ensure(trimmedId.isNotEmpty()) {
                MiruError.ValidationError("Invalid user id", fieldErrors = mapOf("id" to "must not be blank"))
            }
            val existing =
                userRepository.findById(trimmedId).bind()
                    ?: raise(MiruError.NotFound(resource = "User", id = trimmedId))
            ensure(!ViewerIdentity.isAnonymousStorageId(existing.externalUserId)) {
                MiruError.Conflict("Tracking cannot be toggled for anonymous client profiles")
            }
            val linkedAccountId = authAccountRepository?.findAccountIdByMediaUserId(existing.id)?.bind()
            if (existing.isDeactivated && linkedAccountId == null) {
                raise(MiruError.NotFound(resource = "User", id = trimmedId))
            }

            val updated =
                userRepository.updateTrackingIgnored(existing.id, trackingIgnored, clock()).bind()
                    ?: raise(MiruError.NotFound(resource = "User", id = trimmedId))

            val discardedStreamCount =
                if (trackingIgnored) {
                    onDiscardIgnoredUserSessions(updated.serverId, updated.id).fold(
                        ifLeft = { err ->
                            streamsAndUsersLogger.warn(
                                "Failed to discard active sessions for newly ignored user '{}' on server '{}': {}",
                                updated.id,
                                updated.serverId,
                                err.message,
                            )
                            0
                        },
                        ifRight = { it },
                    )
                } else {
                    onClearSuppressedIgnoredSessions(updated.serverId)
                    0
                }

            streamsAndUsersLogger.info(
                "Admin action=update_user_tracking admin={} userId={} serverId={} username={} trackingIgnored={} discardedStreams={}",
                principal.username,
                updated.id,
                updated.serverId,
                updated.username,
                updated.trackingIgnored,
                discardedStreamCount,
            )

            UpdateUserTrackingResult(
                userId = updated.id,
                serverId = updated.serverId,
                trackingIgnored = updated.trackingIgnored,
                discardedStreamCount = discardedStreamCount,
            )
        }

    private fun validateDisplayName(raw: String?): Either<MiruError.ValidationError, String?> =
        either {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
            val maxLength = PasswordPolicy.MAX_DISPLAY_NAME_LENGTH
            val error =
                when {
                    trimmed.length > maxLength -> "must be at most $maxLength characters"
                    trimmed.any { it.isISOControl() } -> "must not contain control characters"
                    else -> null
                }
            ensure(error == null) { MiruError.ValidationError("Invalid display name", fieldErrors = mapOf("displayName" to error)) }
            trimmed
        }

    private suspend fun loadSharedLibrariesByProfile(
        serverIds: Set<String>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, List<String>>> =
        either {
            val accessRepo = libraryAccessRepository ?: return@either emptyMap()
            if (serverIds.isEmpty()) return@either emptyMap()
            val result = LinkedHashMap<Pair<String, String>, List<String>>()
            for (srvId in serverIds) {
                if (!capabilitiesForServer(srvId).supportsLibraryAccess) continue
                val accessRows = accessRepo.findUserLibraryAccessByServer(srvId).bind()
                if (accessRows.isEmpty()) continue
                val visibleSections =
                    if (accessRows.any { it.allLibraries }) {
                        libraryCatalogRepository?.findSectionsByServer(srvId)?.bind().orEmpty()
                    } else {
                        emptyList()
                    }
                val disallowedSectionKeys =
                    if (featurePolicy.isMusicEnabled) {
                        emptySet()
                    } else {
                        // Include admin-excluded sections so excluded music sections never leak
                        // through per-user restricted sectionKeys when ENABLE_MUSIC=false.
                        libraryCatalogRepository
                            ?.findSectionsByServerIncludingExcluded(srvId)
                            ?.bind()
                            .orEmpty()
                            .filterNot { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
                            .mapTo(HashSet()) { it.sectionKey }
                    }
                val allSectionKeys =
                    if (accessRows.any { it.allLibraries }) {
                        visibleSections
                            .filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
                            .map { it.sectionKey }
                            .sortedWith(SHARED_LIBRARY_KEY_ORDER)
                    } else {
                        emptyList()
                    }
                for (row in accessRows) {
                    val shared =
                        if (row.allLibraries) {
                            allSectionKeys
                        } else {
                            row.sectionKeys.filterNot { it in disallowedSectionKeys }.sortedWith(SHARED_LIBRARY_KEY_ORDER)
                        }
                    result[srvId to row.externalUserId] = shared
                }
            }
            result
        }

    private val grandparentKeyCache =
        BoundedTtlCache<Pair<String, String>, String?>(
            maxEntries = GRANDPARENT_KEY_CACHE_MAX_ENTRIES,
            defaultTtlMs = GRANDPARENT_KEY_HIT_TTL_MS,
        )

    private suspend fun resolveGrandparentKeys(
        keys: Set<Pair<String, String>>,
    ): Map<Pair<String, String>, String> {
        if (keys.isEmpty()) return emptyMap()
        val repo = mediaGraphReadRepository ?: return emptyMap()
        val result = HashMap<Pair<String, String>, String>(keys.size)
        val uncached = LinkedHashSet<Pair<String, String>>()
        for (key in keys) {
            val cached = grandparentKeyCache.getEntry(key)
            if (cached != null) {
                cached.value?.let { result[key] = it }
            } else {
                uncached += key
            }
        }
        if (uncached.isEmpty()) return result
        val generation = grandparentKeyCache.currentGeneration()
        val fetched = repo.findGrandparentKeysForItems(uncached).getOrNull() ?: return result
        for (key in uncached) {
            val value = fetched[key]
            val ttl = if (value != null) GRANDPARENT_KEY_HIT_TTL_MS else GRANDPARENT_KEY_MISS_TTL_MS
            grandparentKeyCache.putIfGeneration(generation, key, value, ttlMs = ttl)
            if (value != null) {
                result[key] = value
            }
        }
        return result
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
        grandparentRatingKey: String? = null,
    ): UserRecentPlayItem =
        UserRecentPlayItem(
            id = id,
            serverId = serverId,
            serverName = server?.name?.normalizedDisplayName(),
            serverType = server?.serverType?.lowercase(),
            ratingKey = media.ratingKey,
            grandparentRatingKey = grandparentRatingKey,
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
    ): List<UserUsageStatItem> =
        breakdown
            .groupBy { keySelector(it).ifBlank { UNKNOWN_LABEL } }
            .map { (name, rows) ->
                UserUsageStatItem(
                    name = name,
                    playCount = rows.sumOf { it.playCount },
                    watchDurationSec = rows.sumOf { it.watchDurationSec },
                )
            }.sortedWith(
                compareByDescending<UserUsageStatItem> { it.playCount }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { it.name },
            ).take(TOP_STATS_LIMIT)

    private fun computeDecisionBreakdown(
        breakdown: List<UserPlaybackBreakdownRow>,
        total: Long,
    ): DecisionBreakdown {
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
        return DecisionBreakdown(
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
        val repo = libraryCatalogRepository ?: return emptyMap()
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
    ): List<LibraryBreakdown> {
        val libraryRows =
            breakdown.filterNot { MediaPlaybackSemantics.isLiveTv(it.mediaType) && it.librarySectionKey.isNullOrBlank() }
        val libraryTotal = libraryRows.sumOf { it.playCount }.takeIf { it > 0L } ?: total
        return libraryRows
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
                LibraryBreakdown(
                    librarySectionKey = sectionKey,
                    librarySectionTitle = resolvedTitle,
                    playCount = playCount,
                    watchDurationSec = rows.sumOf { it.watchDurationSec },
                    percent = computeStatsPercent(playCount, libraryTotal),
                )
            }.sortedWith(
                compareByDescending<LibraryBreakdown> { it.playCount }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { (it.librarySectionTitle ?: it.librarySectionKey).orEmpty() },
            )
    }
}
