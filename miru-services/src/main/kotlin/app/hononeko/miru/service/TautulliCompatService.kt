package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.ViewerIdentityResolver
import app.hononeko.miru.identity.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.raise.ensureNotNull
import java.net.URI
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap

private const val MILLIS_PER_DAY = 86_400_000L
private const val DEFAULT_SERVER_INFO_CACHE_TTL_MS = 60_000L
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val MAX_SERVER_REF_LENGTH = 128
private const val MAX_LIVE_DESCENDANT_KEYS = 5_000
private val SERVER_REF_REGEX = Regex("^[A-Za-z0-9_-]+$")
private val WATCH_TIME_MEDIA_TYPES = setOf("movie", "episode", "track")
private val VOD_WATCH_TIME_MEDIA_TYPES = setOf("movie", "episode")
private val SECTION_KEY_ORDER: Comparator<String> =
    compareBy<String>({ it.toLongOrNull() == null }, { it.toLongOrNull() ?: 0L }, { it })

/** The home statistics of Tautulli supported by Miru, in Tautulli's order. */
enum class TautulliStat(
    val id: String,
    val title: String,
    val mediaType: String?,
    val popular: Boolean,
) {
    TOP_MOVIES("top_movies", "Most Watched Movies", "movie", popular = false),
    POPULAR_MOVIES("popular_movies", "Most Popular Movies", "movie", popular = true),
    TOP_TV("top_tv", "Most Watched TV Shows", "episode", popular = false),
    POPULAR_TV("popular_tv", "Most Popular TV Shows", "episode", popular = true),
    TOP_MUSIC("top_music", "Most Played Artists", "track", popular = false),
    POPULAR_MUSIC("popular_music", "Most Popular Artists", "track", popular = true),
    TOP_USERS("top_users", "Most Active Users", mediaType = null, popular = false),
}

data class TautulliHomeStatsQuery(
    val stats: List<TautulliStat> = TautulliStat.entries,
    val timeRangeDays: Int = 30,
    val start: Int = 0,
    val count: Int = 10,
    val byDuration: Boolean = false,
    val sectionId: String? = null,
    /** Plex account IDs. */
    val userIds: Set<String>? = null,
)

data class TautulliHomeStat(
    val stat: TautulliStat,
    val rows: List<TautulliHomeStatRow>,
)

sealed interface TautulliHomeStatRow

/** A movie, show or artist with its plays. [ratingKey] is the one of the movie, show or artist itself. */
data class TautulliMediaStat(
    val mediaType: String,
    val title: String,
    val year: Int?,
    val ratingKey: String,
    val sectionKey: String?,
    val thumbPath: String?,
    val plays: Int,
    val durationSec: Long,
    val users: Int,
    val lastStartedAtMs: Long,
) : TautulliHomeStatRow

/** A user with their total plays and duration in the `top_users` home statistic. */
data class TautulliUserStat(
    val user: UserRecord,
    val plays: Int,
    val durationSec: Long,
    val lastStartedAtMs: Long,
) : TautulliHomeStatRow

data class TautulliActivitySession(
    val session: ActiveSessionRecord,
    val user: UserRecord?,
    val liveTech: StreamTechnicalInfo?,
    val libraryName: String?,
    val grandparentRatingKey: String?,
)

data class TautulliActivity(
    val sessions: List<TautulliActivitySession>,
    val matchedSession: TautulliActivitySession?,
    val filtered: Boolean,
)

data class TautulliUserInfo(
    val user: UserRecord,
    val sharedLibraries: List<String>,
)

data class TautulliServerInfo(
    val identifier: String,
    val name: String,
    val platform: String,
    val version: String,
    val ip: String,
    val port: Int,
    val ssl: Boolean,
    val url: String,
)

enum class TautulliLibrariesSortField {
    SECTION_NAME,
    SECTION_TYPE,
    COUNT,
    PARENT_COUNT,
    CHILD_COUNT,
    LAST_ACCESSED,
    LAST_PLAYED,
    PLAYS,
    DURATION,
}

data class TautulliLibrariesTableQuery(
    val sortBy: TautulliLibrariesSortField = TautulliLibrariesSortField.SECTION_NAME,
    val sortDir: HistorySortDirection = HistorySortDirection.ASC,
    val search: String? = null,
    val start: Int = 0,
    val length: Int = 25,
)

data class TautulliLibraryTableRow(
    val rowId: Int,
    val section: LibrarySectionRecord,
    val plays: Long,
    val durationSec: Long,
    val lastStartedAtMs: Long?,
    val lastPlayedTitle: String,
    val lastRatingKey: String?,
    val lastMediaType: String?,
)

data class TautulliLibrariesTable(
    val rows: List<TautulliLibraryTableRow>,
    val filteredCount: Int,
    val totalCount: Int,
)

