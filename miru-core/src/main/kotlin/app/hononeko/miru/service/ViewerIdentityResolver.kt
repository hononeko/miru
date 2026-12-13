package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.persistence.model.AuthAccountProfileRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import java.util.concurrent.atomic.AtomicLong

private const val DEFAULT_IDENTITY_CACHE_MAX_ENTRIES = 1_024
private const val DEFAULT_IDENTITY_CACHE_TTL_MS = 60_000L
private const val IDENTITY_CACHE_INITIAL_CAPACITY = 16
private const val IDENTITY_CACHE_LOAD_FACTOR = 0.75f

data class ResolvedViewer(
    val canonicalId: String,
    val accountId: String?,
    val accountProfile: AuthAccountProfileRecord? = null,
    val allProfiles: List<UserRecord>,
    val scopedProfiles: List<UserRecord>,
    val targetMediaUserIds: Set<String>,
    val primaryProfile: UserRecord,
    val primaryDisplayName: String?,
    val avatarUrl: String? = null,
)

data class ResolvedMediaUserIdentity(
    val user: UserRecord?,
    val displayName: String?,
    val avatarUrl: String?,
    val accountId: String? = null,
)

/**
 * Bounded, generation-tagged in-memory cache of [ResolvedMediaUserIdentity] keyed by raw media user ID.
 * Eliminates repeated 2–5 query identity lookups on live SSE events, active stream lists, and history pages.
 */
class MediaUserIdentityCache(
    private val isCacheActive: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_IDENTITY_CACHE_TTL_MS,
    maxEntries: Int = DEFAULT_IDENTITY_CACHE_MAX_ENTRIES,
) {
    private data class Entry(
        val identity: ResolvedMediaUserIdentity,
        val expiresAtMs: Long,
    )

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val entries =
        object : LinkedHashMap<String, Entry>(IDENTITY_CACHE_INITIAL_CAPACITY, IDENTITY_CACHE_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > maxEntries
        }

    fun currentGeneration(): Long = generation.get()

    fun get(mediaUserId: String): ResolvedMediaUserIdentity? {
        if (!isCacheActive()) return null
        val nowMs = clock()
        return synchronized(lock) {
            if (!isCacheActive()) return null
            val entry = entries[mediaUserId] ?: return null
            if (nowMs >= entry.expiresAtMs) {
                entries.remove(mediaUserId)
                return null
            }
            entry.identity
        }
    }

    fun getAll(mediaUserIds: Collection<String>): Map<String, ResolvedMediaUserIdentity> {
        if (!isCacheActive() || mediaUserIds.isEmpty()) return emptyMap()
        val nowMs = clock()
        return synchronized(lock) {
            if (!isCacheActive()) return emptyMap()
            val found = HashMap<String, ResolvedMediaUserIdentity>(mediaUserIds.size)
            for (id in mediaUserIds) {
                val entry = entries[id] ?: continue
                if (nowMs >= entry.expiresAtMs) {
                    entries.remove(id)
                } else {
                    found[id] = entry.identity
                }
            }
            found
        }
    }

    fun putIfGeneration(
        expectedGeneration: Long,
        values: Map<String, ResolvedMediaUserIdentity>,
    ) {
        if (!isCacheActive() || values.isEmpty()) return
        val expiresAtMs = clock() + ttlMs
        synchronized(lock) {
            if (!isCacheActive() || generation.get() != expectedGeneration) return
            for ((id, identity) in values) {
                entries[id] = Entry(identity, expiresAtMs)
            }
        }
    }

    fun invalidate() {
        synchronized(lock) {
            generation.incrementAndGet()
            entries.clear()
        }
    }
}

object ViewerIdentityResolver {
    val stableProfileComparator: Comparator<UserRecord> =
        compareBy<UserRecord> { it.createdAtMs }.thenBy { it.id }

    fun displayProfileComparator(serversById: Map<String, MediaServerRecord>): Comparator<LinkedUserProfileItem> =
        compareBy<LinkedUserProfileItem> { (it.serverName ?: serversById[it.serverId]?.name ?: it.serverId).lowercase() }
            .thenBy { it.username.lowercase() }
            .thenBy { it.userId }

