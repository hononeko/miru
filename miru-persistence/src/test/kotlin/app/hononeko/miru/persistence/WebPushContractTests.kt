package app.hononeko.miru.persistence

import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedWebPushRepository
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.WebPushSubscriptionRecord
import app.hononeko.miru.persistence.model.WebPushVapidConfigRecord
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

internal fun FunSpecRootScope.webPushRepositoryTests(handleProvider: () -> DatabaseHandle) {
    context("WebPushRepository") {
        test("stores singleton VAPID config idempotently and manages per-account subscriptions with cascade delete") {
            val handle = handleProvider()
            val accounts = ExposedAuthAccountRepository(handle)
            val webPush = ExposedWebPushRepository(handle)

            webPush.getVapidConfig().shouldBeRight() shouldBe null
            val firstConfig =
                WebPushVapidConfigRecord(
                    publicKey = "pub-key-1",
                    encryptedPrivateKey = "v2:enc-priv-1",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                )
            webPush.insertVapidConfigIfAbsent(firstConfig).shouldBeRight() shouldBe true
            // Second insert ignores conflict and keeps original singleton row
            webPush
                .insertVapidConfigIfAbsent(firstConfig.copy(publicKey = "pub-key-2", createdAtMs = 2_000L))
                .shouldBeRight() shouldBe false
            webPush.getVapidConfig().shouldBeRight() shouldBe firstConfig

            accounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-wp-1",
                        username = "wpuser1",
                        usernameNormalized = "wpuser1",
                        passwordHash = "hash-1",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            accounts
                .insert(
                    AuthAccountRecord(
                        id = "acc-wp-2",
                        username = "wpuser2",
                        usernameNormalized = "wpuser2",
                        passwordHash = "hash-2",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            val sub1 =
                WebPushSubscriptionRecord(
                    id = "sub-1",
                    accountId = "acc-wp-1",
                    endpoint = "https://push.example/device-1",
                    endpointHash = "hash-d1",
                    encryptedKeys = "v2:keys-1",
                    userAgent = "Safari/17",
                    createdAtMs = 2_000L,
                    updatedAtMs = 2_000L,
                )
            webPush.upsertSubscription(sub1).shouldBeRight() shouldBe sub1

            // Upserting same (accountId, endpointHash) updates in-place preserving id & createdAtMs
            val updated =
                webPush
                    .upsertSubscription(
                        sub1.copy(
                            id = "ignored-new-id",
                            encryptedKeys = "v2:keys-1b",
                            updatedAtMs = 3_000L,
                            failureCount = 4,
                        ),
                    ).shouldBeRight()
            updated.id shouldBe "sub-1"
            updated.createdAtMs shouldBe 2_000L
            updated.encryptedKeys shouldBe "v2:keys-1b"
            updated.failureCount shouldBe 0

            webPush.findSubscriptionByEndpointHash("acc-wp-1", "hash-d1").shouldBeRight()?.id shouldBe "sub-1"

            // Delivery success & failure counters
            webPush.recordDeliveryFailure("sub-1", 3_100L).shouldBeRight() shouldBe 1
            webPush.recordDeliveryFailure("sub-1", 3_200L).shouldBeRight() shouldBe 2
            webPush.recordDeliverySuccess("sub-1", 3_300L).shouldBeRight()
            val afterSuccess = webPush.findSubscriptionByEndpointHash("acc-wp-1", "hash-d1").shouldBeRight()!!
            afterSuccess.failureCount shouldBe 0
            afterSuccess.lastSuccessAtMs shouldBe 3_300L

            // Trimming retains newest subscriptions per account
            val sub2 = sub1.copy(id = "sub-2", endpoint = "https://push.example/d2", endpointHash = "hash-d2", updatedAtMs = 4_000L)
            val sub3 = sub1.copy(id = "sub-3", endpoint = "https://push.example/d3", endpointHash = "hash-d3", updatedAtMs = 5_000L)
            webPush.upsertSubscription(sub2).shouldBeRight()
            webPush.upsertSubscription(sub3).shouldBeRight()
            webPush.trimAccountSubscriptions("acc-wp-1", maxKeep = 2).shouldBeRight() shouldBe 1
            webPush.listSubscriptionsForAccount("acc-wp-1").shouldBeRight().map { it.id } shouldBe listOf("sub-3", "sub-2")

            // Account-scoped delete refuses deleting another account's row
            webPush.deleteSubscription("acc-wp-2", "sub-3").shouldBeRight() shouldBe false
            webPush.deleteSubscriptionByEndpointHash("acc-wp-1", "hash-d3").shouldBeRight() shouldBe true
            webPush.listSubscriptionsForAccount("acc-wp-1").shouldBeRight() shouldHaveSize 1

            // Deleting the owning account cascades to web_push_subscriptions
            accounts.delete("acc-wp-1").shouldBeRight() shouldBe true
            webPush.listSubscriptionsForAccount("acc-wp-1").shouldBeRight() shouldHaveSize 0
        }
    }
}
