package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.persistence.port.withBackgroundWritePriority
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * Periodically syncs media server users (including avatar `thumbUrl`s and profile metadata)
 * from [MediaServerAdapter.fetchUserRoster] into [UserRepository].
 */
class MediaUserSyncService(
    private val adapter: MediaServerAdapter,
    private val serverIdProvider: suspend () -> Either<MiruError, String>,
    private val userRepository: UserRepository,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("media-user-sync")),
    private val syncInterval: Duration = DEFAULT_SYNC_INTERVAL,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    /** Runs after each successful sync, while the sync lock is held (e.g. to relink accounts by email). */
    private val onUsersSynced: suspend () -> Unit = {},
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val enablePeriodicLoop: Boolean = true,
) : RealtimeLifecycle {
    init {
        require(syncInterval.isPositive()) { "syncInterval must be positive" }
    }

    private val logger = LoggerFactory.getLogger(MediaUserSyncService::class.java)
    private val syncMutex = Mutex()
    private val lifecycleLock = Any()
    private var job: Job? = null

    override fun start() {
        if (adapter.userRoster == null || !adapter.capabilities.supportsUserIdentity) {
            logger.debug("Skipping MediaUserSyncService start for {}: user roster/identity not supported", adapter.serverType)
            return
        }
        synchronized(lifecycleLock) {
            if (job?.isActive == true) return
            job =
                scope.launch(CoroutineName("media-user-sync-loop")) {
                    runLoop()
                }
        }
    }

    override suspend fun stop() {
        val current = synchronized(lifecycleLock) { job.also { job = null } }
        current?.cancelAndJoin()
    }

    /** Syncs now when this service syncs [serverId]'s users; Right(false) when it serves another server. */
    suspend fun syncIfServes(serverId: String): Either<MiruError, Boolean> =
        either {
            if (adapter.userRoster == null || !adapter.capabilities.supportsUserIdentity) {
                return@either false
            }
            if (serverIdProvider().getOrNull() != serverId) return@either false
            syncOnce().map {}.bind()
            true
        }

    suspend fun syncOnce(): Either<MiruError, Int> =
        syncMutex.withLock {
            if (adapter.userRoster == null || !adapter.capabilities.supportsUserIdentity) {
                return@withLock Either.Right(0)
            }
            withBackgroundWritePriority {
                syncOnceLocked().onRight { onUsersSynced() }
            }
        }

    private suspend fun syncOnceLocked(): Either<MiruError, Int> =
        either {
            val rosterCapability = adapter.userRoster ?: return@either 0
            val serverId = serverIdProvider().bind()
            val roster = rosterCapability.fetchUserRoster().bind()
            val existingByExternalId =
                userRepository
                    .findByServer(serverId)
                    .bind()
                    .associateByTo(linkedMapOf()) { it.externalUserId }
            val hadExistingUsers = existingByExternalId.isNotEmpty()

            val nowMs = clock()
            var syncedCount = 0
            val listedExternalIds = HashSet<String>()
            val newlyAddedUsers = mutableListOf<UserRecord>()
            val localOwnerPolicy = adapter.localOwnerPolicy
            val hasResolvedAdmin = localOwnerPolicy?.hasResolvedAdmin(existingByExternalId.values) == true
            var skippedLocalOwnerFallback = false
            for (mediaUser in roster.users) {
                val externalId = mediaUser.externalId.trim()
                if (externalId.isEmpty() || ViewerIdentity.isAnonymousStorageId(externalId)) continue

                val existing = existingByExternalId[externalId]
                val isUnresolvedLocalOwner =
                    existing == null && mediaUser.isAdmin && localOwnerPolicy?.isPlaceholder(externalId) == true
                if (isUnresolvedLocalOwner && hasResolvedAdmin) {
                    skippedLocalOwnerFallback = true
                    logger.warn(
                        "Skipping local {} owner fallback (externalId={}) during user sync: " +
                            "server {} already has a resolved admin user",
                        adapter.serverType,
                        externalId,
                        serverId,
                    )
                    continue
                }
                val merged =
                    mergeUserRecord(
                        serverId = serverId,
                        externalId = externalId,
                        mediaUser = mediaUser,
                        existing = existing,
                        nowMs = nowMs,
                    )
                val saved =
                    if (existing != null && existing.copy(updatedAtMs = merged.updatedAtMs) == merged) {
                        existing
                    } else {
                        userRepository.upsert(merged).bind()
                    }
                if (existing == null && hadExistingUsers) {
                    newlyAddedUsers += saved
                }
                existingByExternalId[externalId] = saved
                listedExternalIds += externalId
                syncedCount++
            }
            for (added in newlyAddedUsers) {
                webhookEmitter.emit(
                    WebhookEvent.UserAdded(
                        serverId = serverId,
                        userId = added.id,
                        externalUserId = added.externalUserId,
                        username = added.username,
                        isAdmin = added.isAdmin,
                        timestampMs = nowMs,
                    ),
                )
            }
            if (roster.complete) {
                deactivateUsersWithoutAccess(
                    serverId = serverId,
                    knownUsers = existingByExternalId.values,
                    listedExternalIds = listedExternalIds,
                    nowMs = nowMs,
                    skippedLocalOwnerFallback = skippedLocalOwnerFallback,
                ).bind()
            }
            syncedCount
        }

    /**
     * Marks users the complete roster no longer lists as deactivated, so they disappear from user lists while their
     * history stays. Providers with a [app.hononeko.miru.adapter.LocalOwnerPolicy] (e.g., Plex local owner `"1"`)
     * exempt their placeholder owner and resolved admin when the roster falls back to the local placeholder ID.
     */
    private suspend fun deactivateUsersWithoutAccess(
        serverId: String,
        knownUsers: Collection<UserRecord>,
        listedExternalIds: Set<String>,
        nowMs: Long,
        skippedLocalOwnerFallback: Boolean,
    ): Either<MiruError, Unit> =
        either {
            val localOwnerPolicy = adapter.localOwnerPolicy
            val lostAccess =
                knownUsers.filter { user ->
                    val isExemptOwner =
                        localOwnerPolicy?.isExemptFromDeactivation(user, skippedLocalOwnerFallback) == true
                    val isAnonymous = ViewerIdentity.isAnonymousStorageId(user.externalUserId)
                    user.externalUserId !in listedExternalIds && !isExemptOwner && !isAnonymous && !user.isDeactivated
                }
            for (user in lostAccess) {
                userRepository.upsert(user.copy(deactivatedAtMs = nowMs, updatedAtMs = nowMs)).map {}.bind()
                webhookEmitter.emit(
                    WebhookEvent.UserAccessRevoked(
                        serverId = serverId,
                        userId = user.id,
                        externalUserId = user.externalUserId,
                        username = user.username,
                        timestampMs = nowMs,
                    ),
                )
            }
            if (lostAccess.isNotEmpty()) {
                logger.info(
                    "Deactivated {} {} user(s) who no longer have access to the server",
                    lostAccess.size,
                    adapter.serverType,
                )
            }
        }

    private fun mergeUserRecord(
        serverId: String,
        externalId: String,
        mediaUser: MediaUser,
        existing: UserRecord?,
        nowMs: Long,
    ): UserRecord {
        val username =
            mediaUser.username.trim().takeIf { it.isNotEmpty() }
                ?: existing?.username
                ?: externalId
        // Falls back to the name the server sent last time, never to the alias, which lives in its own column.
        val displayName =
            mediaUser.displayName.trim().takeIf { it.isNotEmpty() }
                ?: existing?.displayName
        val email =
            mediaUser.email?.trim()?.takeIf { it.isNotEmpty() }
                ?: existing?.email
        val thumbUrl =
            mediaUser.thumbUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: existing?.thumbUrl

        return UserRecord(
            id = existing?.id ?: idGenerator(),
            serverId = serverId,
            externalUserId = externalId,
            username = username,
            displayName = displayName,
            email = email,
            thumbUrl = thumbUrl,
            isAdmin = mediaUser.isAdmin,
            lastSeenAtMs = existing?.lastSeenAtMs,
            createdAtMs = existing?.createdAtMs ?: nowMs,
            updatedAtMs = nowMs,
            // Listed by the media server, so they have access (again).
            deactivatedAtMs = null,
            // Only an admin sets the alias and trackingIgnored; upsert never overwrites them, and this keeps the record whole.
            alias = existing?.alias,
            trackingIgnored = existing?.trackingIgnored ?: false,
        )
    }

    private suspend fun runLoop() {
        runSafeSync("initial user sync")
        if (!enablePeriodicLoop) return
        while (true) {
            delay(syncInterval)
            runSafeSync("periodic user sync")
        }
    }

    private suspend fun runSafeSync(label: String) {
        try {
            syncOnce().fold(
                ifLeft = { error ->
                    if (error is MiruError.UpstreamUnavailable && error.isNotConfigured) {
                        logger.debug("Skipping {} {}: {}", adapter.serverType, label, error.message)
                    } else {
                        logger.warn("Media server ({}) {} failed: {}", adapter.serverType, label, error.message)
                    }
                },
                ifRight = { count ->
                    logger.debug("Media server ({}) {} completed {}", adapter.serverType, label, kv("users", count))
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Unexpected error during {} {}", adapter.serverType, label, e)
        }
    }

    companion object {
        val DEFAULT_SYNC_INTERVAL: Duration = 1.hours
    }
}