    fun requireTargetViewerAccess(
        principal: MiruPrincipal,
        targetId: String,
    ): Either<MiruError.Forbidden, Unit> {
        if (principal.isAdmin()) return Either.Right(Unit)
        val allowed =
            principal.linkedMediaUserIds.isNotEmpty() &&
                (targetId in principal.linkedMediaUserIds || targetId == principal.accountId)
        return if (allowed) {
            Either.Right(Unit)
        } else {
            Either.Left(MiruError.Forbidden("Access to media user '$targetId' is forbidden"))
        }
    }

    suspend fun resolveViewer(
        userRepository: UserRepository,
        authAccountRepository: AuthAccountRepository?,
        targetId: String,
        serverId: String? = null,
    ): Either<MiruError, ResolvedViewer> =
        either {
            val directUser = userRepository.findById(targetId).bind()
            val accountId: String?
            var loadedAccount: AuthAccountRecord? = null
            val rawProfiles: List<UserRecord>
            if (directUser != null) {
                accountId = authAccountRepository?.findAccountIdByMediaUserId(directUser.id)?.bind()
                // A user who lost access is hidden, unless they belong to a Miru account.
                if (directUser.isDeactivated && accountId == null) {
                    raise(MiruError.NotFound(resource = "User", id = targetId))
                }
                rawProfiles =
                    if (accountId != null) {
                        val linkedIds = authAccountRepository.findLinkedMediaUserIds(accountId).bind()
                        val loaded = userRepository.findByIds(linkedIds).bind()
                        if (loaded.any { it.id == directUser.id }) loaded else loaded + directUser
                    } else {
                        listOf(directUser)
                    }
            } else {
                val account =
                    authAccountRepository?.findById(targetId)?.bind()
                        ?: raise(MiruError.NotFound(resource = "User", id = targetId))
                loadedAccount = account
                accountId = account.id
                val linkedIds = authAccountRepository.findLinkedMediaUserIds(account.id).bind()
                if (linkedIds.isEmpty()) {
                    raise(MiruError.NotFound(resource = "User", id = targetId))
                }
                rawProfiles = userRepository.findByIds(linkedIds).bind()
                if (rawProfiles.isEmpty()) {
                    raise(MiruError.NotFound(resource = "User", id = targetId))
                }
            }

            val accountProfile =
                when {
                    loadedAccount != null -> loadedAccount.toProfileRecord()
                    accountId != null -> authAccountRepository?.findProfilesByIds(listOf(accountId))?.bind()?.get(accountId)
                    else -> null
                }

            val orderedAll = rawProfiles.sortedWith(stableProfileComparator)
            val scopedProfiles =
                if (serverId != null) {
                    orderedAll.filter { it.serverId == serverId }
                } else {
                    orderedAll
                }
            val effectiveProfiles = scopedProfiles.ifEmpty { orderedAll }
            val primaryProfile = effectiveProfiles.first()
            val canonicalId =
                if (serverId != null) {
                    scopedProfiles.firstOrNull()?.id ?: accountId ?: targetId
                } else {
                    accountId ?: orderedAll.first().id
                }
            val primaryDisplayName = resolveDisplayName(accountProfile?.displayName, effectiveProfiles)
            val avatarUrl = resolveAvatarUrl(accountProfile, effectiveProfiles)

            ResolvedViewer(
                canonicalId = canonicalId,
                accountId = accountId,
                accountProfile = accountProfile,
                allProfiles = orderedAll,
                scopedProfiles = scopedProfiles,
                targetMediaUserIds = scopedProfiles.mapTo(LinkedHashSet(scopedProfiles.size)) { it.id },
                primaryProfile = primaryProfile,
                primaryDisplayName = primaryDisplayName,
                avatarUrl = avatarUrl,
            )
        }