data class TautulliHistoryQuery(
    /** Plex account IDs. */
    val userIds: Set<String>? = null,
    val ratingKeys: Set<String>? = null,
    val sectionIds: Set<String>? = null,
    val mediaTypes: Set<String>? = null,
    /** First and last day, in UTC. */
    val after: LocalDate? = null,
    val before: LocalDate? = null,
    val sortBy: HistorySortField = HistorySortField.STARTED_AT,
    val sortDir: HistorySortDirection = HistorySortDirection.DESC,
    val start: Int = 0,
    val length: Int = 25,
    val parentRatingKeys: Set<String>? = null,
    val grandparentRatingKeys: Set<String>? = null,
)

data class TautulliHistory(
    val rows: List<TautulliHistoryRow>,
    val filteredCount: Long,
    val totalCount: Long,
)

data class TautulliHistoryRow(
    val play: PlaybackHistoryRecord,
    val user: UserRecord?,
    val grandparentRatingKey: String?,
)

/** Tautulli's days for a watch time window when none are asked for: the last day, week and month, and all time. */
val TAUTULLI_DEFAULT_QUERY_DAYS: List<Int> = listOf(1, 7, 30, 0)

/** The plays and watched time of the last [queryDays] days, or of all time when it is 0. */
data class TautulliWatchTime(
    val queryDays: Int,
    val totalTimeSec: Long,
    val totalPlays: Int,
)

/** How often and how long one user played an item. */
data class TautulliItemUserStat(
    val user: UserRecord,
    val totalPlays: Int,
    val totalTimeSec: Long,
)

/**
 * Answers the questions of Tautulli's API that Kometa, Seerr, Maintainerr, Homepage, Homarr, and Home Assistant
 * ask, from Miru's own history and live telemetry, strictly scoped to a single Plex server resolved by persistent
 * `slug` or immutable `id`.
 */
