package app.hononeko.miru.persistence

import app.hononeko.miru.notification.NotificationCatalog
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.persistence.exposed.ExposedAccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedNotificationPolicyRepository
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.repository.CachingAccountNotificationPreferencesRepository
import app.hononeko.miru.persistence.repository.CachingNotificationPolicyRepository
import app.hononeko.miru.persistence.table.AccountNotificationPreferencesTable
import app.hononeko.miru.persistence.table.NotificationPolicySettingsTable
import app.hononeko.miru.persistence.table.NotificationTopicPoliciesTable
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.funSpec
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll

@Suppress("LongMethod")
fun notificationPolicyContractSpec(handleProvider: () -> DatabaseHandle) =
    funSpec {
        test("notification policy singleton, sparse topic overrides, reset, unknown topic ignore, and CHECK constraints") {
            val handle = handleProvider()
            val policyRepo = ExposedNotificationPolicyRepository(handle)

            // Fresh state returns defaults
            policyRepo.resetPolicy().shouldBeRight()
            val initial = policyRepo.getPolicySnapshot().shouldBeRight()
            initial.webPushEnabled shouldBe true
            initial.topicModes.shouldBeEmpty()
            initial.updatedAtMs.shouldBeNull()

            // Updating webPushEnabled and sparse topic overrides persists atomically
            val updated =
                policyRepo
                    .updatePolicy(
                        webPushEnabled = false,
                        topicUpdates =
                            mapOf(
                                NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED to NotificationDeliveryMode.IN_APP,
                                NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF,
                                NotificationTopic.SCHEDULED_TASKS_COMPLETED to NotificationDeliveryMode.IN_APP,
                            ),
                        updatedAtMs = 1_000L,
                    ).shouldBeRight()
            updated.webPushEnabled shouldBe false
            updated.topicModes shouldBe
                mapOf(
                    NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED to NotificationDeliveryMode.IN_APP,
                    NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF,
                )
            updated.updatedAtMs shouldBe 1_000L

            // Setting a topic back to default removes its sparse row
            val afterDefault =
                policyRepo
                    .updatePolicy(
                        webPushEnabled = null,
                        topicUpdates =
                            mapOf(
                                NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED to
                                    NotificationCatalog.descriptorFor(NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED).defaultMode,
                            ),
                        updatedAtMs = 2_000L,
                    ).shouldBeRight()
            afterDefault.webPushEnabled shouldBe false
            afterDefault.topicModes shouldBe mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF)
            val topicRowsCount =
                handle.readDatabase
                    .exposedReadQuery("count_topic_policy_rows") {
                        NotificationTopicPoliciesTable.selectAll().count()
                    }.shouldBeRight()
            topicRowsCount shouldBe 1L

            // Unknown DB topic strings (e.g., rolling downgrade) are silently ignored on read
            handle.database
                .exposedQuery("insert_unknown_policy_topic") {
                    NotificationTopicPoliciesTable.insert {
                        it[topic] = "FUTURE_UNKNOWN_TOPIC"
                        it[deliveryMode] = "IN_APP"
                        it[updatedAtMs] = 3_000L
                    }
                }.shouldBeRight()
            val ignoringUnknown = policyRepo.getPolicySnapshot().shouldBeRight()
            ignoringUnknown.topicModes shouldBe mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF)

            // CHECK constraints reject invalid singleton id and invalid delivery modes
            handle.database
                .exposedQuery("invalid_policy_settings_id") {
                    NotificationPolicySettingsTable.insert {
                        it[id] = 2
                        it[webPushEnabled] = true
                        it[updatedAtMs] = 1_000L
                    }
                }.shouldBeLeft()
            handle.database
                .exposedQuery("invalid_topic_policy_mode") {
                    NotificationTopicPoliciesTable.insert {
                        it[topic] = "LIBRARY_SYNC"
                        it[deliveryMode] = "PUSH_ONLY"
                        it[updatedAtMs] = 1_000L
                    }
                }.shouldBeLeft()

            // Reset clears settings and topic rows
            val reset = policyRepo.resetPolicy().shouldBeRight()
            reset.webPushEnabled shouldBe true
            reset.topicModes.shouldBeEmpty()
            reset.updatedAtMs.shouldBeNull()
        }

        test("account notification preferences upsert, clear, unknown topic ignore, CHECK constraint, and ON DELETE CASCADE") {
            val handle = handleProvider()
            val accountRepo = ExposedAuthAccountRepository(handle)
            val prefsRepo = ExposedAccountNotificationPreferencesRepository(handle)
            val accountId = "notif-pref-acc-1"
            accountRepo
                .insert(
                    AuthAccountRecord(
                        id = accountId,
                        username = "notif-user-1",
                        usernameNormalized = "notif-user-1",
                        passwordHash = "",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val empty = prefsRepo.getPreferences(accountId).shouldBeRight()
            empty.topicModes.shouldBeEmpty()
            empty.updatedAtMs.shouldBeNull()

            val updated =
                prefsRepo
                    .updatePreferences(
                        accountId = accountId,
                        topicUpdates =
                            mapOf(
                                NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.IN_APP,
                                NotificationTopic.LIBRARY_SYNC to NotificationDeliveryMode.OFF,
                            ),
                        updatedAtMs = 4_000L,
                    ).shouldBeRight()
            updated.topicModes shouldBe
                mapOf(
                    NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.IN_APP,
                    NotificationTopic.LIBRARY_SYNC to NotificationDeliveryMode.OFF,
                )
            updated.updatedAtMs shouldBe 4_000L

            // Update existing + delete null override atomically
            val mutated =
                prefsRepo
                    .updatePreferences(
                        accountId = accountId,
                        topicUpdates =
                            mapOf(
                                NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF,
                                NotificationTopic.LIBRARY_SYNC to null,
                            ),
                        updatedAtMs = 5_000L,
                    ).shouldBeRight()
            mutated.topicModes shouldBe mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF)
            mutated.updatedAtMs shouldBe 5_000L

            // Unknown DB topic strings ignored gracefully
            handle.database
                .exposedQuery("insert_unknown_account_pref_topic") {
                    AccountNotificationPreferencesTable.insert {
                        it[AccountNotificationPreferencesTable.accountId] = accountId
                        it[topic] = "FUTURE_PREF_TOPIC"
                        it[deliveryMode] = "OFF"
                        it[updatedAtMs] = 6_000L
                    }
                }.shouldBeRight()
            prefsRepo.getPreferences(accountId).shouldBeRight().topicModes shouldBe
                mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF)

            // CHECK constraint rejects invalid delivery mode
            handle.database
                .exposedQuery("invalid_account_pref_mode") {
                    AccountNotificationPreferencesTable.insert {
                        it[AccountNotificationPreferencesTable.accountId] = accountId
                        it[topic] = "LIBRARY_SYNC"
                        it[deliveryMode] = "INVALID"
                        it[updatedAtMs] = 7_000L
                    }
                }.shouldBeLeft()

            // Deleting account cascades preference rows
            accountRepo.delete(accountId).shouldBeRight() shouldBe true
            val remainingRows =
                handle.readDatabase
                    .exposedReadQuery("count_cascaded_pref_rows") {
                        AccountNotificationPreferencesTable
                            .selectAll()
                            .where { AccountNotificationPreferencesTable.accountId eq accountId }
                            .count()
                    }.shouldBeRight()
            remainingRows shouldBe 0L
        }

        test("caching notification policy and preference repositories bypass caches when HA disables caching") {
            val handle = handleProvider()
            val accountRepo = ExposedAuthAccountRepository(handle)
            val rawPolicy = ExposedNotificationPolicyRepository(handle)
            val rawPrefs = ExposedAccountNotificationPreferencesRepository(handle)
            rawPolicy.resetPolicy().shouldBeRight()

            val accountId = "notif-ha-acc-1"
            accountRepo
                .insert(
                    AuthAccountRecord(
                        id = accountId,
                        username = "notif-ha-user",
                        usernameNormalized = "notif-ha-user",
                        passwordHash = "",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            var cacheActive = false
            val cachedPolicy = CachingNotificationPolicyRepository(rawPolicy, isCacheActive = { cacheActive })
            val cachedPrefs = CachingAccountNotificationPreferencesRepository(rawPrefs, isCacheActive = { cacheActive })

            // In HA mode (isCacheActive = false), external raw DB writes are visible immediately
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe true
            rawPolicy.updatePolicy(false, emptyMap(), 1_000L).shouldBeRight()
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe false

            cachedPrefs.getPreferences(accountId).shouldBeRight().topicModes.shouldBeEmpty()
            rawPrefs
                .updatePreferences(
                    accountId,
                    mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.IN_APP),
                    1_000L,
                ).shouldBeRight()
            cachedPrefs.getPreferences(accountId).shouldBeRight().topicModes shouldBe
                mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.IN_APP)

            // In single-node mode (isCacheActive = true), cached values persist until write or invalidation
            cacheActive = true
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe false
            rawPolicy.updatePolicy(true, emptyMap(), 2_000L).shouldBeRight()
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe false
            cachedPolicy.invalidateCache()
            cachedPolicy.getPolicySnapshot().shouldBeRight().webPushEnabled shouldBe true

            cachedPrefs.getPreferences(accountId).shouldBeRight().topicModes shouldBe
                mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.IN_APP)
            rawPrefs.updatePreferences(accountId, mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF), 2_000L)
                .shouldBeRight()
            cachedPrefs.getPreferences(accountId).shouldBeRight().topicModes shouldBe
                mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.IN_APP)
            cachedPrefs.invalidateAccount(accountId)
            cachedPrefs.getPreferences(accountId).shouldBeRight().topicModes shouldBe
                mapOf(NotificationTopic.MEDIA_REQUESTS_AVAILABLE to NotificationDeliveryMode.OFF)

            // deleteAllForAccount invalidates cache entry
            cachedPrefs.deleteAllForAccount(accountId).shouldBeRight() shouldBe 1
            cachedPrefs.getPreferences(accountId).shouldBeRight().topicModes.shouldBeEmpty()

            rawPolicy.resetPolicy().shouldBeRight()
            accountRepo.delete(accountId).shouldBeRight()
        }
    }
