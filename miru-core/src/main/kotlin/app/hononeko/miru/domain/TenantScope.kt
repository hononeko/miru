package app.hononeko.miru.domain

/**
 * Explicit, fail-closed tenant visibility scope for media-user-scoped read queries.
 *
 * Callers must explicitly pass either [AllUsers] (unscoped admin/system query) or [Users]
 * (restricted to the given media user IDs, where an empty set matches zero records).
 * Making this parameter non-null and non-defaulted ensures forgetting tenant scoping fails to compile.
 */
sealed interface TenantScope {
    /** Unrestricted visibility across all media users (e.g., `ADMIN` callers or system jobs). */
    data object AllUsers : TenantScope

    /** Restricted visibility limited strictly to [userIds]; an empty set fails closed (matches nothing). */
    data class Users(
        val userIds: Set<String>,
    ) : TenantScope {
        val isEmpty: Boolean
            get() = userIds.isEmpty()
    }

    /** Returns `true` when this scope can match no users ([Users] with an empty set). */
    val isFailClosedEmpty: Boolean
        get() = this is Users && userIds.isEmpty()

    /**
     * Converts to the nullable user-ID filter set used by low-level SQL builders:
     * `null` for [AllUsers], or [Users.userIds] (possibly empty) for [Users].
     */
    fun toUserIdsOrNull(): Set<String>? =
        when (this) {
            AllUsers -> null
            is Users -> userIds
        }

    companion object {
        val NONE: Users = Users(emptySet())

        fun of(userIds: Set<String>): Users = Users(userIds)

        fun of(vararg userIds: String): Users = Users(userIds.toSet())
    }
}
