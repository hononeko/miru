package app.hononeko.miru.session

import app.hononeko.miru.adapter.LocalOwnerPolicy
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.raise.Raise

/**
 * Resolves a live stream's [StreamUser] to a persisted `users.id` inside a session transaction,
 * enforcing the tracking-ignore defense-in-depth guard, upstream reactivation, Plex local owner
 * placeholder fallback, and synthetic [ViewerIdentity.AnonymousClient] row creation.
 *
 * Returns `null` when the resolved media user has `trackingIgnored = true` or appears in
 * [ignoredUserIds].
 */
internal class SessionUserResolver(
    private val userRepository: UserRepository,
    private val idGenerator: () -> String,
    private val localOwnerPolicy: LocalOwnerPolicy?,
    private val resolveIgnoredUserIds: suspend (serverId: String) -> Set<String>,
) {
    suspend fun Raise<MiruError>.resolveNewSessionUser(
        serverId: String,
        user: StreamUser,
        preLookedUp: UserRecord?,
        nowMs: Long,
    ): String? {
        if (preLookedUp != null) {
            if (preLookedUp.trackingIgnored || preLookedUp.id in resolveIgnoredUserIds(serverId)) {
                return null
            }
            if (preLookedUp.isDeactivated) {
                userRepository
                    .upsert(preLookedUp.copy(deactivatedAtMs = null, lastSeenAtMs = nowMs, updatedAtMs = nowMs))
                    .map {}
                    .bind()
                return preLookedUp.id
            }
            if (userRepository.updateLastSeen(preLookedUp.id, lastSeenAtMs = nowMs).bind()) {
                return preLookedUp.id
            }
        }
        return resolveUserId(serverId, user, nowMs)
    }

    private suspend fun Raise<MiruError>.resolveUserId(
        serverId: String,
        user: StreamUser,
        nowMs: Long,
    ): String? {
        val identity = user.identity
        val storageExternalId = identity.storageExternalId
        val existing = userRepository.findByExternalId(serverId, storageExternalId).bind()
        if (existing != null) {
            if (existing.trackingIgnored || existing.id in resolveIgnoredUserIds(serverId)) {
                return null
            }
            if (existing.isDeactivated) {
                // Someone who is streaming has access again; the next user sync would reactivate them anyway.
                userRepository.upsert(existing.copy(deactivatedAtMs = null, lastSeenAtMs = nowMs, updatedAtMs = nowMs)).map {}.bind()
            } else {
                userRepository.updateLastSeen(existing.id, lastSeenAtMs = nowMs).map {}.bind()
            }
            return existing.id
        }

        return when (identity) {
            is ViewerIdentity.Authenticated -> {
                val policy = localOwnerPolicy
                val isLocalOwnerPlaceholder = policy != null && policy.isPlaceholder(identity.externalUserId)
                if (isLocalOwnerPlaceholder) {
                    val existingUsers = userRepository.findByServer(serverId).bind()
                    val matchedOwner = policy.findFallbackOwner(existingUsers, identity.username)
                    if (matchedOwner != null) {
                        if (matchedOwner.trackingIgnored || matchedOwner.id in resolveIgnoredUserIds(serverId)) {
                            return null
                        }
                        userRepository.updateLastSeen(matchedOwner.id, lastSeenAtMs = nowMs).map {}.bind()
                        return matchedOwner.id
                    }
                }
                userRepository
                    .upsert(
                        UserRecord(
                            id = idGenerator(),
                            serverId = serverId,
                            externalUserId = identity.storageExternalId,
                            username = identity.username,
                            displayName = identity.username,
                            thumbUrl = identity.thumbUrl,
                            isAdmin = isLocalOwnerPlaceholder,
                            lastSeenAtMs = nowMs,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()
                    .id
            }

            is ViewerIdentity.AnonymousClient -> {
                // Persist a bounded non-admin client-app row to satisfy NOT NULL user_id FK constraints
                // without applying authenticated owner heuristics or treating anonymous clients as admins.
                userRepository
                    .upsert(
                        UserRecord(
                            id = idGenerator(),
                            serverId = serverId,
                            externalUserId = identity.storageExternalId,
                            username = identity.displayLabel,
                            displayName = identity.displayLabel,
                            thumbUrl = null,
                            isAdmin = false,
                            lastSeenAtMs = nowMs,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).bind()
                    .id
            }
        }
    }
}
