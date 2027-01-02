package app.hononeko.miru.persistence.table

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object AuthAccountsTable : Table("auth_accounts") {
    val id = text("id")
    val username = text("username")
    val usernameNormalized = text("username_normalized").uniqueIndex()
    val email = text("email").nullable()
    val passwordHash = text("password_hash")
    val role = text("role")
    val roleMode = text("role_mode").default("MANUAL")
    val disabled = bool("disabled").default(false)
    val authProvider = text("auth_provider").default("LOCAL")
    val externalSubject = text("external_subject").nullable()
    val mediaUserLinkMode = text("media_user_link_mode").default("MANUAL")
    val emailVerified = bool("email_verified").nullable()
    val displayName = text("display_name").nullable()
    val avatarBytes = binary("avatar_bytes").nullable()
    val avatarContentType = text("avatar_content_type").nullable()
    val avatarSourceServerId = text("avatar_source_server_id").nullable()
    val avatarUpdatedAtMs = long("avatar_updated_at_ms").nullable()
    val selfLinkLocked = bool("self_link_locked").default(false)
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object AuthAccountMediaUsersTable : Table("auth_account_media_users") {
    val accountId = text("account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.CASCADE)
    val mediaUserId = text("media_user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE).uniqueIndex()
    val linkSource = text("link_source").default("ADMIN_MANUAL")
    val serverId = text("server_id").nullable()
    val createdAtMs = long("created_at_ms")

    override val primaryKey = PrimaryKey(accountId, mediaUserId)
}

object AuthSessionsTable : Table("auth_sessions") {
    val id = text("id")
    val accountId = text("account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.CASCADE)
    val tokenHash = text("token_hash").uniqueIndex()
    val createdAtMs = long("created_at_ms")
    val expiresAtMs = long("expires_at_ms")
    val lastSeenAtMs = long("last_seen_at_ms")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, accountId)
        index(isUnique = false, expiresAtMs)
    }
}

object ApiKeysTable : Table("api_keys") {
    val id = text("id")
    val accountId = text("account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.CASCADE)
    val name = text("name")
    val keyPrefix = text("key_prefix")
    val keyHash = text("key_hash").uniqueIndex()
    val role = text("role")
    val lastUsedAtMs = long("last_used_at_ms").nullable()
    val expiresAtMs = long("expires_at_ms").nullable()
    val revokedAtMs = long("revoked_at_ms").nullable()
    val createdAtMs = long("created_at_ms")

    override val primaryKey = PrimaryKey(id)

    init {
        index(isUnique = false, accountId)
    }
}

object UserPreferencesTable : Table("user_preferences") {
    val accountId = text("account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.CASCADE)
    val theme = text("theme").default("system")
    val palette = text("palette").default("hononeko")
    val timeFormat = text("time_format").default("24h")
    val dateFormat = text("date_format").default("iso")
    val defaultStatsRange = text("default_stats_range").default("30d")
    val relativeTimestamps = bool("relative_timestamps").default(true)
    val analyticsMetric = text("analytics_metric").default("plays")
    val motionPreference = text("motion_preference").default("system")
    val smoothLiveProgress = bool("smooth_live_progress").default(true)
    val showDashboardHighlights = bool("show_dashboard_highlights").default(true)
    val timeZone = text("time_zone").nullable()
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(accountId)
}

object WebPushConfigTable : Table("web_push_config") {
    val id = integer("id")
    val publicKey = text("public_key")
    val encryptedPrivateKey = text("encrypted_private_key")
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object WebPushSubscriptionsTable : Table("web_push_subscriptions") {
    val id = text("id")
    val accountId = text("account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.CASCADE)
    val endpoint = text("endpoint")
    val endpointHash = text("endpoint_hash")
    val encryptedKeys = text("encrypted_keys")
    val userAgent = text("user_agent").nullable()
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")
    val lastSuccessAtMs = long("last_success_at_ms").nullable()
    val failureCount = integer("failure_count").default(0)

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(accountId, endpointHash)
        index(isUnique = false, accountId)
    }
}
