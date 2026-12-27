package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.persistence.model.AuthAccountAvatarRecord
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.BundleHygieneSummaryRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiQueryResult
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.CanonicalMediaGuidMatchRecord
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.LibraryBundleOverlapPairRecord
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemHistoryHydrationRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.persistence.model.SectionStaleSummaryRecord
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.model.TrackTargetLookup
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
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
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryExclusionRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ServerDataCounts
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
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
 * Explicit delegation ensures any new [AuthAccountRepository] write method cannot silently bypass invalidation.
 */
@Suppress("TooManyFunctions")
class StatsInvalidatingAuthAccountRepository(
    private val delegate: AuthAccountRepository,
    private val invalidate: () -> Unit,
    private val onAccountLinksChanged: suspend (String) -> Unit = {},
) : AuthAccountRepository {
    override suspend fun insert(account: AuthAccountRecord): Either<MiruError.PersistenceError, AuthAccountRecord> =
        invalidatingAfter(invalidate) { delegate.insert(account) }

    override suspend fun insertIfAbsent(account: AuthAccountRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter(invalidate) { delegate.insertIfAbsent(account) }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.findById(id)

    override suspend fun findAvatarById(id: String): Either<MiruError.PersistenceError, AuthAccountAvatarRecord?> =
        delegate.findAvatarById(id)

    override suspend fun findProfilesByIds(
        ids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> =
        delegate.findProfilesByIds(ids)

    override suspend fun findAllAccountProfiles(): Either<MiruError.PersistenceError, Map<String, AuthAccountProfileRecord>> =
        delegate.findAllAccountProfiles()

    override suspend fun findByNormalizedUsername(usernameNormalized: String): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.findByNormalizedUsername(usernameNormalized)

    override suspend fun findByProviderAndSubject(
        authProvider: String,
        externalSubject: String,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.findByProviderAndSubject(authProvider, externalSubject)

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

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<AuthAccountRecord>> =
        delegate.findAll()

    override suspend fun count(): Either<MiruError.PersistenceError, Long> =
        delegate.count()

    override suspend fun countLoginAccounts(): Either<MiruError.PersistenceError, Long> =
        delegate.countLoginAccounts()

    override suspend fun countAdmins(): Either<MiruError.PersistenceError, Long> =
        delegate.countAdmins()

    override suspend fun countActiveAdmins(): Either<MiruError.PersistenceError, Long> =
        delegate.countActiveAdmins()

    override suspend fun findPrimaryActiveLoginAdmin(
        preferredNormalizedUsername: String?,
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        delegate.findPrimaryActiveLoginAdmin(preferredNormalizedUsername)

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
    ): Either<MiruError.PersistenceError, AuthAccountRecord?> =
        invalidatingAfter(invalidate) {
            delegate.updateAccount(
                id = id,
                role = role,
                disabled = disabled,
                passwordHash = passwordHash,
                roleMode = roleMode,
                updatedAtMs = updatedAtMs,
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

    override suspend fun findLinkedMediaUserIds(accountId: String): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findLinkedMediaUserIds(accountId)

    override suspend fun findAllMediaUserLinks(): Either<MiruError.PersistenceError, Map<String, String>> =
        delegate.findAllMediaUserLinks()

    override suspend fun findAccountIdByMediaUserId(mediaUserId: String): Either<MiruError.PersistenceError, String?> =
        delegate.findAccountIdByMediaUserId(mediaUserId)

    override suspend fun findAccountIdsByMediaUserIds(
        mediaUserIds: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> =
        delegate.findAccountIdsByMediaUserIds(mediaUserIds)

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
 * removed items pruned, snapshots persisted/compacted, and RBAC library access replaced. Explicit
 * delegation ensures any new [LibraryRepository] write method cannot silently bypass invalidation.
 */
@Suppress("TooManyFunctions")
class StatsInvalidatingLibraryRepository(
    private val delegate: LibraryRepository,
    private val invalidate: () -> Unit,
    private val invalidateLibraries: (serverIds: Set<String>) -> Unit = { invalidate() },
) : LibraryRepository {
    override suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit> =
        invalidatingResult(
            onSuccess = { invalidateLibraries(setOf(section.serverId)) },
            onFailure = invalidate,
            write = { delegate.upsertSection(section) },
        )

    override suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        delegate.findAllSections()

    override suspend fun findSection(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, LibrarySectionRecord?> =
        delegate.findSection(serverId, sectionKey)

    override suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        delegate.findSectionsByKey(sectionKey)

    override suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        delegate.findSectionsByServer(serverId)

    override suspend fun findSectionsByServerIncludingExcluded(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        delegate.findSectionsByServerIncludingExcluded(serverId)

    override suspend fun insertSnapshot(snapshot: LibrarySnapshotRecord): Either<MiruError.PersistenceError, Unit> =
        invalidatingResult(
            onSuccess = { invalidateLibraries(setOf(snapshot.serverId)) },
            onFailure = invalidate,
            write = { delegate.insertSnapshot(snapshot) },
        )

    override suspend fun findSnapshots(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<LibrarySnapshotRecord>> =
        delegate.findSnapshots(serverId, sectionKey, limit, fromMs, toMs)

    override suspend fun findDailyGrowth(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<LibraryGrowthDayRecord>> =
        delegate.findDailyGrowth(serverId, sectionKey, limit, fromMs, toMs)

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

    override suspend fun findGrandparentKeys(
        serverId: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> =
        delegate.findGrandparentKeys(serverId, ratingKeys)

    override suspend fun findGrandparentKeysForItems(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, String>> =
        delegate.findGrandparentKeysForItems(keys)

    override suspend fun findLeafRatingKeysByGrandparentKeys(
        serverId: String?,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findLeafRatingKeysByGrandparentKeys(serverId, grandparentRatingKeys)

    override suspend fun findCachedGrandparentKeys(
        serverId: String,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findCachedGrandparentKeys(serverId, grandparentRatingKeys)

    override suspend fun findGrandparents(serverId: String): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> =
        delegate.findGrandparents(serverId)

    override suspend fun findGrandparentsForRatingKey(
        serverId: String,
        grandparentRatingKey: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> =
        delegate.findGrandparentsForRatingKey(serverId, grandparentRatingKey)

    override suspend fun lacksGrandparentKeys(serverId: String): Either<MiruError.PersistenceError, Boolean> =
        delegate.lacksGrandparentKeys(serverId)

    override suspend fun lacksEpisodeIndices(serverId: String): Either<MiruError.PersistenceError, Boolean> =
        delegate.lacksEpisodeIndices(serverId)

    override suspend fun findCachedChildrenByGrandparent(
        serverId: String,
        grandparentRatingKey: String,
        mediaType: String,
        allowedSectionKeys: Set<String>?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> =
        delegate.findCachedChildrenByGrandparent(serverId, grandparentRatingKey, mediaType, allowedSectionKeys, limit)

    override suspend fun findRecentlyAdded(
        serverId: String,
        sectionKey: String?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> =
        delegate.findRecentlyAdded(serverId, sectionKey, limit)

    override suspend fun findRecentlyAddedAcrossSections(
        sections: Set<Pair<String, String>>,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> =
        delegate.findRecentlyAddedAcrossSections(sections, limit)

    override suspend fun findStaleMedia(
        serverId: String,
        sectionKey: String,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): Either<MiruError.PersistenceError, StaleMediaReportRecord> =
        delegate.findStaleMedia(serverId, sectionKey, unwatchedCutoffMs, neverPlayedOnly, sort, limit, offset)

    override suspend fun summarizeStaleMediaBySection(
        serverId: String?,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, List<SectionStaleSummaryRecord>> =
        delegate.summarizeStaleMediaBySection(serverId, unwatchedCutoffMs, neverPlayedOnly)

    override suspend fun summarizeStorageRoi(
        serverId: String?,
        sectionKey: String?,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, List<StorageRoiBucketRecord>> =
        delegate.summarizeStorageRoi(serverId, sectionKey, fromMs)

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

    override suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit> =
        invalidatingAfter(invalidate) { delegate.replaceUserLibraryAccess(serverId, records) }

    override suspend fun findUserLibraryAccessByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<UserLibraryAccessRecord>> =
        delegate.findUserLibraryAccessByServer(serverId)

    override suspend fun findAccessibleLibrariesForMediaUsers(
        mediaUserIds: Set<String>,
    ): Either<MiruError.PersistenceError, ResolvedLibraryAccess> =
        delegate.findAccessibleLibrariesForMediaUsers(mediaUserIds)

    override suspend fun findSectionKeysByRatingKey(ratingKey: String): Either<MiruError.PersistenceError, Set<Pair<String, String>>> =
        delegate.findSectionKeysByRatingKey(ratingKey)

    override suspend fun findSectionKeyForRatingKey(
        serverId: String,
        ratingKey: String,
    ): Either<MiruError.PersistenceError, String?> =
        delegate.findSectionKeyForRatingKey(serverId, ratingKey)

    override suspend fun findCachedRatingKeys(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findCachedRatingKeys(serverId, sectionKey)

    override suspend fun findExistingRatingKeys(
        serverId: String,
        sectionKey: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findExistingRatingKeys(serverId, sectionKey, ratingKeys)

    override suspend fun findUnsnapshottedNonEmptySectionKeys(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findUnsnapshottedNonEmptySectionKeys(serverId)

    override suspend fun summarizeCachedSectionMedia(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Pair<Long, Long>> =
        delegate.summarizeCachedSectionMedia(serverId, sectionKey)

    override suspend fun findMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String?, String>, Boolean>> =
        delegate.findMediaAvailability(keys)

    override suspend fun resolveLiveShowTargets(
        lookups: Collection<ShowTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<ShowTargetLookup, ResolvedMediaTarget>> =
        delegate.resolveLiveShowTargets(lookups, scopeServerId)

    override suspend fun resolveLiveMovieTargets(
        lookups: Collection<MovieTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<MovieTargetLookup, ResolvedMediaTarget>> =
        delegate.resolveLiveMovieTargets(lookups, scopeServerId)

    override suspend fun resolveLiveTrackTargets(
        lookups: Collection<TrackTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<TrackTargetLookup, ResolvedMediaTarget>> =
        delegate.resolveLiveTrackTargets(lookups, scopeServerId)

    override suspend fun compactSnapshots(olderThanMs: Long): Either<MiruError.PersistenceError, Int> =
        invalidatingWhen(
            onMatch = invalidate,
            onFailure = invalidate,
            shouldInvalidate = { it > 0 },
            write = { delegate.compactSnapshots(olderThanMs) },
        )

    override suspend fun findEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> =
        delegate.findEnrichedMetadata(keys)

    override suspend fun findShowEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> =
        delegate.findShowEnrichedMetadata(keys)

    override suspend fun countItemsNeedingMetadataEnrichment(serverId: String?): Either<MiruError.PersistenceError, Long> =
        delegate.countItemsNeedingMetadataEnrichment(serverId)

    override suspend fun findServerIdsNeedingMetadataEnrichment(): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findServerIdsNeedingMetadataEnrichment()

    override suspend fun findSectionKeysNeedingMetadataEnrichment(serverId: String): Either<MiruError.PersistenceError, Set<String>> =
        delegate.findSectionKeysNeedingMetadataEnrichment(serverId)

    override suspend fun summarizeBundledCatalog(
        bundleSpecs: List<Triple<String, String, Set<Pair<String, String>>>>,
    ): Either<MiruError.PersistenceError, Map<String, BundledLibrarySummaryRecord>> =
        delegate.summarizeBundledCatalog(bundleSpecs)

    override suspend fun summarizeBundleStorageRoi(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, BundleStorageRoiQueryResult> =
        delegate.summarizeBundleStorageRoi(members, fromMs)

    override suspend fun summarizeBundledStaleMedia(
        bundleMembers: Map<String, Set<Pair<String, String>>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, Map<String, BundleHygieneSummaryRecord>> =
        delegate.summarizeBundledStaleMedia(bundleMembers, unwatchedCutoffMs, neverPlayedOnly)

    override suspend fun findBundledStaleMedia(
        members: Set<Pair<String, String>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): Either<MiruError.PersistenceError, BundledStaleMediaReportRecord> =
        delegate.findBundledStaleMedia(members, unwatchedCutoffMs, neverPlayedOnly, sort, limit, offset)

    override suspend fun findBundledRecentlyAdded(
        standaloneSections: Set<Pair<String, String>>,
        bundleMembersByBundleId: Map<String, Set<Pair<String, String>>>,
        limit: Int,
        includeHoldingServers: Boolean,
    ): Either<MiruError.PersistenceError, List<BundledRecentMediaItemRecord>> =
        delegate.findBundledRecentlyAdded(standaloneSections, bundleMembersByBundleId, limit, includeHoldingServers)

    override suspend fun findBundleOverlapPairs(
        candidateSections: List<Triple<String, String, String>>,
    ): Either<MiruError.PersistenceError, List<LibraryBundleOverlapPairRecord>> =
        delegate.findBundleOverlapPairs(candidateSections)

    override suspend fun findMediaByExternalGuid(
        providerGuid: String,
        mediaType: String?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<CanonicalMediaGuidMatchRecord>> =
        delegate.findMediaByExternalGuid(providerGuid, mediaType, serverId)

    override suspend fun resolveMediaEntityIdsByExternalGuids(
        mediaType: String,
        providerGuids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> =
        delegate.resolveMediaEntityIdsByExternalGuids(mediaType, providerGuids)

    override suspend fun resolveMediaEntityIdsByRatingKeys(
        mediaType: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> =
        delegate.resolveMediaEntityIdsByRatingKeys(mediaType, ratingKeys)

    override suspend fun forEachHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int,
        onChunk: (List<MediaItemHistoryHydrationRecord>) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        delegate.forEachHistoryHydrationByServer(serverId, chunkSize, onChunk)

    override suspend fun findHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>> =
        delegate.findHistoryHydrationByServer(serverId, chunkSize)

    override suspend fun countCachedItemsByServer(serverId: String): Either<MiruError.PersistenceError, Long> =
        delegate.countCachedItemsByServer(serverId)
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
