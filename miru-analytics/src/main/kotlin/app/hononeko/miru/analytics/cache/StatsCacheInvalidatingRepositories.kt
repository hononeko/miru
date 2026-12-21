package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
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
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.runAfterTransactionCommit
import arrow.core.Either

/*
 * Repository decorators that invalidate the stats cache after writes affecting cached analytics:
 * - Playback single-play writes (insert, merge, finalize) perform scoped playback invalidation
 *   by (serverId, userId), leaving unrelated servers, unrelated viewers, and StorageRoi entries warm.
 * - Library sync writes perform scoped library invalidation by serverId, targeting only StorageRoi entries.
 * - Media-user renames/aliases perform hard scoped user invalidation.
 * - Account/RBAC/link mutations, server mutations, bulk imports, and rollup rebuilds perform immediate
 *   hard global invalidation (`invalidateAll`) so stale payloads are never served across permission or
 *   structural changes.
 */

/**
 * Plays: finalized sessions, resume merges, bulk imports, sparse upgrades, duplicate removals, and
 * rollup reconciliations. Explicit delegation ensures any new [PlaybackWriteRepository] write method
 * cannot silently bypass [StatsResultCache] invalidation.
 */
class StatsInvalidatingPlaybackWriteRepository(
    private val delegate: PlaybackWriteRepository,
    private val invalidate: () -> Unit,
    private val invalidatePlayback: (serverId: String?, userId: String?) -> Unit = { _, _ -> invalidate() },
) : PlaybackWriteRepository {
    override val claimsActiveSessionOnFinalize: Boolean
        get() = delegate.claimsActiveSessionOnFinalize

    override suspend fun insert(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, PlaybackHistoryRecord> =
        invalidatingResult(
            onSuccess = { invalidatePlayback(record.serverId, record.userId) },
            onFailure = invalidate,
            write = { delegate.insert(record) },
        )

    override suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(
            onMatch = { invalidatePlayback(record.serverId, record.userId) },
            onFailure = invalidate,
            shouldInvalidate = { it },
            write = { delegate.insertIfAbsentByImportKey(record) },
        )

    override suspend fun insertBatchIfAbsentByImportKey(records: List<PlaybackHistoryRecord>): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { it > 0 },
            write = { delegate.insertBatchIfAbsentByImportKey(records) },
        )

    override suspend fun findExistingImportKeys(keys: Set<String>): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findExistingImportKeys(keys)

    override suspend fun findExistingImportKeysForServer(
        serverId: String,
        keys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findExistingImportKeysForServer(serverId, keys)

    override suspend fun findLatestMergeCandidate(
        serverId: String,
        userId: String,
        ratingKey: String,
        minStoppedAtMs: Long,
        playerMachineId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> =
        delegate.findLatestMergeCandidate(serverId, userId, ratingKey, minStoppedAtMs, playerMachineId)

    override suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(
            onMatch = { invalidatePlayback(record.serverId, record.userId) },
            onFailure = invalidate,
            shouldInvalidate = { it },
            write = { delegate.updateMergedSession(record) },
        )

    override suspend fun upgradeSparseBatch(
        upgrades: List<PlaybackHistoryUpgrade>,
    ): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { it > 0 },
            write = { delegate.upgradeSparseBatch(upgrades) },
        )

    override suspend fun deleteDuplicatesBatch(
        removals: List<DuplicateRemovalSpec>,
    ): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { it > 0 },
            write = { delegate.deleteDuplicatesBatch(removals) },
        )

    override suspend fun finalizeActiveSession(
        request: SessionFinalizationRequest,
        historyIdGenerator: () -> String,
    ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
        invalidatingWhen(
            onMatch = { invalidatePlayback(request.session.serverId, request.session.userId) },
            onFailure = invalidate,
            shouldInvalidate = { outcome ->
                outcome is SessionFinalizationOutcome.Inserted ||
                    outcome is SessionFinalizationOutcome.Merged
            },
            write = { delegate.finalizeActiveSession(request, historyIdGenerator) },
        )

    override suspend fun reconcileStatsRollupsIfNeeded(nowMs: Long): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { rebuilt -> rebuilt },
            write = { delegate.reconcileStatsRollupsIfNeeded(nowMs) },
        )

    override suspend fun reconcileStatsRollupsChunked(
        nowMs: Long,
        chunkSize: Int,
        interChunkDelayMs: Long,
    ): Either<MiruError.PersistenceError, RollupReconcileSummary> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { summary -> summary.rebuilt },
            write = { delegate.reconcileStatsRollupsChunked(nowMs, chunkSize, interChunkDelayMs) },
        )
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

    constructor(
        delegate: PlaybackHistoryRepository,
        cache: StatsResultCache,
    ) : this(
        writeDelegate =
            StatsInvalidatingPlaybackWriteRepository(
                delegate = delegate,
                invalidate = cache::invalidateAll,
                invalidatePlayback = { serverId, userId -> cache.invalidatePlayback(serverId, userId) },
            ),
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
    private val invalidateUser: (userId: String, serverId: String?) -> Unit = { _, _ -> invalidate() },
) : UserRepository by delegate {
    override suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord> =
        invalidatingResult(
            onSuccess = { invalidateUser(user.id, user.serverId) },
            onFailure = invalidate,
            write = { delegate.upsert(user) },
        )

    override suspend fun updateAlias(
        id: String,
        alias: String?,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> =
        invalidatingResult(
            onSuccess = { invalidateUser(id, null) },
            onFailure = invalidate,
            write = { delegate.updateAlias(id, alias, updatedAtMs) },
        )

    override suspend fun setAliasIfUnset(
        id: String,
        alias: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(
            onMatch = { invalidateUser(id, null) },
            onFailure = invalidate,
            shouldInvalidate = { it },
            write = { delegate.setAliasIfUnset(id, alias, updatedAtMs) },
        )
}

/**
 * Servers: every mutating write performs immediate hard invalidation of cached stats & viewer identities;
 * explicit delegation ensures new [MediaServerRepository] write methods cannot silently bypass invalidation.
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
 * Accounts group their linked media users into one viewer and name it, so every account/link/profile mutation
 * performs immediate hard invalidation (`invalidateAll`) and never serves stale payloads across RBAC changes.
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
    private val invalidateLibraries: (serverIds: Set<String>) -> Unit = { invalidate() },
) : LibraryRepository by delegate {
    override suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit> =
        invalidatingResult(
            onSuccess = { invalidateLibraries(setOf(section.serverId)) },
            onFailure = invalidate,
            write = { delegate.upsertSection(section) },
        )

    override suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int> =
        if (items.isEmpty()) {
            delegate.upsertMediaItems(items)
        } else {
            val serverIds = items.mapTo(LinkedHashSet()) { it.serverId }
            invalidatingWhen(
                onMatch = { invalidateLibraries(serverIds) },
                onFailure = invalidate,
                shouldInvalidate = { it > 0 },
                write = { delegate.upsertMediaItems(items) },
            )
        }

    override suspend fun deleteItemsNotIn(
        serverId: String,
        sectionKey: String,
        activeRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(
            onMatch = { invalidateLibraries(setOf(serverId)) },
            onFailure = invalidate,
            shouldInvalidate = { it > 0 },
            write = { delegate.deleteItemsNotIn(serverId, sectionKey, activeRatingKeys) },
        )
}

/** Excluded library toggles immediately alter visible sections, hygiene, and Storage ROI. */
class StatsInvalidatingLibraryExclusionRepository(
    private val delegate: LibraryExclusionRepository,
    private val invalidate: () -> Unit,
) : LibraryExclusionRepository by delegate {
    override suspend fun replaceForServer(
        serverId: String,
        sectionKeys: Set<String>,
        excludedAtMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>> =
        invalidatingAfter(invalidate) { delegate.replaceForServer(serverId, sectionKeys, excludedAtMs) }
}

fun PlaybackWriteRepository.invalidatingStats(cache: StatsResultCache): PlaybackWriteRepository =
    StatsInvalidatingPlaybackWriteRepository(
        delegate = this,
        invalidate = cache::invalidateAll,
        invalidatePlayback = { serverId, userId -> cache.invalidatePlayback(serverId, userId) },
    )

fun PlaybackHistoryRepository.invalidatingStats(cache: StatsResultCache): PlaybackHistoryRepository =
    StatsInvalidatingPlaybackHistoryRepository(this, cache)

fun LibraryRepository.invalidatingStats(cache: StatsResultCache): LibraryRepository =
    StatsInvalidatingLibraryRepository(
        delegate = this,
        invalidate = cache::invalidateAll,
        invalidateLibraries = { serverIds -> cache.invalidateLibraries(serverIds) },
    )

fun LibraryExclusionRepository.invalidatingStats(cache: StatsResultCache): LibraryExclusionRepository =
    StatsInvalidatingLibraryExclusionRepository(
        delegate = this,
        invalidate = cache::invalidateAll,
    )

class StatsInvalidatingLibraryBundleRepository(
    private val delegate: LibraryBundleRepository,
    private val invalidate: () -> Unit,
) : LibraryBundleRepository {
    override suspend fun findAll(): Either<MiruError.PersistenceError, List<LibraryBundleRecord>> = delegate.findAll()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, LibraryBundleRecord?> = delegate.findById(id)

    override suspend fun create(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long,
    ): Either<MiruError, LibraryBundleRecord> =
        invalidatingAfter(invalidate) { delegate.create(id, name, sectionType, members, nowMs) }

    override suspend fun update(
        id: String,
        name: String,
        sectionType: String,
        members: List<LibraryBundleMemberRefRecord>,
        nowMs: Long,
    ): Either<MiruError, LibraryBundleRecord> =
        invalidatingAfter(invalidate) { delegate.update(id, name, sectionType, members, nowMs) }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { it },
            write = { delegate.delete(id) },
        )
}

fun LibraryBundleRepository.invalidatingStats(cache: StatsResultCache): LibraryBundleRepository =
    StatsInvalidatingLibraryBundleRepository(
        delegate = this,
        invalidate = cache::invalidateAll,
    )

fun UserRepository.invalidatingStats(
    cache: StatsResultCache,
    onMutated: () -> Unit = {},
): UserRepository =
    StatsInvalidatingUserRepository(
        delegate = this,
        invalidate = {
            cache.invalidateAll()
            onMutated()
        },
        invalidateUser = { userId, serverId ->
            cache.invalidateUser(userId = userId, serverId = serverId)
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
            cache.invalidateAll()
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
            cache.invalidateAll()
            onMutated()
        },
        onAccountLinksChanged = onAccountLinksChanged,
    )

// After the write (and strictly after commit when inside a write transaction), never before: a stats read
// starting in between would cache the old rows under the new generation. On error/exception, fall back to
// hard invalidation immediately since a write can commit before its error surfaces.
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

private suspend fun <E, T> invalidatingResult(
    onSuccess: () -> Unit,
    onFailure: () -> Unit,
    write: suspend () -> Either<E, T>,
): Either<E, T> =
    try {
        val result = write()
        val action = result.fold(ifLeft = { onFailure }, ifRight = { onSuccess })
        runAfterTransactionCommit(action)
        result
    } catch (t: Throwable) {
        onFailure()
        throw t
    }

private suspend fun <E, T> invalidatingWhen(
    onMatch: () -> Unit,
    onFailure: () -> Unit,
    shouldInvalidate: (T) -> Boolean,
    write: suspend () -> Either<E, T>,
): Either<E, T> =
    try {
        val result = write()
        val action =
            result.fold(
                ifLeft = { onFailure },
                ifRight = { value -> if (shouldInvalidate(value)) onMatch else null },
            )
        if (action != null) {
            runAfterTransactionCommit(action)
        }
        result
    } catch (t: Throwable) {
        onFailure()
        throw t
    }
