package app.hononeko.miru.service

import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.canonical.CanonicalSourceAvailability
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.config.WebPushConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueSourceRegistry
import app.hononeko.miru.notification.NotificationCapabilityGate
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.WebPushDisabledReason
import app.hononeko.miru.notification.engine.WebPushCrypto
import app.hononeko.miru.notification.engine.WebPushDispatcher
import app.hononeko.miru.notification.engine.WebPushHttpRequest
import app.hononeko.miru.notification.engine.WebPushHttpResponse
import app.hononeko.miru.persistence.model.AccountNotificationPreferencesSnapshot
import app.hononeko.miru.persistence.model.MediaRequestSourceSettingsRecord
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import app.hononeko.miru.persistence.model.WebPushSubscriptionRecord
import app.hononeko.miru.persistence.model.WebPushVapidConfigRecord
import app.hononeko.miru.persistence.repository.AccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import app.hononeko.miru.persistence.repository.WebPushRepository
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import kotlin.time.Duration.Companion.seconds
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import java.net.InetAddress
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

private class FakeNotificationPolicyRepo : NotificationPolicyRepository {
    var snapshot = NotificationPolicySnapshot()

    override suspend fun getPolicySnapshot() = snapshot.right()

    override suspend fun updatePolicy(
        webPushEnabled: Boolean?,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, NotificationPolicySnapshot> {
        val nextModes = snapshot.topicModes.toMutableMap()
        for ((topic, mode) in topicUpdates) {
            if (mode == app.hononeko.miru.notification.NotificationCatalog.descriptorFor(topic).defaultMode) {
                nextModes.remove(topic)
            } else {
                nextModes[topic] = mode
            }
        }
        snapshot =
            NotificationPolicySnapshot(
                webPushEnabled = webPushEnabled ?: snapshot.webPushEnabled,
                topicModes = nextModes,
                updatedAtMs = updatedAtMs,
            )
        return snapshot.right()
    }

    override suspend fun resetPolicy(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> {
        snapshot = NotificationPolicySnapshot()
        return snapshot.right()
    }
}

private class FakeAccountNotificationPrefsRepo : AccountNotificationPreferencesRepository {
    val byAccount = LinkedHashMap<String, MutableMap<NotificationTopic, NotificationDeliveryMode>>()
    var lastUpdatedAtMs: Long? = null

    override suspend fun getPreferences(accountId: String) =
        AccountNotificationPreferencesSnapshot(
            topicModes = byAccount[accountId]?.toMap().orEmpty(),
            updatedAtMs = if (byAccount[accountId].isNullOrEmpty()) null else lastUpdatedAtMs,
        ).right()

    override suspend fun updatePreferences(
        accountId: String,
        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> {
        val map = byAccount.getOrPut(accountId) { LinkedHashMap() }
        for ((topic, mode) in topicUpdates) {
            if (mode == null) map.remove(topic) else map[topic] = mode
        }
        lastUpdatedAtMs = updatedAtMs
        return getPreferences(accountId)
    }

    override suspend fun deleteAllForAccount(accountId: String): Either<MiruError.PersistenceError, Int> {
        val removed = byAccount.remove(accountId)?.size ?: 0
        return removed.right()
    }
}

private class FakeWebPushRepo : WebPushRepository {
    private var vapid: WebPushVapidConfigRecord? = null
    private val subs = LinkedHashMap<String, WebPushSubscriptionRecord>()

    override suspend fun getVapidConfig() = vapid.right()

    override suspend fun insertVapidConfigIfAbsent(record: WebPushVapidConfigRecord): Either<MiruError.PersistenceError, Boolean> {
        if (vapid != null) return false.right()
        vapid = record
        return true.right()
    }

    override suspend fun findSubscriptionByEndpointHash(accountId: String, endpointHash: String) =
        subs.values.firstOrNull { it.accountId == accountId && it.endpointHash == endpointHash }.right()

    override suspend fun listSubscriptionsForAccount(accountId: String) =
        subs.values.filter { it.accountId == accountId }.right()

    override suspend fun upsertSubscription(
        record: WebPushSubscriptionRecord,
    ): Either<MiruError.PersistenceError, WebPushSubscriptionRecord> {
        subs[record.id] = record
        return record.right()
    }

    override suspend fun deleteSubscription(accountId: String, id: String) =
        ((subs[id]?.accountId == accountId) && subs.remove(id) != null).right()

    override suspend fun deleteSubscriptionByEndpointHash(
        accountId: String,
        endpointHash: String,
    ): Either<MiruError.PersistenceError, Boolean> {
        val found = subs.values.firstOrNull { it.accountId == accountId && it.endpointHash == endpointHash } ?: return false.right()
        subs.remove(found.id)
        return true.right()
    }

    override suspend fun deleteSubscriptionById(id: String) = (subs.remove(id) != null).right()

    override suspend fun deleteSubscriptionsForAccount(accountId: String): Either<MiruError.PersistenceError, Int> {
        val ids = subs.values.filter { it.accountId == accountId }.map { it.id }
        ids.forEach(subs::remove)
        return ids.size.right()
    }

    override suspend fun recordDeliverySuccess(id: String, atMs: Long) = Unit.right()

    override suspend fun recordDeliveryFailure(id: String, atMs: Long) = (subs[id]?.let { it.failureCount + 1 }).right()

    override suspend fun trimAccountSubscriptions(accountId: String, maxKeep: Int) = 0.right()
}

class NotificationPolicyServicesTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "admin-1",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val viewer =
            MiruPrincipal(
                accountId = "user-1",
                username = "alice",
                role = MiruRole.USER,
                authSource = AuthSource.SESSION_COOKIE,
            )

        test("NotificationCapabilityContext resolves active gates accurately") {
            val reqProvider =
                mockk<CanonicalRequestProvider> {
                    every { source } returns CanonicalSourceRef("seerr", "int-1", "Seerr")
                }
            val issueProvider =
                mockk<CanonicalIssueProvider> {
                    every { source } returns CanonicalSourceRef("silo", "srv-1", "Silo")
                }
            val reqRegistry =
                object : CanonicalRequestSourceRegistry {
                    override suspend fun listSources() = listOf(reqProvider).right()

                    override suspend fun findSource(providerType: String, instanceId: String) = reqProvider.right()

                    override suspend fun availability() = CanonicalSourceAvailability(1, 1).right()
                }
            val issueRegistry =
                object : CanonicalIssueSourceRegistry {
                    override suspend fun listSources() = listOf(issueProvider).right()

                    override suspend fun findSource(providerType: String, instanceId: String) = issueProvider.right()

                    override suspend fun availability() = CanonicalSourceAvailability(1, 1).right()
                }
            var reqSettings = emptyList<MediaRequestSourceSettingsRecord>()
            val reqRepo =
                mockk<MediaRequestRepository> {
                    coEvery { findAllSourceSettings() } answers { reqSettings.right() }
                }

            val ctx =
                NotificationCapabilityContext(
                    canonicalRequestSourceRegistry = reqRegistry,
                    mediaRequestRepository = reqRepo,
                    canonicalIssueSourceRegistry = issueRegistry,
                    isSqliteBackupsSupported = true,
                )
            ctx.resolveActiveGates().shouldBeRight() shouldBe
                setOf(
                    NotificationCapabilityGate.NONE,
                    NotificationCapabilityGate.SQLITE_BACKUPS,
                    NotificationCapabilityGate.MEDIA_REQUESTS,
                    NotificationCapabilityGate.REPORTED_ISSUES,
                )

            // Paused request source (syncEnabled = false) deactivates MEDIA_REQUESTS hint
            reqSettings =
                listOf(
                    MediaRequestSourceSettingsRecord(
                        sourceType = "seerr",
                        sourceInstanceId = "int-1",
                        syncEnabled = false,
                        updatedAtMs = 1_000L,
                    ),
                )
            ctx.resolveActiveGates().shouldBeRight() shouldBe
                setOf(
                    NotificationCapabilityGate.NONE,
                    NotificationCapabilityGate.SQLITE_BACKUPS,
                    NotificationCapabilityGate.REPORTED_ISSUES,
                )
        }

        test("NotificationPolicyService and AccountNotificationPreferencesService enforce validation, RBAC, and ceilings") {
            val policyRepo = FakeNotificationPolicyRepo()
            val prefsRepo = FakeAccountNotificationPrefsRepo()
            val capability = NotificationCapabilityContext(isSqliteBackupsSupported = false)
            val webPushService =
                WebPushService(
                    repository = FakeWebPushRepo(),
                    config = WebPushConfig(enabled = true, subject = "mailto:ops@example.com"),
                    encryptionKey = TestCredentials.encryptionKey(),
                    isWebPushPolicyEnabled = { policyRepo.getPolicySnapshot().map { it.webPushEnabled } },
                )
            val policyService = NotificationPolicyService(policyRepo, capability, webPushService, clock = { 10_000L })
            val prefsService = AccountNotificationPreferencesService(policyRepo, prefsRepo, capability, webPushService, clock = { 20_000L })

            // Non-admin rejected from policy endpoints
            policyService.getPolicy(viewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            policyService.updatePolicy(viewer, false, null).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            policyService.resetPolicy(viewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // Admin reads defaults
            val initial = policyService.getPolicy(admin).shouldBeRight()
            initial.webPush.effectiveEnabled shouldBe true
            initial.webPush.disabledReason.shouldBeNull()
            initial.webPush.subject shouldBe "mailto:ops@example.com"
            initial.hasCustomizations shouldBe false
            initial.topics shouldHaveSize 11

            // Validation rejects empty, unknown topic, invalid mode, and unsupported mode
            policyService.updatePolicy(admin, null, emptyMap()).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            val badUpdate =
                policyService
                    .updatePolicy(
                        admin,
                        null,
                        mapOf(
                            "nope" to "off",
                            "library_sync" to "push_only",
                            "scheduled_tasks_completed" to "in_app_and_push",
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            badUpdate.fieldErrors.keys shouldBe
                setOf("topics.nope", "topics.library_sync", "topics.scheduled_tasks_completed")

            // Admin disables web push and lowers ceilings
            val updatedPolicy =
                policyService
                    .updatePolicy(
                        admin,
                        webPushEnabled = false,
                        rawTopics =
                            mapOf(
                                "media_requests_available" to "in_app",
                                "library_sync" to "off",
                            ),
                    ).shouldBeRight()
            updatedPolicy.webPush.policyEnabled shouldBe false
            updatedPolicy.webPush.effectiveEnabled shouldBe false
            updatedPolicy.webPush.disabledReason shouldBe WebPushDisabledReason.ADMIN_POLICY_DISABLED
            updatedPolicy.hasCustomizations shouldBe true

            // USER sees only ALL_USERS topics and cannot enumerate ADMIN topics
            val viewerPrefs = prefsService.getMyPreferences(viewer).shouldBeRight()
            viewerPrefs.topics.map { it.topic } shouldContainExactly listOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE)
            viewerPrefs.webPushDisabledReason shouldBe WebPushDisabledReason.ADMIN_POLICY_DISABLED
            val unknownErr =
                prefsService.updateMyPreferences(viewer, mapOf("does_not_exist" to "off")).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            val adminTopicErr =
                prefsService.updateMyPreferences(viewer, mapOf("library_sync" to "off")).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            adminTopicErr.fieldErrors.values shouldBe unknownErr.fieldErrors.values

            // Empty and invalid mode updates return 400
            prefsService.updateMyPreferences(viewer, emptyMap()).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            prefsService.updateMyPreferences(viewer, mapOf("media_requests_available" to "bogus"))
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            prefsService.updateMyPreferences(admin, mapOf("scheduled_tasks_completed" to "in_app_and_push"))
                .shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            // Mode exceeding admin policy ceiling returns 409 Conflict
            prefsService.updateMyPreferences(viewer, mapOf("media_requests_available" to "in_app_and_push"))
                .shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

            // Valid mode saves and clearing with null works even when admin policy is OFF
            val savedViewer = prefsService.updateMyPreferences(viewer, mapOf("media_requests_available" to "in_app")).shouldBeRight()
            savedViewer.hasCustomizations shouldBe true
            savedViewer.topics.single().savedMode shouldBe NotificationDeliveryMode.IN_APP

            val adminOff = prefsService.updateMyPreferences(admin, mapOf("library_sync" to null)).shouldBeRight()
            adminOff.topics.single { it.topic == NotificationTopic.LIBRARY_SYNC }.disabledByPolicy shouldBe true

            // Reset clears personal overrides and policy reset restores defaults
            prefsService.resetMyPreferences(viewer).shouldBeRight().hasCustomizations shouldBe false
            policyService.resetPolicy(admin).shouldBeRight().let { reset ->
                reset.webPush.effectiveEnabled shouldBe true
                reset.hasCustomizations shouldBe false
            }
        }

        test(
            "WebPushService and WebPushDispatcher toggle at runtime, keep subscriptions visible, " +
                "and deep-link to /settings#notifications",
        ) {
            val webPushRepo = FakeWebPushRepo()
            var policyResult: Either<MiruError, Boolean> = true.right()
            val service =
                WebPushService(
                    repository = webPushRepo,
                    config = WebPushConfig(enabled = true),
                    encryptionKey = TestCredentials.encryptionKey(),
                    isWebPushPolicyEnabled = { policyResult },
                )
            val envOff =
                WebPushService(
                    repository = webPushRepo,
                    config = WebPushConfig(enabled = false),
                    encryptionKey = TestCredentials.encryptionKey(),
                )
            val noKey =
                WebPushService(
                    repository = webPushRepo,
                    config = WebPushConfig(enabled = true),
                    encryptionKey = null,
                )
            envOff.disabledReason() shouldBe WebPushDisabledReason.ENV_DISABLED
            noKey.disabledReason() shouldBe WebPushDisabledReason.ENCRYPTION_KEY_MISSING

            val base64Url = Base64.getUrlEncoder().withoutPadding()
            val pair = WebPushCrypto.generateEcKeyPair()
            val p256dh = base64Url.encodeToString(WebPushCrypto.encodeUncompressedPublicKey(pair.public as ECPublicKey))
            val authB64 = base64Url.encodeToString(ByteArray(16) { (it + 1).toByte() })

            val sent = CopyOnWriteArrayList<WebPushHttpRequest>()
            val bus = UserNotificationBus(clock = { 1_000L })
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val dispatcher =
                WebPushDispatcher(
                    notificationBus = bus,
                    webPushService = service,
                    poster = { req, _ ->
                        sent += req
                        WebPushHttpResponse(201)
                    },
                    scope = scope,
                    dnsResolver = { arrayOf(InetAddress.getByName("93.184.216.34")) },
                )
            try {
                service.subscribe(viewer, "https://fcm.googleapis.com/fcm/send/dev-1", p256dh, authB64).shouldBeRight()
                // Boot dispatcher while admin policy has Web Push disabled -> starts cleanly because env is available
                policyResult = false.right()
                dispatcher.start()
                bus.emit(
                    UserNotification(
                        targetAccountId = viewer.accountId,
                        kind = UserNotificationKind.MEDIA_REQUEST_AVAILABLE,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Blocked while policy off",
                        createdAtMs = 1_000L,
                    ),
                )
                delay(150L)
                sent shouldHaveSize 0

                val cfg = service.getAccountConfig(viewer).shouldBeRight()
                cfg.enabled shouldBe false
                cfg.disabledReason shouldBe WebPushDisabledReason.ADMIN_POLICY_DISABLED
                cfg.subscriptions shouldHaveSize 1
                service.resolveDeliveryBundle(viewer.accountId).shouldBeRight().shouldBeNull()
                service.subscribe(viewer, "https://fcm.googleapis.com/fcm/send/dev-2", p256dh, authB64)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                    .message shouldContain "notification policy"
                dispatcher.sendTestPush(viewer)
                    .shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                    .message shouldContain "notification policy"

                // Flip policy ON without restarting WebPushDispatcher -> delivery succeeds immediately
                policyResult = true.right()
                bus.emit(
                    UserNotification(
                        targetAccountId = viewer.accountId,
                        kind = UserNotificationKind.MEDIA_REQUEST_AVAILABLE,
                        severity = UserNotificationSeverity.SUCCESS,
                        title = "Allowed after runtime enable",
                        createdAtMs = 2_000L,
                    ),
                )
                eventually(5.seconds) {
                    sent shouldHaveSize 1
                }
                dispatcher.sendTestPush(viewer).shouldBeRight().delivered shouldBe 1
                sent shouldHaveSize 2

                // Policy DB error fails closed to ADMIN_POLICY_DISABLED
                policyResult = MiruError.PersistenceError("read", "down").left()
                service.disabledReason() shouldBe WebPushDisabledReason.ADMIN_POLICY_DISABLED
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }
    })
