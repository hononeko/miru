package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.AvatarMutation
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.AllowSelfLinkingUpdate
import app.hononeko.miru.persistence.model.ExternalUrlUpdate
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.NameUpdate
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.SlugUpdate
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import app.hononeko.miru.persistence.repository.AuthAccountReadRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.LibraryAccessReadRepository
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.repository.LibraryBundleReadRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogReadRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionReadRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ReferenceSnapshotMetadata
import app.hononeko.miru.persistence.repository.UserReadRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either

/*
 * Repository decorators that invalidate the stats cache after writes affecting cached analytics:
 * - Playback single-play writes (insert, merge, finalize) perform scoped playback invalidation
 *   by (serverId, userId), leaving unrelated servers and unrelated viewers warm while also
 *   invalidating matching `StorageRoi` entries whose watch/play metrics depend on playback history.
 * - Library sync writes perform scoped library invalidation by serverId, targeting only StorageRoi entries.
 * - Media-user renames/aliases perform hard scoped user invalidation.
 * - Account/RBAC/link mutations, server mutations, bulk imports, and rollup rebuilds perform immediate
 *   hard global invalidation (`invalidateAll`) so stale payloads are never served across permission or
 *   structural changes.
 *
 * Each decorator delegates only its narrow CQRS `*ReadRepository` sub-interface(s) via Kotlin `by`
 * and implements its `*WriteRepository` sub-interface explicitly so any new write method fails to
 * compile until its cache-invalidation policy is declared.
 */

/**
 * Plays: finalized sessions, resume merges, bulk imports, sparse upgrades, duplicate removals, and
 * rollup reconciliations. Explicit overrides ensure any new [PlaybackWriteRepository] member cannot
 * silently bypass [StatsResultCache] invalidation or fall back to interface defaults.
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

    override suspend fun hasAnyForServer(serverId: String): Either<MiruError.PersistenceError, Boolean> =
        delegate.hasAnyForServer(serverId)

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
    private val importReadDelegate: ImportHistoryQueryRepository,
    private val analyticsDelegate: AnalyticsQueryRepository,
) : PlaybackHistoryRepository,
    PlaybackWriteRepository by writeDelegate,
    HistoryReadRepository by readDelegate,
    ImportHistoryQueryRepository by importReadDelegate,
    AnalyticsQueryRepository by analyticsDelegate {
    constructor(
        delegate: PlaybackHistoryRepository,
        invalidate: () -> Unit,
    ) : this(
        writeDelegate = StatsInvalidatingPlaybackWriteRepository(delegate, invalidate),
        readDelegate = delegate,
        importReadDelegate = delegate,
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
        importReadDelegate = delegate,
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
    private val onTrackingIgnoredMutated: () -> Unit = {},
) : UserRepository,
    UserReadRepository by delegate {
    override suspend fun upsert(user: UserRecord): Either<MiruError.PersistenceError, UserRecord> =
        invalidatingResult(
            onSuccess = { invalidateUser(user.id, user.serverId) },
            onFailure = invalidate,
            write = { delegate.upsert(user) },
        )

    // Last-seen timestamps are not included in cached analytics payloads.
    override suspend fun updateLastSeen(
        id: String,
        lastSeenAtMs: Long,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        delegate.updateLastSeen(id, lastSeenAtMs, updatedAtMs)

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

    /**
     * Tracking ignore is strictly forward-looking (no history or rollup changes), so it invalidates
     * identity and ignored-user snapshots post-commit without flushing [StatsResultCache].
     */
    override suspend fun updateTrackingIgnored(
        id: String,
        ignored: Boolean,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, UserRecord?> =
        invalidatingWhen(
            onMatch = onTrackingIgnoredMutated,
            onFailure = onTrackingIgnoredMutated,
            shouldInvalidate = { it != null },
            write = { delegate.updateTrackingIgnored(id, ignored, updatedAtMs) },
        )
}