class TautulliCompatService(
    private val playbackHistoryRepository: HistoryReadRepository,
    private val userRepository: UserRepository,
    private val libraryCatalogRepository: LibraryCatalogRepository,
    private val libraryAccessRepository: LibraryAccessRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val adapterResolver: ServerAdapterResolver = ServerAdapterResolver.of(adapterForServer = { null }),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Names users by their account's name, like the rest of Miru does; it is what `friendly_name` answers. */
    private val authAccountRepository: AuthAccountRepository? = null,
    private val activeSessionRepository: ActiveSessionRepository? = null,
    private val liveTechnicalProvider: suspend () -> Map<ActiveSessionKey, StreamTechnicalInfo> = { emptyMap() },
    private val serverInfoCacheTtlMs: Long = DEFAULT_SERVER_INFO_CACHE_TTL_MS,
    private val featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
) {
    constructor(
        playbackHistoryRepository: HistoryReadRepository,
        userRepository: UserRepository,
        libraryRepository: LibraryRepository,
        mediaServerRepository: MediaServerRepository,
        adapterResolver: ServerAdapterResolver = ServerAdapterResolver.of(adapterForServer = { null }),
        clock: () -> Long = System::currentTimeMillis,
        authAccountRepository: AuthAccountRepository? = null,
        activeSessionRepository: ActiveSessionRepository? = null,
        liveTechnicalProvider: suspend () -> Map<ActiveSessionKey, StreamTechnicalInfo> = { emptyMap() },
        serverInfoCacheTtlMs: Long = DEFAULT_SERVER_INFO_CACHE_TTL_MS,
        featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.NONE,
    ) : this(
        playbackHistoryRepository = playbackHistoryRepository,
        userRepository = userRepository,
        libraryCatalogRepository = libraryRepository,
        libraryAccessRepository = libraryRepository,
        mediaGraphReadRepository = libraryRepository,
        mediaServerRepository = mediaServerRepository,
        adapterResolver = adapterResolver,
        clock = clock,
        authAccountRepository = authAccountRepository,
        activeSessionRepository = activeSessionRepository,
        liveTechnicalProvider = liveTechnicalProvider,
        serverInfoCacheTtlMs = serverInfoCacheTtlMs,
        featurePolicy = featurePolicy,
    )
    private data class CachedServerIdentity(
        val identity: ServerIdentity,
        val fetchedAtMs: Long,
    )

    private val serverIdentityCache = ConcurrentHashMap<String, CachedServerIdentity>()

    /**
     * Resolves a per-server Tautulli path segment ([serverRef], either persistent `slug` or immutable `id`)
     * to a Plex [MediaServerRecord].
     *
     * Returns `ValidationError` (400) for syntactically invalid references or non-Plex servers (e.g. Jellyfin),
     * and `NotFound` (404) when no server matches [serverRef].
     */
    suspend fun resolvePlexServer(serverRef: String): Either<MiruError, MediaServerRecord> =
        either {
            val trimmed = serverRef.trim()
            ensure(
                trimmed.isNotEmpty() &&
                    trimmed.length <= MAX_SERVER_REF_LENGTH &&
                    SERVER_REF_REGEX.matches(trimmed),
            ) {
                MiruError.ValidationError("Invalid server reference '$trimmed'")
            }
            val server =
                ensureNotNull(mediaServerRepository.findByIdOrSlug(trimmed).bind()) {
                    MiruError.NotFound("MediaServer", trimmed)
                }
            ensure(MediaServerProviderCatalog.supportsTautulliCompat(server.serverType)) {
                val label = server.slug.ifBlank { server.id }
                MiruError.ValidationError(
                    "Tautulli compatibility API only supports Plex servers; '$label' is a ${server.serverType} server",
                )
            }
            server
        }

    suspend fun homeStats(
        serverRef: String,
        query: TautulliHomeStatsQuery,
    ): Either<MiruError, List<TautulliHomeStat>> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val effectiveStats =
                if (featurePolicy.isMusicEnabled) {
                    query.stats
                } else {
                    query.stats.filterNot { it == TautulliStat.TOP_MUSIC || it == TautulliStat.POPULAR_MUSIC }
                }
            if (effectiveStats.isEmpty()) {
                return@either emptyList()
            }
            val includeUsers = TautulliStat.TOP_USERS in effectiveStats
            val includeMedia = effectiveStats.any { it.mediaType != null }
            val userWatchTimeMediaTypes =
                if (featurePolicy.isMusicEnabled) WATCH_TIME_MEDIA_TYPES else VOD_WATCH_TIME_MEDIA_TYPES
            val mediaTypes =
                buildSet {
                    effectiveStats.mapNotNullTo(this) { it.mediaType }
                    if (includeUsers) addAll(userWatchTimeMediaTypes)
                }
            val mediaAccumulator =
                if (includeMedia) MediaStatAccumulator(mediaGraphReadRepository.findGrandparents(serverId).bind()) else null
            val userAccumulator = if (includeUsers) UserStatAccumulator() else null

            playbackHistoryRepository
                .forEachMediaPlay(
                    serverId = serverId,
                    mediaTypes = mediaTypes,
                    fromMs = clock() - query.timeRangeDays * MILLIS_PER_DAY,
                    userIds = query.userIds?.let { resolveUserIds(serverId, it) },
                ) { row ->
                    if (query.sectionId == null || row.sectionKey == query.sectionId) {
                        mediaAccumulator?.record(row)
                        userAccumulator?.record(row)
                    }
                }.bind()

            val topUserRows =
                if (userAccumulator != null) {
                    val named = namedUsers(userAccumulator.userIds()).bind()
                    userAccumulator
                        .stats(named)
                        .sortedWith(userRanking(query.byDuration))
                        .drop(query.start)
                        .take(query.count)
                } else {
                    emptyList()
                }

            effectiveStats.map { stat ->
                val rows: List<TautulliHomeStatRow> =
                    if (stat.mediaType == null) {
                        topUserRows
                    } else {
                        mediaAccumulator
                            ?.stats(stat.mediaType)
                            .orEmpty()
                            .sortedWith(ranking(stat, query.byDuration))
                            .drop(query.start)
                            .take(query.count)
                    }
                TautulliHomeStat(stat = stat, rows = rows)
            }
        }

    suspend fun activity(
        serverRef: String,
        sessionKey: String? = null,
        sessionId: String? = null,
    ): Either<MiruError, TautulliActivity> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val normalizedKey = sessionKey?.trim()?.takeIf { it.isNotEmpty() }
            val normalizedId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
            val filtered = normalizedKey != null || normalizedId != null

            val serverSessions =
                activeSessionRepository
                    ?.findAll()
                    ?.bind()
                    .orEmpty()
                    .filter { it.serverId == serverId }

            if (filtered) {
                val matched =
                    serverSessions.firstOrNull { session ->
                        (normalizedKey == null || session.sessionKey == normalizedKey) &&
                            (normalizedId == null || session.sessionId == normalizedId)
                    }
                        ?: return@either TautulliActivity(sessions = emptyList(), matchedSession = null, filtered = true)
                val enriched = enrichActivitySessions(serverId, listOf(matched)).single()
                return@either TautulliActivity(sessions = listOf(enriched), matchedSession = enriched, filtered = true)
            }

            if (serverSessions.isEmpty()) {
                return@either TautulliActivity(sessions = emptyList(), matchedSession = null, filtered = false)
            }

            val enriched = enrichActivitySessions(serverId, serverSessions)
            TautulliActivity(sessions = enriched, matchedSession = null, filtered = false)
        }

    private suspend fun Raise<MiruError>.enrichActivitySessions(
        serverId: String,
        sessions: List<ActiveSessionRecord>,
    ): List<TautulliActivitySession> {
        val liveTechByKey = liveTechnicalProvider()
        val users = namedUsers(sessions.map { it.userId }).bind()
        val sectionNames =
            libraryCatalogRepository
                .findSectionsByServer(serverId)
                .bind()
                .associate { it.sectionKey to it.title }
        val grandparentKeys =
            mediaGraphReadRepository
                .findGrandparentKeys(serverId, sessions.mapTo(HashSet()) { it.media.ratingKey })
                .bind()
        return sessions.map { session ->
            TautulliActivitySession(
                session = session,
                user = users[session.userId],
                liveTech = liveTechByKey[session.key],
                libraryName = session.media.librarySectionKey?.let { sectionNames[it] },
                grandparentRatingKey = grandparentKeys[session.media.ratingKey],
            )
        }
    }

    suspend fun history(
        serverRef: String,
        query: TautulliHistoryQuery,
    ): Either<MiruError, TautulliHistory> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val requestedGrandparentKeys = query.grandparentRatingKeys
            val cachedGrandparentKeys =
                if (requestedGrandparentKeys != null) {
                    mediaGraphReadRepository.findCachedGrandparentKeys(serverId, requestedGrandparentKeys).bind()
                } else {
                    emptySet()
                }
            val uncachedGrandparentKeys = requestedGrandparentKeys?.let { it - cachedGrandparentKeys }.orEmpty()
            val liveGrandparentLeaves =
                if (uncachedGrandparentKeys.isNotEmpty()) {
                    descendantKeys(serverId, uncachedGrandparentKeys, allLeaves = true)
                } else {
                    null
                }
            val ratingKeys =
                listOfNotNull(
                    query.ratingKeys,
                    query.parentRatingKeys?.let { descendantKeys(serverId, it, allLeaves = false) },
                    if (cachedGrandparentKeys.isEmpty()) liveGrandparentLeaves else null,
                ).reduceOrNull { left, right -> left.intersect(right) }
            val filter =
                HistoryFilter(
                    serverId = serverId,
                    userIds = query.userIds?.let { resolveUserIds(serverId, it) },
                    ratingKeys = ratingKeys,
                    grandparentRatingKeys = cachedGrandparentKeys.takeIf { it.isNotEmpty() },
                    grandparentExtraRatingKeys =
                        if (cachedGrandparentKeys.isNotEmpty()) {
                            liveGrandparentLeaves?.takeIf { it.isNotEmpty() }
                        } else {
                            null
                        },
                    librarySectionKeys = query.sectionIds,
                    mediaTypes = resolveAllowedHistoryMediaTypes(query.mediaTypes),
                    startedFromMs = query.after?.startOfDayMs(),
                    startedBeforeMs = query.before?.plusDays(1)?.startOfDayMs(),
                    sortBy = query.sortBy,
                    sortDir = query.sortDir,
                    limit = query.length,
                    offset = query.start,
                )
            val totalMediaTypes = resolveAllowedHistoryMediaTypes(null)
            val total =
                playbackHistoryRepository
                    .query(HistoryFilter(serverId = serverId, mediaTypes = totalMediaTypes, limit = 0))
                    .bind()
                    .totalCount
            if (query.mediaTypes != null && filter.mediaTypes?.isEmpty() == true) {
                return@either TautulliHistory(rows = emptyList(), filteredCount = 0L, totalCount = total)
            }
            val page = playbackHistoryRepository.query(filter).bind()
            val users = namedUsers(page.items.map { it.userId }).bind()
            val grandparentKeys =
                mediaGraphReadRepository
                    .findGrandparentKeys(serverId, page.items.mapTo(HashSet()) { it.media.ratingKey })
                    .bind()

            TautulliHistory(
                rows =
                    page.items.map { play ->
                        TautulliHistoryRow(
                            play = play,
                            user = users[play.userId],
                            grandparentRatingKey = grandparentKeys[play.media.ratingKey],
                        )
                    },
                filteredCount = page.totalCount,
                totalCount = total,
            )
        }

    private suspend fun Raise<MiruError>.requirePlex(serverId: String): MediaServerAdapter =
        ensureNotNull(adapterResolver.adapterForServer(serverId)) {
            MiruError.UpstreamUnavailable("plex", "Plex media hierarchy is unavailable")
        }

    private suspend fun Raise<MiruError>.descendantKeys(
        serverId: String,
        keys: Set<String>,
        allLeaves: Boolean,
    ): Set<String> {
        val adapter = requirePlex(serverId)
        val details =
            adapter.mediaDetails
                ?: raise(MiruError.UpstreamUnavailable("plex", "Plex media hierarchy is unavailable"))
        val expanded = linkedSetOf<String>()
        for (key in keys) {
            for (child in details.fetchMediaChildren(key, allLeaves).bind()) {
                expanded += child.ratingKey
                ensure(expanded.size <= MAX_LIVE_DESCENDANT_KEYS) {
                    MiruError.ValidationError(
                        "History hierarchy filter exceeds maximum supported live child expansion ($MAX_LIVE_DESCENDANT_KEYS)",
                    )
                }
            }
        }
        return expanded
    }

    suspend fun metadata(
        serverRef: String,
        ratingKey: String,
    ): Either<MiruError, MediaItemDetails> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val adapter = requirePlex(serverId)
            val detailsCapability =
                adapter.mediaDetails
                    ?: raise(MiruError.NotFound(resource = "Media item", id = ratingKey))
            val details = detailsCapability.fetchMediaDetails(ratingKey).bind()
            if (!featurePolicy.isSessionMediaTypeAllowed(details.mediaType)) {
                raise(disabledMediaTypeConflict(details.mediaType))
            }
            details
        }

    suspend fun children(
        serverRef: String,
        ratingKey: String,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val adapter = requirePlex(serverId)
            val detailsCapability =
                adapter.mediaDetails
                    ?: raise(MiruError.UpstreamUnavailable("plex", "Plex media hierarchy is unavailable"))
            val children = detailsCapability.fetchMediaChildren(ratingKey).bind()
            val allowed = children.filter { featurePolicy.isSessionMediaTypeAllowed(it.mediaType) }
            if (children.isNotEmpty() && allowed.isEmpty()) {
                raise(disabledMediaTypeConflict(children.first().mediaType))
            }
            allowed
        }

    private fun disabledMediaTypeConflict(mediaType: MediaType): MiruError.Conflict =
        when (mediaType) {
            MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK -> MiruError.Conflict("Music is disabled")
            MediaType.LIVE_TV -> MiruError.Conflict("Live TV is disabled")
            else -> MiruError.Conflict("Media type '${mediaType.name.lowercase()}' is disabled")
        }

    suspend fun users(serverRef: String): Either<MiruError, List<TautulliUserInfo>> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val activeUsers = userRepository.findByServer(serverId).bind().filterNot { it.isDeactivated }
            val named = namedUsers(activeUsers.map { it.id }).bind()
            val accessByExternalId =
                libraryAccessRepository
                    .findUserLibraryAccessByServer(serverId)
                    .bind()
                    .associateBy { it.externalUserId }
            val disabledSectionKeys =
                if (featurePolicy.isMusicEnabled) {
                    emptySet()
                } else {
                    libraryCatalogRepository
                        .findSectionsByServerIncludingExcluded(serverId)
                        .bind()
                        .filterNot { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
                        .mapTo(HashSet()) { it.sectionKey }
                }
            val allSectionKeys =
                if (accessByExternalId.values.any { it.allLibraries }) {
                    libraryCatalogRepository
                        .findSectionsByServer(serverId)
                        .bind()
                        .filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
                        .map { it.sectionKey }
                        .sortedWith(SECTION_KEY_ORDER)
                } else {
                    emptyList()
                }
            activeUsers.map { user ->
                val access = accessByExternalId[user.externalUserId]
                val sharedLibraries =
                    when {
                        access == null -> emptyList()
                        access.allLibraries -> allSectionKeys
                        else -> access.sectionKeys.filterNot { it in disabledSectionKeys }.sortedWith(SECTION_KEY_ORDER)
                    }
                TautulliUserInfo(
                    user = named[user.id] ?: user,
                    sharedLibraries = sharedLibraries,
                )
            }
        }

    suspend fun serverInfo(serverRef: String): Either<MiruError, TautulliServerInfo> =
        either {
            val dbRecord = resolvePlexServer(serverRef).bind()
            val identity = fetchCachedServerIdentity(dbRecord.id)
            val parsedUrl = parseServerUrl(dbRecord.baseUrl)
            TautulliServerInfo(
                identifier =
                    identity?.machineIdentifier?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
                        ?: dbRecord.machineId,
                name = dbRecord.name.trim().takeIf { it.isNotEmpty() } ?: identity?.friendlyName.orEmpty(),
                platform = identity?.platform?.trim().orEmpty(),
                version =
                    identity?.version?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }.orEmpty(),
                ip = parsedUrl.ip,
                port = parsedUrl.port,
                ssl = parsedUrl.ssl,
                url = parsedUrl.url,
            )
        }

    suspend fun libraries(serverRef: String): Either<MiruError, List<LibrarySectionRecord>> =
        either {
            libraryCatalogRepository
                .findSectionsByServer(resolvePlexServer(serverRef).bind().id)
                .bind()
                .filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
        }

    suspend fun librariesTable(
        serverRef: String,
        query: TautulliLibrariesTableQuery,
    ): Either<MiruError, TautulliLibrariesTable> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val sections =
                libraryCatalogRepository
                    .findSectionsByServer(serverId)
                    .bind()
                    .filter { featurePolicy.isLibrarySectionTypeAllowed(it.sectionType) }
            val summariesBySection = playbackHistoryRepository.summarizeByLibrarySection(serverId).bind()
            val allRows =
                sections.mapIndexed { index, section ->
                    val summary = summariesBySection[section.sectionKey]
                    val lastPlayedTitle =
                        summary?.let {
                            listOfNotNull(it.lastGrandparentTitle?.takeIf(String::isNotBlank), it.lastTitle).joinToString(" - ")
                        }.orEmpty()
                    TautulliLibraryTableRow(
                        rowId = index + 1,
                        section = section,
                        plays = summary?.plays ?: 0L,
                        durationSec = summary?.durationSec ?: 0L,
                        lastStartedAtMs = summary?.lastStartedAtMs,
                        lastPlayedTitle = lastPlayedTitle,
                        lastRatingKey = summary?.lastRatingKey,
                        lastMediaType = summary?.lastMediaType,
                    )
                }
            val normalizedSearch = query.search?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val filteredRows =
                if (normalizedSearch == null) {
                    allRows
                } else {
                    allRows.filter { row ->
                        row.section.title.lowercase().contains(normalizedSearch) ||
                            row.section.sectionType.lowercase().contains(normalizedSearch) ||
                            row.section.sectionKey.lowercase().contains(normalizedSearch) ||
                            row.lastPlayedTitle.lowercase().contains(normalizedSearch)
                    }
                }
            val sortedRows = filteredRows.sortedWith(libraryTableComparator(query.sortBy, query.sortDir))
            TautulliLibrariesTable(
                rows = sortedRows.drop(query.start).take(query.length),
                filteredCount = filteredRows.size,
                totalCount = allRows.size,
            )
        }

    private suspend fun fetchCachedServerIdentity(serverId: String): ServerIdentity? {
        val now = clock()
        val cached = serverIdentityCache[serverId]
        if (cached != null && now - cached.fetchedAtMs < serverInfoCacheTtlMs) {
            return cached.identity
        }
        val fresh = adapterResolver.adapterForServer(serverId)?.checkHealth()?.getOrNull() ?: return null
        serverIdentityCache[serverId] = CachedServerIdentity(identity = fresh, fetchedAtMs = now)
        return fresh
    }

    private data class ParsedServerUrl(
        val ip: String,
        val port: Int,
        val ssl: Boolean,
        val url: String,
    )

    private fun parseServerUrl(rawBaseUrl: String?): ParsedServerUrl {
        val trimmed = rawBaseUrl?.trim()?.trimEnd('/').orEmpty()
        if (trimmed.isEmpty()) {
            return ParsedServerUrl(ip = "", port = 0, ssl = false, url = "")
        }
        val uri = Either.catch { URI(trimmed) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        val ssl = scheme == "https"
        val host = uri?.host.orEmpty()
        val port =
            uri?.port?.takeIf { it > 0 }
                ?: when (scheme) {
                    "https" -> HTTPS_DEFAULT_PORT
                    "http" -> HTTP_DEFAULT_PORT
                    else -> 0
                }
        val hasEmbeddedUserInfo = !uri?.rawUserInfo.isNullOrEmpty()
        val sanitizedUrl =
            if (hasEmbeddedUserInfo && !scheme.isNullOrEmpty() && host.isNotEmpty()) {
                val portPart = if (uri.port > 0) ":${uri.port}" else ""
                "$scheme://$host$portPart${uri.rawPath.orEmpty()}".trimEnd('/')
            } else {
                trimmed
            }
        return ParsedServerUrl(ip = host, port = port, ssl = ssl, url = sanitizedUrl)
    }

    private fun libraryTableComparator(
        sortBy: TautulliLibrariesSortField,
        sortDir: HistorySortDirection,
    ): Comparator<TautulliLibraryTableRow> {
        val primary: Comparator<TautulliLibraryTableRow> =
            when (sortBy) {
                TautulliLibrariesSortField.SECTION_NAME -> compareBy { it.section.title.lowercase() }
                TautulliLibrariesSortField.SECTION_TYPE -> compareBy { it.section.sectionType.lowercase() }
                TautulliLibrariesSortField.COUNT -> compareBy { it.section.itemCount }
                TautulliLibrariesSortField.PARENT_COUNT -> compareBy { it.section.childCount }
                TautulliLibrariesSortField.CHILD_COUNT -> compareBy { it.section.leafCount }
                TautulliLibrariesSortField.LAST_ACCESSED -> compareBy { it.lastStartedAtMs ?: Long.MIN_VALUE }
                TautulliLibrariesSortField.LAST_PLAYED -> compareBy { it.lastPlayedTitle.lowercase() }
                TautulliLibrariesSortField.PLAYS -> compareBy { it.plays }
                TautulliLibrariesSortField.DURATION -> compareBy { it.durationSec }
            }
        val directed = if (sortDir == HistorySortDirection.DESC) primary.reversed() else primary
        return directed.thenBy { it.section.title.lowercase() }.thenBy { it.section.sectionKey }
    }

    /**
     * The watch time of an item in each window of [queryDays]. The item is a movie, episode or track by its own rating
     * key, or a show or artist, whose plays are those of its episodes or tracks.
     */
    suspend fun itemWatchTimeStats(
        serverRef: String,
        ratingKey: String,
        queryDays: List<Int> = TAUTULLI_DEFAULT_QUERY_DAYS,
    ): Either<MiruError, List<TautulliWatchTime>> =
        either {
            val windows = WatchTimeWindows(queryDays, clock())
            forEachItemPlay(resolvePlexServer(serverRef).bind().id, ratingKey, windows::record)
            windows.result()
        }

    /** The users with [ids] by id, each carrying the name Miru shows for them, which `friendly_name` answers. */
    private suspend fun namedUsers(ids: Collection<String>): Either<MiruError, Map<String, UserRecord>> =
        ViewerIdentityResolver.resolveMediaUserIdentities(userRepository, authAccountRepository, ids).map { identities ->
            identities
                .mapNotNull { (id, identity) -> identity.user?.let { user -> id to user.withShownName(identity.displayName) } }
                .toMap()
        }

    /** The users who played an item, most plays first, then most watched time. */
    suspend fun itemUserStats(
        serverRef: String,
        ratingKey: String,
    ): Either<MiruError, List<TautulliItemUserStat>> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val plays = HashMap<String, Int>()
            val seconds = HashMap<String, Long>()
            forEachItemPlay(serverId, ratingKey) { row ->
                plays.merge(row.userId, 1, Int::plus)
                seconds.merge(row.userId, row.watchedDurationSec.toLong(), Long::plus)
            }
            namedUsers(plays.keys)
                .bind()
                .values
                .map { user -> TautulliItemUserStat(user, plays.getValue(user.id), seconds.getValue(user.id)) }
                .sortedWith(
                    compareByDescending<TautulliItemUserStat> { it.totalPlays }
                        .thenByDescending { it.totalTimeSec }
                        .thenBy { it.user.externalUserId },
                )
        }

    /** The watch time of the user with the Plex account ID [externalUserId] in each window of [queryDays]. */
    private fun resolveAllowedHistoryMediaTypes(requested: Set<String>?): Set<String>? {
        val allowed =
            buildSet {
                add("movie")
                add("episode")
                add("clip")
                if (featurePolicy.isMusicEnabled) add("track")
                if (featurePolicy.isLiveTvEnabled) add("live_tv")
            }
        if (requested != null) {
            return requested.filterTo(LinkedHashSet()) { featurePolicy.isSessionMediaTypeAllowed(it) }
        }
        return if (featurePolicy.isMusicEnabled && featurePolicy.isLiveTvEnabled) null else allowed
    }

    private fun watchTimeMediaTypes(): Set<String> =
        if (featurePolicy.isMusicEnabled) WATCH_TIME_MEDIA_TYPES else VOD_WATCH_TIME_MEDIA_TYPES

    suspend fun userWatchTimeStats(
        serverRef: String,
        externalUserId: String,
        queryDays: List<Int> = TAUTULLI_DEFAULT_QUERY_DAYS,
    ): Either<MiruError, List<TautulliWatchTime>> =
        either {
            val serverId = resolvePlexServer(serverRef).bind().id
            val windows = WatchTimeWindows(queryDays, clock())
            val user = userRepository.findByExternalId(serverId, externalUserId).bind()
            if (user != null) {
                playbackHistoryRepository
                    .forEachWatchTimePlay(
                        serverId = serverId,
                        userId = user.id,
                        mediaTypes = watchTimeMediaTypes(),
                        onRow = windows::record,
                    ).bind()
            }
            windows.result()
        }

    /** The plays of a movie, episode or track, or of the episodes or tracks of a show or artist. */
    private suspend fun Raise<MiruError>.forEachItemPlay(
        serverId: String,
        ratingKey: String,
        onPlay: (MediaPlayRow) -> Unit,
    ) {
        val grandparents = GrandparentResolver(mediaGraphReadRepository.findGrandparentsForRatingKey(serverId, ratingKey).bind())
        playbackHistoryRepository
            .forEachWatchTimePlay(
                serverId = serverId,
                itemRatingKey = ratingKey,
                grandparentTitle = grandparents.titleOf(ratingKey),
                mediaTypes = watchTimeMediaTypes(),
            ) { row ->
                // The query also finds plays of other shows or artists with the same title
                if (row.ratingKey == ratingKey || grandparents.resolve(row) == ratingKey) {
                    onPlay(row)
                }
            }.bind()
    }

    private suspend fun Raise<MiruError>.resolveUserIds(
        serverId: String,
        externalUserIds: Set<String>,
    ): Set<String> =
        externalUserIds.mapNotNullTo(LinkedHashSet()) { externalId ->
            userRepository.findByExternalId(serverId, externalId).bind()?.id
        }

    private fun ranking(
        stat: TautulliStat,
        byDuration: Boolean,
    ): Comparator<TautulliMediaStat> {
        val byAmount =
            if (byDuration) {
                compareByDescending<TautulliMediaStat> { it.durationSec }
            } else {
                compareByDescending { it.plays }
            }
        val ranking =
            if (stat.popular) {
                compareByDescending<TautulliMediaStat> { it.users }.then(byAmount)
            } else {
                byAmount
            }
        return ranking.thenByDescending { it.lastStartedAtMs }.thenBy { it.ratingKey }
    }

    private fun userRanking(byDuration: Boolean): Comparator<TautulliUserStat> {
        val primary =
            if (byDuration) {
                compareByDescending<TautulliUserStat> { it.durationSec }.thenByDescending { it.plays }
            } else {
                compareByDescending<TautulliUserStat> { it.plays }.thenByDescending { it.durationSec }
            }
        return primary.thenByDescending { it.lastStartedAtMs }.thenBy { it.user.externalUserId }
    }

    private fun LocalDate.startOfDayMs(): Long = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}

