package app.hononeko.miru.notification

import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.AccountNotificationPreferenceRecord
import app.hononeko.miru.persistence.model.AccountNotificationPreferencesSnapshot
import app.hononeko.miru.persistence.model.NotificationPolicySettingsRecord
import app.hononeko.miru.persistence.model.NotificationPolicySnapshot
import app.hononeko.miru.persistence.model.NotificationTopicPolicyRecord
import app.hononeko.miru.persistence.repository.AccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.CachingAccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.CachingNotificationPolicyRepository
import app.hononeko.miru.persistence.repository.NotificationPolicyRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class NotificationDeliveryPolicyEvaluatorTest :
    FunSpec({
        test("NotificationCatalog maps all 11 topics and all 18 kinds exhaustively with exact wire values") {
            val allTopics = NotificationCatalog.allTopicDescriptors()
            allTopics shouldHaveSize 11
            NotificationTopic.entries.map { it.wireValue } shouldContainExactly
                listOf(
                    "media_requests_pending",
                    "media_requests_auto_approved",
                    "media_requests_failed",
                    "media_requests_available",
                    "media_issues_reported",
                    "scheduled_tasks_failed",
                    "backups_failed",
                    "imports_and_reconcile",
                    "library_sync",
                    "backups_completed",
                    "scheduled_tasks_completed",
                )

            // Every UserNotificationKind resolves to a valid descriptor
            UserNotificationKind.entries.forEach { kind ->
                val topic = NotificationCatalog.defaultTopicFor(kind)
                NotificationCatalog.descriptorFor(topic).topic shouldBe topic
            }

            // Role visibility
            val availableDesc = NotificationCatalog.descriptorFor(NotificationTopic.MEDIA_REQUESTS_AVAILABLE)
            availableDesc.audience shouldBe NotificationAudience.ALL_USERS
            availableDesc.isVisibleTo(MiruRole.USER) shouldBe true
            availableDesc.isVisibleTo(MiruRole.ADMIN) shouldBe true

            NotificationCatalog
                .allTopicDescriptors()
                .filter { it.topic != NotificationTopic.MEDIA_REQUESTS_AVAILABLE }
                .forEach { descriptor ->
                    descriptor.audience shouldBe NotificationAudience.ADMIN
                    descriptor.isVisibleTo(MiruRole.USER) shouldBe false
                    descriptor.isVisibleTo(MiruRole.ADMIN) shouldBe true
                }

            // Scheduled task completions exclude push
            NotificationCatalog.descriptorFor(NotificationTopic.SCHEDULED_TASKS_COMPLETED).let { descriptor ->
                descriptor.supportedModes shouldContainExactly
                    listOf(NotificationDeliveryMode.OFF, NotificationDeliveryMode.IN_APP)
                descriptor.defaultMode shouldBe NotificationDeliveryMode.IN_APP
                descriptor.maxSupportedMode shouldBe NotificationDeliveryMode.IN_APP
            }

            // Wire & storage parsing
            NotificationDeliveryMode.fromWireValue("in_app_and_push") shouldBe NotificationDeliveryMode.IN_APP_AND_PUSH
            NotificationDeliveryMode.fromWireValue("IN_APP").shouldBeNull()
            NotificationDeliveryMode.fromWireValue(" ").shouldBeNull()
            NotificationDeliveryMode.fromStorageValue("IN_APP") shouldBe NotificationDeliveryMode.IN_APP
            NotificationDeliveryMode.fromStorageValue("in_app").shouldBeNull()
            NotificationCatalog.topicByWireValue("library_sync") shouldBe NotificationTopic.LIBRARY_SYNC
            NotificationCatalog.topicByWireValue("unknown_topic").shouldBeNull()
            NotificationTopic.fromStorageValue("LIBRARY_SYNC") shouldBe NotificationTopic.LIBRARY_SYNC
            NotificationTopic.fromStorageValue("FUTURE_TOPIC").shouldBeNull()
            WebPushDisabledReason.entries.map { it.wireValue } shouldContainExactly
                listOf("env_disabled", "encryption_key_missing", "admin_policy_disabled")
        }

        test("evaluates monotonic clamping, non-destructive ceiling changes, producer narrowing, and outcomes") {
            val libraryDesc = NotificationCatalog.descriptorFor(NotificationTopic.LIBRARY_SYNC)
            val taskDoneDesc = NotificationCatalog.descriptorFor(NotificationTopic.SCHEDULED_TASKS_COMPLETED)

            // Default policy allows IN_APP_AND_PUSH on library_sync, but producer IN_APP_ONLY is never escalated
            val defaultPolicy = NotificationPolicySnapshot()
            NotificationDeliveryPolicyEvaluator.evaluate(
                descriptor = libraryDesc,
                policy = defaultPolicy,
                savedUserMode = null,
                requestedChannels = NotificationChannel.IN_APP_ONLY,
            ).let { eval ->
                eval.policyMode shouldBe NotificationDeliveryMode.IN_APP_AND_PUSH
                eval.effectiveMode shouldBe NotificationDeliveryMode.IN_APP_AND_PUSH
                eval.effectiveChannels shouldBe NotificationChannel.IN_APP_ONLY
                eval.clampedByPolicy shouldBe false
                eval.disabledByPolicy shouldBe false
                eval.outcome shouldBe NotificationRoutingOutcome.DELIVERED
            }

            // Corrupt DB policy above supported max is clamped down to descriptor.maxSupportedMode
            NotificationDeliveryPolicyEvaluator.resolvePolicyMode(
                descriptor = taskDoneDesc,
                policy =
                    NotificationPolicySnapshot(
                        topicModes =
                            mapOf(
                                NotificationTopic.SCHEDULED_TASKS_COMPLETED to NotificationDeliveryMode.IN_APP_AND_PUSH,
                            ),
                    ),
            ) shouldBe NotificationDeliveryMode.IN_APP

            // Admin lowers ceiling to IN_APP while user saved IN_APP_AND_PUSH -> clamped non-destructively
            val inAppPolicy =
                NotificationPolicySnapshot(topicModes = mapOf(NotificationTopic.LIBRARY_SYNC to NotificationDeliveryMode.IN_APP))
            NotificationDeliveryPolicyEvaluator.evaluate(
                descriptor = libraryDesc,
                policy = inAppPolicy,
                savedUserMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                requestedChannels = NotificationChannel.IN_APP_AND_PUSH,
            ).let { eval ->
                eval.effectiveMode shouldBe NotificationDeliveryMode.IN_APP
                eval.effectiveChannels shouldBe NotificationChannel.IN_APP_ONLY
                eval.clampedByPolicy shouldBe true
                eval.disabledByPolicy shouldBe false
                eval.outcome shouldBe NotificationRoutingOutcome.DELIVERED
            }

            // Admin ceiling IN_APP suppresses BROWSER_PUSH-only request -> SUPPRESSED_POLICY
            NotificationDeliveryPolicyEvaluator.evaluate(
                descriptor = libraryDesc,
                policy = inAppPolicy,
                savedUserMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                requestedChannels = setOf(NotificationChannel.BROWSER_PUSH),
            ).let { eval ->
                eval.effectiveChannels shouldBe emptySet()
                eval.outcome shouldBe NotificationRoutingOutcome.SUPPRESSED_POLICY
            }

            // Raising ceiling restores prior saved user preference
            NotificationDeliveryPolicyEvaluator.evaluateMode(
                descriptor = libraryDesc,
                policy = defaultPolicy,
                savedUserMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
            ) shouldBe NotificationDeliveryMode.IN_APP_AND_PUSH

            // Admin policy OFF -> SUPPRESSED_POLICY
            val offPolicy =
                NotificationPolicySnapshot(topicModes = mapOf(NotificationTopic.LIBRARY_SYNC to NotificationDeliveryMode.OFF))
            NotificationDeliveryPolicyEvaluator.evaluate(
                descriptor = libraryDesc,
                policy = offPolicy,
                savedUserMode = NotificationDeliveryMode.IN_APP,
                requestedChannels = NotificationChannel.IN_APP_AND_PUSH,
            ).let { eval ->
                eval.effectiveChannels shouldBe emptySet()
                eval.disabledByPolicy shouldBe true
                eval.clampedByPolicy shouldBe true
                eval.outcome shouldBe NotificationRoutingOutcome.SUPPRESSED_POLICY
            }

            // Policy allows IN_APP_AND_PUSH, user opted out (OFF) -> SUPPRESSED_PREFERENCE
            NotificationDeliveryPolicyEvaluator.evaluate(
                descriptor = libraryDesc,
                policy = defaultPolicy,
                savedUserMode = NotificationDeliveryMode.OFF,
                requestedChannels = NotificationChannel.IN_APP_AND_PUSH,
            ).let { eval ->
                eval.effectiveChannels shouldBe emptySet()
                eval.disabledByPolicy shouldBe false
                eval.clampedByPolicy shouldBe false
                eval.outcome shouldBe NotificationRoutingOutcome.SUPPRESSED_PREFERENCE
            }

            // evaluateChannels helper mirrors evaluate().effectiveChannels
            NotificationDeliveryPolicyEvaluator.evaluateChannels(
                descriptor = libraryDesc,
                policy = inAppPolicy,
                savedUserMode = NotificationDeliveryMode.IN_APP_AND_PUSH,
                requestedChannels = NotificationChannel.IN_APP_AND_PUSH,
            ) shouldBe NotificationChannel.IN_APP_ONLY
        }

        test("caching notification repositories invalidate on update/reset and persistence record models round-trip fields") {
            val settingsRecord = NotificationPolicySettingsRecord(webPushEnabled = false, updatedAtMs = 10L)
            val topicRecord =
                NotificationTopicPolicyRecord(
                    topic = NotificationTopic.LIBRARY_SYNC,
                    deliveryMode = NotificationDeliveryMode.IN_APP,
                    updatedAtMs = 20L,
                )
            val prefRecord =
                AccountNotificationPreferenceRecord(
                    accountId = "acc-1",
                    topic = NotificationTopic.MEDIA_REQUESTS_AVAILABLE,
                    deliveryMode = NotificationDeliveryMode.OFF,
                    updatedAtMs = 30L,
                )
            settingsRecord.webPushEnabled shouldBe false
            settingsRecord.updatedAtMs shouldBe 10L
            topicRecord.topic shouldBe NotificationTopic.LIBRARY_SYNC
            topicRecord.deliveryMode shouldBe NotificationDeliveryMode.IN_APP
            topicRecord.updatedAtMs shouldBe 20L
            prefRecord.accountId shouldBe "acc-1"
            prefRecord.topic shouldBe NotificationTopic.MEDIA_REQUESTS_AVAILABLE
            prefRecord.deliveryMode shouldBe NotificationDeliveryMode.OFF
            prefRecord.updatedAtMs shouldBe 30L

            var policyReads = 0
            var policyState = NotificationPolicySnapshot()
            val policyDelegate =
                object : NotificationPolicyRepository {
                    override suspend fun getPolicySnapshot(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> {
                        policyReads += 1
                        return policyState.right()
                    }

                    override suspend fun updatePolicy(
                        webPushEnabled: Boolean?,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode>,
                        updatedAtMs: Long,
                    ): Either<MiruError.PersistenceError, NotificationPolicySnapshot> {
                        policyState =
                            NotificationPolicySnapshot(
                                webPushEnabled = webPushEnabled ?: policyState.webPushEnabled,
                                topicModes = topicUpdates,
                                updatedAtMs = updatedAtMs,
                            )
                        return policyState.right()
                    }

                    override suspend fun resetPolicy(): Either<MiruError.PersistenceError, NotificationPolicySnapshot> {
                        policyState = NotificationPolicySnapshot()
                        return policyState.right()
                    }
                }
            val cachedPolicy = CachingNotificationPolicyRepository(policyDelegate)
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe true
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe true
            policyReads shouldBe 1
            cachedPolicy
                .updatePolicy(false, mapOf(NotificationTopic.LIBRARY_SYNC to NotificationDeliveryMode.OFF), 100L)
                .shouldBeRight()
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe false
            policyReads shouldBe 2
            cachedPolicy.resetPolicy().shouldBeRight().webPushEnabled shouldBe true
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe true
            policyReads shouldBe 3

            var prefReads = 0
            var prefState = AccountNotificationPreferencesSnapshot()
            val prefDelegate =
                object : AccountNotificationPreferencesRepository {
                    override suspend fun getPreferences(
                        accountId: String,
                    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> {
                        prefReads += 1
                        return prefState.right()
                    }

                    override suspend fun updatePreferences(
                        accountId: String,
                        topicUpdates: Map<NotificationTopic, NotificationDeliveryMode?>,
                        updatedAtMs: Long,
                    ): Either<MiruError.PersistenceError, AccountNotificationPreferencesSnapshot> {
                        prefState =
                            AccountNotificationPreferencesSnapshot(
                                topicModes =
                                    buildMap {
                                        topicUpdates.forEach { (topic, mode) ->
                                            if (mode != null) put(topic, mode)
                                        }
                                    },
                                updatedAtMs = updatedAtMs,
                            )
                        return prefState.right()
                    }

                    override suspend fun deleteAllForAccount(accountId: String): Either<MiruError.PersistenceError, Int> {
                        val size = prefState.topicModes.size
                        prefState = AccountNotificationPreferencesSnapshot()
                        return size.right()
                    }
                }
            val cachedPrefs = CachingAccountNotificationPreferencesRepository(prefDelegate)
            cachedPrefs.getPreferences("acc-1").shouldBeRight()
            cachedPrefs.getPreferences("acc-1").shouldBeRight()
            prefReads shouldBe 1
            cachedPrefs
                .updatePreferences(
                    "acc-1",
                    mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.IN_APP),
                    200L,
                ).shouldBeRight()
            cachedPrefs.getPreferences("acc-1").shouldBeRight().topicModes[NotificationTopic.MEDIA_REQUESTS_AVAILABLE] shouldBe
                NotificationDeliveryMode.IN_APP
            prefReads shouldBe 2
            cachedPrefs.deleteAllForAccount("acc-1").shouldBeRight() shouldBe 1
            cachedPrefs.getPreferences("acc-1").shouldBeRight().topicModes shouldBe emptyMap()
            prefReads shouldBe 3
        }
    })
