package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.ViewerIdentityResolver.withShownName
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.raise.ensureNotNull
import java.time.LocalDate
import java.time.ZoneOffset

private const val MILLIS_PER_DAY = 86_400_000L
private val WATCH_TIME_MEDIA_TYPES = setOf("movie", "episode", "track")

/** The home statistics of Tautulli that are about media, in Tautulli's order. */
enum class TautulliStat(
    val id: String,
    val title: String,
    val mediaType: String,
    val popular: Boolean,
) {
    TOP_MOVIES("top_movies", "Most Watched Movies", "movie", popular = false),
    POPULAR_MOVIES("popular_movies", "Most Popular Movies", "movie", popular = true),
    TOP_TV("top_tv", "Most Watched TV Shows", "episode", popular = false),
    POPULAR_TV("popular_tv", "Most Popular TV Shows", "episode", popular = true),
    TOP_MUSIC("top_music", "Most Played Artists", "track", popular = false),
    POPULAR_MUSIC("popular_music", "Most Popular Artists", "track", popular = true),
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
    val rows: List<TautulliMediaStat>,
)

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
 * Answers the questions of Tautulli's API that Kometa and similar tools ask, from Miru's own history.
 *
 * All answers are about the connected media server, because rating keys and sections only mean something there.
 */
class TautulliCompatService(
    private val playbackHistoryRepository: PlaybackHistoryRepository,
    private val userRepository: UserRepository,
    private val libraryRepository: LibraryRepository,
    private val serverIdProvider: suspend () -> Either<MiruError, String>,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Names users by their account's name, like the rest of Miru does; it is what `friendly_name` answers. */
    private val authAccountRepository: AuthAccountRepository? = null,
    private val plexAdapter: () -> PlexMediaServerAdapter? = { null },
) {
    suspend fun homeStats(query: TautulliHomeStatsQuery): Either<MiruError, List<TautulliHomeStat>> =
        either {
            val serverId = serverIdProvider().bind()
            val mediaTypes = query.stats.mapTo(HashSet()) { it.mediaType }
            val accumulator = MediaStatAccumulator(libraryRepository.findGrandparents(serverId).bind())

            playbackHistoryRepository
                .forEachMediaPlay(
                    serverId = serverId,
                    mediaTypes = mediaTypes,
                    fromMs = clock() - query.timeRangeDays * MILLIS_PER_DAY,
                    userIds = query.userIds?.let { resolveUserIds(serverId, it) },
                ) { row ->
                    if (query.sectionId == null || row.sectionKey == query.sectionId) {
                        accumulator.record(row)
                    }
                }.bind()

            query.stats.map { stat ->
                TautulliHomeStat(
                    stat = stat,
                    rows =
                        accumulator
                            .stats(stat.mediaType)
                            .sortedWith(ranking(stat, query.byDuration))
                            .drop(query.start)
                            .take(query.count),
                )
            }
        }

    suspend fun history(query: TautulliHistoryQuery): Either<MiruError, TautulliHistory> =
        either {
            val serverId = serverIdProvider().bind()
            val ratingKeys =
                listOfNotNull(
                    query.ratingKeys,
                    query.parentRatingKeys?.let { descendantKeys(it, allLeaves = false) },
                    query.grandparentRatingKeys?.let { descendantKeys(it, allLeaves = true) },
                ).reduceOrNull { left, right -> left.intersect(right) }
            val filter =
                HistoryFilter(
                    serverId = serverId,
                    userIds = query.userIds?.let { resolveUserIds(serverId, it) },
                    ratingKeys = ratingKeys,
                    librarySectionKeys = query.sectionIds,
                    mediaTypes = query.mediaTypes,
                    startedFromMs = query.after?.startOfDayMs(),
                    startedBeforeMs = query.before?.plusDays(1)?.startOfDayMs(),
                    sortBy = query.sortBy,
                    sortDir = query.sortDir,
                    limit = query.length,
                    offset = query.start,
                )
            val page = playbackHistoryRepository.query(filter).bind()
            val total = playbackHistoryRepository.query(HistoryFilter(serverId = serverId, limit = 0)).bind().totalCount
            val users = namedUsers(page.items.map { it.userId }).bind()
            val grandparentKeys =
                libraryRepository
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

    private fun Raise<MiruError>.requirePlex(): PlexMediaServerAdapter =
        ensureNotNull(plexAdapter()) { MiruError.UpstreamUnavailable("plex", "Plex media hierarchy is unavailable") }

    private suspend fun Raise<MiruError>.descendantKeys(
        keys: Set<String>,
        allLeaves: Boolean,
    ): Set<String> {
        val adapter = requirePlex()
        return keys.flatMapTo(linkedSetOf()) { key ->
            adapter.fetchMediaChildren(key, allLeaves).bind().map { it.ratingKey }
        }
    }

    suspend fun metadata(ratingKey: String): Either<MiruError, MediaItemDetails> =
        either { requirePlex().fetchMediaDetails(ratingKey).bind() }

    suspend fun children(ratingKey: String): Either<MiruError, List<MediaItemDetails>> =
        either { requirePlex().fetchMediaChildren(ratingKey).bind() }

    suspend fun users(): Either<MiruError, List<UserRecord>> =
        either {
            val users = userRepository.findByServer(serverIdProvider().bind()).bind()
            val named = namedUsers(users.map { it.id }).bind()
            users.map { named[it.id] ?: it }
        }

    /**
     * The watch time of an item in each window of [queryDays]. The item is a movie, episode or track by its own rating
     * key, or a show or artist, whose plays are those of its episodes or tracks.
     */
    suspend fun itemWatchTimeStats(
        ratingKey: String,
        queryDays: List<Int> = TAUTULLI_DEFAULT_QUERY_DAYS,
    ): Either<MiruError, List<TautulliWatchTime>> =
        either {
            val windows = WatchTimeWindows(queryDays, clock())
            forEachItemPlay(serverIdProvider().bind(), ratingKey, windows::record)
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
    suspend fun itemUserStats(ratingKey: String): Either<MiruError, List<TautulliItemUserStat>> =
        either {
            val serverId = serverIdProvider().bind()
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
    suspend fun userWatchTimeStats(
        externalUserId: String,
        queryDays: List<Int> = TAUTULLI_DEFAULT_QUERY_DAYS,
    ): Either<MiruError, List<TautulliWatchTime>> =
        either {
            val serverId = serverIdProvider().bind()
            val windows = WatchTimeWindows(queryDays, clock())
            val user = userRepository.findByExternalId(serverId, externalUserId).bind()
            if (user != null) {
                playbackHistoryRepository
                    .forEachWatchTimePlay(
                        serverId = serverId,
                        userId = user.id,
                        mediaTypes = WATCH_TIME_MEDIA_TYPES,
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
        val grandparents = GrandparentResolver(libraryRepository.findGrandparentsForRatingKey(serverId, ratingKey).bind())
        playbackHistoryRepository
            .forEachWatchTimePlay(
                serverId = serverId,
                itemRatingKey = ratingKey,
                grandparentTitle = grandparents.titleOf(ratingKey),
                mediaTypes = WATCH_TIME_MEDIA_TYPES,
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

    private fun LocalDate.startOfDayMs(): Long = atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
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
