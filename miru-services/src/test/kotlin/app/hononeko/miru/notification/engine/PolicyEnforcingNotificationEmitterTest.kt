package app.hononeko.miru.notification.engine

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.notification.NotificationChannel
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationRoutingMetricsListener
import app.hononeko.miru.notification.NotificationRoutingOutcome
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.notification.UserNotification
import app.hononeko.miru.notification.UserNotificationBus
import app.hononeko.miru.notification.UserNotificationKind
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.persistence.model.AccountNotificationPreferencesSnapshot
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import app.hononeko.miru.persistence.repository.AccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

class PolicyEnforcingNotificationEmitterTest :
    FunSpec({
        fun notif(
            accountId: String = "acc-1",
            kind: UserNotificationKind = UserNotificationKind.LIBRARY_SYNC_FAILED,
            topic: NotificationTopic = NotificationTopic.LIBRARY_SYNC,
            title: String = "Sync failed",
            channels: Set<NotificationChannel> = NotificationChannel.IN_APP_AND_PUSH,
        ): UserNotification =
            UserNotification(
                targetAccountId = accountId,
                kind = kind,
                topic = topic,
                severity = UserNotificationSeverity.ERROR,
                title = title,
                createdAtMs = 1_000L,
                channels = channels,
            )

        test("delivers permitted channels, suppresses policy/preference blocks, and fails closed on DB errors") {
            var policyResult: Either<MiruError.PersistenceError, NotificationPolicySnapshot> =
                NotificationPolicySnapshot(
                    topicModes =
                        mapOf(
                            NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED to NotificationDeliveryMode.OFF,
                            NotificationTopic.LIBRARY_SYNC to NotificationDeliveryMode.IN_APP,
                        ),
                ).right()
            var prefsResult: Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> =
                AccountNotificationPreferencesSnapshot(
                    topicModes =
                        mapOf(
                            NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF,
                        ),
                ).right()

            val policyRepo =
                object : NotificationPolicyRepository {
                    override suspend fun getPolicySnapshot() = policyResult

                    override suspend fun updatePolicy(
                        webPushEnabled: Boolean?,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun resetPolicy() = error("unused")
                }
            val prefsRepo =
                object : AccountNotificationPreferencesRepository {
                    override suspend fun getPreferences(accountId: String) = prefsResult

                    override suspend fun updatePreferences(
                        accountId: String,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun deleteAllForAccount(accountId: String) = error("unused")
                }

            val bus = UserNotificationBus(clock = { 1_000L })
            val outcomes = CopyOnWriteArrayList<Pair<NotificationTopic, NotificationRoutingOutcome>>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val emitter =
                PolicyEnforcingNotificationEmitter(
                    delegateBus = bus,
                    policyRepository = policyRepo,
                    preferencesRepository = prefsRepo,
                    scope = scope,
                    metricsListener = NotificationRoutingMetricsListener { topic, outcome -> outcomes += topic to outcome },
                )
            val delivered = CopyOnWriteArrayList<UserNotification>()
            val collector = scope.launch { bus.events.collect { delivered += it } }

            try {
                emitter.start()
                // 1. Pre-sanitize rejects blank account/title/empty channels
                emitter.emit(notif(accountId = "   "))
                emitter.emit(notif(title = "   "))
                emitter.emit(notif(channels = emptySet()))

                // 2. Policy clamps IN_APP_AND_PUSH to IN_APP
                emitter.processNotification(notif(topic = NotificationTopic.LIBRARY_SYNC))
                // 3. Policy OFF suppresses
                emitter.processNotification(
                    notif(
                        kind = UserNotificationKind.MEDIA_REQUEST_RECEIVED,
                        topic = NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED,
                    ),
                )
                // 4. User preference OFF suppresses
                emitter.processNotification(
                    notif(
                        kind = UserNotificationKind.MEDIA_REQUEST_AVAILABLE,
                        topic = NotificationTopic.MEDIA_REQUESTS_AVAILABLE,
                    ),
                )

                // 5. DB policy read Left fails closed
                policyResult = MiruError.PersistenceError("read", "db down").left()
                emitter.processNotification(notif(topic = NotificationTopic.BACKUPS_FAILED))

                // 6. DB prefs read Left fails closed
                policyResult = NotificationPolicySnapshot().right()
                prefsResult = MiruError.PersistenceError("read", "db down").left()
                emitter.processNotification(notif(topic = NotificationTopic.IMPORTS_AND_RECONCILE))

                // 7. Stop drains buffered items cleanly and allows restart
                prefsResult = AccountNotificationPreferencesSnapshot().right()
                emitter.emit(notif(topic = NotificationTopic.BACKUPS_COMPLETED, title = "Backup done"))
                emitter.stop()

                // Verify queued item was drained into bus replay buffer
                val replayed = bus.recentForAccount("acc-1", "deadbeef-0")
                replayed.map { it.topic } shouldContainExactly listOf(NotificationTopic.LIBRARY_SYNC, NotificationTopic.BACKUPS_COMPLETED)
                replayed.first().channels shouldBe NotificationChannel.IN_APP_ONLY

                outcomes shouldContainExactly
                    listOf(
                        NotificationTopic.LIBRARY_SYNC to NotificationRoutingOutcome.DELIVERED,
                        NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED to NotificationRoutingOutcome.SUPPRESSED_POLICY,
                        NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationRoutingOutcome.SUPPRESSED_PREFERENCE,
                        NotificationTopic.BACKUPS_FAILED to NotificationRoutingOutcome.DROPPED_ERROR,
                        NotificationTopic.IMPORTS_AND_RECONCILE to NotificationRoutingOutcome.DROPPED_ERROR,
                        NotificationTopic.BACKUPS_COMPLETED to NotificationRoutingOutcome.DELIVERED,
                    )

                // Restart works after stop
                emitter.start()
                emitter.emit(notif(topic = NotificationTopic.LIBRARY_SYNC, title = "After restart"))
                emitter.stop()
                bus.recentForAccount("acc-1", "deadbeef-0") shouldHaveSize 3
            } finally {
                collector.cancel()
                scope.cancel()
            }
        }

        test("records DROPPED_OVERFLOW when bounded queue overflows and drains throwing repos fail-closed") {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val policyRepo =
                object : NotificationPolicyRepository {
                    override suspend fun getPolicySnapshot(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> {
                        gate.await()
                        throw IllegalStateException("boom")
                    }

                    override suspend fun updatePolicy(
                        webPushEnabled: Boolean?,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun resetPolicy() = error("unused")
                }
            val prefsRepo =
                object : AccountNotificationPreferencesRepository {
                    override suspend fun getPreferences(accountId: String) = AccountNotificationPreferencesSnapshot().right()

                    override suspend fun updatePreferences(
                        accountId: String,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun deleteAllForAccount(accountId: String) = error("unused")
                }

            val bus = UserNotificationBus()
            val outcomes = CopyOnWriteArrayList<NotificationRoutingOutcome>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val emitter =
                PolicyEnforcingNotificationEmitter(
                    delegateBus = bus,
                    policyRepository = policyRepo,
                    preferencesRepository = prefsRepo,
                    scope = scope,
                    metricsListener = NotificationRoutingMetricsListener { _, outcome -> outcomes += outcome },
                    queueCapacity = 2,
                )

            try {
                emitter.start()
                repeat(5) { idx ->
                    emitter.emit(notif(title = "Burst $idx"))
                }
                delay(20L)
                gate.complete(Unit)
                emitter.stop()
                outcomes shouldContain NotificationRoutingOutcome.DROPPED_OVERFLOW
                outcomes shouldContain NotificationRoutingOutcome.DROPPED_ERROR
                bus.recentForAccount("acc-1", "deadbeef-0").shouldBeEmpty()
            } finally {
                gate.complete(Unit)
                scope.cancel()
            }
        }

        test("emit before start and after stop is a safe no-op with no overflow or stale flush") {
            val policyRepo =
                object : NotificationPolicyRepository {
                    override suspend fun getPolicySnapshot() = NotificationPolicySnapshot().right()

                    override suspend fun updatePolicy(
                        webPushEnabled: Boolean?,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun resetPolicy() = error("unused")
                }
            val prefsRepo =
                object : AccountNotificationPreferencesRepository {
                    override suspend fun getPreferences(accountId: String) = AccountNotificationPreferencesSnapshot().right()

                    override suspend fun updatePreferences(
                        accountId: String,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun deleteAllForAccount(accountId: String) = error("unused")
                }
            val bus = UserNotificationBus(clock = { 1_000L })
            val outcomes = CopyOnWriteArrayList<NotificationRoutingOutcome>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val emitter =
                PolicyEnforcingNotificationEmitter(
                    delegateBus = bus,
                    policyRepository = policyRepo,
                    preferencesRepository = prefsRepo,
                    scope = scope,
                    metricsListener = NotificationRoutingMetricsListener { _, outcome -> outcomes += outcome },
                    queueCapacity = 2,
                )

            try {
                repeat(10) { idx ->
                    emitter.emit(notif(title = "Follower pre-start $idx"))
                }
                outcomes.shouldBeEmpty()

                emitter.start()
                emitter.stop()
                bus.recentForAccount("acc-1", "deadbeef-0").shouldBeEmpty()
                outcomes.shouldBeEmpty()

                repeat(10) { idx ->
                    emitter.emit(notif(title = "Post-stop $idx"))
                }
                outcomes.shouldBeEmpty()

                emitter.start()
                emitter.emit(notif(title = "Fresh after restart"))
                emitter.stop()
                bus.recentForAccount("acc-1", "deadbeef-0").map { it.title } shouldContainExactly listOf("Fresh after restart")
                outcomes shouldContainExactly listOf(NotificationRoutingOutcome.DELIVERED)
            } finally {
                scope.cancel()
            }
        }

        test("suppresses in-flight admin-audience notifications when account was demoted to USER") {
            val policyRepo =
                object : NotificationPolicyRepository {
                    override suspend fun getPolicySnapshot() = NotificationPolicySnapshot().right()

                    override suspend fun updatePolicy(
                        webPushEnabled: Boolean?,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun resetPolicy() = error("unused")
                }
            val prefsRepo =
                object : AccountNotificationPreferencesRepository {
                    override suspend fun getPreferences(accountId: String) = AccountNotificationPreferencesSnapshot().right()

                    override suspend fun updatePreferences(
                        accountId: String,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
                        updatedAtMs: Long,
                    ) = error("unused")

                    override suspend fun deleteAllForAccount(accountId: String) = error("unused")
                }
            val demotedUser =
                app.hononeko.miru.persistence.model.AuthAccountRecord(
                    id = "acc-demoted",
                    username = "former-admin",
                    usernameNormalized = "former-admin",
                    passwordHash = "hash",
                    role = "USER",
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            val accountRepo =
                io.mockk.mockk<app.hononeko.miru.persistence.repository.AuthAccountRepository>(relaxed = true).also {
                    io.mockk.coEvery { it.findById("acc-demoted") } returns demotedUser.right()
                }
            val bus = UserNotificationBus(clock = { 1_000L })
            val outcomes = CopyOnWriteArrayList<NotificationRoutingOutcome>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val emitter =
                PolicyEnforcingNotificationEmitter(
                    delegateBus = bus,
                    policyRepository = policyRepo,
                    preferencesRepository = prefsRepo,
                    scope = scope,
                    metricsListener = NotificationRoutingMetricsListener { _, outcome -> outcomes += outcome },
                    accountRepository = accountRepo,
                )
            try {
                emitter.processNotification(
                    notif(
                        accountId = "acc-demoted",
                        topic = NotificationTopic.IMPORTS_AND_RECONCILE,
                        title = "Import completed",
                    ),
                )
                bus.recentForAccount("acc-demoted", "deadbeef-0").shouldBeEmpty()
                outcomes shouldContainExactly listOf(NotificationRoutingOutcome.SUPPRESSED_POLICY)
            } finally {
                scope.cancel()
            }
        }
    })