    suspend fun resolveScopedFilterUserIdsBatch(
        authAccountRepository: AuthAccountRepository?,
        targetIds: Collection<String>,
    ): Either<MiruError, Set<String>> =
        either {
            val unique = targetIds.distinct()
            if (unique.isEmpty()) return@either emptySet()
            if (authAccountRepository == null) return@either unique.toCollection(LinkedHashSet())
            if (unique.size == 1) {
                return@either resolveScopedFilterUserIds(authAccountRepository, unique.single()).bind()
            }
            val allLinks = authAccountRepository.findAllMediaUserLinks().bind()
            val mediaIdsByAccount = HashMap<String, MutableSet<String>>()
            for ((mediaUserId, accountId) in allLinks) {
                mediaIdsByAccount.getOrPut(accountId) { LinkedHashSet() }.add(mediaUserId)
            }
            val result = LinkedHashSet<String>()
            val unresolved = mutableListOf<String>()
            for (targetId in unique) {
                val ownerAccountId = allLinks[targetId]
                if (ownerAccountId != null) {
                    val linked = mediaIdsByAccount[ownerAccountId].orEmpty()
                    if (linked.isEmpty()) result += targetId else result.addAll(linked)
                    continue
                }
                val linkedForAccount = mediaIdsByAccount[targetId].orEmpty()
                if (linkedForAccount.isNotEmpty()) {
                    result.addAll(linkedForAccount)
                } else {
                    unresolved += targetId
                }
            }
            if (unresolved.isNotEmpty()) {
                val existingAccounts = authAccountRepository.findProfilesByIds(unresolved).bind().keys
                for (targetId in unresolved) {
                    if (targetId !in existingAccounts) {
                        result += targetId
                    }
                }
            }
            result
        }

    suspend fun resolveScopedFilterUserIds(
        authAccountRepository: AuthAccountRepository?,
        targetId: String,
    ): Either<MiruError, Set<String>> =
        either {
            if (authAccountRepository == null) return@either setOf(targetId)
            val ownerAccountId = authAccountRepository.findAccountIdByMediaUserId(targetId).bind()
            if (ownerAccountId != null) {
                val linked = authAccountRepository.findLinkedMediaUserIds(ownerAccountId).bind()
                return@either if (linked.isEmpty()) setOf(targetId) else linked
            }
            val linkedForAccount = authAccountRepository.findLinkedMediaUserIds(targetId).bind()
            if (linkedForAccount.isNotEmpty()) {
                return@either linkedForAccount
            }
            if (authAccountRepository.findById(targetId).bind() != null) {
                return@either emptySet()
            }
            setOf(targetId)
        }

    suspend fun resolveOverviewViewerMap(
        userRepository: UserRepository,
        authAccountRepository: AuthAccountRepository?,
        rawUserIds: Collection<String>,
        serverId: String?,
        preloadedLinks: Map<String, String>? = null,
    ): Either<MiruError, Map<String, UserRecord>> =
        either {
            if (rawUserIds.isEmpty()) {
                return@either emptyMap()
            }
            val directUsers = userRepository.findByIds(rawUserIds).bind().associateBy { it.id }
            if (authAccountRepository == null) {
                return@either directUsers
            }

            if (serverId != null) {
                val links = authAccountRepository.findAccountIdsByMediaUserIds(directUsers.keys).bind()
                if (links.isEmpty()) {
                    return@either directUsers
                }
                val accountProfiles = authAccountRepository.findProfilesByIds(links.values).bind()
                return@either directUsers.mapValues { (uid, user) ->
                    val linkedAccountId = links[uid]
                    val accountDisplay = linkedAccountId?.let { accountProfiles[it]?.displayName.normalizedDisplayName() }
                    val shown = if (accountDisplay != null) user.withShownName(accountDisplay) else user
                    if (linkedAccountId != null && shown.isDeactivated) shown.copy(deactivatedAtMs = null) else shown
                }
            }

            val allLinks = preloadedLinks ?: authAccountRepository.findAllMediaUserLinks().bind()
            val activeAccountIds = rawUserIds.mapNotNullTo(HashSet()) { allLinks[it] }
            if (activeAccountIds.isEmpty()) {
                return@either directUsers
            }

            val accountProfilesById = authAccountRepository.findProfilesByIds(activeAccountIds).bind()
            val siblingMediaIds =
                allLinks.entries
                    .filter { (_, accId) -> accId in activeAccountIds }
                    .map { (mediaUserId, _) -> mediaUserId }
            val missingMediaIds = siblingMediaIds.filter { it !in directUsers }
            val allUsersById =
                if (missingMediaIds.isEmpty()) {
                    directUsers
                } else {
                    directUsers + userRepository.findByIds(missingMediaIds).bind().associateBy { it.id }
                }

            val result = LinkedHashMap<String, UserRecord>(directUsers.size + activeAccountIds.size)
            for ((uid, user) in allUsersById) {
                if (uid !in allLinks) {
                    result[uid] = user
                }
            }

            val mediaIdsByAccount =
                allLinks.entries
                    .filter { (_, accId) -> accId in activeAccountIds }
                    .groupBy(keySelector = { it.value }, valueTransform = { it.key })

            for ((accountId, linkedMediaIds) in mediaIdsByAccount) {
                val profiles =
                    linkedMediaIds
                        .mapNotNull { allUsersById[it] }
                        .sortedWith(stableProfileComparator)
                val primary = profiles.firstOrNull() ?: continue
                val bestDisplayName = resolveDisplayName(accountProfilesById[accountId]?.displayName, profiles)
                // Linked Miru accounts are never hidden as deactivated (their user page stays accessible).
                result[accountId] = primary.copy(id = accountId, deactivatedAtMs = null).withShownName(bestDisplayName)
            }

            result
        }

