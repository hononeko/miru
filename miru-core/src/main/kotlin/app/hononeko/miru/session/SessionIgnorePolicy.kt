package app.hononeko.miru.session

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.LocalOwnerPolicy
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.persistence.model.UserRecord

/**
 * Policy deciding whether a live [ActiveStreamSnapshot] should be ignored before reaching library
 * exclusion lookups or [SessionStateEngine].
 *
 * Isolates live-stream ignore matching so per-user `tracking_ignored` rules and future client,
 * IP, or User-Agent rules can plug in cleanly without changing [IgnoredUserSessionFilter].
 */
interface SessionIgnorePolicy {
    /** Fast-path check returning `true` only when at least one ignore rule may match [serverId]. */
    suspend fun hasActiveRules(serverId: String): Boolean

    /** Returns `true` when [snapshot] on [serverId] must be dropped from live tracking. */
    suspend fun shouldIgnore(
        serverId: String,
        snapshot: ActiveStreamSnapshot,
    ): Boolean

    companion object {
        val NONE: SessionIgnorePolicy =
            object : SessionIgnorePolicy {
                override suspend fun hasActiveRules(serverId: String): Boolean = false

                override suspend fun shouldIgnore(
                    serverId: String,
                    snapshot: ActiveStreamSnapshot,
                ): Boolean = false
            }
    }
}

/**
 * Default [SessionIgnorePolicy] matching media users whose `users.tracking_ignored` flag is enabled.
 *
 * Honors [localOwnerPolicy] fallback (e.g. Plex local owner placeholder ID `"1"` during a `plex.tv`
 * outage) so an ignored server admin cannot silently fail open.
 */
class UserTrackingIgnorePolicy(
    private val ignoredUsersProvider: suspend (serverId: String) -> List<UserRecord>,
    private val localOwnerPolicy: LocalOwnerPolicy? = null,
    private val allServerUsersProvider: (suspend (serverId: String) -> List<UserRecord>)? = null,
) : SessionIgnorePolicy {
    override suspend fun hasActiveRules(serverId: String): Boolean = ignoredUsersProvider(serverId).isNotEmpty()

    override suspend fun shouldIgnore(
        serverId: String,
        snapshot: ActiveStreamSnapshot,
    ): Boolean {
        val ignoredUsers = ignoredUsersProvider(serverId)
        if (ignoredUsers.isEmpty()) return false

        val externalId = snapshot.viewer.storageExternalId
        if (ignoredUsers.any { it.externalUserId == externalId }) {
            return true
        }

        val policy = localOwnerPolicy ?: return false
        if (!policy.isPlaceholder(externalId)) {
            return false
        }
        val ignoredAdmins = ignoredUsers.filter { it.isAdmin }
        if (ignoredAdmins.isEmpty()) {
            return false
        }

        val username = (snapshot.viewer as? ViewerIdentity.Authenticated)?.username?.trim().orEmpty()
        val allUsers = allServerUsersProvider?.invoke(serverId)
        return if (allUsers != null && allUsers.isNotEmpty()) {
            policy.findFallbackOwner(allUsers, username)?.trackingIgnored == true
        } else {
            policy.findFallbackOwner(ignoredAdmins, username) != null
        }
    }
}
