package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.rollup.RollupReconcileSummary
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.runAfterTransactionCommit
import arrow.core.Either

/*
 * Repository decorators that invalidate the stats cache after every write that changes a stats payload: plays
 * recorded, merged, imported, or removed with their server, and the names, links and profiles that label the
 * viewers in them. Reads and the other writes pass straight through.
 */

/** Plays: finalized sessions, resume merges, bulk imports, and rollup reconciliations. */
class StatsInvalidatingPlaybackWriteRepository(
    private val delegate: PlaybackWriteRepository,
    private val invalidate: () -> Unit,
) : PlaybackWriteRepository by delegate {
    override suspend fun insert(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, PlaybackHistoryRecord> =
        invalidatingAfter(invalidate) { delegate.insert(record) }

    override suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(invalidate, shouldInvalidate = { it }) { delegate.insertIfAbsentByImportKey(record) }

    override suspend fun insertBatchIfAbsentByImportKey(records: List<PlaybackHistoryRecord>): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(invalidate, shouldInvalidate = { it > 0 }) { delegate.insertBatchIfAbsentByImportKey(records) }

    override suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(invalidate, shouldInvalidate = { it }) { delegate.updateMergedSession(record) }

    override suspend fun finalizeActiveSession(
        request: SessionFinalizationRequest,
        historyIdGenerator: () -> String,
    ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
        try {
            val result = delegate.finalizeActiveSession(request, historyIdGenerator)
            val shouldInvalidate =
                result.fold(
                    ifLeft = { true },
                    ifRight = { outcome ->
                        outcome is SessionFinalizationOutcome.Inserted ||
                            outcome is SessionFinalizationOutcome.Merged
                    },
                )
            if (shouldInvalidate) {
                runAfterTransactionCommit(invalidate)
            }
            result
        } catch (t: Throwable) {
            invalidate()
            throw t
        }

    override suspend fun reconcileStatsRollupsIfNeeded(nowMs: Long): Either<MiruError.PersistenceError, Boolean> =
        try {
            val result = delegate.reconcileStatsRollupsIfNeeded(nowMs)
            val shouldInvalidate = result.fold(ifLeft = { true }, ifRight = { rebuilt -> rebuilt })
            if (shouldInvalidate) {
                runAfterTransactionCommit(invalidate)
            }
            result
        } catch (t: Throwable) {
            invalidate()
            throw t
        }

    override suspend fun reconcileStatsRollupsChunked(
        nowMs: Long,
        chunkSize: Int,
        interChunkDelayMs: Long,
    ): Either<MiruError.PersistenceError, RollupReconcileSummary> =
        try {
            val result = delegate.reconcileStatsRollupsChunked(nowMs, chunkSize, interChunkDelayMs)
            val shouldInvalidate = result.fold(ifLeft = { true }, ifRight = { summary -> summary.rebuilt })
            if (shouldInvalidate) {
                runAfterTransactionCommit(invalidate)
            }
            result
        } catch (t: Throwable) {
            invalidate()
            throw t
        }
}

/** Composite playback repository decorator delegating write invalidation to [StatsInvalidatingPlaybackWriteRepository]. */
class StatsInvalidatingPlaybackHistoryRepository private constructor(
    private val writeDelegate: PlaybackWriteRepository,
    private val readDelegate: HistoryReadRepository,
    private val analyticsDelegate: AnalyticsQueryRepository,
) : PlaybackHistoryRepository,
    PlaybackWriteRepository by writeDelegate,
    HistoryReadRepository by readDelegate,
    AnalyticsQueryRepository by analyticsDelegate {
    constructor(
        delegate: PlaybackHistoryRepository,
        invalidate: () -> Unit,
    ) : this(
        writeDelegate = StatsInvalidatingPlaybackWriteRepository(delegate, invalidate),
        readDelegate = delegate,
        analyticsDelegate = delegate,
    )
}

/**
 * Media users' names, written by session tracking, user sync and imports, and the names admins give users without an
 * account. Last-seen times are not shown in stats.
 */
class StatsInvalidatingUserRepository(
    private val delegate: UserRepository,
    private val invalidate: () -> Unit,
) : UserRepository by delegate {
    override suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord> =
        invalidatingAfter(invalidate) { delegate.upsert(user) }

    override suspend fun updateAlias(
        id: String,
        alias: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> = invalidatingAfter(invalidate) { delegate.updateAlias(id, alias, updatedAtMs) }

    override suspend fun setAliasIfUnset(
        id: String,
        alias: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(invalidate, shouldInvalidate = { it }) { delegate.setAliasIfUnset(id, alias, updatedAtMs) }
}

/**
 * Servers: every mutating write invalidates cached stats & viewer identities; explicit delegation
 * ensures new [MediaServerRepository] write methods cannot silently bypass cache invalidation.
 */
class StatsInvalidatingMediaServerRepository(
    private val delegate: MediaServerRepository,
    private val invalidate: () -> Unit,
    private val onServerDeleted: suspend () -> Unit = {},
) : MediaServerRepository {
    override suspend fun upsert(server: MediaServerRecord): Either<MiruError.PersistenceError, MediaServerRecord> =
        invalidatingAfter(invalidate) { delegate.upsert(server) }

    override suspend fun updateCredentials(
        id: String,
        name: String,
        baseUrl: String,
        encryptedToken: String?,
        clientIdentifier: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        invalidatingAfter(invalidate) {
            delegate.updateCredentials(id, name, baseUrl, encryptedToken, clientIdentifier, updatedAtMs)
        }

    override suspend fun clearCredentials(
        id: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        invalidatingAfter(invalidate) { delegate.clearCredentials(id, updatedAtMs) }

    override suspend fun updateExternalUrl(
        id: String,
        externalUrl: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        delegate.updateExternalUrl(id, externalUrl, updatedAtMs)

    override suspend fun updateSlug(
        id: String,
        slug: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        delegate.updateSlug(id, slug, updatedAtMs)

    override suspend fun updateSettings(
        id: String,
        externalUrl: ExternalUrlUpdate,
        slug: SlugUpdate,
        name: NameUpdate,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        if (name is NameUpdate.Set) {
            invalidatingAfter(invalidate) { delegate.updateSettings(id, externalUrl, slug, name, updatedAtMs) }
        } else {
            delegate.updateSettings(id, externalUrl, slug, name, updatedAtMs)
        }

    override suspend fun countServerData(id: String): Either<MiruError.PersistenceError, ServerDataCounts> =
        delegate.countServerData(id)

    override suspend fun countAllServerData(): Either<MiruError.PersistenceError, Map<String, ServerDataCounts>> =
        delegate.countAllServerData()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        delegate.findById(id)

    override suspend fun findBySlug(slug: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        delegate.findBySlug(slug)

    override suspend fun findByIdOrSlug(ref: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        delegate.findByIdOrSlug(ref)

    override suspend fun findByMachineId(machineId: String): Either<MiruError.PersistenceError, MediaServerRecord?> =
        delegate.findByMachineId(machineId)

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<MediaServerRecord>> =
        delegate.findAll()

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter(invalidate) {
            val result = delegate.delete(id)
            if (result.getOrNull() == true) {
                onServerDeleted()
            }
            result
        }
}

/**
 * Accounts group their linked media users into one viewer and name it, so stats change with the links and the
 * account's display name. Sign-in, password and role writes do not change them.
 */
class StatsInvalidatingAuthAccountRepository(
    private val delegate: AuthAccountRepository,
    private val invalidate: () -> Unit,
    private val onAccountLinksChanged: suspend (String) -> Unit = {},
) : AuthAccountRepository by delegate {
    override suspend fun insert(account: AuthAccountRecord): Either<MiruError.PersistenceError, AuthAccountRecord> =
        invalidatingAfter(invalidate) { delegate.insert(account) }

    override suspend fun insertIfAbsent(account: AuthAccountRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter(invalidate) { delegate.insertIfAbsent(account) }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter(invalidate) {
            val result = delegate.delete(id)
            if (result.getOrNull() == true) {
                onAccountLinksChanged(id)
            }
            result
        }

    override suspend fun replaceLinkedMediaUserIds(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String?,
    ): Either<MiruError.PersistenceError, Unit> =
        invalidatingAfter(invalidate) {
            val result = delegate.replaceLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs, linkMode)
            if (result.isRight()) {
                onAccountLinksChanged(accountId)
            }
            result
        }

    override suspend fun replaceLinkedMediaUserIdsIfAuto(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter(invalidate) {
            val result = delegate.replaceLinkedMediaUserIdsIfAuto(accountId, mediaUserIds, createdAtMs)
            if (result.getOrNull() == true) {
                onAccountLinksChanged(accountId)
            }
            result
        }

    override suspend fun updateProfile(
        id: String,
        displayName: DisplayNameMutation,
        avatar: AvatarMutation,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) { delegate.updateProfile(id, displayName, avatar, updatedAtMs) }

    override suspend fun setDisplayNameIfUnset(
        id: String,
        displayName: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter(invalidate) { delegate.setDisplayNameIfUnset(id, displayName, updatedAtMs) }

    override suspend fun activateUnclaimedAccount(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) {
            delegate.activateUnclaimedAccount(id, username, usernameNormalized, email, passwordHash, role, updatedAtMs)
        }

    override suspend fun promoteNoAuthToLocal(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) {
            delegate.promoteNoAuthToLocal(id, username, usernameNormalized, email, passwordHash, updatedAtMs)
        }

    override suspend fun promoteNoAuthToOidc(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        externalSubject: String,
        mediaUserLinkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) {
            delegate.promoteNoAuthToOidc(
                id = id,
                username = username,
                usernameNormalized = usernameNormalized,
                email = email,
                emailVerified = emailVerified,
                externalSubject = externalSubject,
                mediaUserLinkMode = mediaUserLinkMode,
                updatedAtMs = updatedAtMs,
            )
        }
}

/** Library syncs: sections added/renamed, cached media items upserted, and removed items pruned. */
class StatsInvalidatingLibraryRepository(
    private val delegate: LibraryRepository,
    private val invalidate: () -> Unit,
) : LibraryRepository by delegate {
    override suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit> =
        invalidatingAfter(invalidate) { delegate.upsertSection(section) }

    override suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int> =
        if (items.isEmpty()) {
            delegate.upsertMediaItems(items)
        } else {
            invalidatingWhen(invalidate, shouldInvalidate = { it > 0 }) { delegate.upsertMediaItems(items) }
        }

    override suspend fun deleteItemsNotIn(
        serverId: String,
        sectionKey: String,
        activeRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(invalidate, shouldInvalidate = { it > 0 }) {
            delegate.deleteItemsNotIn(serverId, sectionKey, activeRatingKeys)
        }
}

fun PlaybackWriteRepository.invalidatingStats(cache: StatsResultCache): PlaybackWriteRepository =
    StatsInvalidatingPlaybackWriteRepository(this, cache::invalidate)

fun PlaybackHistoryRepository.invalidatingStats(cache: StatsResultCache): PlaybackHistoryRepository =
    StatsInvalidatingPlaybackHistoryRepository(this, cache::invalidate)

fun LibraryRepository.invalidatingStats(cache: StatsResultCache): LibraryRepository =
    StatsInvalidatingLibraryRepository(this, cache::invalidate)

fun UserRepository.invalidatingStats(
    cache: StatsResultCache,
    onMutated: () -> Unit = {},
): UserRepository =
    StatsInvalidatingUserRepository(
        delegate = this,
        invalidate = {
            cache.invalidate()
            onMutated()
        },
    )

fun MediaServerRepository.invalidatingStats(
    cache: StatsResultCache,
    onServerDeleted: suspend () -> Unit = {},
    onMutated: () -> Unit = {},
): MediaServerRepository =
    StatsInvalidatingMediaServerRepository(
        delegate = this,
        invalidate = {
            cache.invalidate()
            onMutated()
        },
        onServerDeleted = onServerDeleted,
    )

fun AuthAccountRepository.invalidatingStats(
    cache: StatsResultCache,
    onAccountLinksChanged: suspend (String) -> Unit = {},
    onMutated: () -> Unit = {},
): AuthAccountRepository =
    StatsInvalidatingAuthAccountRepository(
        delegate = this,
        invalidate = {
            cache.invalidate()
            onMutated()
        },
        onAccountLinksChanged = onAccountLinksChanged,
    )

// After the write (and strictly after commit when inside a write transaction), never before: a stats read
// starting in between would cache the old rows under the new generation. On exception, invalidate immediately
// since a write can commit before its error surfaces.
private suspend fun <T> invalidatingAfter(
    invalidate: () -> Unit,
    write: suspend () -> T,
): T =
    try {
        val result = write()
        runAfterTransactionCommit(invalidate)
        result
    } catch (t: Throwable) {
        invalidate()
        throw t
    }

private suspend fun <E, T> invalidatingWhen(
    invalidate: () -> Unit,
    shouldInvalidate: (T) -> Boolean,
    write: suspend () -> Either<E, T>,
): Either<E, T> =
    try {
        val result = write()
        val needsInvalidation = result.fold(ifLeft = { true }, ifRight = shouldInvalidate)
        if (needsInvalidation) {
            runAfterTransactionCommit(invalidate)
        }
        result
    } catch (t: Throwable) {
        invalidate()
        throw t
    }