/**
 * Servers: every mutating write performs immediate hard invalidation of cached stats & viewer identities;
 * explicit [MediaServerWriteRepository] implementation ensures new write methods cannot silently bypass invalidation.
 * Implements [ReferenceSnapshotMetadata] forwarding to [delegate] so runtime summary caches stay coherent when
 * this decorator wraps `CachingMediaServerRepository`.
 */
class StatsInvalidatingMediaServerRepository(
    private val delegate: MediaServerRepository,
    private val invalidate: () -> Unit,
    private val onServerDeleted: suspend () -> Unit = {},
    private val onServerDeletedPostCommit: () -> Unit = {},
) : MediaServerRepository,
    MediaServerReadRepository by delegate,
    ReferenceSnapshotMetadata {
    override fun snapshotGeneration(): Long = (delegate as? ReferenceSnapshotMetadata)?.snapshotGeneration() ?: 0L

    override fun isCachingEnabled(): Boolean = (delegate as? ReferenceSnapshotMetadata)?.isCachingEnabled() == true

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
        allowSelfLinking: AllowSelfLinkingUpdate,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, MediaServerRecord?> =
        if (name is NameUpdate.Set) {
            invalidatingAfter(invalidate) {
                delegate.updateSettings(id, externalUrl, slug, name, allowSelfLinking, updatedAtMs)
            }
        } else {
            delegate.updateSettings(id, externalUrl, slug, name, allowSelfLinking, updatedAtMs)
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        try {
            val result = delegate.delete(id)
            val deleted = result.getOrNull() == true
            if (deleted) {
                onServerDeleted()
            }
            val shouldInvalidateDeletedCaches = deleted || result.isLeft()
            runAfterTransactionCommit {
                invalidate()
                if (shouldInvalidateDeletedCaches) {
                    onServerDeletedPostCommit()
                }
            }
            result
        } catch (t: Throwable) {
            invalidate()
            onServerDeletedPostCommit()
            throw t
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
) : AuthAccountRepository,
    AuthAccountReadRepository by delegate {
    override suspend fun insert(account: AuthAccountRecord): Either<MiruError.PersistenceError, AuthAccountRecord> =
        invalidatingAfter(invalidate) { delegate.insert(account) }

    override suspend fun insertIfAbsent(account: AuthAccountRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter(invalidate) { delegate.insertIfAbsent(account) }

    override suspend fun updateOidcProfile(
        id: String,
        username: String,
        usernameNormalized: String,
        email: String?,
        emailVerified: Boolean?,
        role: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) {
            delegate.updateOidcProfile(
                id = id,
                username = username,
                usernameNormalized = usernameNormalized,
                email = email,
                emailVerified = emailVerified,
                role = role,
                updatedAtMs = updatedAtMs,
            )
        }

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

    // Password-hash rotation never alters viewer identity, roles, links, or stats payloads.
    override suspend fun updatePasswordHash(
        id: String,
        passwordHash: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.updatePasswordHash(id, passwordHash, updatedAtMs)

    override suspend fun updateAccount(
        id: String,
        role: String,
        disabled: Boolean,
        passwordHash: String?,
        roleMode: String?,
        updatedAtMs: Long,
        selfLinkLocked: Boolean?,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) {
            delegate.updateAccount(
                id = id,
                role = role,
                disabled = disabled,
                passwordHash = passwordHash,
                roleMode = roleMode,
                updatedAtMs = updatedAtMs,
                selfLinkLocked = selfLinkLocked,
            )
        }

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

    override suspend fun addSelfVerifiedMediaUserLink(
        accountId: String,
        mediaUserId: String,
        serverId: String,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, SelfVerifiedLinkOutcome> =
        invalidatingAfter(invalidate) {
            val result = delegate.addSelfVerifiedMediaUserLink(accountId, mediaUserId, serverId, createdAtMs)
            if (result.getOrNull() is SelfVerifiedLinkOutcome.Linked) {
                onAccountLinksChanged(accountId)
            }
            result
        }

    override suspend fun updateMediaUserLinkMode(
        id: String,
        linkMode: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) { delegate.updateMediaUserLinkMode(id, linkMode, updatedAtMs) }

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
}

/**
 * Library syncs and user-library access mutations: sections added/renamed, cached media items upserted,
 * removed items pruned, snapshots persisted/compacted, and RBAC library access replaced.
 */
class StatsInvalidatingLibraryRepository(
    private val delegate: LibraryRepository,
    private val invalidate: () -> Unit,
    private val invalidateLibraries: (serverIds: Set<String>) -> Unit = { invalidate() },
) : LibraryRepository,
    LibraryCatalogReadRepository by delegate,
    LibraryAccessReadRepository by delegate,
    LibraryAnalyticsRepository by delegate,
    MediaGraphReadRepository by delegate {
    override suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit> =
        invalidatingResult(
            onSuccess = { invalidateLibraries(setOf(section.serverId)) },
            onFailure = invalidate,
            write = { delegate.upsertSection(section) },
        )

    override suspend fun insertSnapshot(snapshot: LibrarySnapshotRecord): Either<MiruError.PersistenceError, Unit> =
        invalidatingResult(
            onSuccess = { invalidateLibraries(setOf(snapshot.serverId)) },
            onFailure = invalidate,
            write = { delegate.insertSnapshot(snapshot) },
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

    override suspend fun deleteItemsUpdatedBefore(
        serverId: String,
        sectionKey: String,
        updatedBeforeMs: Long,
    ): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(
            onMatch = { invalidateLibraries(setOf(serverId)) },
            onFailure = invalidate,
            shouldInvalidate = { it > 0 },
            write = { delegate.deleteItemsUpdatedBefore(serverId, sectionKey, updatedBeforeMs) },
        )

    override suspend fun compactSnapshots(olderThanMs: Long): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { it > 0 },
            write = { delegate.compactSnapshots(olderThanMs) },
        )

    override suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit> =
        invalidatingAfter(invalidate) { delegate.replaceUserLibraryAccess(serverId, records) }
}

/** Excluded library toggles immediately alter visible sections, hygiene, and Storage ROI. */
class StatsInvalidatingLibraryExclusionRepository(
    private val delegate: LibraryExclusionRepository,
    private val invalidate: () -> Unit,
) : LibraryExclusionRepository,
    LibraryExclusionReadRepository by delegate {
    override suspend fun replaceForServer(
        serverId: String,
        sectionKeys: Set<String>,
        excludedAtMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>> =
        invalidatingAfter(invalidate) { delegate.replaceForServer(serverId, sectionKeys, excludedAtMs) }
}

class StatsInvalidatingLibraryBundleRepository(
    private val delegate: LibraryBundleRepository,
    private val invalidate: () -> Unit,
) : LibraryBundleRepository,
    LibraryBundleReadRepository by delegate {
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

fun LibraryBundleRepository.invalidatingStats(cache: StatsResultCache): LibraryBundleRepository =
    StatsInvalidatingLibraryBundleRepository(
        delegate = this,
        invalidate = cache::invalidateAll,
    )

fun UserRepository.invalidatingStats(
    cache: StatsResultCache,
    onMutated: () -> Unit = {},
    onTrackingIgnoredMutated: () -> Unit = onMutated,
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
        onTrackingIgnoredMutated = onTrackingIgnoredMutated,
    )

fun MediaServerRepository.invalidatingStats(
    cache: StatsResultCache,
    onServerDeleted: suspend () -> Unit = {},
    onServerDeletedPostCommit: () -> Unit = {},
    onMutated: () -> Unit = {},
): MediaServerRepository =
    StatsInvalidatingMediaServerRepository(
        delegate = this,
        invalidate = {
            cache.invalidateAll()
            onMutated()
        },
        onServerDeleted = onServerDeleted,
        onServerDeletedPostCommit = onServerDeletedPostCommit,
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
