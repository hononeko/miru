package app.hononeko.miru.persistence

import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.factory.TestFactory
import io.kotest.core.spec.style.funSpec
import io.kotest.core.spec.style.scopes.FunSpecRootScope
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

fun inboundWebhookContractSpec(handleProvider: () -> DatabaseHandle): TestFactory =
    funSpec {
        lateinit var repo: ExposedInboundWebhookRepository

        beforeEach {
            val handle = handleProvider()
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DELETE FROM inbound_webhook_endpoints")
                }
            }
            repo = ExposedInboundWebhookRepository(handle)
        }

        registerInboundWebhookCrudAndReceiptTests { repo }
        registerInboundWebhookCheckConstraintTests { repo }
    }

private fun FunSpecRootScope.registerInboundWebhookCrudAndReceiptTests(
    repoProvider: () -> ExposedInboundWebhookRepository,
) {
    test("persists CRUD, source lookup/cleanup, secret rotation, and monotonic vs unconditional receipts across all auth modes") {
        val repo = repoProvider()
        val hashA = TokenCrypto.sha256Hex("secret-a")
        val hashB = TokenCrypto.sha256Hex("secret-b")
        val bearer =
            InboundWebhookEndpointRecord(
                id = "11111111-1111-4111-8111-111111111111",
                name = "Bearer Endpoint",
                classifierKey = "generic",
                sourceType = "seerr",
                sourceInstanceId = "default",
                allowedTopics = setOf(InboundWebhookTopic.REPORTED_ISSUES, InboundWebhookTopic.MEDIA_REQUESTS),
                authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                secretHash = hashA,
                secretPrefix = "miru_wh_aaaa",
                enabled = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        val header =
            InboundWebhookEndpointRecord(
                id = "22222222-2222-4222-8222-222222222222",
                name = "Header Endpoint",
                classifierKey = "generic",
                allowedTopics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                authHeaderName = "x-custom-secret",
                secretHash = hashB,
                secretPrefix = "miru_wh_bbbb",
                enabled = true,
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L,
            )
        val hmac =
            InboundWebhookEndpointRecord(
                id = "33333333-3333-4333-8333-333333333333",
                name = "HMAC Endpoint",
                classifierKey = "generic",
                sourceType = "seerr",
                sourceInstanceId = "default",
                allowedTopics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                authMode = InboundWebhookAuthMode.HMAC_SHA256,
                encryptedSecret = "v2:fakeiv.fakeciphertext",
                secretPrefix = "miru_wh_cccc",
                enabled = false,
                createdAtMs = 3_000L,
                updatedAtMs = 3_000L,
            )

        repo.insert(bearer).shouldBeRight()
        repo.insert(header).shouldBeRight()
        repo.insert(hmac).shouldBeRight()

        repo.findAll().shouldBeRight().map { it.id }.shouldContainExactly(bearer.id, header.id, hmac.id)
        val loadedBearer = repo.findById(bearer.id).shouldBeRight().shouldNotBeNull()
        loadedBearer.allowedTopics shouldBe setOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.REPORTED_ISSUES)
        loadedBearer.secretHash shouldBe hashA
        loadedBearer.encryptedSecret.shouldBeNull()

        repo.findBySource("seerr", "default").shouldBeRight().map { it.id }.shouldContainExactly(bearer.id, hmac.id)
        repo.findBySource("seerr", "other").shouldBeRight() shouldBe emptyList()

        verifyReceiptSemantics(repo, bearer.id, header.id)
        verifyUpdateRotationAndCleanup(repo, loadedBearer, header.id, hashA)
    }
}

private suspend fun verifyReceiptSemantics(
    repo: ExposedInboundWebhookRepository,
    bearerId: String,
    headerId: String,
) {
    repo.recordReceiptUnconditional(bearerId, 10_000L, "test_ping").shouldBeRight() shouldBe true
    repo.findById(bearerId).shouldBeRight().shouldNotBeNull().let {
        it.lastReceivedAtMs shouldBe 10_000L
        it.lastEventLabel shouldBe "test_ping"
    }
    repo.recordReceiptUnconditional(bearerId, 9_500L, "older_ping").shouldBeRight() shouldBe true
    repo.findById(bearerId).shouldBeRight().shouldNotBeNull().let {
        it.lastReceivedAtMs shouldBe 9_500L
        it.lastEventLabel shouldBe "older_ping"
    }

    repo.recordReceiptMonotonic(bearerId, 9_000L, "stale").shouldBeRight() shouldBe false
    repo.recordReceiptMonotonic(bearerId, 9_500L, "equal").shouldBeRight() shouldBe false
    repo.findById(bearerId).shouldBeRight().shouldNotBeNull().let {
        it.lastReceivedAtMs shouldBe 9_500L
        it.lastEventLabel shouldBe "older_ping"
    }
    repo.recordReceiptMonotonic(bearerId, 12_000L, "webhook").shouldBeRight() shouldBe true
    repo.findById(bearerId).shouldBeRight().shouldNotBeNull().let {
        it.lastReceivedAtMs shouldBe 12_000L
        it.lastEventLabel shouldBe "webhook"
    }
    repo.recordReceiptMonotonic(headerId, 5_000L, "initial").shouldBeRight() shouldBe true
    repo.findById(headerId).shouldBeRight().shouldNotBeNull().lastReceivedAtMs shouldBe 5_000L
}