    suspend fun resolveMediaUserIdentities(
        userRepository: UserRepository,
        authAccountRepository: AuthAccountRepository?,
        mediaUserIds: Collection<String>,
        preloadedUsersById: Map<String, UserRecord>? = null,
        identityCache: MediaUserIdentityCache? = null,
    ): Either<MiruError, Map<String, ResolvedMediaUserIdentity>> =
        either {
            val uniqueIds = mediaUserIds.distinct()
            if (uniqueIds.isEmpty()) return@either emptyMap()

            val cacheGen = identityCache?.currentGeneration() ?: 0L
            val cached =
                if (preloadedUsersById == null && identityCache != null) {
                    identityCache.getAll(uniqueIds)
                } else {
                    emptyMap()
                }
            val uncachedIds =
                if (cached.isEmpty()) {
                    uniqueIds
                } else {
                    uniqueIds.filter { it !in cached }
                }
            if (uncachedIds.isEmpty()) {
                return@either cached
            }

            val directUsers =
                preloadedUsersById
                    ?: userRepository.findByIds(uncachedIds).bind().associateBy { it.id }

            if (authAccountRepository == null) {
                val resolved =
                    uncachedIds.associateWith { uid ->
                        val user = directUsers[uid]
                        ResolvedMediaUserIdentity(
                            user = user,
                            displayName = user?.shownName,
                            avatarUrl = user?.avatarProxyUrl(),
                        )
                    }
                identityCache?.putIfGeneration(cacheGen, resolved)
                return@either if (cached.isEmpty()) resolved else cached + resolved
            }

            val linksByTarget = authAccountRepository.findAccountIdsByMediaUserIds(uncachedIds).bind()
            val accountIds = linksByTarget.values.toSet()
            if (accountIds.isEmpty()) {
                val resolved =
                    uncachedIds.associateWith { uid ->
                        val user = directUsers[uid]
                        ResolvedMediaUserIdentity(
                            user = user,
                            displayName = user?.shownName,
                            avatarUrl = user?.avatarProxyUrl(),
                        )
                    }
                identityCache?.putIfGeneration(cacheGen, resolved)
                return@either if (cached.isEmpty()) resolved else cached + resolved
            }

            val accountProfilesById = authAccountRepository.findProfilesByIds(accountIds).bind()
            val linkedIdsByAccount: Map<String, Set<String>> =
                if (accountIds.size == 1) {
                    val singleAccountId = accountIds.single()
                    mapOf(singleAccountId to authAccountRepository.findLinkedMediaUserIds(singleAccountId).bind())
                } else {
                    val allLinks = authAccountRepository.findAllMediaUserLinks().bind()
                    allLinks.entries
                        .filter { (_, accId) -> accId in accountIds }
                        .groupBy(keySelector = { it.value }, valueTransform = { it.key })
                        .mapValues { it.value.toSet() }
                }

            val allNeededMediaIds = linkedIdsByAccount.values.flatten().distinct()
            val missingIds = allNeededMediaIds.filter { it !in directUsers }
            val allUsersById =
                if (missingIds.isEmpty()) {
                    directUsers
                } else {
                    directUsers + userRepository.findByIds(missingIds).bind().associateBy { it.id }
                }

            val resolved =
                uncachedIds.associateWith { uid ->
                    val direct = directUsers[uid]
                    val accountId = linksByTarget[uid]
                    val accountProfile = accountId?.let { accountProfilesById[it] }
                    val orderedSiblings =
                        if (accountId != null) {
                            linkedIdsByAccount[accountId]
                                .orEmpty()
                                .mapNotNull { allUsersById[it] }
                                .ifEmpty { listOfNotNull(direct) }
                                .sortedWith(stableProfileComparator)
                        } else {
                            listOfNotNull(direct)
                        }
                    ResolvedMediaUserIdentity(
                        user = direct,
                        displayName = resolveDisplayName(accountProfile?.displayName, orderedSiblings),
                        avatarUrl =
                            resolveAvatarUrl(
                                accountProfile = accountProfile,
                                profiles = orderedSiblings,
                                preferredUser = direct,
                            ),
                        accountId = accountId,
                    )
                }
            identityCache?.putIfGeneration(cacheGen, resolved)
            if (cached.isEmpty()) resolved else cached + resolved
        }