private class UserStatAccumulator {
    private class Totals {
        var plays = 0
        var durationSec = 0L
        var lastStartedAtMs = Long.MIN_VALUE
    }

    private val totalsByUserId = LinkedHashMap<String, Totals>()

    fun record(row: MediaPlayRow) {
        val totals = totalsByUserId.getOrPut(row.userId) { Totals() }
        totals.plays++
        totals.durationSec += row.watchedDurationSec
        if (row.startedAtMs > totals.lastStartedAtMs) {
            totals.lastStartedAtMs = row.startedAtMs
        }
    }

    fun userIds(): Set<String> = totalsByUserId.keys

    fun stats(usersById: Map<String, UserRecord>): List<TautulliUserStat> =
        totalsByUserId.entries.mapNotNull { (userId, totals) ->
            val user = usersById[userId] ?: return@mapNotNull null
            TautulliUserStat(
                user = user,
                plays = totals.plays,
                durationSec = totals.durationSec,
                lastStartedAtMs = totals.lastStartedAtMs,
            )
        }
}

/**
 * Finds the show or artist of a play of an episode or track. The history only has the rating key of the episode or
 * track. Its show or artist comes from the library cache: by that key, or by title when the item is no longer in the
 * library. Shows and artists that are not in the library, or whose title is ambiguous there, are not found.
 */
