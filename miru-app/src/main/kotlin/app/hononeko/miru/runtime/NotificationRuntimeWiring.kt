package app.hononeko.miru.runtime

import app.hononeko.miru.StartupCleanupStack
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.metrics.MiruMetricsTelemetry
import app.hononeko.miru.notification.NotificationRoutingMetricsListener
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.delivery.OkHttpWebPushHttpPoster
import app.hononeko.miru.notification.engine.PolicyEnforcingNotificationEmitter
import app.hononeko.miru.notification.engine.WebPushDispatcher
import app.hononeko.miru.persistence.model.ScheduledJobRunRecord
import app.hononeko.miru.persistence.model.isNoAuth
import app.hononeko.miru.persistence.model.isUnclaimed
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.scheduler.ScheduledJobDefinition
import app.hononeko.miru.scheduler.builtin.BuiltInScheduledJobs
import app.hononeko.miru.service.AccountNotificationPreferencesService
import app.hononeko.miru.service.NotificationCapabilityContext
import app.hononeko.miru.service.NotificationPolicyService
import app.hononeko.miru.service.WebPushService
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.slf4j.LoggerFactory

private val notificationWiringLogger = LoggerFactory.getLogger("app.hononeko.miru.runtime.NotificationRuntimeWiring")

internal data class CoreNotificationComponents(
    val bus: UserNotificationBus?,
    val emitter: UserNotificationEmitter,
    val routerScope: CoroutineScope?,
    val webPushService: WebPushService?,
    val webPushDispatcher: WebPushDispatcher?,
    val webPushPosterCloseable: AutoCloseable?,
    val webPushScope: CoroutineScope?,
)

internal fun createCoreNotificationComponents(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    metricsTelemetry: MiruMetricsTelemetry?,
    cleanup: StartupCleanupStack,
): CoreNotificationComponents {
    if (!appConfig.notifications.enabled) {
        return CoreNotificationComponents(
            bus = null,
            emitter = UserNotificationEmitter.Noop,
            routerScope = null,
            webPushService = null,
            webPushDispatcher = null,
            webPushPosterCloseable = null,
            webPushScope = null,
        )
    }
    val bus = UserNotificationBus()
    val routerScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("notification-policy-router"))
            .also { cleanup.registerScope("notification-policy-router-scope", it) }
    val emitter =
        PolicyEnforcingNotificationEmitter(
            delegateBus = bus,
            policyRepository = persistenceRuntime.notificationPolicyRepository,
            preferencesRepository = persistenceRuntime.accountNotificationPreferencesRepository,
            scope = routerScope,
            metricsListener = metricsTelemetry?.notificationRoutingMetricsListener() ?: NotificationRoutingMetricsListener.Noop,
            accountRepository = persistenceRuntime.accountRepository,
        )
    val webPushService =
        WebPushService(
            repository = persistenceRuntime.webPushRepository,
            config = appConfig.webPush,
            encryptionKey = appConfig.security.encryptionKey,
            isWebPushPolicyEnabled = {
                persistenceRuntime.notificationPolicyRepository.getPolicySnapshot().map { it.webPushEnabled }
            },
        )
    // Gate worker creation on environment availability (NOT dynamic admin policy) so toggling
    // webPushEnabled in Admin -> Notifications works immediately without restarting Miru.
    val webPushScope =
        if (webPushService.isEnvironmentAvailable) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("web-push-dispatcher"))
                .also { cleanup.registerScope("web-push-scope", it) }
        } else {
            null
        }
    val ownedPoster =
        if (webPushScope != null) {
            OkHttpWebPushHttpPoster().also { cleanup.registerCloseable("web-push-http-poster", it) }
        } else {
            null
        }
    val dispatcher =
        if (webPushScope != null && ownedPoster != null) {
            WebPushDispatcher(
                notificationBus = bus,
                webPushService = webPushService,
                poster = ownedPoster,
                scope = webPushScope,
            )
        } else {
            null
        }
    return CoreNotificationComponents(
        bus = bus,
        emitter = emitter,
        routerScope = routerScope,
        webPushService = webPushService,
        webPushDispatcher = dispatcher,
        webPushPosterCloseable = ownedPoster,
        webPushScope = webPushScope,
    )
}

