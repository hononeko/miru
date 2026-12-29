package app.hononeko.miru.notification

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

/**
 * Single source of truth mapping each [UserNotificationKind] to its category and default
 * delivery channels. Backed by a compile-time exhaustive `when` over [UserNotificationKind]
 * so adding a new notification kind without declaring its delivery policy fails compilation.
 */
object NotificationCatalog {
    private val descriptors: Map<UserNotificationKind, NotificationKindDescriptor> =
        EnumMap<UserNotificationKind, NotificationKindDescriptor>(UserNotificationKind::class.java).apply {
            for (kind in UserNotificationKind.entries) {
                put(kind, buildDescriptor(kind))
            }
        }

    fun descriptorFor(kind: UserNotificationKind): NotificationKindDescriptor =
        descriptors.getValue(kind)

    fun defaultChannelsFor(kind: UserNotificationKind): Set<NotificationChannel> =
        descriptorFor(kind).defaultChannels

    fun allDescriptors(): List<NotificationKindDescriptor> =
        UserNotificationKind.entries.map(::descriptorFor)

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
