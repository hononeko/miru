package app.hononeko.miru.persistence

import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.auth.TokenCrypto
import app.hononeko.miru.persistence.exposed.ExposedInboundWebhookRepository
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptFilter
import app.hononeko.miru.persistence.model.InboundWebhookReceiptRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptStatus
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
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
        registerInboundWebhookReceiptLogTests { repo }
        registerInboundWebhookHmacSchemeAndExternalIdTests { repo }
        registerInboundWebhookCheckConstraintTests { repo }
    }

private fun FunSpecRootScope.registerInboundWebhookCrudAndReceiptTests(
    repoProvider: () -> ExposedInboundWebhookRepository,
) {
    test("persists CRUD, source lookup/cleanup, secret rotation, and monotonic vs unconditional receipts across all auth modes") {
        val repo = repoProvider()
        val encKey = TestCredentials.encryptionKey(seed = "contract-enc")
        val secretA = TestCredentials.webhookSecret(seed = "contract-a")
        val secretB = TestCredentials.webhookSecret(seed = "contract-b")
        val hmacSecret = TestCredentials.webhookSecret(seed = "contract-hmac")
        val hashA = TokenCrypto.sha256Hex(secretA)
        val hashB = TokenCrypto.sha256Hex(secretB)
        val hmacId = "33333333-3333-4333-8333-333333333333"
        val hmacCiphertext =
            CredentialCrypto
                .encrypt(hmacSecret, encKey, CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET, recordId = hmacId)
                .shouldBeRight()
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
                secretPrefix = secretA.take(12),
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
                secretPrefix = secretB.take(12),
                enabled = true,
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L,
            )
        val hmac =
            InboundWebhookEndpointRecord(
                id = hmacId,
                name = "HMAC Endpoint",
                classifierKey = "generic",
                sourceType = "seerr",
                sourceInstanceId = "default",
                allowedTopics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                authMode = InboundWebhookAuthMode.HMAC_SHA256,
                encryptedSecret = hmacCiphertext,
                secretPrefix = hmacSecret.take(12),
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

    val rotatedSecret = TestCredentials.webhookSecret(seed = "contract-a-v2")
    val rotatedHash = TokenCrypto.sha256Hex(rotatedSecret)
    val rotatedPrefix = rotatedSecret.take(12)
    val rotated =
        repo
            .rotateSecret(
                id = loadedBearer.id,
                secretHash = rotatedHash,
                encryptedSecret = null,
                secretPrefix = rotatedPrefix,
                updatedAtMs = 20_000L,
            ).shouldBeRight()
            .shouldNotBeNull()
    rotated.secretHash shouldBe rotatedHash
    rotated.secretPrefix shouldBe rotatedPrefix
    rotated.updatedAtMs shouldBe 20_000L
    rotated.lastReceivedAtMs shouldBe 12_000L
    rotated.name shouldBe "Renamed Bearer"

    val atomicSecret = TestCredentials.webhookSecret(seed = "contract-a-v3")
    val atomicHash = TokenCrypto.sha256Hex(atomicSecret)
    val atomicPrefix = atomicSecret.take(12)
    val atomicUpdated =
        repo
            .updateWithSecret(
                rotated.copy(
                    name = "Atomic Bearer",
                    receiverBaseUrl = "http://miru:8080",
                    secretHash = atomicHash,
                    secretPrefix = atomicPrefix,
                    enabled = true,
                    updatedAtMs = 20_500L,
                ),
            ).shouldBeRight()
            .shouldNotBeNull()
    atomicUpdated.name shouldBe "Atomic Bearer"
    atomicUpdated.receiverBaseUrl shouldBe "http://miru:8080"
    atomicUpdated.secretHash shouldBe atomicHash
    atomicUpdated.secretPrefix shouldBe atomicPrefix
    atomicUpdated.enabled shouldBe true

    repo
        .updateWithSecret(atomicUpdated.copy(id = "99999999-9999-4999-8999-999999999999"))
        .shouldBeRight()
        .shouldBeNull()

    repo
        .rotateSecret(
            id = "99999999-9999-4999-8999-999999999999",
            secretHash = rotatedHash,
            encryptedSecret = null,
            secretPrefix = rotatedPrefix,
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
        val encKey = TestCredentials.encryptionKey(seed = "contract-check-enc")
        val secret = TestCredentials.webhookSecret(seed = "contract-check")
        val hash = TokenCrypto.sha256Hex(secret)
        val ciphertext =
            CredentialCrypto
                .encrypt(secret, encKey, CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET, recordId = "check")
                .shouldBeRight()
        val base =
            InboundWebhookEndpointRecord(
                id = "44444444-4444-4444-8444-444444444444",
                name = "Check Test",
                allowedTopics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                secretHash = hash,
                secretPrefix = secret.take(12),
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        val invalidRows =
            listOf(
                base.copy(id = "c1", authHeaderName = "x-token"),
                base.copy(id = "c2", encryptedSecret = ciphertext),
                base.copy(id = "c3", secretHash = null),
                base.copy(id = "c4", authMode = InboundWebhookAuthMode.HEADER_TOKEN, authHeaderName = null),
                base.copy(
                    id = "c5",
                    authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                    authHeaderName = "x-tok",
                    encryptedSecret = ciphertext,
                ),
                base.copy(id = "c6", authMode = InboundWebhookAuthMode.HMAC_SHA256, secretHash = null),
                base.copy(
                    id = "c7",
                    authMode = InboundWebhookAuthMode.HMAC_SHA256,
                    secretHash = hash,
                    encryptedSecret = ciphertext,
                ),
                base.copy(
                    id = "c8",
                    authMode = InboundWebhookAuthMode.HMAC_SHA256,
                    secretHash = null,
                    encryptedSecret = ciphertext,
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

private fun FunSpecRootScope.registerInboundWebhookReceiptLogTests(
    repoProvider: () -> ExposedInboundWebhookRepository,
) {
    test("persists, filters, paginates, prunes oldest, and cascades inbound receipt logs on SQLite and PostgreSQL") {
        val repo = repoProvider()
        val secretR1 = TestCredentials.webhookSecret(seed = "contract-r1")
        val secretR2 = TestCredentials.webhookSecret(seed = "contract-r2")
        val hashA = TokenCrypto.sha256Hex(secretR1)
        val hashB = TokenCrypto.sha256Hex(secretR2)
        val epA =
            InboundWebhookEndpointRecord(
                id = "aaaa1111-1111-4111-8111-111111111111",
                name = "Seerr Primary",
                allowedTopics = setOf(InboundWebhookTopic.MEDIA_REQUESTS),
                authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                secretHash = hashA,
                secretPrefix = secretR1.take(12),
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )
        val epB =
            InboundWebhookEndpointRecord(
                id = "bbbb2222-2222-4222-8222-222222222222",
                name = "Custom Automation",
                allowedTopics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                secretHash = hashB,
                secretPrefix = secretR2.take(12),
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L,
            )
        repo.insert(epA).shouldBeRight()
        repo.insert(epB).shouldBeRight()

        val r1 =
            InboundWebhookReceiptRecord(
                id = "rec-1",
                endpointId = epA.id,
                endpointName = epA.name,
                status = InboundWebhookReceiptStatus.FAILED,
                httpStatus = 401,
                outcomeCode = "invalid_auth_scheme",
                errorMessage = "Authorization header must start with 'Bearer ' followed by the webhook secret.",
                receivedAtMs = 10_000L,
            )
        val r2 =
            InboundWebhookReceiptRecord(
                id = "rec-2",
                endpointId = epA.id,
                endpointName = epA.name,
                status = InboundWebhookReceiptStatus.TEST_PING,
                httpStatus = 200,
                outcomeCode = "test_ping",
                eventLabel = "test_ping",
                receivedAtMs = 20_000L,
            )
        val r3 =
            InboundWebhookReceiptRecord(
                id = "rec-3",
                endpointId = epB.id,
                endpointName = epB.name,
                status = InboundWebhookReceiptStatus.ACCEPTED,
                httpStatus = 202,
                outcomeCode = "accepted",
                eventLabel = "generic",
                triggeredTopics = listOf(InboundWebhookTopic.REPORTED_ISSUES),
                receivedAtMs = 30_000L,
            )
        val r4 =
            InboundWebhookReceiptRecord(
                id = "rec-4",
                endpointId = epA.id,
                endpointName = epA.name,
                status = InboundWebhookReceiptStatus.IGNORED,
                httpStatus = 202,
                outcomeCode = "ignored",
                receivedAtMs = 40_000L,
            )

        repo.insertReceipt(r1, maxRetainedRows = 10).shouldBeRight() shouldBe 0
        repo.insertReceipt(r2, maxRetainedRows = 10).shouldBeRight() shouldBe 0
        repo.insertReceipt(r3, maxRetainedRows = 10).shouldBeRight() shouldBe 0
        repo.insertReceipt(r4, maxRetainedRows = 3).shouldBeRight() shouldBe 1

        // Oldest row (r1) was pruned; newest-first ordering applies
        val all = repo.queryReceipts(InboundWebhookReceiptFilter(limit = 10, offset = 0)).shouldBeRight()
        all.totalCount shouldBe 3L
        all.items.map { it.id } shouldContainExactly listOf("rec-4", "rec-3", "rec-2")
        all.items[1].triggeredTopics shouldContainExactly listOf(InboundWebhookTopic.REPORTED_ISSUES)

        // Status + endpointId filtering + pagination
        val byStatus =
            repo.queryReceipts(InboundWebhookReceiptFilter(status = InboundWebhookReceiptStatus.ACCEPTED)).shouldBeRight()
        byStatus.totalCount shouldBe 1L
        byStatus.items.map { it.id } shouldContainExactly listOf("rec-3")

        val byEndpointPage =
            repo
                .queryReceipts(InboundWebhookReceiptFilter(endpointId = epA.id, limit = 1, offset = 1))
                .shouldBeRight()
        byEndpointPage.totalCount shouldBe 2L
        byEndpointPage.items.map { it.id } shouldContainExactly listOf("rec-2")

        // Deleting endpoint cascades its receipts
        repo.deleteById(epA.id).shouldBeRight() shouldBe true
        val remaining = repo.queryReceipts(InboundWebhookReceiptFilter()).shouldBeRight()
        remaining.totalCount shouldBe 1L
        remaining.items.map { it.id } shouldContainExactly listOf("rec-3")
    }
}

private fun FunSpecRootScope.registerInboundWebhookHmacSchemeAndExternalIdTests(
    repoProvider: () -> ExposedInboundWebhookRepository,
) {
    test("persists hmacScheme, externalWebhookId, and LIBRARY_CATALOG topic on both SQLite and PostgreSQL") {
        val repo = repoProvider()
        val encKey = TestCredentials.encryptionKey(seed = "contract-silo-enc")
        val secret = TestCredentials.webhookSecret(seed = "contract-silo-secret")
        val siloId = "55555555-5555-4555-8555-555555555555"
        val ciphertext =
            CredentialCrypto
                .encrypt(secret, encKey, CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET, recordId = siloId)
                .shouldBeRight()
        val record =
            InboundWebhookEndpointRecord(
                id = siloId,
                name = "Home Silo (Auto)",
                classifierKey = "silo",
                sourceType = "silo",
                sourceInstanceId = "srv-silo-1",
                allowedTopics = setOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.LIBRARY_CATALOG),
                authMode = InboundWebhookAuthMode.HMAC_SHA256,
                hmacScheme = InboundWebhookHmacScheme.SILO_V1,
                encryptedSecret = ciphertext,
                secretPrefix = secret.take(12),
                externalWebhookId = "01JSILOCHANNEL",
                receiverBaseUrl = "https://miru.example.com",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        val inserted = repo.insert(record).shouldBeRight()
        inserted.hmacScheme shouldBe InboundWebhookHmacScheme.SILO_V1
        inserted.externalWebhookId shouldBe "01JSILOCHANNEL"
        inserted.receiverBaseUrl shouldBe "https://miru.example.com"
        inserted.allowedTopics shouldBe setOf(InboundWebhookTopic.LIBRARY_CATALOG, InboundWebhookTopic.MEDIA_REQUESTS)

        val loaded = repo.findById(siloId).shouldBeRight().shouldNotBeNull()
        loaded.hmacScheme shouldBe InboundWebhookHmacScheme.SILO_V1
        loaded.externalWebhookId shouldBe "01JSILOCHANNEL"
        loaded.receiverBaseUrl shouldBe "https://miru.example.com"
        loaded.allowedTopics shouldBe setOf(InboundWebhookTopic.LIBRARY_CATALOG, InboundWebhookTopic.MEDIA_REQUESTS)
    }
}