internal fun createNotificationAdminAndPreferenceServices(
    appConfig: AppConfig,
    persistenceRuntime: PersistenceRuntime,
    canonicalRequestSourceRegistry: CanonicalRequestSourceRegistry?,
    canonicalIssueSourceRegistry: CanonicalIssueSourceRegistry?,
    isSqliteBackupsSupported: Boolean,
    webPushService: WebPushService?,
): Pair<NotificationPolicyService?, AccountNotificationPreferencesService?> {
    if (!appConfig.notifications.enabled) {
        return null to null
    }
    val capabilityContext =
        NotificationCapabilityContext(
            canonicalRequestSourceRegistry = canonicalRequestSourceRegistry,
            mediaRequestRepository = persistenceRuntime.mediaRequestRepository,
            canonicalIssueSourceRegistry = canonicalIssueSourceRegistry,
            reportedIssueRepository = persistenceRuntime.reportedIssueRepository,
            isSqliteBackupsSupported = isSqliteBackupsSupported,
            mediaRequestsEnabled = appConfig.requests.enabled,
            reportedIssuesEnabled = appConfig.issues.enabled,
        )
    return NotificationPolicyService(
        policyRepository = persistenceRuntime.notificationPolicyRepository,
        capabilityContext = capabilityContext,
        webPushService = webPushService,
    ) to
        AccountNotificationPreferencesService(
            policyRepository = persistenceRuntime.notificationPolicyRepository,
            preferencesRepository = persistenceRuntime.accountNotificationPreferencesRepository,
            capabilityContext = capabilityContext,
            webPushService = webPushService,
        )
}

internal fun createAutomatedJobFailureNotifier(
    authAccountRepository: AuthAccountRepository,
    userNotificationEmitter: UserNotificationEmitter,
    authMode: AuthMode = AuthMode.LOCAL,
): suspend (ScheduledJobDefinition, ScheduledJobRunRecord) -> Unit =
    { definition, run ->
        val adminIds =
            authAccountRepository.findAll().fold(
                ifLeft = { err ->
                    notificationWiringLogger.warn(
                        "Failed to load accounts for automated job failure notification (job={}): {}",
                        definition.id,
                        err.message,
                    )
                    return@fold emptyList()
                },
                ifRight = { accounts ->
                    accounts
                        .asSequence()
                        .filter {
                            !it.disabled &&
                                !it.isUnclaimed() &&
                                (authMode == AuthMode.NONE || !it.isNoAuth()) &&
                                it.role.equals(MiruRole.ADMIN.name, ignoreCase = true)
                        }
                        .map { it.id }
                        .distinct()
                        .toList()
                },
            )
        if (adminIds.isNotEmpty()) {
            val isBackupJob = definition.id == BuiltInScheduledJobs.DATABASE_BACKUP
            val createdAtMs = run.finishedAtMs ?: run.startedAtMs
            for (adminId in adminIds) {
                val notification =
                    if (isBackupJob) {
                        UserNotification(
                            targetAccountId = adminId,
                            kind = UserNotificationKind.BACKUP_FAILED,
                            topic = NotificationTopic.BACKUPS_FAILED,
                            severity = UserNotificationSeverity.ERROR,
                            title = "Scheduled backup failed",
                            detail = run.errorDetail ?: "Automatic database backup failed.",
                            dedupeKey = "admin:backup:scheduled:${run.id}",
                            inlineScope = "admin:backups",
                            actionHref = "/admin#backups",
                            actionLabel = "View backups",
                            createdAtMs = createdAtMs,
                        )
                    } else {
                        UserNotification(
                            targetAccountId = adminId,
                            kind = UserNotificationKind.SCHEDULED_JOB_FAILED,
                            topic = NotificationTopic.SCHEDULED_TASKS_FAILED,
                            severity = UserNotificationSeverity.ERROR,
                            title = "${definition.name} failed",
                            detail = run.errorDetail ?: "Scheduled task failed.",
                            dedupeKey = "admin:job:${run.jobId}:${run.id}",
                            inlineScope = "admin:tasks",
                            actionHref = "/admin#tasks",
                            actionLabel = "View tasks",
                            createdAtMs = createdAtMs,
                        )
                    }
                userNotificationEmitter.emit(notification)
            }
        }
    }
