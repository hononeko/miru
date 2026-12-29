package app.hononeko.miru.notification

import app.hononeko.miru.auth.MiruRole
import java.util.EnumMap

/**
 * Delivery channels available for Miru notifications.
 *
 * Built-in app channels (`IN_APP` over SSE, `BROWSER_PUSH` over local Notification API / Web Push VAPID)
 * establish the foundational routing seam so future external providers (e.g. ntfy, Apprise) can plug into
 * the same channel catalog and dispatch contract.
 */
enum class NotificationChannel(
    val wireValue: String,
) {
    IN_APP("in_app"),
    BROWSER_PUSH("browser_push"),
    ;

    companion object {
        val IN_APP_ONLY: Set<NotificationChannel> = setOf(IN_APP)
        val IN_APP_AND_PUSH: Set<NotificationChannel> = setOf(IN_APP, BROWSER_PUSH)
    }
}

/**
 * Monotonic delivery mode enforced across admin issuance policy and per-account preferences.
 *
 * Requiring [IN_APP] whenever [NotificationChannel.BROWSER_PUSH] is enabled prevents silent drops
 * on visible browser tabs (where the service worker suppresses duplicate OS banners).
 */
enum class NotificationDeliveryMode(
    val wireValue: String,
    val rank: Int,
) {
    OFF("off", 0),
    IN_APP("in_app", 1),
    IN_APP_AND_PUSH("in_app_and_push", 2),
    ;

    fun toChannels(): Set<NotificationChannel> =
        when (this) {
            OFF -> emptySet()
            IN_APP -> NotificationChannel.IN_APP_ONLY
            IN_APP_AND_PUSH -> NotificationChannel.IN_APP_AND_PUSH
        }

    fun clampTo(ceiling: NotificationDeliveryMode): NotificationDeliveryMode =
        if (this.rank <= ceiling.rank) this else ceiling

    companion object {
        val ALL_MODES: List<NotificationDeliveryMode> = listOf(OFF, IN_APP, IN_APP_AND_PUSH)
        val IN_APP_MODES: List<NotificationDeliveryMode> = listOf(OFF, IN_APP)

        fun fromWireValue(raw: String?): NotificationDeliveryMode? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireValue == clean }
        }

        fun fromStorageValue(raw: String?): NotificationDeliveryMode? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.name == clean }
        }
    }
}

/** Audience scope controlling which roles can view and customize a [NotificationTopic]. */
enum class NotificationAudience(
    val wireValue: String,
) {
    ADMIN("admin"),
    ALL_USERS("all_users"),
}

/** Visual grouping for [NotificationTopic] rows in Settings and Admin UI. */
enum class NotificationTopicGroup(
    val wireValue: String,
) {
    ALERTS("alerts"),
    ACTIONS("actions"),
}

/** Runtime feature capability gate used as a visibility/context hint for [NotificationTopic] rows. */
enum class NotificationCapabilityGate(
    val wireValue: String,
) {
    NONE("none"),
    MEDIA_REQUESTS("media_requests"),
    REPORTED_ISSUES("reported_issues"),
    SQLITE_BACKUPS("sqlite_backups"),
}

/** Reason why server-side VAPID Web Push delivery is currently disabled. */
enum class WebPushDisabledReason(
    val wireValue: String,
) {
    ENV_DISABLED("env_disabled"),
    ENCRYPTION_KEY_MISSING("encryption_key_missing"),
    ADMIN_POLICY_DISABLED("admin_policy_disabled"),
}

/**
 * Semantic notification topics partitioning all [UserNotificationKind] values into user-meaningful
 * policy and preference controls.
 */
enum class NotificationTopic(
    val wireValue: String,
) {
    MEDIA_REQUESTS_PENDING("media_requests_pending"),
    MEDIA_REQUESTS_AUTO_APPROVED("media_requests_auto_approved"),
    MEDIA_REQUESTS_FAILED("media_requests_failed"),
    MEDIA_REQUESTS_AVAILABLE("media_requests_available"),
    MEDIA_ISSUES_REPORTED("media_issues_reported"),
    SCHEDULED_TASKS_FAILED("scheduled_tasks_failed"),
    BACKUPS_FAILED("backups_failed"),
    IMPORTS_AND_RECONCILE("imports_and_reconcile"),
    LIBRARY_SYNC("library_sync"),
    BACKUPS_COMPLETED("backups_completed"),
    SCHEDULED_TASKS_COMPLETED("scheduled_tasks_completed"),
    ;

    companion object {
        fun fromWireValue(raw: String?): NotificationTopic? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.wireValue == clean }
        }

        fun fromStorageValue(raw: String?): NotificationTopic? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.name == clean }
        }
    }
}

/** High-level functional grouping for notification event kinds. */
enum class NotificationCategory(
    val wireValue: String,
) {
    IMPORTS("imports"),
    LIBRARIES("libraries"),
    TASKS("tasks"),
    BACKUPS("backups"),
    REQUESTS("requests"),
    ISSUES("issues"),
}

/** Metadata and default delivery policy for a [UserNotificationKind]. */
data class NotificationKindDescriptor(
    val kind: UserNotificationKind,
    val category: NotificationCategory,
    val defaultChannels: Set<NotificationChannel>,
)