private suspend fun verifyUpdateRotationAndCleanup(
    repo: ExposedInboundWebhookRepository,
    loadedBearer: InboundWebhookEndpointRecord,
    headerId: String,
    originalHash: String,
) {
    repo
        .update(loadedBearer.copy(name = "Renamed Bearer", enabled = false, updatedAtMs = 15_000L))
        .shouldBeRight() shouldBe true
    repo.findById(loadedBearer.id).shouldBeRight().shouldNotBeNull().let {
        it.name shouldBe "Renamed Bearer"
        it.enabled shouldBe false
        it.secretHash shouldBe originalHash
        it.lastReceivedAtMs shouldBe 12_000L
        it.updatedAtMs shouldBe 15_000L
    }

    val rotatedHash = TokenCrypto.sha256Hex("secret-a-v2")
    val rotated =
        repo
            .rotateSecret(
                id = loadedBearer.id,
                secretHash = rotatedHash,
                encryptedSecret = null,
                secretPrefix = "miru_wh_zzzz",
                updatedAtMs = 20_000L,
            ).shouldBeRight()
            .shouldNotBeNull()
    rotated.secretHash shouldBe rotatedHash
    rotated.secretPrefix shouldBe "miru_wh_zzzz"
    rotated.updatedAtMs shouldBe 20_000L
    rotated.lastReceivedAtMs shouldBe 12_000L
    rotated.name shouldBe "Renamed Bearer"

    repo
        .rotateSecret(
            id = "99999999-9999-4999-8999-999999999999",
            secretHash = rotatedHash,
            encryptedSecret = null,
            secretPrefix = "miru_wh_none",
            updatedAtMs = 21_000L,
        ).shouldBeRight()
        .shouldBeNull()

    repo.deleteBySource("seerr", "default").shouldBeRight() shouldBe 2
    repo.findAll().shouldBeRight().map { it.id }.shouldContainExactly(headerId)
    repo.deleteById(headerId).shouldBeRight() shouldBe true
    repo.deleteById(headerId).shouldBeRight() shouldBe false
}

private fun FunSpecRootScope.registerInboundWebhookCheckConstraintTests(
    repoProvider: () -> ExposedInboundWebhookRepository,
) {
    test("enforces DB CHECK constraints on credential parity and atomic source binding on both SQLite and PostgreSQL") {
        val repo = repoProvider()
        val hash = TokenCrypto.sha256Hex("secret-check")
        val base =
            InboundWebhookEndpointRecord(
                id = "44444444-4444-4444-8444-444444444444",
                name = "Check Test",
                allowedTopics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                secretHash = hash,
                secretPrefix = "miru_wh_test",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        val invalidRows =
            listOf(
                base.copy(id = "c1", authHeaderName = "x-token"),
                base.copy(id = "c2", encryptedSecret = "v2:a.b"),
                base.copy(id = "c3", secretHash = null),
                base.copy(id = "c4", authMode = InboundWebhookAuthMode.HEADER_TOKEN, authHeaderName = null),
                base.copy(
                    id = "c5",
                    authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                    authHeaderName = "x-tok",
                    encryptedSecret = "v2:a.b",
                ),
                base.copy(id = "c6", authMode = InboundWebhookAuthMode.HMAC_SHA256, secretHash = null),
                base.copy(
                    id = "c7",
                    authMode = InboundWebhookAuthMode.HMAC_SHA256,
                    secretHash = hash,
                    encryptedSecret = "v2:a.b",
                ),
                base.copy(
                    id = "c8",
                    authMode = InboundWebhookAuthMode.HMAC_SHA256,
                    secretHash = null,
                    encryptedSecret = "v2:a.b",
                    authHeaderName = "x-sig",
                ),
                base.copy(id = "c9", sourceType = "seerr", sourceInstanceId = null),
                base.copy(id = "c10", sourceType = null, sourceInstanceId = "default"),
            )
        for (invalid in invalidRows) {
            repo.insert(invalid).shouldBeLeft()
        }
        repo.findAll().shouldBeRight() shouldBe emptyList()
    }
}
