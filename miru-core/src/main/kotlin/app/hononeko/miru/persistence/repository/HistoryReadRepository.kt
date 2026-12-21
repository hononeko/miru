package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.MediaItemDetailedStatsRecord
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.ReconcileCandidateRecord
import app.hononeko.miru.persistence.model.SemanticDedupPlayRecord
import app.hononeko.miru.persistence.model.SparseUpgradeCandidateRecord
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import arrow.core.Either

/**
 * Read-only CQRS history query port for paginated history search/browsing, play detail lookups,
 * media/user summaries, and Tautulli compatibility queries.
 */
@Suppress("TooManyFunctions")
interface HistoryReadRepository {
    suspend fun findById(id: String): Either<MiruError.PersistenceError, PlaybackHistoryRecord?>


    suspend fun query(filter: HistoryFilter): Either<MiruError.PersistenceError, HistoryPage>

    suspend fun summarizeByUser(
        userIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>>

    suspend fun summarizeByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, MediaPlaySummary>

    suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, MediaPlaySummary>

    /**
     * Computes aggregate play summary and returns up to [recentLimit] newest matching plays (ordered by
     * `stopped_at_ms DESC, id ASC`) for a leaf item or container (show, season, album, artist).
     */
    suspend fun summarizeAndListRecent(
        criteria: MediaPlayMatchCriteria,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
        recentLimit: Int = 5,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> = Either.Right(MediaPlaySummaryWithRecent.EMPTY)

    /**
     * Computes rolling day-window totals ([windowDays], where `0` = all time) and per-user breakdown
     * for a leaf item or container matching [criteria], strictly scoped by [allowedUserIds] and [serverId].
     */
    suspend fun summarizeMediaDetailedStats(
        criteria: MediaPlayMatchCriteria,
        windowDays: List<Int>,
        nowMs: Long,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, MediaItemDetailedStatsRecord> =
        Either.Right(MediaItemDetailedStatsRecord.empty(windowDays))

    /**
     * Most recent recorded play matching [ratingKey] (optionally scoped to [serverId] and [allowedUserIds]),
     * used to build archived media details when the item is no longer on the media server.
     */
    suspend fun findLatestByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> = Either.Right(null)

    suspend fun listRecentByUser(
        userId: String,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>>

    /** The latest [limit] plays of any of [userIds], newest first, with ties in the order [query] lists them. */
    suspend fun listRecentByUsers(
        userIds: Set<String>,
        serverId: String? = null,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>>

    /** Play counts and watch time of [userIds], one row per combination of the values a user's plays break down by. */
    suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>>

    /** Per-library-section play totals and latest play metadata for [serverId], keyed by `library_section_key`. */
    suspend fun summarizeByLibrarySection(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, LibrarySectionPlaySummary>> = Either.Right(emptyMap())

    /**
     * Per-`(serverId, librarySectionKey)` play totals and latest play metadata, optionally scoped to [serverId]
     * and [allowedUserIds] (for RBAC-scoped `USER` queries).
     */
    suspend fun summarizeByLibrarySections(
        serverId: String? = null,
        allowedUserIds: Set<String>? = null,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, LibrarySectionPlaySummary>> =
        if (serverId != null && allowedUserIds == null) {
            summarizeByLibrarySection(serverId).map { bySection ->
                bySection.mapKeys { (sectionKey, _) -> serverId to sectionKey }
            }
        } else {
            Either.Right(emptyMap())
        }

    /** Plays of [mediaTypes] on a server that stopped at or after [fromMs], oldest first. */
    suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>? = null,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    /**
     * Plays on a server that a question about watch time is about, oldest first: those of [userId] when it is given, and
     * those of an item when [itemRatingKey] is. An item's plays are the ones with its rating key and the ones of cached
     * items whose show or artist it is. With [grandparentTitle], also the ones whose show or artist has that title, so that
     * episodes and tracks that are no longer in the library are found too: callers decide which of those are the item's.
     */
    suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String? = null,
        itemRatingKey: String? = null,
        grandparentTitle: String? = null,
        mediaTypes: Set<String>? = null,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    /** Whether [userId] has any recorded play in history from [playerMachineId]. */
    suspend fun hasUserSeenDevice(
        userId: String,
        playerMachineId: String,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    /**
     * Loads compact play windows and canonical `media_entity_id` references for [userIds] (optionally
     * bounded by `stopped_at_ms >= minStoppedAtMs`) to populate an in-memory semantic dedup index.
     */
    suspend fun listSemanticDedupPlays(
        userIds: Set<String>,
        minStoppedAtMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<SemanticDedupPlayRecord>> = Either.Right(emptyList())

    /**
     * Non-mutating batch lookup of existing canonical `media_entity_id` values matching
     * `history_media_dim.media_entity_id` semantics (movie -> movie entity, episode -> show entity,
     * track -> track entity). Unmatched inputs are omitted from the returned map (keyed by input index).
     */
    suspend fun resolveExistingMediaEntityIds(
        inputs: List<CanonicalMediaEntityLookupInput>,
    ): Either<MiruError.PersistenceError, Map<Int, Long>> = Either.Right(emptyMap())

    /**
     * Fast partial-indexed count of sparse native plays (`plex-native:` / `jellyfin-native:`) on [serverId].
     */
    suspend fun countSparseNativePlaysByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, Long> = Either.Right(0L)

    /**
     * Loads sparse native upgrade candidates on [serverId] (optionally bounded by `stopped_at_ms >= minStoppedAtMs`)
     * using `idx_playback_history_sparse_native`.
     */
    suspend fun listSparseNativeUpgradeCandidates(
        serverId: String,
        minStoppedAtMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<SparseUpgradeCandidateRecord>> = Either.Right(emptyList())

    /**
     * Streams compact Pass-1 reconciliation candidates for [userIds] (with optional server and UTC time
     * bounds) directly from `readDatabase` using JDBC cursor streaming.
     */
    suspend fun streamReconcileCandidates(
        userIds: Set<String>,
        serverIds: Set<String>? = null,
        sinceMs: Long? = null,
        untilMs: Long? = null,
        onRow: (ReconcileCandidateRecord) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    /**
     * Batch-loads full [PlaybackHistoryRecord] details by primary key from `readDatabase` for on-demand
     * reconciliation preview page hydration.
     */
    suspend fun findByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, PlaybackHistoryRecord>> = Either.Right(emptyMap())
}