private class GrandparentResolver(
    grandparents: List<GrandparentItemRecord>,
) {
    private val keysBySectionAndTitle = grandparents.groupBy({ it.sectionKey to it.title }, { it.ratingKey })
    private val keysByTitle = grandparents.groupBy({ it.title }, { it.ratingKey })
    private val titlesByKey = grandparents.associate { it.ratingKey to it.title }

    /** The title of the show or artist with [ratingKey], or null when it is not one in the library. */
    fun titleOf(ratingKey: String): String? = titlesByKey[ratingKey]

    fun resolve(row: MediaPlayRow): String? {
        row.grandparentRatingKey?.let { return it }
        val title = row.grandparentTitle ?: return null
        val candidates =
            if (row.sectionKey != null) {
                keysBySectionAndTitle[row.sectionKey to title]
            } else {
                keysByTitle[title]
            }
        return candidates?.distinct()?.singleOrNull()
    }
}

/**
 * Sums up plays and watched time in windows of days back from [nowMs], like Tautulli: a window counts the plays that
 * stopped in it, 0 days is all time, and a window without watched time has no plays either.
 */
private class WatchTimeWindows(
    private val queryDays: List<Int>,
    nowMs: Long,
) {
    private val fromMs = queryDays.map { days -> if (days > 0) nowMs - days * MILLIS_PER_DAY else Long.MIN_VALUE }
    private val seconds = LongArray(queryDays.size)
    private val plays = IntArray(queryDays.size)

    fun record(row: MediaPlayRow) {
        fromMs.forEachIndexed { index, from ->
            if (row.stoppedAtMs >= from) {
                seconds[index] += row.watchedDurationSec.toLong()
                plays[index]++
            }
        }
    }

    fun result(): List<TautulliWatchTime> =
        queryDays.mapIndexed { index, days ->
            val totalTimeSec = seconds[index]
            TautulliWatchTime(days, totalTimeSec, totalPlays = if (totalTimeSec > 0L) plays[index] else 0)
        }
}