/** Metadata, audience, capability gate, and delivery mode bounds for a [NotificationTopic]. */
data class NotificationTopicDescriptor(
    val topic: NotificationTopic,
    val category: NotificationCategory,
    val group: NotificationTopicGroup,
    val audience: NotificationAudience,
    val supportedModes: List<NotificationDeliveryMode>,
    val defaultMode: NotificationDeliveryMode,
    val capabilityGate: NotificationCapabilityGate,
) {
    val maxSupportedMode: NotificationDeliveryMode
        get() = supportedModes.maxBy { it.rank }

    fun isVisibleTo(role: MiruRole): Boolean =
        when (role) {
            MiruRole.ADMIN -> true
            MiruRole.USER -> audience == NotificationAudience.ALL_USERS
        }
}

/**
 * Single source of truth mapping each [UserNotificationKind] and [NotificationTopic] to its
 * category, audience, capability gate, and default delivery policy. Backed by compile-time
 * exhaustive `when` blocks so adding a new kind or topic without declaring its policy fails compilation.
 */
object NotificationCatalog {
    private val descriptors: Map<UserNotificationKind, NotificationKindDescriptor> =
        EnumMap<UserNotificationKind, NotificationKindDescriptor>(UserNotificationKind::class.java).apply {
            for (kind in UserNotificationKind.entries) {
                put(kind, buildDescriptor(kind))
            }
        }

    private val topicDescriptors: Map<NotificationTopic, NotificationTopicDescriptor> =
        EnumMap<NotificationTopic, NotificationTopicDescriptor>(NotificationTopic::class.java).apply {
            for (topic in NotificationTopic.entries) {
                put(topic, buildTopicDescriptor(topic))
            }
        }

    private val defaultTopicsByKind: Map<UserNotificationKind, NotificationTopic> =
        EnumMap<UserNotificationKind, NotificationTopic>(UserNotificationKind::class.java).apply {
            for (kind in UserNotificationKind.entries) {
                put(kind, resolveDefaultTopic(kind))
            }
        }

    fun descriptorFor(kind: UserNotificationKind): NotificationKindDescriptor =
        descriptors.getValue(kind)

    fun defaultChannelsFor(kind: UserNotificationKind): Set<NotificationChannel> =
        descriptorFor(kind).defaultChannels

    fun allDescriptors(): List<NotificationKindDescriptor> =
        UserNotificationKind.entries.map(::descriptorFor)

    fun descriptorFor(topic: NotificationTopic): NotificationTopicDescriptor =
        topicDescriptors.getValue(topic)

    fun defaultTopicFor(kind: UserNotificationKind): NotificationTopic =
        defaultTopicsByKind.getValue(kind)

    fun allTopicDescriptors(): List<NotificationTopicDescriptor> =
        NotificationTopic.entries.map(::descriptorFor)

    fun topicByWireValue(wireValue: String): NotificationTopic? =
        NotificationTopic.fromWireValue(wireValue)

    private fun resolveDefaultTopic(kind: UserNotificationKind): NotificationTopic =
        when (kind) {
            UserNotificationKind.MEDIA_REQUEST_RECEIVED -> NotificationTopic.MEDIA_REQUESTS_PENDING
            UserNotificationKind.MEDIA_REQUEST_FAILED -> NotificationTopic.MEDIA_REQUESTS_FAILED
            UserNotificationKind.MEDIA_REQUEST_AVAILABLE -> NotificationTopic.MEDIA_REQUESTS_AVAILABLE
            UserNotificationKind.MEDIA_ISSUE_REPORTED -> NotificationTopic.MEDIA_ISSUES_REPORTED
            UserNotificationKind.SCHEDULED_JOB_FAILED -> NotificationTopic.SCHEDULED_TASKS_FAILED
            UserNotificationKind.SCHEDULED_JOB_COMPLETED -> NotificationTopic.SCHEDULED_TASKS_COMPLETED
            UserNotificationKind.BACKUP_FAILED -> NotificationTopic.BACKUPS_FAILED
            UserNotificationKind.BACKUP_CREATED,
            UserNotificationKind.BACKUP_VERIFIED,
            UserNotificationKind.BACKUP_S3_UPLOADED,
            -> NotificationTopic.BACKUPS_COMPLETED
            UserNotificationKind.IMPORT_COMPLETED,
            UserNotificationKind.IMPORT_FAILED,
            UserNotificationKind.RECONCILE_PREVIEW_COMPLETED,
            UserNotificationKind.RECONCILE_PREVIEW_FAILED,
            UserNotificationKind.RECONCILE_APPLY_COMPLETED,
            UserNotificationKind.RECONCILE_APPLY_FAILED,
            -> NotificationTopic.IMPORTS_AND_RECONCILE
            UserNotificationKind.LIBRARY_SYNC_COMPLETED,
            UserNotificationKind.LIBRARY_SYNC_FAILED,
            -> NotificationTopic.LIBRARY_SYNC
        }