    /**
     * The name Miru shows for each of [mediaUserIds]: their person's name (see [resolveDisplayName]), else their
     * username. Ids of unknown media users are left out.
     */
    suspend fun resolveShownNames(
        userRepository: UserRepository,
        authAccountRepository: AuthAccountRepository?,
        mediaUserIds: Collection<String>,
    ): Either<MiruError, Map<String, String>> =
        resolveMediaUserIdentities(userRepository, authAccountRepository, mediaUserIds).map { identities ->
            identities.mapNotNull { (id, identity) ->
                identity.user?.let { user -> id to (identity.displayName ?: user.username) }
            }.toMap()
        }

    @Suppress("LongParameterList")
    fun buildUserSummaryDto(
        id: String,
        accountId: String?,
        orderedProfiles: List<UserRecord>,
        serversById: Map<String, MediaServerRecord>,
        activeStreamCount: Int,
        totalPlays: Long,
        totalWatchDurationSec: Long,
        linkedProfileRecords: List<UserRecord> = orderedProfiles,
        accountProfile: AuthAccountProfileRecord? = null,
        sharedLibrariesByProfile: Map<Pair<String, String>, List<String>> = emptyMap(),
    ): UserSummaryItem {
        val primary = orderedProfiles.first()
        val primaryDisplayName = resolveDisplayName(accountProfile?.displayName, orderedProfiles)
        val primaryServer = serversById[primary.serverId]
        val avatarUrl = resolveAvatarUrl(accountProfile, orderedProfiles)
        val lastSeenAtMs = orderedProfiles.mapNotNull { it.lastSeenAtMs }.maxOrNull()
        val profileDtos =
            linkedProfileRecords
                .map { profile ->
                    profile.toLinkedProfileDto(
                        server = serversById[profile.serverId],
                        sharedLibraries = sharedLibrariesByProfile[profile.serverId to profile.externalUserId],
                    )
                }.sortedWith(displayProfileComparator(serversById))

        return UserSummaryItem(
            id = id,
            accountId = accountId,
            serverId = primary.serverId,
            serverName = primaryServer?.name?.normalizedDisplayName(),
            serverType = primaryServer?.serverType?.lowercase(),
            externalUserId = primary.externalUserId,
            username = primary.username,
            displayName = primaryDisplayName,
            hasCustomDisplayName =
                accountProfile?.displayName.normalizedDisplayName() != null ||
                    orderedProfiles.any { it.alias.normalizedDisplayName() != null },
            isAdmin = orderedProfiles.any { it.isAdmin },
            avatarUrl = avatarUrl,
            isStreaming = activeStreamCount > 0,
            activeStreamCount = activeStreamCount,
            lastSeenAtMs = lastSeenAtMs,
            totalPlays = totalPlays,
            totalWatchDurationSec = totalWatchDurationSec,
            sharedLibraries = sharedLibrariesByProfile[primary.serverId to primary.externalUserId],
            linkedProfiles = profileDtos,
        )
    }