/**
 * Sums up plays per movie, show and artist. Plays have to be recorded oldest first. Plays of shows and artists that
 * [GrandparentResolver] does not find are left out, as there is no rating key to report them with.
 */
private class MediaStatAccumulator(
    grandparents: List<GrandparentItemRecord>,
) {
    private data class GroupKey(
        val mediaType: String,
        val identity: String,
        val year: Int?,
    )

    private class Group(
        val mediaType: String,
        val ratingKeyOfGroup: String?,
    ) {
        var latest: MediaPlayRow? = null
        var plays = 0
        var durationSec = 0L
        val users = HashSet<String>()
    }

    private val groups = LinkedHashMap<GroupKey, Group>()
    private val resolver = GrandparentResolver(grandparents)

    fun record(row: MediaPlayRow) {
        val group =
            if (row.mediaType == MOVIE) {
                groups.getOrPut(GroupKey(MOVIE, row.title, row.year)) { Group(MOVIE, ratingKeyOfGroup = null) }
            } else {
                val ratingKey = resolver.resolve(row) ?: return
                groups.getOrPut(GroupKey(row.mediaType, ratingKey, year = null)) { Group(row.mediaType, ratingKey) }
            }
        group.latest = row
        group.plays++
        group.durationSec += row.watchedDurationSec
        group.users += row.userId
    }

    fun stats(mediaType: String): List<TautulliMediaStat> =
        groups.values
            .filter { it.mediaType == mediaType }
            .mapNotNull { group ->
                val latest = group.latest ?: return@mapNotNull null
                TautulliMediaStat(
                    mediaType = mediaType,
                    title = if (mediaType == MOVIE) latest.title else latest.grandparentTitle ?: latest.title,
                    year = latest.year,
                    ratingKey = group.ratingKeyOfGroup ?: latest.ratingKey,
                    sectionKey = latest.sectionKey,
                    // Of an episode or track it would not be the picture of the show or artist
                    thumbPath = latest.thumbPath.takeIf { mediaType == MOVIE },
                    plays = group.plays,
                    durationSec = group.durationSec,
                    users = group.users.size,
                    lastStartedAtMs = latest.startedAtMs,
                )
            }

    private companion object {
        const val MOVIE = "movie"
    }
}