    @Suppress("LongMethod")
    private fun buildTopicDescriptor(topic: NotificationTopic): NotificationTopicDescriptor =
        when (topic) {
            NotificationTopic.MEDIA_REQUESTS_PENDING ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.REQUESTS,
                    group = NotificationTopicGroup.ALERTS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.MEDIA_REQUESTS,
                )

            NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.REQUESTS,
                    group = NotificationTopicGroup.ALERTS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.MEDIA_REQUESTS,
                )

            NotificationTopic.MEDIA_REQUESTS_FAILED ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.REQUESTS,
                    group = NotificationTopicGroup.ALERTS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.MEDIA_REQUESTS,
                )

            NotificationTopic.MEDIA_REQUESTS_AVAILABLE ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.REQUESTS,
                    group = NotificationTopicGroup.ALERTS,
                    audience = NotificationAudience.ALL_USERS,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.MEDIA_REQUESTS,
                )

            NotificationTopic.MEDIA_ISSUES_REPORTED ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.ISSUES,
                    group = NotificationTopicGroup.ALERTS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.REPORTED_ISSUES,
                )

            NotificationTopic.SCHEDULED_TASKS_FAILED ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.TASKS,
                    group = NotificationTopicGroup.ALERTS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.NONE,
                )

            NotificationTopic.BACKUPS_FAILED ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.BACKUPS,
                    group = NotificationTopicGroup.ALERTS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.SQLITE_BACKUPS,
                )

            NotificationTopic.IMPORTS_AND_RECONCILE ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.IMPORTS,
                    group = NotificationTopicGroup.ACTIONS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.NONE,
                )

            NotificationTopic.LIBRARY_SYNC ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.LIBRARIES,
                    group = NotificationTopicGroup.ACTIONS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.NONE,
                )

            NotificationTopic.BACKUPS_COMPLETED ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.BACKUPS,
                    group = NotificationTopicGroup.ACTIONS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.ALL_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                    capabilityGate = NotificationCapabilityGate.SQLITE_BACKUPS,
                )

            NotificationTopic.SCHEDULED_TASKS_COMPLETED ->
                NotificationTopicDescriptor(
                    topic = topic,
                    category = NotificationCategory.TASKS,
                    group = NotificationTopicGroup.ACTIONS,
                    audience = NotificationAudience.ADMIN,
                    supportedModes = NotificationDeliveryMode.IN_APP_MODES,
                    defaultMode = NotificationDeliveryMode.IN_APP,
                    capabilityGate = NotificationCapabilityGate.NONE,
                )
        }

    private fun buildDescriptor(kind: UserNotificationKind): NotificationKindDescriptor =
        when (kind) {
            UserNotificationKind.IMPORT_COMPLETED,
            UserNotificationKind.IMPORT_FAILED,
            UserNotificationKind.RECONCILE_PREVIEW_COMPLETED,
            UserNotificationKind.RECONCILE_PREVIEW_FAILED,
            UserNotificationKind.RECONCILE_APPLY_COMPLETED,
            UserNotificationKind.RECONCILE_APPLY_FAILED,
            ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.IMPORTS,
                    defaultChannels = NotificationChannel.IN_APP_AND_PUSH,
                )

            UserNotificationKind.LIBRARY_SYNC_COMPLETED ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.LIBRARIES,
                    defaultChannels = NotificationChannel.IN_APP_ONLY,
                )

            UserNotificationKind.LIBRARY_SYNC_FAILED ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.LIBRARIES,
                    defaultChannels = NotificationChannel.IN_APP_AND_PUSH,
                )

            UserNotificationKind.SCHEDULED_JOB_COMPLETED ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.TASKS,
                    defaultChannels = NotificationChannel.IN_APP_ONLY,
                )

            UserNotificationKind.SCHEDULED_JOB_FAILED ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.TASKS,
                    defaultChannels = NotificationChannel.IN_APP_AND_PUSH,
                )

            UserNotificationKind.BACKUP_CREATED,
            UserNotificationKind.BACKUP_S3_UPLOADED,
            UserNotificationKind.BACKUP_FAILED,
            ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.BACKUPS,
                    defaultChannels = NotificationChannel.IN_APP_AND_PUSH,
                )

            UserNotificationKind.BACKUP_VERIFIED ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.BACKUPS,
                    defaultChannels = NotificationChannel.IN_APP_ONLY,
                )

            UserNotificationKind.MEDIA_REQUEST_RECEIVED,
            UserNotificationKind.MEDIA_REQUEST_FAILED,
            UserNotificationKind.MEDIA_REQUEST_AVAILABLE,
            ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.REQUESTS,
                    defaultChannels = NotificationChannel.IN_APP_AND_PUSH,
                )

            UserNotificationKind.MEDIA_ISSUE_REPORTED ->
                NotificationKindDescriptor(
                    kind = kind,
                    category = NotificationCategory.ISSUES,
                    defaultChannels = NotificationChannel.IN_APP_AND_PUSH,
                )
        }
}

/** Encodes a channel set into deterministic canonical wire values in enum order. */
fun Set<NotificationChannel>.toWireValues(): List<String> =
    NotificationChannel.entries.filter { it in this }.map { it.wireValue }