    /**
     * The best name among a person's media profiles: the alias of a person without an account (linked media users
     * have none), else the first synced name that is more than the username, else the first synced name.
     */
    fun bestMediaProfileDisplayName(profiles: Collection<UserRecord>): String? {
        profiles.firstNotNullOfOrNull { it.alias.normalizedDisplayName() }?.let { return it }
        var fallback: String? = null
        for (profile in profiles) {
            val candidate = profile.displayName.normalizedDisplayName() ?: continue
            if (candidate != profile.username.trim()) {
                return candidate
            }
            if (fallback == null) {
                fallback = candidate
            }
        }
        return fallback
    }

    /** The name Miru shows for a person: their account's own name, else the best name of their media profiles. */
    fun resolveDisplayName(
        accountDisplayName: String?,
        profiles: Collection<UserRecord>,
    ): String? = accountDisplayName.normalizedDisplayName() ?: bestMediaProfileDisplayName(profiles)

    /**
     * The URL of an account's own (uploaded or imported) avatar, versioned by its update time so
     * browsers drop a cached copy as soon as it changes; null when the account has none.
     */
    fun accountAvatarUrl(
        accountId: String,
        avatarUpdatedAtMs: Long?,
    ): String? = avatarUpdatedAtMs?.let { "/api/v1/users/$accountId/avatar?v=$it" }

    /**
     * The avatar URL to show for a person: when linked to a Miru account, only the account's own stored avatar
     * (never falling back to a media server picture, so removing an avatar actually clears it); for an unlinked
     * media user, their synced media-server picture.
     */
    fun resolveAvatarUrl(
        accountProfile: AuthAccountProfileRecord?,
        profiles: Collection<UserRecord>,
        preferredUser: UserRecord? = null,
    ): String? =
        if (accountProfile != null) {
            accountAvatarUrl(accountProfile.id, accountProfile.avatarUpdatedAtMs)
        } else {
            preferredUser?.avatarProxyUrl()
                ?: profiles.firstNotNullOfOrNull { it.avatarProxyUrl() }
        }

    fun AuthAccountRecord.toProfileRecord(): AuthAccountProfileRecord =
        AuthAccountProfileRecord(
            id = id,
            username = username,
            displayName = displayName,
            avatarContentType = avatarContentType,
            avatarSourceServerId = avatarSourceServerId,
            avatarUpdatedAtMs = avatarUpdatedAtMs,
        )

    fun UserRecord.toLinkedProfileDto(
        server: MediaServerRecord?,
        sharedLibraries: List<String>? = null,
    ): LinkedUserProfileItem =
        LinkedUserProfileItem(
            userId = id,
            serverId = serverId,
            serverName = server?.name?.normalizedDisplayName(),
            serverType = server?.serverType?.lowercase(),
            externalUserId = externalUserId,
            username = username,
            displayName = displayName.normalizedDisplayName(),
            isAdmin = isAdmin,
            avatarUrl = avatarProxyUrl(),
            lastSeenAtMs = lastSeenAtMs,
            sharedLibraries = sharedLibraries,
        )

    /**
     * This record carrying [name] as the one to show, for when it stands for a person whose name was resolved from
     * their account and linked profiles. Its alias is dropped so that [UserRecord.shownName] returns [name].
     */
    fun UserRecord.withShownName(name: String?): UserRecord = copy(displayName = name, alias = null)

    fun UserRecord.avatarProxyUrl(): String? =
        thumbUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { "/api/v1/users/$id/avatar" }
}
